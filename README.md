# PhoneCam

Câmera de um celular Android como webcam no Linux, por USB (adb), sem o limite de qualidade do DroidCam.

- `app/`: app Android. Camera2 → MediaCodec (H.264, hardware) → servidor TCP em `127.0.0.1:5000`.
- `client/phonecam_client.py`: faz `adb forward`, lê o H.264 com ffmpeg e grava no v4l2loopback (`/dev/video10`).
- `scripts/phonecam`: comando único que abre o app no celular já transmitindo e roda o cliente.

**Status:** testado num celular com Android 10: câmera frontal em 1280x960, até 30 fps com luz razoável, atraso baixo. O app pede Android 7.0 (API 24) ou mais novo.

## Requisitos no PC

- Linux com o módulo `v4l2loopback`
- `adb` (platform-tools), `ffmpeg` e Python 3
- Celular com a depuração USB ativada

## Compilar

- Android SDK com platform 29 e build-tools 34.0.0. Aponte o caminho em `ANDROID_HOME` ou em `local.properties` (`sdk.dir=...`), que não vai para o git.
- JDK 17. Versões muito novas do Java não funcionam com o Gradle 8.7.
- Gradle: wrapper 8.7 (`gradlew`), com AGP 8.5.2.

```bash
export JAVA_HOME=/caminho/do/jdk-17 ANDROID_HOME=/caminho/do/android-sdk
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Também dá para abrir a pasta no Android Studio.

## Usar

Jeito fácil:

```bash
scripts/phonecam              # câmera frontal, 1280x960
scripts/phonecam --traseira   # câmera traseira
scripts/phonecam --fluido     # mais fps com pouca luz, imagem mais escura
scripts/phonecam --qualidade  # imagem mais clara, fps cai com pouca luz
PHONECAM_SIZE=1280x720 scripts/phonecam
```

O script encerra clientes antigos (e o DroidCam, se estiver rodando), abre o app no celular já transmitindo e roda o cliente. No Ctrl+C, fecha o app no celular. Para usar de qualquer pasta, crie um link: `ln -s "$PWD/scripts/phonecam" ~/.local/bin/phonecam`.

Sem opção, a exposição fica um pouco reduzida (`ev` -6), o bastante para 30 fps com luz razoável. Para outro valor, use `PHONECAM_EV` (-12 a 12 em muitos aparelhos).

Variáveis opcionais: `PHONECAM_DEV` (padrão `/dev/video10`), `PHONECAM_SIZE`, `PHONECAM_FLIP` (padrão `hv`) e `PHONECAM_RETURN_APP` (pacote de um app para reabrir no celular ao encerrar).

O app aceita início pelo adb: `adb shell am start -S -n dev.phonecam/.MainActivity --ez autostart true --ez front true`. Também aceita `--ei ev`, `--ei bitrate` e `--es size 1280x720`.

Passo a passo manual:

1. No celular, abra o PhoneCam e toque em **Iniciar**. Conceda a permissão de câmera. O botão **Câmera** troca entre frontal (padrão) e traseira, com o stream parado.
2. No PC: `python3 client/phonecam_client.py`
3. Nos apps, escolha o dispositivo pelo nome do `/dev/video10` (o `card_label` do v4l2loopback). Recarregue a página do Meet se ele não aparecer.

Ctrl+C encerra. Opções: `--flip` (`hv` padrão, `h`, `v` ou `""`) e `--size` (`1280x960` padrão; `1280x720` para 16:9).

Só um cliente por vez: o app derruba o cliente anterior quando chega um novo. Só um programa por vez lê a câmera virtual (ffplay, Meet etc.).

Para ver fora do Meet: `ffplay -f v4l2 -i /dev/video10`

### v4l2loopback

Com poucos buffers, o módulo pode aceitar só 640x480. Carregado assim, aceita 1280x960:

```bash
sudo modprobe -r v4l2loopback
sudo modprobe v4l2loopback devices=1 video_nr=10 card_label="PhoneCam" exclusive_caps=1 max_buffers=4
```

Para valer depois do boot, coloque essas opções num arquivo em `/etc/modprobe.d/`.

### Detalhes do cliente que importam

- Saída em `yuv420p`: com `yuyv422` o loopback não entrega frames.
- `-use_wallclock_as_timestamps 1` e `-fps_mode passthrough`: o H.264 do MediaCodec não tem marcação de tempo, e sem isso o ffmpeg só escreve o primeiro frame.
- `-flags low_delay -threads 1`: com várias threads, o decodificador segura um frame por thread e o atraso passa de 1 s.
- `-threads 1` também na saída: sem isso, o codificador `rawvideo` segura um frame.
- O app envia um delimitador (AUD) depois de cada frame. Sem ele, o decodificador só libera um frame quando o seguinte chega.

## Limitações conhecidas

- Celulares antigos costumam ter HAL de câmera legacy. Nesse caso o Camera2 roda em nível LEGACY, com menos controle de foco e exposição.
- O app captura no maior tamanho até 1280x960 que o encoder aceitar.
- Só um cliente por vez.
- Sem autenticação: é seguro porque a porta fica só em `127.0.0.1` e o acesso passa pelo adb.

## Licença

GPL-3.0. Veja o arquivo `LICENSE`.
