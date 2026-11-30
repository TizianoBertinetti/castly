# Arquitectura general de Castly

Este documento describe la arquitectura de **Castly** tal como está implementada en el código fuente actual (rama `fix/ola-4-estabilidad-remux-y-ui`, tras Olas 1–4, funciones 1–6 y renovación UI v5 con preview Media3). Explica cómo se organizan las capas de la aplicación, cómo se inicializa el proceso, qué hilos y primitivas de sincronización coordinan el envío de video y qué módulos integran la solución de extremo a extremo.

Para profundizar en subsistemas concretos, consultá las guías dedicadas:
- [Cast, SSDP y protocolo DLNA](cast-y-dlna.md)
- [Motor de streaming local, HLS y remux](streaming-y-remux.md)
- [Navegador, sniffer, AdBlock y resolvers](navegador-sniffer-y-resolvers.md)
- [Interfaz, navegación, temas y accesibilidad](ui-temas-y-accesibilidad.md)
- [Datos, persistencia y seguridad](datos-y-seguridad.md)
- [Desarrollo, testing y herramientas (`tools/`)](desarrollo-testing-y-tools.md)

---

## 1. Principios de diseño

1. **Todo el tráfico hacia el TV pasa por el celular.** Los Smart TVs DLNA antiguos no reproducen listas HLS modernas (`.m3u8`), ni comparten cookies o encabezados `Referer`/`Origin` del navegador, ni resuelven pistas de video y audio separadas. Castly actúa como intermediario completo: descarga los flujos desde el origen, los transforma en tiempo real a un flujo MPEG-TS o MP4 compatible y los sirve por HTTP/1.1 sin `Transfer-Encoding: chunked`.
2. **Cero dependencias externas de casteo o servidor HTTP.** Tanto el descubrimiento SSDP/UPnP como el cliente SOAP DLNA, el servidor HTTP local (`java.net.ServerSocket`), los demuxers/muxer (fMP4, SIDX, Packed Audio, MPEG-TS) están escritos directamente en Kotlin sobre la biblioteca estándar y OkHttp. Para previsualizar los streams detectados dentro de la UI antes de castearlos se utiliza AndroidX Media3 `1.5.1`.
3. **Núcleos de lógica pura testeables en la JVM.** Las máquinas de estados y componentes puros críticas (`CastSessionEngine`, `CastStreamPreparer`, `PlaybackWatcher`, `StallDetector`, `NetworkDropRecovery`, `CastReport`, `HlsPlaylist`, `DashManifest`, `M3uPlaylist`, `TsContinuity`, `Subtitles`, `Remuxer`, `BlocklistParser`, `SortedDomainSet`) están desacopladas de `Context`, red y reloj del sistema (vía interfaces como `CastEnvironment` y `StreamBackend`) para ejecutarse de forma determinista en unit tests JVM.
4. **Sin YouTube.** Los links de YouTube se reconocen pero no se resuelven (por sus términos de uso): `YoutubeResolver` devuelve un aviso claro en castellano.

---

## 2. Panorama de subsistemas

```mermaid
flowchart TD
    subgraph UI["Capa de Presentacion (Jetpack Compose)"]
        MAIN["MainActivity y CastlyNavHost"]
        HOME["HomeScreen y RecentCasts"]
        BROW["BrowserScreen, BrowserTabsSheet y BrowserViewModel"]
        PREV["DetectedVideosSheet + InlineVideoPreview (Media3)"]
        SHEETS["CastDeviceSheet, RemoteControlSheet, IptvSheet, MiniPlayer"]
        SETT["SettingsScreen"]
    end

    subgraph CORE_NAV["Navegacion, Deteccion y Resolucion"]
        WV["WebView + video_sniffer.js + ad_cleaner.js"]
        SNIFF["VideoSnifferClient, DetectedVideoCatalog y RequestLog"]
        ADB["AdBlockEngine y RemoteBlocklist"]
        RES["PageVideoResolver (VK, Dailymotion, Vimeo)"]
    end

    subgraph CORE_CAST["Orquestacion y Protocolo DLNA"]
        CM["CastManager (fachada) + CastSessionEngine"]
        PREP["CastStreamPreparer + CastReportStore"]
        WATCH["PlaybackWatcher, StallDetector, NetworkDropRecovery"]
        SVC["CastPlaybackService (MediaSession + VolumeProvider)"]
        SSDP["SsdpDiscovery y LanNetwork"]
        DLNA["DlnaController (SOAP + DIDL-Lite)"]
    end

    subgraph CORE_STREAM["Servidor Local, Streaming y Remux"]
        MSS["MediaStreamServer (ServerSocket :46000)"]
        HLS["HlsStreamer, DashManifest, LocalMediaReader, M3uPlaylist"]
        THUMB["VideoThumbnailFetcher (LRU miniaturas 16:9)"]
        REMUX["Remuxer (Fmp4Demuxer, TsDemuxer, PackedAudio, TsMuxer, TsContinuity)"]
        WS["WebSocketSource, PageRelay, ByteQueueStream"]
        SUB["Subtitles (VTT/SRT a /sub.srt)"]
        UP["UpstreamClient (OkHttp)"]
    end

    subgraph DATA["Persistencia"]
        ROOM["AppDatabase v2 (Room - favoritos)"]
        HIST["CastHistory y CastQueue (archivos atómicos)"]
        FAV["FaviconStore e IptvStore"]
        PREFS["AppSettings (SharedPreferences)"]
    end

    TV["Smart TV / Renderer DLNA en LAN"]
    CDN["Sitio web / CDN origen"]

    MAIN --> HOME
    MAIN --> DISC
    MAIN --> BROW
    MAIN --> SETT
    BROW --> WV
    BROW --> PREV
    WV <--> SNIFF
    WV --> ADB
    WV -.-> NET
    BROW --> RES
    BROW --> CM
    PREV --> THUMB
    PREV --> UP
    HOME --> CM
    HOME --> FAV
    SHEETS <--> CM

    CM --> WATCH
    CM --> SVC
    CM --> SSDP
    CM --> DLNA
    CM --> MSS

    MSS --> HLS
    MSS --> WS
    MSS --> SUB
    HLS --> REMUX
    HLS --> UP
    THUMB --> UP
    WS --> UP

    UP -->|HTTP / WebSocket| CDN
    SSDP <-->|"SSDP UDP 1900 y XML"| TV
    DLNA -->|"SOAP HTTP POST"| TV
    TV -->|"HTTP GET stream / sub.srt"| MSS

    HOME --> ROOM
    HOME --> HIST
    BROW --> FAV
    CM --> HIST
    CM --> PREFS
    SETT --> PREFS
```

---

## 3. Punto de entrada e inicialización del proceso

### 3.1 `CastlyApp` (`CastlyApp.kt`)

La clase `CastlyApp` (declarada en `AndroidManifest.xml` con `android:name=".CastlyApp"`) inicializa las dependencias globales en `onCreate()` en un orden preciso:

1. **Preferencias**: `AppSettings.init(this)` carga `SharedPreferences("castly_settings", MODE_PRIVATE)` e hidrata los `StateFlow` reactivos. `AppTheme` se restringe a `LIGHT`, `DARK` o `SYSTEM`.
2. **Historial, cola, IPTV, favicons y temporales**: `CastHistory.init(this)` lee `filesDir/historial_de_envios.txt` (hasta 20 entradas, limpiando archivos viejos con `cookie\u0002`), `CastQueue.init(this)` restaura `filesDir/cola_de_reproduccion.txt` (hasta 30 ítems), `IptvStore.init(this)` registra `filesDir/iptv/` sin leer ni parsear listas `.m3u` hasta abrir IPTV (`ensureLoaded()`), y `FaviconStore.init(this)` prepara `filesDir/favicons/` (con cuota LRU de `200` archivos) para caché de mini-logos web. Además, en segundo plano limpia posibles archivos huérfanos en `cacheDir/thumbs_tmp` (`VideoThumbnailFetcher.cleanupOrphanTempFiles`).
3. **Motor AdBlock en segundo plano**: lanza en `applicationScope` (`CoroutineScope(SupervisorJob() + Dispatchers.Default)`) la carga de `AdBlockEngine.initialize(applicationContext)` (listas embebidas en `assets/blocklists/` + copia en disco `filesDir/adblock/hagezi-pro.txt` y actualización si venció los 7 días).
5. **Subsistema de cast**: `CastManager.init(this)` guarda `applicationContext` e inicializa `LanNetwork.init(context)` con `ConnectivityManager`.

### 3.2 `MainActivity` y recepción de enlaces (`MainActivity.kt`, `SharedLink.kt`)

- Declarada en el manifest con `android:launchMode="singleTask"`, `android:configChanges="orientation|screenSize|keyboardHidden"` y `android:windowSoftInputMode="adjustResize"`.
- **Tema de ventana sin parpadeo**: antes de `super.onCreate(savedInstanceState)`, lee `AppSettings.appTheme.value` y, mediante `isLightTheme(theme)` (que resuelve `AppTheme.SYSTEM` según `Configuration.UI_MODE_NIGHT_MASK`), aplica `setTheme(...)` con `R.style.Theme_Castly`, `R.style.Theme_Castly_Light` o `R.style.Theme_Castly_Dark` para que la ventana pinte el fondo correcto desde el primer frame.
- **Barras del sistema**: `applySystemBars(theme)` habilita *edge-to-edge* transparente y ajusta automáticamente el contraste de íconos según `isLightTheme(theme)` (`SystemBarStyle.light` si claro; `SystemBarStyle.dark` en `DARK` o `SYSTEM` nocturno), actualizándose reactivamente ante cambios en Ajustes.
- **Compartir enlaces (`ACTION_SEND`)**: el único intent-filter externo además de `MAIN`/`LAUNCHER` es `Intent.ACTION_SEND` con `mimeType="text/plain"` (no hay deep links `ACTION_VIEW`). `handleShare(intent)` corre en `onCreate` (solo si `savedInstanceState == null`) y en `onNewIntent`:
  - `SharedLink.find(text)` extrae la primera URL `http://` o `https://` limpiando puntuación final (`.,;:!?)]'`).
  - Si el texto no contiene URL, `AppSettings.resolveInput(text)` lo convierte en URL o búsqueda web en el motor configurado.
  - Emite el resultado en `sharedUrl: MutableStateFlow<String?>`, que `CastlyNavHost` consume navegando a `Routes.browser(url)` con `popUpTo` hacia la pantalla raíz para no apilar múltiples `WebView`.
- **Diálogo global de fallo**: `CastFailureDialog()` se monta directamente en el `Surface` raíz de `MainActivity`, por fuera de `CastlyNavHost`, de modo que cualquier fallo de casteo se informa aunque el usuario esté en Inicio, Ajustes o el Navegador.

---

## 4. Estructura de paquetes y responsabilidades

### 4.1 Código compartido (`app/src/main/java/com/personal/castly/`, 84 archivos `.kt`)

| Paquete | Archivos principales | Responsabilidad |
|---|---|---|
| Raíz | `CastlyApp.kt`, `MainActivity.kt`, `SharedLink.kt` | Inicialización global, actividad única Compose, recepción de `ACTION_SEND`. |
| `cast/` | `CastManager.kt`, `CastSessionEngine.kt`, `CastStreamPreparer.kt`, `CastReportStore.kt`, `ScreenMirrorController.kt`, `SsdpDiscovery.kt`, `DlnaController.kt`, `LanNetwork.kt`, `CastPlaybackService.kt`, `PlaybackWatcher.kt`, `StallDetector.kt`, `NetworkDropRecovery.kt`, `CastReport.kt`, `PhoneInfo.kt` | Descubrimiento SSDP/UPnP, control SOAP DLNA, captura en vivo `MediaProjection`/`MediaCodec`, polling adaptativo (`1 s`/`4 s`), relajación de `WifiLock` tras `2 min` de pausa, foreground service `mediaPlayback\|mediaProjection` y diagnóstico explicable. |
| `core/stream/` | `MediaStreamServer.kt`, `ScreenMirrorMuxer.kt`, `ScreenMirrorHub.kt`, `HlsStreamer.kt`, `HlsPlaylist.kt`, `DashManifest.kt`, `LocalMediaReader.kt`, `M3uPlaylist.kt`, `VideoThumbnailFetcher.kt`, `StreamChoice.kt`, `StreamStats.kt`, `Subtitles.kt`, `TsContinuity.kt`, `UpstreamClient.kt`, `WebSocketSource.kt` | Servidor HTTP/1.1 sobre `ServerSocket`, HLS, espejo de pantalla MPEG-TS (`/screen.ts`), MPEG-DASH `.mpd` sin DRM, archivos locales SAF, playlists IPTV `.m3u`, caché acotada en bytes y limpieza en `onTrimMemory`, extractor de miniaturas 16:9, subtítulos SRT y streaming WebSocket. |
| `core/stream/remux/` | `EsTypes.kt`, `Fmp4Demuxer.kt`, `TsDemuxer.kt`, `PackedAudio.kt`, `Sidx.kt`, `TsMuxer.kt`, `Remuxer.kt` | Demultiplexado de CMAF/fMP4, MPEG-TS, Packed Audio (ID3 + ADTS) e índices `sidx`; intercalado A/V y remultiplexado a MPEG-TS con cálculo de PAT/PMT/CRC-32/PCR. |
| `core/sniffer/` | `VideoSnifferClient.kt`, `VideoUrl.kt`, `BrowserIdentity.kt`, `RequestLog.kt` | Interceptación de red, `ServiceWorkerClientCompat`, puente `AndroidBridge` para `video_sniffer.js`, anti-SSRF en URLs de medios, UA móvil/escritorio y log diagnóstico. |
| `core/adblocker/` | `AdBlockEngine.kt`, `BlocklistParser.kt`, `RemoteBlocklist.kt` | Motor jerárquico de bloqueo por dominio en memoria, parser de listas `hosts`/dominios y sincronización semanal de HaGeZi Pro. |
| `core/resolver/` | `PageVideoResolver.kt`, `SiteResolvers.kt`, `VkResolver.kt`, `YoutubeResolver.kt` | Extracción directa HTTP sin depender del DOM del WebView para VK, Dailymotion y Vimeo; YouTube se rechaza con aviso. |
| `data/db/` | `AppDatabase.kt`, `FavoriteDao.kt`, `FavoriteEntity.kt` | Base de datos Room v2 (`castly_database`) con esquemas exportados en `app/schemas/`. |
| `data/repository/` | `FavoritesRepository.kt` | Acceso reactivo y normalización de URLs para sitios favoritos. |
| `data/favicons/` | `FaviconStore.kt` | Caché en RAM y disco (`filesDir/favicons/`) de mini-logos web capturados por `WebView` u obtenidos bajo demanda. |
| `data/iptv/` | `IptvStore.kt` | Almacenamiento atómico de listas `.m3u` y canales favoritos en `filesDir/iptv/`. |
| `data/history/` | `CastHistory.kt`, `CastQueue.kt` | Historial persistente en `filesDir/historial_de_envios.txt` y cola FIFO persistida en `filesDir/cola_de_reproduccion.txt` (`prepend`, reordenamiento, sin cookies y excluidos de backup). |
| `data/settings/` | `AppSettings.kt` | Preferencias en `SharedPreferences` expuestas como `StateFlow` (incl. `adBlockPausedSites` y 4 modos de tema). |
| `ui/navigation/` | `CastlyNavHost.kt` | Rutas `onboarding`, `main` y `browser?url={url}` con transiciones direccionales. |
| `ui/main/` | `MainScreen.kt` | Contenedor con barra de navegación (2 o 3 pestañas), `AnimatedContent` + `rememberSaveableStateHolder()`, `SnackbarHost` compartido, `MiniPlayer` y `RemoteControlSheet`. |
| `ui/home/` | `HomeScreen.kt`, `HomeViewModel.kt`, `RecentCasts.kt` (+ `Splashes.kt` por flavor) | Encabezado compacto, buscador inicial, carrusel de envíos recientes y grilla 2 columnas con mini-logos web. |
| `ui/browser/` | `BrowserScreen.kt`, `BrowserViewModel.kt`, `BrowserTabManager.kt`, `BrowserTabsSheet.kt`, `DetectedVideoCatalog.kt`, `DetectedVideosSheet.kt`, `InlineVideoPreview.kt`, `RequestLogSheet.kt` | Navegador WebView multipestaña (grilla 2 col, barra URL con gesto horizontal), barra acoplada de videos detectados, hoja con miniaturas 16:9, preview inline Media3 `1.5.1` y diagnóstico de red. |
| `ui/cast/` | `CastDeviceSheet.kt`, `RemoteControlSheet.kt`, `StreamChoicePicker.kt`, `NoTvHelp.kt`, `CastFailureDialog.kt` | Selección de TV con miniaturas, selector inline, skeletons y sondeo de calidades; control remoto con `Anterior` (3 min) / `Siguiente`; ayuda de red e informe. |
| `ui/iptv/` | `IptvSheet.kt` | Hoja para importar, filtrar y enviar canales de listas IPTV `.m3u`. |
| `ui/components/` | `MiniPlayer.kt` | Reproductor compacto estilo cápsula persistente mientras hay cast activo. |
| `ui/onboarding/` | `OnboardingScreen.kt` | Flujo de 3 pantallas de bienvenida en primer uso. |
| `ui/settings/` | `SettingsScreen.kt` | Configuración agrupada por categorías con selector visual de temas, ayuda, licencias y privacidad. |
| `ui/theme/` | `Color.kt`, `Palettes.kt`, `CastlyColors.kt`, `Theme.kt`, `Type.kt`, `Shapes.kt`, `ColonSplit.kt` | Sistema visual de 3 modos (`LIGHT`, `DARK`, `SYSTEM` Material You; `COLON` queda en el código sin ofrecerse), `TabularStyle` (`tnum`), tokens semánticos y encabezado diagonal. |


## 5. Flujos principales y modelo de concurrencia

### 5.1 Flujo de detección, envío y control remoto

```mermaid
sequenceDiagram
    participant U as Usuario
    participant B as BrowserScreen / ViewModel
    participant R as Sniffer o PageVideoResolver
    participant CM as CastManager
    participant MS as MediaStreamServer
    participant TV as Smart TV (DLNA)

    U->>B: Abre URL o comparte link (ACTION_SEND)
    alt Sitio soportado (VK, Dailymotion, Vimeo)
        B->>R: PageVideoResolver.resolve(url) en Dispatchers.IO
        R-->>B: VideoUrl (directo o SplitStreams)
    else Pagina general con reproductor HTML/JS
        B->>R: shouldInterceptRequest + video_sniffer.js
        R-->>B: VideoUrl priorizado (WebSocket > HLS > MP4)
    end
    U->>B: Toca "Enviar al TV"
    B->>CM: castTo(device, video, choice)
    CM->>MS: start() + prepareHls / prepareSplit / prepareProgressive / prepareWebSocket
    MS-->>CM: Session (/id/stream.ts | stream.mp4 | video.mp4 | live.ts)
    CM->>CM: Carga subtitulos (/id/sub.srt) y resumeAt de CastHistory
    CM->>MS: allowedClient = device.address
    CM->>TV: SOAP GetTransportInfo -> Stop (si no idle) -> SetAVTransportURI -> Play
    TV->>MS: HTTP GET /id/stream.ts (Range opcional)
    MS-->>TV: 200 OK / 206 + streams MPEG-TS continuos
    loop Cada 1000 ms (pollJob)
        CM->>TV: GetTransportInfo + GetPositionInfo (+ GetVolume cada 5 ticks)
        CM->>CM: PlaybackWatcher.check + StallDetector.update + CastHistory.updateProgress
    end
```

### 5.2 Flujo de cambio de calidad, seek en HLS o corte de Wi-Fi del celular

```mermaid
sequenceDiagram
    participant U as Usuario / Monitor
    participant CM as CastManager
    participant MS as MediaStreamServer
    participant TV as Smart TV (DLNA)

    alt Seek en HLS VOD o cambio de calidad/audio
        U->>CM: seekTo / skip (debounce 700 ms) o changeChoice (debounce 1500 ms)
    else Caida de red del celular (ECONNABORTED)
        MS-->>CM: onPhoneNetworkDrop -> NetworkDropRecovery.onDrop
        CM->>CM: waitForWifi() hasta 15 s y retrocede 3 s
    end
    CM->>CM: Adquiere commandMutex y cancela seekJob previo
    CM->>MS: cancelActiveStreams() (cierra sockets bloqueados)
    CM->>MS: seekHls() / prepareStream() -> nuevo sessionId
    CM->>TV: Stop condicional -> SetAVTransportURI (nueva URL sin &) -> Play
    CM->>CM: Reinicia PlaybackWatcher y StallDetector
```

### 5.3 Primitivas de concurrencia y protección contra carreras

| Mecanismo | Dónde vive | Qué protege |
|---|---|---|
| `generation: AtomicInteger` | `CastSessionEngine` | Incrementado en cada `castTo()` y `stop()`. Todas las etapas asincrónicas verifican `isCurrent(gen)` antes de mutar estado o cerrar el servidor, impidiendo que un `stop()` tardío mate un cast nuevo. |
| `commandMutex: Mutex` | `CastSessionEngine` | Serializa `play`, `pause`, `seekTo`, `resend`, `restreamWithChoice` y `onPhoneNetworkDrop` para no enviar acciones `AVTransport` superpuestas al TV. |
| `volumeRequests: Channel<Int>(CONFLATED)` | `CastSessionEngine` | Canal permanente independiente de `commandMutex`. Descarta valores intermedios al arrastrar el slider o presionar teclas físicas de volumen y evita quedar bloqueado detrás de un seek HLS. |
| `seekJob` y `pollJob` | `CastSessionEngine` | Permiten cancelar re-envíos previos (`cancelPendingSeek`) y pausar el polling (`seekInProgress = true`) durante transiciones. |
| `writeMutex: Mutex` | `CastReportStore` | Serializa la escritura atómica de `ultimo_envio_al_tv.txt` en background al cerrar o reemplazar un informe. |
| `ThreadPoolExecutor(0, 48)` | `MediaStreamServer` | Limita la concurrencia HTTP hacia el TV a `MAX_THREADS = 48`; el exceso se rechaza y cierra inmediatamente para evitar agotamiento de memoria/hilos. |
| `CompletableFuture` singleflight | `SegmentCache` (`HlsStreamer`) | Evita descargas duplicadas del mismo segmento cuando el warm-up, el productor y una reconexión por `Range` piden el mismo recurso a la vez. |
| `Semaphore(2)` + `Semaphore(3)` | `VideoThumbnailFetcher` / `FaviconStore` | Acota descargas simultáneas de miniaturas 16:9 (2 en paralelo, timeout `3,5 s`) y mini-logos web (3 en paralelo). |
| `SingleThreadExecutor` | `CastHistory`, `CastQueue`, `FaviconStore` | Serializa escrituras atómicas en `filesDir` fuera del hilo principal. |
| `@Synchronized` / `synchronized` | `CastHistory`, `RequestLog`, `AppDatabase`, `YoutubeResolver` | Garantiza consistencia en disco/memoria desde múltiples dispatchers. |
| `kotlinx.coroutines.sync.Mutex` | `BrowserProxy` | Serializa la activación/desactivación del `ProxyController` de AndroidX WebKit. |

---

## 6. Convenciones de proyecto y build

- **Gradle Wrapper `9.3.0`**, **AGP `8.13.0`**, **Kotlin `2.1.0`**, **KSP `2.1.0-1.0.29`**, **Java/JVM `17`**.
- **SDK Android**: `minSdk = 26` (Android 8.0), `compileSdk = 36`, `targetSdk = 36`.
- **`BuildConfig.BUILD_ID`**: calculado en `app/build.gradle.kts` como `git rev-parse --short HEAD` más `"*"` si el árbol tiene cambios sin commitear (sin fecha, para compilaciones reproducibles).
- **`nonTransitiveRClass = true`** y **`kotlin.code.style = official`** habilitados en `gradle.properties`.
- La aplicación y toda su interfaz se mantienen redactadas en castellano (variante rioplatense en textos de usuario).
