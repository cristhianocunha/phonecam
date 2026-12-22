package dev.phonecam

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        private const val REQ_CAMERA = 1
        private const val PREFS = "phonecam"
        private const val KEY_FRONT = "front"

        // Extras usados pelo comando `phonecam` no PC:
        //   adb shell am start -S -n dev.phonecam/.MainActivity --ez autostart true --ez front true
        const val EXTRA_AUTOSTART = "autostart"
        const val EXTRA_FRONT = "front"

        // Ajustes opcionais, válidos só para a transmissão iniciada por esse comando:
        //   --ei ev -12 (passos de exposição)  --ei bitrate 4000000  --es size 1280x720
        const val EXTRA_EV = "ev"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_SIZE = "size"
    }

    private lateinit var prefs: SharedPreferences

    private lateinit var statusView: TextView
    private lateinit var toggle: Button
    private lateinit var cameraButton: Button

    // Atualiza o status enquanto a tela está aberta, porque o serviço não fala com a Activity.
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            statusView.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        statusView = findViewById(R.id.status)
        toggle = findViewById(R.id.toggle)
        toggle.setOnClickListener {
            if (StreamService.isRunning) stopStream() else askPermissionAndStart()
        }
        cameraButton = findViewById(R.id.camera)
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        // Com o serviço rodando, a escolha atual dele vale mais do que a salva.
        if (!StreamService.isRunning) {
            StreamService.useFront = prefs.getBoolean(KEY_FRONT, true)
        }
        cameraButton.setOnClickListener {
            if (StreamService.isRunning) {
                Toast.makeText(this, "Pare a transmissão para trocar a câmera", Toast.LENGTH_SHORT).show()
            } else {
                StreamService.useFront = !StreamService.useFront
                prefs.edit().putBoolean(KEY_FRONT, StreamService.useFront).apply()
                refresh()
            }
        }
        // Só na primeira criação: ao girar a tela, a Activity é recriada com o mesmo
        // Intent, e o stream não deve reiniciar sozinho depois de você tocar em Parar.
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null || StreamService.isRunning) return
        if (intent.hasExtra(EXTRA_FRONT)) {
            StreamService.useFront = intent.getBooleanExtra(EXTRA_FRONT, true)
            prefs.edit().putBoolean(KEY_FRONT, StreamService.useFront).apply()
        }
        if (intent.getBooleanExtra(EXTRA_AUTOSTART, false)) {
            intent.removeExtra(EXTRA_AUTOSTART)
            StreamService.tuning = readTuning(intent)
            askPermissionAndStart()
        }
    }

    private fun readTuning(intent: Intent): StreamService.Tuning {
        val size = intent.getStringExtra(EXTRA_SIZE)?.lowercase()?.split("x")?.mapNotNull { it.toIntOrNull() }
        val default = StreamService.Tuning()
        return StreamService.Tuning(
            maxWidth = size?.getOrNull(0) ?: default.maxWidth,
            maxHeight = size?.getOrNull(1) ?: default.maxHeight,
            bitrate = intent.getIntExtra(EXTRA_BITRATE, default.bitrate).coerceIn(500_000, 20_000_000),
            exposureSteps = intent.getIntExtra(EXTRA_EV, default.exposureSteps)
        )
    }

    override fun onResume() {
        super.onResume()
        statusView.post(ticker)
    }

    override fun onPause() {
        statusView.removeCallbacks(ticker)
        super.onPause()
    }

    private fun refresh() {
        statusView.text = StreamService.status
        toggle.text = if (StreamService.isRunning) "Parar" else "Iniciar"
        cameraButton.text = if (StreamService.useFront) "Câmera: frontal" else "Câmera: traseira"
    }

    private fun askPermissionAndStart() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startStream()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startStream()
        } else {
            statusView.text = "Permissão de câmera negada"
        }
    }

    private fun startStream() {
        val intent = Intent(this, StreamService::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopStream() {
        stopService(Intent(this, StreamService::class.java))
    }
}
