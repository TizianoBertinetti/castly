# Castly

[![CI](https://github.com/TizianoBertinetti/castly/actions/workflows/ci.yml/badge.svg)](https://github.com/TizianoBertinetti/castly/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-2.1-7F52FF?logo=kotlin&logoColor=white)
![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?logo=jetpackcompose&logoColor=white)
![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)
![License](https://img.shields.io/badge/licencia-MIT-blue)

**Un navegador para Android que detecta los videos de la web y los manda a tu Smart TV por DLNA/UPnP o Chromecast.**

Abrís una página (o compartís un enlace desde otra app), le das play al video y Castly lo envía al televisor sin instalar nada en la tele: alcanza con que entienda DLNA (casi todos los Smart TV) o tenga Chromecast. También espeja la pantalla del celular y manda videos guardados en el teléfono. Para DLNA, el celular actúa como servidor local: descarga el video, lo remuxea en tiempo real a un formato que los televisores DLNA entienden y lo sirve por Wi-Fi mientras controlás la reproducción desde la app, la notificación o las teclas físicas de volumen.

**Firma del release:** con un `keystore.properties` en la raíz (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`; ignorado en Git) `assembleRelease` sale firmado. Sin ese archivo, el release compila sin firmar; para desarrollo usá `assembleDebug` (lleva el sufijo `.debug`).

---

## Funcionalidades principales

- **Navegador endurecido, multipestaña y video sniffer.** Soporta hasta 6 pestañas aisladas (selector en 2 columnas + gesto horizontal en la barra URL), modo sitio de escritorio y progreso real de carga. Scripts inyectados al inicio de cada frame (`DOCUMENT_START_SCRIPT`), interceptación de red y de Service Workers detectan streams HLS (`.m3u8`), MPEG-DASH (`.mpd`), MP4 progresivos y reproductores por WebSocket (MPEG-TS), priorizando el playlist maestro y bloqueando popups y esquemas externos.
- **Selector múltiple y preview 16:9 con Media3.** Al detectar 1 o más videos aparece una barra acoplada al pie para abrir `Videos detectados`: muestra miniaturas 16:9 y duración perezosas (`VideoThumbnailFetcher`), chips visibles (`Preview`, `Enviar`/`A la cola`, `Verificar`, `Externo`, `Copiar`) y reproductor inline con **Media3 `1.5.1`** (`InlineVideoPreview`, arranque mudo, `+15s` y liberación automática al enviar al TV).
- **Resolvers directos.** Extraen videos de **VK**, **Dailymotion** y **Vimeo** sin depender de la reproducción en el WebView, incluso al compartir un enlace con `ACTION_SEND` o al retomar desde el historial.
- **Motor HLS/DASH y remux en el teléfono.** Convierte HLS (TS o fMP4/CMAF), MPEG-DASH sin DRM (`.mpd`), pistas de audio separadas, `AES-128` y streams divididos `sidx` en un flujo MPEG-TS continuo con corrección de continuidad (`TsContinuity`), keepalive contra cortes por inactividad, seek en VOD y soporte de `Range: bytes=N-` para reconexiones.
- **Archivos locales e IPTV `.m3u`.** Envío directo de videos del teléfono y subtítulos `.srt`/`.vtt` mediante Storage Access Framework (`Kind.LOCAL_FILE`) e importador/reproductor de listas IPTV `.m3u` aportadas por el usuario.
- **Transmisión directa de pantalla por DLNA (`MediaProjection`).** Botón rápido desde Inicio para transmitir la pantalla del teléfono en vivo (`720p`/`540p`, H.264 por hardware en `MediaCodec`, con **rotación automática** vertical/horizontal sin cortar la sesión, audio interno opcional en Android 10+ vía `AudioPlaybackCapture` y acceso directo al Cast inalámbrico del sistema).
- **Servidor HTTP sobre sockets crudos (`:46000`).** Control total de cabeceras DLNA sin `Transfer-Encoding: chunked`, sin parámetros `&` en las URLs (evita cuelgues en TVs Philips), restringido a la IP del TV seleccionado (`allowedClient`), pool de descargas compartido y caché acotada en bytes (`28 MiB`).
- **Casteo DLNA/UPnP propio.** Descubrimiento SSDP/UPnP multicast más sondeo directo de los últimos TVs conocidos (`LanNetwork` evade rutas VPN), negociación MIME ante error `714`, DIDL-Lite con subtítulos multi-idioma / locales SRT (`<res>` y `CaptionInfo.sec`) con desfase en vivo y control de volumen/mute/seek/reproducción.
- **Control remoto, memoria `Anterior` (3 min), batería optimizada y resiliencia.** Servicio `mediaPlayback|mediaProjection` con `MediaSession`, teclas físicas de volumen vinculadas al TV (`VolumeProvider`), `WakeLock`/`WifiLock` relajado automáticamente tras `2 min` en pausa, WebViews en pausa cuando están inactivas con tope LRU de `3` instancias vivas, `IptvStore` bajo demanda, cuota de disco en `FaviconStore` (`200` archivos) + topes de descarga compartiendo `UpstreamClient.SHARED`, polling SOAP adaptativo (`1 s`/`4 s`) + tope `720p` en ahorro de batería, acceso en Ajustes a batería sin restricciones, limpieza de caché RAM/temporales en arranque/`onTrimMemory`, control remoto con **`Anterior`** / **`Siguiente`**, Sleep Timer, cola persistente reordenable (`CastQueue`), degradación automática de calidad (`StallDetector`) y recuperación ante cortes de Wi-Fi (`NetworkDropRecovery`).
- **Diagnóstico explicable.** Ante fallas, `CastReport` analiza lo ocurrido (red, tiempos de origen vs envío al TV, errores SOAP/HTTP) y arma un informe compartible; el navegador incluye además un registro opcional de peticiones (`RequestLog`).
- **AdBlock y diseño moderno.** Bloqueo por dominio con HaGeZi Pro (actualización semanal, pausa por sitio) y reglas CSS conservadoras; onboarding inicial, sitios favoritos en Room con **mini-logos web (`FaviconStore`)** en Inicio, `MiniPlayer` cápsula y **3 modos de tema** (`Claro`, `Oscuro` y `Sistema` Material You).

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
| `cast/` | Descubrimiento SSDP, evasión VPN (`LanNetwork`), control SOAP DLNA, orquestación modular (`CastManager`, `CastSessionEngine`, `CastStreamPreparer`, `CastReportStore`), foreground service (`CastPlaybackService`), resiliencia (`PlaybackWatcher`, `StallDetector`, `NetworkDropRecovery`) e informes (`CastReport`). |
| `core/stream/` y `remux/` | Servidor HTTP local sobre `ServerSocket`, cliente upstream OkHttp, parser/streamer HLS, MPEG-DASH `.mpd` (`DashManifest`), archivos locales (`LocalMediaReader`), listas IPTV (`.m3u`, `M3uPlaylist`), extractor perezoso de miniaturas (`VideoThumbnailFetcher`), demuxers (`fMP4`, `TS`, `PackedAudio`, `Sidx`), `TsMuxer`, `TsContinuity`, `WebSocketSource`/`PageRelay` y subtítulos SRT. |
| `core/sniffer/` | Interceptación WebView y Service Workers, puente `AndroidBridge` con validación anti-SSRF, identidad de navegador y registro diagnóstico (`RequestLog`). |
| `core/resolver/` | Extracción directa HTTP para VK, Dailymotion y Vimeo. YouTube no se resuelve (por sus términos de uso) y lo avisa. |
| `core/adblocker/` | Parser de blocklists, motor jerárquico en memoria, descarga atómica de HaGeZi Pro y limpieza CSS. |
| `data/` | Room v2 (`db/`, `repository/`), historial y cola persistida (`history/`), caché de mini-logos web (`favicons/`), listas IPTV (`iptv/`) y preferencias (`settings/`). |
| `ui/` | Pantallas Compose: `home/`, `browser/` (incl. `DetectedVideosSheet`, `InlineVideoPreview`, `BrowserTabsSheet`), `cast/` (incl. `CastDeviceSheet`, `RemoteControlSheet`), `iptv/`, `settings/`, `onboarding/`, `main/`, `navigation/`, `components/` (`MiniPlayer`) y `theme/`. |

### Documentación técnica completa

- **[Índice general (`docs/README.md`)](docs/README.md)** — Mapa completo de la documentación.
- **[Estado del proyecto (`PROJECT_STATUS.md`)](PROJECT_STATUS.md)** — Estado vigente tras las Olas 1–4, funciones 1–6 y renovación UI v5 con preview Media3, qué falta validar en TV física, deuda técnica y roadmap.
- **[Arquitectura general](docs/arquitectura.md)** — Capas, arranque, diagramas de secuencia y modelo de concurrencia.
- **[Cast, SSDP y protocolo DLNA](docs/cast-y-dlna.md)** — Descubrimiento, acciones SOAP, DIDL-Lite, quirks por TV y resiliencia.
- **[Motor de streaming, HLS y remux](docs/streaming-y-remux.md)** — `MediaStreamServer`, `HlsStreamer`, demux/remux a MPEG-TS, `WebSocketSource` y subtítulos.
- **[Navegador, sniffer, AdBlock y resolvers](docs/navegador-sniffer-y-resolvers.md)** — Endurecimiento WebView, hooks JS, anti-SSRF, bloqueador y extractores.
- **[UI, navegación, temas y accesibilidad](docs/ui-temas-y-accesibilidad.md)** — Pantallas, flujos, paletas y accesibilidad.
- **[Datos, persistencia y seguridad](docs/datos-y-seguridad.md)** — Room v2, `CastHistory`, `AppSettings`, controles `S-1`..`S-8` y permisos.
- **[Desarrollo, testing y herramientas (`tools/`)](docs/desarrollo-testing-y-tools.md)** — Dependencias, suites de test, CI y guía de scripts.

---

## Stack

Kotlin `2.1.0` · Jetpack Compose + Material 3 (BOM `2025.04.01`) · Coroutines `1.9.0` · Navigation Compose `2.8.9` · Room `2.7.1` (KSP) · OkHttp `4.12.0` · AndroidX WebKit `1.13.0` · **AndroidX Media3 `1.5.1`** · JUnit 4 · Gradle `9.3.0` / AGP `8.13.0` (`compileSdk 36`, `minSdk 26`) · Python `3.12` para las herramientas de prueba.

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
./gradlew :app:testDebugUnitTest                     # suites JVM (416 tests)
./gradlew :app:compileDebugAndroidTestKotlin
./gradlew lintDebug                                  # Android Lint
python -m unittest discover -s tools/tests -t . -v                     # suite Python (100 tests)
```

- **Tests Kotlin/JVM (`416` `@Test`):** cubren descubrimiento SSDP, SOAP/DIDL-Lite con `FakeRenderer`, orquestación de sesiones (`CastSessionEngineTest`, `CastStreamPreparerTest`), estrés XML, máquinas de resiliencia, diagnóstico `CastReport`, remux fMP4/TS/PackedAudio, `SegmentCacheTest`, `ScreenMirrorTest`, `DashManifestTest`, `M3uPlaylistTest`, `VideoThumbnailFetcherTest`, `MediaStreamServer`, `WebSocketSource`, AdBlock (`SortedDomainSet`), resolvers, navegador (`BrowserTabManagerTest`, `DetectedVideoCatalogTest`), `FaviconStoreTest`, preferencias/favoritos/historial/cola y el laboratorio con **`ffmpeg`** (`HlsStreamerLabTest`, `MediaStreamServerTest` y `CastEndToEndTest`, omitidos automáticamente si no hay `ffmpeg`). Al correr `:app:testDebugUnitTest` pasan `410` y se omiten `6` opt-in.
- **Base instrumentada (`app/src/androidTest/`):** `AppSmokeInstrumentedTest` (`3` `@Test`: paquete de la app, Room SQLite real en memoria y assets de AdBlock); su ejecución requiere emulador o dispositivo conectado.
- **Tests opt-in de red/dispositivo (`6`):** se habilitan bajo demanda mediante `CASTLY_RENDERER` (TV o Kodi real) y `CASTLY_VIRTUAL_TV` (`virtual_tv.py`), además del test local de `HaGeZi Pro` en `tmpdir`.
- **Tests Python (`100` tests en `tools/tests/test_dlna_tester.py`):** validan sin red el generador DIDL/SOAP, parsing, proxy HTTP/HLS y suites de bombardeo de `dlna_tester.py`.

---

## Herramientas de prueba (`tools/`)

Conjunto de `32` archivos auxiliares (Python stdlib, salvo `simulador_tv.py` que usa `flask>=3.0` en `tools/requirements.txt`, más scripts PowerShell para Windows):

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

Proyecto en desarrollo activo: Olas 1–4 de correcciones y la renovación de la interfaz (UI v5 con preview Media3). Compila y pasa los tests en CI, con Android Lint sin warnings en `app/src/`; falta una regresión en TVs Philips físicas sobre las últimas mejoras, la firma de distribución y las capturas. Detalle completo en [PROJECT_STATUS.md](PROJECT_STATUS.md).

---

## Historial

Este repositorio arranca en noviembre de 2026. Castly se desarrolla desde octubre de 2026 en un repositorio privado
(más de 100 commits y 17 pull requests) que además incluye funciones de uso personal; acá se publica la app sin ellas,
y por eso los primeros commits son grandes.

---

## Licencia

[MIT](LICENSE) © Tiziano Bertinetti · Detalle de componentes de terceros en [NOTICE](NOTICE).

Las dependencias de terceros y sus licencias están en [NOTICE](NOTICE).

Privacidad: [POLITICA_DE_PRIVACIDAD.md](POLITICA_DE_PRIVACIDAD.md).
