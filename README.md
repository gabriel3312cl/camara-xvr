# Cámara XVR

App Android que convierte el teléfono en cámara IP y la registra en un grabador Dahua de la red local.

Es un proyecto personal, publicado como respaldo y probado con un XVR1B08-I. No está afiliado a Dahua. Úsalo solo con equipos y redes tuyos.

## Estructura

    app/              cámara, codificadores de hardware, servicio en segundo plano y pantalla
    core/src/main/    Kotlin puro: servidor RTSP (H.264/H.265 + AAC), ONVIF, búsqueda y cliente del XVR
    core/src/test/    pruebas automáticas, sin equipos reales
    core/src/tools/   herramientas de diagnóstico para la terminal

## Compilar e instalar

Requiere Android 11 o superior en el teléfono, y JDK 17 o superior y el SDK de Android 36 para compilar. Indica el JDK en `JAVA_HOME` y el SDK en `ANDROID_HOME` o en `local.properties`.

```bash
./gradlew :core:test :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

El APK queda firmado con `~/.android/debug.keystore`. Respalda ese archivo: sin él no se puede actualizar la app conservando sus datos.

## Conexión

Puertos: RTSP 8554 (`/main`, `/sub`), ONVIF 8080. Usuario `xvr`; la clave se genera en cada instalación y se guarda cifrada.

## Diagnóstico

Las tres primeras leen `XVR_IP`, `LAN_XVR_USER` y `LAN_XVR_PASS` del entorno; la última, `CAM_PASS`.

| Comando | Qué hace |
|---|---|
| `./gradlew :core:xvrCli` | Modelo, firmware y canales del XVR |
| `./gradlew :core:xvrRaw` | Configuración guardada de cada canal IP, sin contraseñas |
| `./gradlew :core:xvrSplit` | Vista del monitor. Con `--args="Split16"` la cambia |
| `./gradlew :core:rtspProbe --args="IP main 10 salida.h265"` | Mide fps, bitrate y pérdidas de la cámara, y guarda el video |

## Límites conocidos

- Se registra por ONVIF. El modo "personalizado" (URL RTSP) queda de respaldo: el XVR1B08-I responde "ok" pero no lo guarda, por eso se relee el canal tras cada intento.
- El registro usa la API web interna de Dahua (RPC2), sin documentación pública: un firmware nuevo podría cambiarla.
- Media1 de ONVIF no contempla H.265; el códec real se anuncia en RTSP y en Media2.
- ONVIF no permite cambiar la calidad desde el grabador: se ajusta en la app.
- Tras reiniciar el teléfono hay que tocar la notificación: Android no deja abrir la cámara sola.
- El orden de los cuadros del monitor no se puede cambiar por red en el XVR1B08-I: `split.setSource` y `split.saveSources` responden con error. `xvrSplit` permite leerlo.
- Con varios teléfonos: el XVR admite 2 canales IP y 40 Mbps en total. Si ya hay otra cámara IP activa, la app baja la nueva a 6 Mbps al registrarla.

## Licencia

[MITNC-1.0](LICENSE): MIT con una exclusión para Anthropic y sus sistemas, con texto tomado de [1CatRT](https://github.com/1CatAI/1CatRT/blob/main/LICENSE). No es una licencia aprobada por la OSI.
