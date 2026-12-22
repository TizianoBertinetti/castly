# Castly

[![CI](https://github.com/TizianoBertinetti/castly/actions/workflows/ci.yml/badge.svg)](https://github.com/TizianoBertinetti/castly/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-2.1-7F52FF?logo=kotlin&logoColor=white)
![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?logo=jetpackcompose&logoColor=white)
![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)
![License](https://img.shields.io/badge/licencia-MIT-blue)

Un navegador para Android que detecta los videos de la web y los manda a tu Smart TV por DLNA/UPnP o Chromecast.

Abrís una página (o compartís un enlace desde otra app), le das play al video y Castly lo manda al televisor sin instalar nada en la tele: tiene que entender DLNA o ser un Chromecast. También puede mandarlo a un navegador de tu red (receptor web, con QR o PIN), espejar la pantalla del celular y mandar videos guardados en el teléfono. El celular actúa como servidor: baja el video, para DLNA lo convierte en tiempo real a MPEG-TS (sin recodificarlo) y lo sirve por Wi-Fi mientras controlás la reproducción desde la app, la notificación o los botones de volumen.

## Requisitos

- Celular con **Android 8.0 o superior**.
- El celular y el televisor **en la misma red Wi-Fi / LAN** (no sirven los datos móviles ni las redes de invitados que aíslan los equipos).
- Un televisor con DLNA/UPnP activado, un Chromecast, o cualquier equipo con navegador en la misma red.

## Descargar e instalar

La app no está en Play Store. Se baja de [Releases](https://github.com/TizianoBertinetti/castly/releases); si todavía no hay ninguna publicada, podés [compilarla](#cómo-compilar).

1. Desde el celular, abrí la última release y descargá `castly-X.Y.Z.apk`. Un archivo que termina en `-sin-firmar.apk` **no se puede instalar**: Android lo rechaza.
2. (Recomendado) Verificá la descarga: el SHA-256 del archivo tiene que ser el de `SHA256SUMS.txt`. En Windows: `Get-FileHash .\castly-X.Y.Z.apk`; en Linux/macOS: `sha256sum castly-X.Y.Z.apk`.
3. Abrí el APK. Android va a avisar que no podés instalar apps de **origen desconocido** desde ese navegador o gestor de archivos: tocá «Ajustes», activá «Permitir de esta fuente», volvé e instalá.
4. Si Play Protect pregunta, es porque la app no viene de una tienda: podés elegir «Instalar de todas formas» si la bajaste de este repositorio y el SHA-256 coincide.

Para actualizar, instalá el APK nuevo encima: se conservan tus datos. Si Android dice que la firma no coincide, tenés una compilación de otro origen y hay que desinstalarla antes (se borran los datos).

Castly avisa cuando hay una versión nueva (un punto sobre «Ajustes»); se puede apagar en Ajustes.

## Primer uso

1. Seguí o saltá la introducción.
2. En Inicio, escribí una búsqueda o pegá la dirección de una página con video. También podés «Compartir» un enlace o un video desde otra app hacia Castly.
3. Dale play al video en la página. Cuando aparezca la barra de videos detectados, tocá «Enviar al TV» y elegí tu equipo. Android puede pedir permiso de notificaciones: sirve para los controles en la pantalla bloqueada.
4. Manejalo desde el control remoto de la app. Si el TV no aparece, está la ayuda en Ajustes › Ayuda.

## Limitaciones

- **YouTube no**: Castly no manda videos de YouTube (por sus términos de uso).
- **Contenido con DRM no** (Netflix, Disney+, Prime Video y similares; Widevine/CENC/SAMPLE-AES): se rechaza.
- No todas las páginas funcionan: algunas usan reproductores que no se pueden detectar o atan el video a la sesión.
- **No hay transcodificación**: el televisor tiene que entender los códecs del video. Lo que viene en AV1 o VP9 muchos televisores no lo reproducen.
- De la web se detectan HLS (`.m3u8`, TS o fMP4, con AES-128), MPEG-DASH (`.mpd`) sin DRM, MP4 y MPEG-TS por WebSocket.
- Los videos del teléfono se mandan tal cual están (MP4, MKV, WebM, TS, MOV, AVI): que se vean depende del televisor.
- Chromecast no recibe el espejo de pantalla ni los streams por WebSocket.
- Los subtítulos (`.srt` / `.vtt`) no los muestran todos los televisores.
- Algunos celulares cortan el envío al apagar la pantalla: Ajustes › «Batería en segundo plano» › «Sin restricciones».

## Televisores y receptores probados

| Equipo | Estado |
|---|---|
| Philips 43PFG5102 / Saphi (DLNA) | Probado en el equipo real con versiones anteriores. Las últimas mejoras no se volvieron a probar ahí. |
| Kodi (DLNA) | Probado. |
| Samsung 6 Series | Solo contra una TV virtual (`tools/virtual_tv.py`), no en un Samsung real. |
| Samsung (Tizen), LG, Sony, Android TV / Google TV reales | No probado. |
| Chromecast | No probado en un equipo real (solo tests automáticos). |
| Receptor web en televisores | No hay pruebas registradas. |

Si la probás en otro equipo, contá cómo te fue (abajo).

## Datos y privacidad

No hay cuentas, analíticas ni servidores del autor. El historial, los favoritos y las listas se guardan en el celular (los favoritos pueden entrar en la copia de seguridad de Android). La app se conecta a las páginas que visitás, baja la lista de bloqueo de publicidad y, una vez por día, consulta en GitHub si hay una versión nueva. El receptor web y el servidor del video usan HTTP sin cifrar dentro de tu red. El detalle completo está en la [Política de privacidad](POLITICA_DE_PRIVACIDAD.md).

## Reportar un problema

Abrí un [issue](https://github.com/TizianoBertinetti/castly/issues) contando qué hiciste, qué esperabas y qué pasó, la versión (Ajustes › Acerca de), el modelo del celular y el del televisor. Si falló un envío, adjuntá el informe de Ajustes › «Mandar informe del último envío al TV»: **los issues son públicos y el informe muestra qué estabas viendo**. Incluye el título del video, la dirección de la página, la del reproductor y la del video (pueden traer tokens de sesión), el nombre de tu televisor y direcciones IP de tu red. Antes de pegarlo, borrá o tapá esas líneas.

## Funcionalidades principales

| Área | Qué hace |
|---|---|
| Navegador y sniffer | Hasta 6 pestañas aisladas (selector en 2 columnas + gesto horizontal en la barra URL), modo sitio de escritorio y progreso real de carga. Scripts al inicio de cada frame (`DOCUMENT_START_SCRIPT`), interceptación de red y de Service Workers detectan HLS (`.m3u8`), MPEG-DASH (`.mpd`), MP4 progresivos y WebSocket (MPEG-TS), priorizando el playlist maestro y bloqueando popups y esquemas externos. |
| Selector y preview Media3 | Al detectar 1 o más videos aparece la barra para abrir `Videos detectados`: miniaturas 16:9 y duración perezosas (`VideoThumbnailFetcher`), acciones visibles (`Preview`, `Enviar`/`A la cola`, `Verificar`, `Externo`, `Copiar`) y reproductor inline con **Media3 `1.5.1`** (`InlineVideoPreview`, arranque mudo, `+15s` y liberación automática al enviar al TV). |
| Resolvers directos | Extraen videos de **VK**, **Dailymotion** y **Vimeo** sin depender de la reproducción en el WebView, incluso al compartir un enlace con `ACTION_SEND` o retomar desde el historial. |
| Motor HLS/DASH y remux | Convierte HLS (TS o fMP4/CMAF), MPEG-DASH sin DRM (`.mpd`), pistas de audio separadas, `AES-128` y streams divididos `sidx` en un flujo MPEG-TS continuo con `TsContinuity`, keepalive contra cortes por inactividad, seek en VOD y `Range: bytes=N-` para reconexiones. |
| Archivos locales e IPTV `.m3u` | Envío directo de videos del teléfono y subtítulos `.srt`/`.vtt` vía Storage Access Framework (`Kind.LOCAL_FILE`) e importador/reproductor de listas IPTV `.m3u` aportadas por el usuario. |
| Espejo de pantalla (`MediaProjection`) | Botón rápido desde Inicio para transmitir la pantalla en vivo (`720p`/`540p`, H.264 por hardware en `MediaCodec`, con rotación automática vertical/horizontal sin cortar la sesión, audio interno opcional en Android 10+ vía `AudioPlaybackCapture` y acceso al Cast inalámbrico del sistema). |
| Servidor HTTP propio (`:46000`) | Sockets crudos con control de cabeceras DLNA sin `Transfer-Encoding: chunked`, sin parámetros `&` en las URLs (evita cuelgues en TVs Philips), restringido a la IP del TV (`allowedClient`), pool de descargas compartido y caché acotada a `28 MiB`. |
| Casteo DLNA/UPnP | Descubrimiento SSDP/UPnP multicast más sondeo directo de últimos TVs (`LanNetwork` evade rutas VPN), negociación MIME ante error `714`, DIDL-Lite con subtítulos multi-idioma o SRT locales (`<res>` y `CaptionInfo.sec`) con desfase en vivo y control de volumen/mute/seek/reproducción. |
| Control, batería y resiliencia | Servicio `mediaPlayback\|mediaProjection` con `MediaSession`, teclas de volumen vinculadas al TV (`VolumeProvider`), `WakeLock`/`WifiLock` relajado tras `2 min` en pausa, WebViews inactivos en pausa (tope LRU `3`), `IptvStore` bajo demanda, `FaviconStore` con cuota de `200` archivos, `UpstreamClient.SHARED`, polling SOAP adaptativo (`1 s`/`4 s`), tope `720p` en ahorro de batería, limpieza en arranque/`onTrimMemory`, control `Anterior` (3 min) / `Siguiente`, Sleep Timer, cola persistente (`CastQueue`), `StallDetector` y `NetworkDropRecovery`. |
| Diagnóstico | Ante fallas, `CastReport` analiza red, tiempos de origen vs envío al TV y errores SOAP/HTTP en un informe compartible; el navegador suma registro opcional de peticiones (`RequestLog`). |
| AdBlock y diseño | Bloqueo por dominio con HaGeZi Pro (actualización semanal, pausa por sitio) y reglas CSS conservadoras; onboarding, favoritos en Room con `FaviconStore` en Inicio, `MiniPlayer` cápsula y 3 temas (`Claro`, `Oscuro` y `Sistema` Material You). |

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

### Flujo de casteo al TV

```mermaid
sequenceDiagram
    participant U as Usuario / WebView
    participant CM as CastManager
    participant SRV as MediaStreamServer (:46000)
    participant TV as Smart TV (DLNA)

    U->>CM: Selecciona video detectado y TV
    CM->>SRV: Prepara stream (remux HLS/DASH/MP4 + sub.srt)
    CM->>TV: SetAVTransportURI (URL local :46000 + DIDL-Lite)
    CM->>TV: Play (SOAP)
    TV->>SRV: HTTP GET /stream.ts (Range / keepalive)
    SRV-->>TV: Flujo MPEG-TS continuo
    CM->>TV: Polling GetTransportInfo (1s / 4s)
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

- [Índice general (`docs/README.md`)](docs/README.md): mapa completo de la documentación.
- [Estado del proyecto (`PROJECT_STATUS.md`)](PROJECT_STATUS.md): estado tras las Olas 1 a 4, funciones 1 a 6 y renovación UI v5 con preview Media3, qué falta validar en TV física, deuda técnica y roadmap.
- [Arquitectura general](docs/arquitectura.md): capas, arranque, diagramas de secuencia y modelo de concurrencia.
- [Cast, SSDP y protocolo DLNA](docs/cast-y-dlna.md): descubrimiento, acciones SOAP, DIDL-Lite, quirks por TV y resiliencia.
- [Motor de streaming, HLS y remux](docs/streaming-y-remux.md): `MediaStreamServer`, `HlsStreamer`, demux/remux a MPEG-TS, `WebSocketSource` y subtítulos.
- [Navegador, sniffer, AdBlock y resolvers](docs/navegador-sniffer-y-resolvers.md): endurecimiento WebView, hooks JS, anti-SSRF, bloqueador y extractores.
- [UI, navegación, temas y accesibilidad](docs/ui-temas-y-accesibilidad.md): pantallas, flujos, paletas y accesibilidad.
- [Datos, persistencia y seguridad](docs/datos-y-seguridad.md): Room v2, `CastHistory`, `AppSettings`, controles `S-1`..`S-8` y permisos.
- [Desarrollo, testing y herramientas (`tools/`)](docs/desarrollo-testing-y-tools.md): dependencias, suites de test, CI y guía de scripts.

## Stack

Kotlin `2.1.0` · Jetpack Compose + Material 3 (BOM `2025.04.01`) · Coroutines `1.9.0` · Navigation Compose `2.8.9` · Room `2.7.1` (KSP) · OkHttp `4.12.0` · AndroidX WebKit `1.13.0` · **AndroidX Media3 `1.5.1`** · JUnit 4 · Gradle `9.3.0` / AGP `8.13.0` (`compileSdk 36`, `minSdk 26`) · Python `3.12` para las herramientas de prueba.

## Cómo compilar

Requisitos: Android Studio (Narwhal 3 Feature Drop, 2025.1.3, o superior) o Android SDK API 36 con JDK 17 o superior (`ffmpeg` opcional en el `PATH` para los tests del laboratorio HLS).

```bash
git clone https://github.com/TizianoBertinetti/castly.git
cd castly
./gradlew :app:assembleDebug   # -> app/build/outputs/apk/debug/
./gradlew :app:installDebug    # instalar en un dispositivo conectado
```

La build de desarrollo lleva el sufijo `.debug` y se instala al lado de la de release.

### Release

```bash
python tools/empaquetar_release.py   # assembleRelease + dist/ con APK, licencias y SHA-256
```

- La versión sale de `versionName` / `versionCode` en `app/build.gradle.kts`, y el texto de la release, de [CHANGELOG.md](CHANGELOG.md).
- Firma: variables `CASTLY_STORE_FILE`, `CASTLY_STORE_PASSWORD`, `CASTLY_KEY_ALIAS` y `CASTLY_KEY_PASSWORD`, o un `keystore.properties` en la raíz (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`; ignorado en Git). Sin esos datos el APK sale **sin firmar**.
- Al subir un tag `vX.Y.Z`, [`release.yml`](.github/workflows/release.yml) arma lo mismo y deja la release en borrador.

El celular y el televisor deben estar conectados a la misma red Wi-Fi / LAN.

## Tests

```bash
./gradlew :app:testDebugUnitTest                     # suites JVM (425 tests)
./gradlew :app:compileDebugAndroidTestKotlin
./gradlew lintDebug                                  # Android Lint
python -m unittest discover -s tools/tests -t . -v   # suite Python (105 tests)
```

- Tests Kotlin/JVM (`425` `@Test`): cubren descubrimiento SSDP, SOAP/DIDL-Lite con `FakeRenderer`, orquestación de sesiones (`CastSessionEngineTest`, `CastStreamPreparerTest`), estrés XML, máquinas de resiliencia, diagnóstico `CastReport`, remux fMP4/TS/PackedAudio, `SegmentCacheTest`, `ScreenMirrorTest`, `DashManifestTest`, `M3uPlaylistTest`, `VideoThumbnailFetcherTest`, `MediaStreamServer`, `WebSocketSource`, AdBlock (`SortedDomainSet`), resolvers, navegador (`BrowserTabManagerTest`, `DetectedVideoCatalogTest`), `FaviconStoreTest`, preferencias/favoritos/historial/cola y el laboratorio con `ffmpeg` (`HlsStreamerLabTest`, `MediaStreamServerTest` y `CastEndToEndTest`, omitidos automáticamente si no hay `ffmpeg`). Al correr `:app:testDebugUnitTest` pasan `419` y se omiten `6` opt-in.
- Base instrumentada (`app/src/androidTest/`): `AppSmokeInstrumentedTest` (`3` `@Test`: paquete de la app, Room SQLite real en memoria y assets de AdBlock); su ejecución requiere emulador o dispositivo conectado.
- Tests opt-in de red/dispositivo (`6`): se habilitan bajo demanda mediante `CASTLY_RENDERER` (TV o Kodi real) y `CASTLY_VIRTUAL_TV` (`virtual_tv.py`), además del test local de `HaGeZi Pro` en `tmpdir`.
- Tests Python (`105`: 100 en `tools/tests/test_dlna_tester.py` y 5 del empaquetado): validan sin red el generador DIDL/SOAP, parsing, proxy HTTP/HLS y suites de bombardeo de `dlna_tester.py`.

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

## Estado

Proyecto en desarrollo activo: Olas 1 a 4 de correcciones y renovación de la interfaz (UI v5 con preview Media3). Compila y pasa los tests en CI, con Android Lint sin warnings en `app/src/`; falta una regresión en TVs Philips físicas sobre las últimas mejoras, probar el APK release en un celular, la firma de distribución y las capturas de pantalla. Detalle completo en [PROJECT_STATUS.md](PROJECT_STATUS.md).

## Historial

Este repositorio arranca en noviembre de 2026. Castly se desarrolla desde octubre de 2026 en un repositorio privado (más de 100 commits y 17 pull requests) que además incluye funciones de uso personal; acá se publica la app sin ellas, y por eso los primeros commits son grandes.

## Licencia

[MIT](LICENSE) © Tiziano Bertinetti. Detalle de componentes de terceros en [NOTICE](NOTICE) y textos completos en [`licenses/`](licenses); van también dentro del APK (Ajustes › Licencias).

Privacidad: [POLITICA_DE_PRIVACIDAD.md](POLITICA_DE_PRIVACIDAD.md).
