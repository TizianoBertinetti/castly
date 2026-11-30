# Castly

[![CI](https://github.com/TizianoBertinetti/castly/actions/workflows/ci.yml/badge.svg)](https://github.com/TizianoBertinetti/castly/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-2.1-7F52FF?logo=kotlin&logoColor=white)
![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?logo=jetpackcompose&logoColor=white)
![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)
![License](https://img.shields.io/badge/licencia-MIT-blue)

**Un navegador para Android que detecta los videos de la web y los manda a tu Smart TV por DLNA/UPnP.**

Abrís una página (o compartís un enlace desde otra app), le das play al video y Castly lo envía al televisor sin necesitar aplicaciones instaladas en la tele ni Chromecast. El celular actúa como servidor local: descarga el video, lo remuxea en tiempo real a un formato que los televisores DLNA entienden y lo sirve por Wi-Fi mientras controlás la reproducción desde la app, la notificación o las teclas físicas de volumen.

**Firma del release:** con un `keystore.properties` en la raíz (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`; ignorado en Git) `assembleRelease` sale firmado. Sin ese archivo, el release compila sin firmar; para desarrollo usá `assembleDebug` (lleva el sufijo `.debug`).

---

## Funcionalidades principales

- **Navegador endurecido y video sniffer.** Scripts inyectados al inicio de cada frame (`DOCUMENT_START_SCRIPT`), interceptación de red y de Service Workers detectan streams HLS (`.m3u8`), MP4 progresivos y reproductores por WebSocket (JSMpeg/MPEG-TS), priorizando el playlist maestro y bloqueando popups y esquemas externos.
- **Resolvers directos.** Extraen videos de **VK**, **Dailymotion** y **Vimeo** sin depender de la reproducción en el WebView, incluso al compartir un enlace con `ACTION_SEND` o al retomar desde el historial.
- **Motor HLS y remux en el teléfono.** Convierte HLS (TS o fMP4/CMAF), pistas de audio separadas, `AES-128` y streams divididos `sidx` en un flujo MPEG-TS continuo con corrección de continuidad (`TsContinuity`), keepalive contra cortes por inactividad, seek en VOD y soporte de `Range: bytes=N-` para reconexiones.
- **Servidor HTTP sobre sockets crudos (`:46000`).** Control total de cabeceras DLNA sin `Transfer-Encoding: chunked`, sin parámetros `&` en las URLs (evita cuelgues en TVs Philips), restringido a la IP del TV seleccionado (`allowedClient`) y con pool acotado.
- **Casteo DLNA/UPnP propio.** Descubrimiento SSDP/UPnP multicast más sondeo directo de los últimos TVs conocidos (`LanNetwork` evade rutas VPN), negociación MIME ante error `714`, DIDL-Lite con subtítulos SRT (`<res>` y `CaptionInfo.sec`) y control de volumen/seek/reproducción.
- **Control remoto, cola y resiliencia.** Servicio `mediaPlayback` con `MediaSession`, teclas físicas de volumen vinculadas al TV (`VolumeProvider`), `WakeLock`/`WifiLock`, degradación automática de calidad ante trabas (`StallDetector`), recuperación automática ante cortes de Wi-Fi (`NetworkDropRecovery`), historial con reanudación y cola de reproducción.
- **Diagnóstico explicable.** Ante fallas, `CastReport` analiza lo ocurrido (red, tiempos de origen vs envío al TV, errores SOAP/HTTP) y arma un informe compartible; el navegador incluye además un registro opcional de peticiones (`RequestLog`).
- **AdBlock y personalización.** Bloqueo por dominio con HaGeZi Pro (actualización semanal) y reglas CSS conservadoras; onboarding inicial, sitios favoritos en Room y temas Claro y Oscuro.

---

## Arquitectura y documentación

```mermaid
flowchart LR
    subgraph Celular["Celular Android"]
        WV["WebView + video_sniffer.js"] -->|"URL detectada"| VM["BrowserViewModel"]
        RES["PageVideoResolver"] -->|"Video resuelto"| VM
        VM --> CM["CastManager"]
        CM --> SSDP["SsdpDiscovery + LanNetwork"]
        CM --> DLNA["DlnaController (SOAP)"]
        CM --> SRV["MediaStreamServer (:46000)"]
        SRV --> HLS["HlsStreamer + Remuxer + TsContinuity"]
        HLS --> UP["UpstreamClient (OkHttp)"]
    end
    UP -->|"Segmentos / MP4 / WS"| CDN["Sitio web o CDN"]
    SSDP <-->|"SSDP UDP 1900 / XML"| TV["Smart TV DLNA"]
    DLNA -->|"SetAVTransportURI / Play / Seek"| TV
    TV -->|"HTTP GET stream.ts / sub.srt"| SRV
```

| Paquete (`app/src/...`) | Responsabilidad |
|---|---|
| `cast/` | Descubrimiento SSDP, evasión VPN (`LanNetwork`), control SOAP DLNA, orquestación (`CastManager`), foreground service (`CastPlaybackService`), resiliencia (`PlaybackWatcher`, `StallDetector`, `NetworkDropRecovery`) e informes (`CastReport`). |
| `core/stream/` y `remux/` | Servidor HTTP local sobre `ServerSocket`, cliente upstream OkHttp, parser/streamer HLS, demuxers (`fMP4`, `TS`, `PackedAudio`, `Sidx`), `TsMuxer`, `TsContinuity`, `WebSocketSource`/`PageRelay` y subtítulos SRT. |
| `core/sniffer/` | Interceptación WebView y Service Workers, puente `AndroidBridge` con validación anti-SSRF, identidad de navegador y registro diagnóstico (`RequestLog`). |
| `core/resolver/` | Extracción directa HTTP para VK, Dailymotion y Vimeo. YouTube no se resuelve (por sus términos de uso) y lo avisa. |
| `core/adblocker/` | Parser de blocklists, motor jerárquico en memoria, descarga atómica de HaGeZi Pro y limpieza CSS. |
| `data/` | Room v2 (`db/`, `repository/`), historial y cola (`history/`), y preferencias (`settings/`). |
| `ui/` | Pantallas Compose: `home/`, `browser/`, `cast/`, `settings/`, `onboarding/`, `main/`, `navigation/`, `components/` y `theme/`. |

### Documentación técnica completa

- **[Índice general (`docs/README.md`)](docs/README.md)** — Mapa completo de la documentación.
- **[Estado del proyecto (`PROJECT_STATUS.md`)](PROJECT_STATUS.md)** — Qué funciona, qué falta validar en TV física, deuda técnica y roadmap.
- **[Arquitectura general](docs/arquitectura.md)** — Capas, arranque, diagramas de secuencia y modelo de concurrencia.
- **[Cast, SSDP y protocolo DLNA](docs/cast-y-dlna.md)** — Descubrimiento, acciones SOAP, DIDL-Lite, quirks por TV y resiliencia.
- **[Motor de streaming, HLS y remux](docs/streaming-y-remux.md)** — `MediaStreamServer`, `HlsStreamer`, demux/remux a MPEG-TS, `WebSocketSource` y subtítulos.
- **[Navegador, sniffer, AdBlock y resolvers](docs/navegador-sniffer-y-resolvers.md)** — Endurecimiento WebView, hooks JS, anti-SSRF, bloqueador y extractores.
- **[UI, navegación, temas y accesibilidad](docs/ui-temas-y-accesibilidad.md)** — Pantallas, flujos, paletas y accesibilidad.
- **[Datos, persistencia y seguridad](docs/datos-y-seguridad.md)** — Room v2, `CastHistory`, `AppSettings`, controles `S-1`..`S-8` y permisos.
- **[Desarrollo, testing y herramientas (`tools/`)](docs/desarrollo-testing-y-tools.md)** — Dependencias, suites de test, CI y guía de scripts.

---

## Stack

Kotlin `2.1.0` · Jetpack Compose + Material 3 (BOM `2025.04.01`) · Coroutines `1.9.0` · Navigation Compose `2.8.9` · Room `2.7.1` (KSP) · OkHttp `4.12.0` · AndroidX WebKit `1.13.0` · JUnit 4 · Gradle `9.3.0` / AGP `8.13.0` (`compileSdk 36`, `minSdk 26`) · Python `3.12` para las herramientas de prueba.

---

## Cómo compilar

Requisitos: Android Studio (Ladybug o superior) o Android SDK API 36 con JDK 17 (`ffmpeg` opcional en el `PATH` para los tests del laboratorio HLS).

```bash
git clone https://github.com/TizianoBertinetti/castly.git
cd castly
./gradlew :app:assembleDebug   # -> app/build/outputs/apk/debug/
./gradlew :app:installDebug    # instalar en un dispositivo conectado
```

El celular y el televisor deben estar conectados a la misma red Wi-Fi / LAN.

---

## Tests

```bash
./gradlew :app:testDebugUnitTest                     # suites JVM (250 tests)
./gradlew lintDebug                                  # Android Lint
python -m unittest discover -s tools/tests -t . -v   # suite Python (100 tests)
```

- **Tests Kotlin/JVM (250 tests):** cubren descubrimiento SSDP, SOAP/DIDL-Lite con `FakeRenderer`, estrés XML, máquinas de resiliencia, diagnóstico `CastReport`, remux fMP4/TS/PackedAudio, `MediaStreamServer`, `WebSocketSource`, AdBlock, resolvers, Room/preferencias y un laboratorio con **`ffmpeg`** (`HlsStreamerLabTest` y `CastEndToEndTest`, que se saltean solos si no hay `ffmpeg`).
- **Tests opt-in de red o dispositivo:** se habilitan con `CASTLY_RENDERER` (TV o Kodi real) y `CASTLY_VIRTUAL_TV` (`virtual_tv.py`).
- **Tests Python (`100` tests en `tools/tests/test_dlna_tester.py`):** validan sin red el generador DIDL/SOAP, parsing, proxy HTTP/HLS y suites de bombardeo de `dlna_tester.py`.

---

## Herramientas de prueba (`tools/`)

Archivos auxiliares (Python stdlib, salvo `simulador_tv.py` que usa `flask>=3.0` en `tools/requirements.txt`, más scripts PowerShell para Windows):

| Herramienta | Propósito |
|---|---|
| `virtual_tv.py` | TV DLNA virtual (perfil `samsung6` o clonado con `--clone`) que reproduce en VLC y registra SOAP, DIDL-Lite, sondas HTTP y análisis TS en `tools/virtual_tv_captures/`. |
| `dlna_tester.py` | Cliente DLNA, generador sintético MP4/TS/HLS, proxy reverso y motor de bombardeo de compatibilidad (6 suites / 50 casos). |
| `find_renderers.py`, `kodi_renderer.py` | Descubre renderers DLNA en la red o prepara Kodi como receptor de pruebas. |
| `capture_stream.py`, `test_virtual_tv_client.py` | Graba y analiza con `ffprobe` streams servidos por Castly o prueba `virtual_tv.py` desde PC. |
| `sniffer_test/` | Servidor local (`server.py` + `test.html`) para probar `video_sniffer.js` en navegador. |
| `probe_tv.py`, `listen_ssdp.py`, `capture_http.py`, `*.ps1` | Diagnóstico de bajo nivel SSDP/SOAP/COM contra hardware físico en Windows. |

```bash
python tools/virtual_tv.py --no-vlc    # TV virtual sin reproducir video, solo registra
python tools/find_renderers.py         # Lista TVs y renderers DLNA en la red
```

---

## Estado

Proyecto en desarrollo activo. Compila y pasa los tests en CI; falta una regresión en TVs físicas sobre las últimas mejoras, la firma de distribución y las capturas. Detalle en [PROJECT_STATUS.md](PROJECT_STATUS.md).

---

## Licencia

[MIT](LICENSE) © Tiziano Bertinetti

Privacidad: [POLITICA_DE_PRIVACIDAD.md](POLITICA_DE_PRIVACIDAD.md).
