#!/usr/bin/env python3
"""PhoneCam (PC): recebe o H.264 do app no celular via adb e grava no v4l2loopback.

Uso:
    python3 phonecam_client.py                 # /dev/video10, porta 5000, espelha H e V
    python3 phonecam_client.py --flip ""       # sem espelhar
    python3 phonecam_client.py --flip h        # só horizontal

Antes: o app PhoneCam no celular precisa estar com a transmissão iniciada (botão Iniciar).
"""
import argparse
import os
import shutil
import signal
import subprocess
import sys
import time

RETRY_SECONDS = 2


def die(msg):
    print(f"erro: {msg}", file=sys.stderr)
    sys.exit(1)


def adb(*args):
    return subprocess.run(["adb", *args], capture_output=True, text=True)


def build_vf(flip, size):
    filters = []
    if "h" in flip:
        filters.append("hflip")
    if "v" in flip:
        filters.append("vflip")
    if size:
        w, h = size.lower().split("x")
        filters.append(f"scale={int(w)}:{int(h)}")
    return ",".join(filters)


def run_ffmpeg(port, dev, vf):
    cmd = [
        # "error": com o relógio como marcação de tempo, o ffmpeg avisa "Non-monotonic DTS"
        # a cada frame. É inofensivo para a câmera virtual e só enchia o log.
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin",
        "-fflags", "nobuffer",
        # O H.264 do MediaCodec chega sem marcação de tempo. Sem o relógio, todo frame
        # parece ser do mesmo instante e o ffmpeg descarta tudo depois do primeiro.
        "-use_wallclock_as_timestamps", "1",
        # Decodificação em uma thread só: com várias, o ffmpeg segura um frame por thread
        # (num PC com muitos núcleos, ~11 frames, mais de 1 s de atraso a 10 fps).
        "-flags", "low_delay", "-threads", "1",
        # Janela de análise explícita: sem ela o ffmpeg às vezes não acha o SPS e desiste.
        "-analyzeduration", "2000000", "-probesize", "5000000",
        "-f", "h264",
        "-i", f"tcp://127.0.0.1:{port}",
    ]
    if vf:
        cmd += ["-vf", vf]
    # Escreve cada frame assim que ele chega, sem o controle de taxa que descartava frames.
    cmd += ["-fps_mode", "passthrough"]
    # yuv420p (YU12): o v4l2loopback não entrega frames quando o escritor manda yuyv422.
    # Uma thread também na saída: o codificador rawvideo usa threads por quadro e
    # segurava um quadro inteiro antes de gravar.
    cmd += ["-threads", "1", "-pix_fmt", "yuv420p", "-f", "v4l2", dev]
    return subprocess.Popen(cmd)


def main():
    ap = argparse.ArgumentParser(description="Câmera do celular como webcam (PhoneCam).")
    ap.add_argument("--dev", default="/dev/video10", help="dispositivo v4l2loopback")
    ap.add_argument("--port", type=int, default=5000, help="porta do app no celular")
    ap.add_argument("--flip", default="hv", help="h = espelhar horizontal, v = vertical, vazio = nada")
    ap.add_argument("--size", default="1280x960",
                    help="resolução enviada ao loopback (4:3 mantém a proporção da câmera; use 1280x720 para 16:9)")
    args = ap.parse_args()

    if shutil.which("adb") is None:
        die("adb não encontrado")
    if shutil.which("ffmpeg") is None:
        die("ffmpeg não encontrado")
    if not os.path.exists(args.dev):
        die(f"{args.dev} não existe (carregue o módulo v4l2loopback)")
    if adb("get-state").returncode != 0:
        die("celular não conectado por USB (adb)")

    fwd = adb("forward", f"tcp:{args.port}", f"tcp:{args.port}")
    if fwd.returncode != 0:
        die(f"adb forward falhou: {fwd.stderr.strip()}")

    vf = build_vf(args.flip, args.size)
    state = {"proc": None}

    def stop(signum, frame):
        proc = state["proc"]
        if proc and proc.poll() is None:
            proc.terminate()
        raise SystemExit(0)

    signal.signal(signal.SIGINT, stop)
    signal.signal(signal.SIGTERM, stop)

    print(f"==> Escrevendo em {args.dev} (filtro: {vf or 'nenhum'}). Ctrl+C encerra.", flush=True)
    try:
        while True:
            # Recria o encaminhamento a cada tentativa: ele some se o cabo cair ou se outro
            # cliente, ao sair, remover o mesmo encaminhamento.
            adb("forward", f"tcp:{args.port}", f"tcp:{args.port}")
            state["proc"] = run_ffmpeg(args.port, args.dev, vf)
            rc = state["proc"].wait()
            print(f"==> Sem vídeo do celular (ffmpeg saiu com {rc}); nova tentativa em {RETRY_SECONDS} s",
                  flush=True)
            time.sleep(RETRY_SECONDS)
    finally:
        adb("forward", "--remove", f"tcp:{args.port}")


if __name__ == "__main__":
    main()
