package dev.phonecam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.view.Surface
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Captura a câmera escolhida, codifica em H.264 com o encoder de hardware e
 * envia o fluxo bruto (Annex B) para um cliente conectado em 127.0.0.1:PORT.
 * O cliente chega pelo USB via `adb forward`, então a porta não fica exposta na rede.
 */
class StreamService : Service() {

    companion object {
        const val PORT = 5000
        private const val TAG = "PhoneCam"
        private const val CHANNEL_ID = "phonecam"
        private const val NOTIF_ID = 1
        // 1280x960 (4:3) é o que sai na câmera virtual. Capturar maior só custa fps e atraso.
        private const val MAX_W = 1280
        private const val MAX_H = 960
        private const val FPS = 30
        private const val BITRATE = 8_000_000

        // Com pouca luz a câmera expõe cada quadro por mais tempo e o fps cai, mesmo pedindo
        // 30 fixos. Escurecer um pouco (passos de compensação) devolve o fps.
        private const val EXPOSURE_STEPS = -6

        // Quadros à espera do USB. Passou disso, o cliente está lento: é melhor pular
        // até o próximo keyframe do que acumular atraso.
        private const val MAX_QUEUED = 4

        // Delimitador de quadro (AUD). Enviado depois de cada quadro, avisa ao decodificador
        // que ele terminou; sem isso, o quadro só é liberado quando o seguinte chega.
        private val FRAME_END = byteArrayOf(0, 0, 0, 1, 9, 0xF0.toByte())

        @Volatile
        var tuning = Tuning()

        @Volatile
        var isRunning = false

        @Volatile
        var status = "Parado"

        // false = traseira, true = frontal. Só muda com o stream parado.
        // A MainActivity carrega e salva a escolha; o padrão é a frontal.
        @Volatile
        var useFront = true
    }

    data class Tuning(
        val maxWidth: Int = MAX_W,
        val maxHeight: Int = MAX_H,
        val bitrate: Int = BITRATE,
        val exposureSteps: Int = EXPOSURE_STEPS
    )

    /** Um cliente e a fila curta de quadros que a thread dele envia. */
    private class Client(val socket: Socket) {
        val queue = LinkedBlockingQueue<ByteArray>()
        fun close() {
            try {
                socket.close()
            } catch (e: Exception) {
            }
        }
    }

    private val lock = Any()
    private var cameraThread: HandlerThread? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var server: ServerSocket? = null

    @Volatile
    private var encoding = false

    @Volatile
    private var wantSyncFrame = false

    // Protegidos por `lock`.
    private var client: Client? = null
    private var clientNeedsKey = false
    private var configBytes: ByteArray? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification())
        if (!isRunning) {
            try {
                startStreaming()
            } catch (e: Exception) {
                stopStreaming()
                status = "Erro: ${e.message}"
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopStreaming()
        super.onDestroy()
    }

    private fun startStreaming() {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val wantedFacing = if (useFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val cameraId = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wantedFacing
        } ?: throw IllegalStateException(if (useFront) "sem câmera frontal" else "sem câmera traseira")
        Log.i(TAG, "usando câmera $cameraId (${if (useFront) "frontal" else "traseira"})")
        val chars = manager.getCameraCharacteristics(cameraId)
        val tune = tuning

        // Maior resolução, dentro do limite pedido, que o encoder aceita.
        val size = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(MediaCodec::class.java)
            ?.filter { it.width <= tune.maxWidth && it.height <= tune.maxHeight }
            ?.maxByOrNull { it.width * it.height }
            ?: throw IllegalStateException("nenhuma resolução compatível com o encoder")

        // Prefere a faixa que termina em 30 fps, com o piso mais alto.
        val fpsRange: Range<Int>? = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.maxByOrNull { (if (it.upper == FPS) 1000 else 0) + it.lower }
            ?.takeIf { it.upper <= FPS }

        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        val useContinuousAf = afModes.contains(CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO)

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, tune.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            // Um keyframe por segundo: um cliente que entra no meio do fluxo se recupera rápido.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // 0 = tempo real: pede ao encoder que não segure frames.
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        val exposure = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            ?.clamp(tune.exposureSteps) ?: 0

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        encoder.start()

        encoding = true
        Log.i(TAG, "encoder ${size.width}x${size.height} iniciado, fps=$fpsRange ev=$exposure bitrate=${tune.bitrate}")
        thread(name = "encoder") { encodeLoop(encoder, inputSurface) }

        // Só 127.0.0.1: o acesso vem do adb forward, não da rede Wi-Fi.
        val srv = ServerSocket()
        srv.reuseAddress = true
        srv.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT))
        server = srv
        thread(name = "accept") {
            while (!srv.isClosed) {
                val s = try {
                    srv.accept()
                } catch (e: Exception) {
                    break
                }
                onClient(s)
            }
        }

        val camThread = HandlerThread("camera").also { it.start() }
        cameraThread = camThread
        val handler = Handler(camThread.looper)

        manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                camera = device
                device.createCaptureSession(listOf(inputSurface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(inputSurface)
                            if (useContinuousAf) {
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            }
                            if (fpsRange != null) {
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                            }
                            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, exposure)
                        }.build()
                        s.setRepeatingRequest(request, null, handler)
                        status = "Pronto: ${size.width}x${size.height}, aguardando USB"
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        status = "Falha ao configurar a câmera"
                    }
                }, handler)
            }

            override fun onDisconnected(device: CameraDevice) {
                device.close()
                status = "Câmera desconectada"
            }

            override fun onError(device: CameraDevice, error: Int) {
                device.close()
                status = "Erro da câmera ($error)"
            }
        }, handler)

        isRunning = true
        status = "Abrindo a câmera..."
    }

    private fun onClient(s: Socket) {
        val c = Client(s)
        try {
            s.tcpNoDelay = true
            // Buffer pequeno: o que fica nele é atraso que a fila não enxerga.
            s.sendBufferSize = 64 * 1024
        } catch (e: Exception) {
            Log.w(TAG, "falha ao aceitar cliente", e)
            c.close()
            return
        }
        synchronized(lock) {
            client?.close()
            // Sem o SPS/PPS o cliente não consegue decodificar nada.
            configBytes?.let { c.queue.add(it) }
            client = c
            clientNeedsKey = true
            wantSyncFrame = true
            status = "Transmitindo para o cliente USB"
            Log.i(TAG, "cliente conectado, config=${configBytes?.size ?: -1} bytes")
        }
        thread(name = "sender") { sendLoop(c) }
    }

    private fun sendLoop(c: Client) {
        try {
            val out = c.socket.getOutputStream()
            while (!c.socket.isClosed) {
                val bytes = c.queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                out.write(bytes)
            }
        } catch (e: Exception) {
            // Cliente saiu ou foi substituído.
        } finally {
            c.close()
            synchronized(lock) {
                if (client === c) {
                    client = null
                    if (encoding) status = "Cliente desconectado, aguardando USB"
                }
            }
        }
    }

    private fun encodeLoop(encoder: MediaCodec, inputSurface: Surface) {
        val info = MediaCodec.BufferInfo()
        var events = 0
        var sent = 0
        var dropped = 0
        try {
            while (encoding) {
                if (wantSyncFrame) {
                    wantSyncFrame = false
                    encoder.setParameters(Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    })
                    Log.i(TAG, "pedido de keyframe enviado")
                }

                val idx = encoder.dequeueOutputBuffer(info, 100_000)
                events++
                if (events <= 5 || events % 100 == 0) {
                    Log.i(TAG, "dequeue #$events idx=$idx size=${info.size} flags=${info.flags} enviados=$sent descartados=$dropped atraso_ms=${captureDelayMs(info)}")
                }
                if (idx < 0) continue
                if (info.size == 0) {
                    encoder.releaseOutputBuffer(idx, false)
                    continue
                }

                val buf = encoder.getOutputBuffer(idx)
                if (buf != null) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val bytes = ByteArray(info.size)
                    buf.get(bytes)

                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                    synchronized(lock) {
                        if (isConfig) {
                            configBytes = bytes
                            client?.queue?.add(bytes)
                        } else client?.let { c ->
                            if (c.queue.size >= MAX_QUEUED) {
                                // Descarta o atraso e recomeça de um keyframe novo.
                                dropped += c.queue.size
                                c.queue.clear()
                                configBytes?.let { c.queue.add(it) }
                                clientNeedsKey = true
                                wantSyncFrame = true
                            }
                            // Depois de conectar, descarta até o próximo keyframe.
                            if (!clientNeedsKey || isKey) {
                                clientNeedsKey = false
                                c.queue.add(bytes + FRAME_END)
                                sent++
                            }
                        }
                    }
                }
                encoder.releaseOutputBuffer(idx, false)
            }
        } catch (e: Exception) {
            status = "Erro no encoder: ${e.message}"
        } finally {
            try {
                encoder.stop()
            } catch (e: Exception) {
                // Já parado.
            }
            encoder.release()
            inputSurface.release()
        }
    }

    /** Tempo da captura até a saída do encoder. A câmera pode usar qualquer um dos dois relógios. */
    private fun captureDelayMs(info: MediaCodec.BufferInfo): Long {
        val mono = System.nanoTime() / 1000 - info.presentationTimeUs
        val boot = SystemClock.elapsedRealtimeNanos() / 1000 - info.presentationTimeUs
        return (if (mono >= 0) mono else boot) / 1000
    }

    private fun stopStreaming() {
        encoding = false
        try {
            session?.close()
        } catch (e: Exception) {
        }
        session = null
        try {
            camera?.close()
        } catch (e: Exception) {
        }
        camera = null
        try {
            server?.close()
        } catch (e: Exception) {
        }
        server = null
        synchronized(lock) {
            client?.close()
            client = null
            configBytes = null
        }
        cameraThread?.quitSafely()
        cameraThread = null
        isRunning = false
        status = "Parado"
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "PhoneCam", NotificationManager.IMPORTANCE_LOW)
            )
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("PhoneCam")
            .setContentText("Câmera sendo transmitida por USB")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
    }
}
