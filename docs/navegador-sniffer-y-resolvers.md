# Navegador, Video Sniffer, AdBlock y Resolvers

Este documento cubre la pila de navegación web y extracción de streams de Castly: endurecimiento del `WebView`, interceptación pasiva y en JavaScript para detectar videos y subtítulos, el bloqueador de anuncios por dominio/CSS, los resolvers directos por sitio y el registro diagnóstico de peticiones.

---

## 1. Navegador WebView e identidad (`BrowserScreen.kt`, `BrowserIdentity.kt`)

### 1.1 Configuración y endurecimiento del `WebView`

- **Identidad de navegador y modo escritorio (`BrowserIdentity.kt`)**: expone `userAgent(context)` (perfil móvil: toma `WebSettings.getDefaultUserAgent(context)` y quita `; wv)` y `\s*Version/\d+(\.\d+)*`) y `desktopUserAgent(context)` / `userAgent(context, desktopMode)` (perfil escritorio `Mozilla/5.0 (X11; Linux x86_64) ... Chrome/<ver> Safari/537.36` vía `desktopLike()`, conservando la versión real de Chrome para no delatarse como bot). Al activar *"Sitio de escritorio"* en una pestaña, `BrowserViewModel` reinicia sus detecciones/resolución pendientes, recarga el `WebView` con el UA de escritorio e inyecta ese mismo `"User-Agent"` en `VideoUrl.headers` para que `CastStreamPreparer.upstreamHeaders` y `UpstreamClient` lo preserven ante CDNs que atan tokens al UA.
- **Navegador multipestaña (`BrowserTabManager.kt`, `BrowserTabsSheet.kt`, `BrowserScreen.kt`)**: soporta hasta `MAX_TABS = 6` pestañas aisladas (`BrowserTabRecord`: URL, título, navegación, progreso real vía `onProgressChanged`, `desktopMode`, `DetectedVideoCatalog`, `pageSubtitles`, `resolvedPage`) y captura de favicons vía `onReceivedIcon` hacia `FaviconStore`. `BrowserScreen` conserva un `TabWebViewHolder` por pestaña para no perder estado del player al alternarlas, con tope LRU **`MAX_LIVE_WEBVIEWS = 3`** (guarda la URL de las pestañas desalojadas en `restoreUrls` y nunca desaloja mientras `PageRelay.isActive()` está activo), remueve el `parent` previo al montar en `AndroidView`, rota `installServiceWorkerClient()` hacia el `VideoSnifferClient` de la pestaña activa y destruye los holders al cerrar pestañas o salir del navegador. La barra inferior muestra badges de estado en la URL **solo cuando están activos** (modo sitio de escritorio o AdBlock pausado), admite **gesto horizontal (`detectHorizontalDragGestures`)** en la barra URL para cambiar entre pestañas y abre `BrowserTabsSheet` con grilla de **2 columnas**.
- **Supresión de cabecera identificadora**: cuando el WebView soporta `WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST`, configura `setRequestedWithHeaderOriginAllowList(settings, emptySet())` para ocultar `X-Requested-With: com.personal.castly`.
- **Cookies y contenido mixto**: habilita `setAcceptThirdPartyCookies(webView, true)` (esencial para iframes cross-origin y desafíos Cloudflare) y `MIXED_CONTENT_COMPATIBILITY_MODE`. Activa `javaScriptEnabled = true`, `domStorageEnabled = true` y `mediaPlaybackRequiresUserGesture = false`.
- **Popups y navegación segura (`shouldOverrideUrlLoading` + `onCreateWindow`)**:
  - Bloquea incondicionalmente cualquier esquema distinto de `http`/`https` (`intent://`, `market://`, etc.) para frenar redirecciones forzadas a Play Store o apps externas, incluso con AdBlock apagado.
  - Configura `setSupportMultipleWindows(true)` y `javaScriptCanOpenWindowsAutomatically = false`. `onCreateWindow` devuelve `false` (bloquea `window.open` / popups) salvo cuando proviene de un gesto real del usuario sobre un enlace (`isUserGesture == true` en `SRC_ANCHOR_TYPE` / `SRC_IMAGE_ANCHOR_TYPE` con URL `http*`), en cuyo caso abre el enlace `target="_blank"` en una nueva pestaña (o en la actual si ya alcanzó `MAX_TABS`).
- **Recuperación del proceso de render y pantalla completa**:
  - `onRenderProcessGone`: remueve y destruye el `WebView` caído de la pestaña afectada e incrementa su `renderGeneration` en `BrowserScreen` para recrearlo automáticamente sobre su última URL.
  - `onShowCustomView` / `onHideCustomView` + `BackHandler`: soporta reproducción HTML5 en pantalla completa dentro de la app.

---

## 2. Video Sniffer (`VideoSnifferClient.kt`, `video_sniffer.js`, `VideoUrl.kt`)

### 2.1 Puntos de interceptación en Android (`VideoSnifferClient.kt`)

| Canal | Alcance | Qué hace |
|---|---|---|
| `shouldInterceptRequest` | Frame principal + todos los `<iframe>` | Aplica AdBlock; si no bloquea y es `GET`, valida `isPublicMediaUrl`, detecta URLs de video (`VideoUrl` con `requestHeaders` y `sourceFrame` tomando `Referer` real cuando es subframe) o subtítulos (`.vtt`/`.srt`/`.webvtt`). Nunca altera ni intercepta la descarga legítima. |
| `ServiceWorkerClientCompat` | Peticiones en segundo plano de Service Workers (`RequestLog.Source.WORKER`) | Aplica las mismas reglas de AdBlock y detección pasiva cuando el WebView lo soporta, usando clientes estáticos delegadores en `companion object` que se liberan en `DisposableEffect.onDispose` vía `uninstallServiceWorkerClient()` para no retener el `WebView`/`ViewModel`. |
| `DOCUMENT_START_SCRIPT` | Todos los frames (incluyendo cross-origin) antes de que corran los scripts de la página | Inyecta `assets/js/video_sniffer.js` mediante `WebViewCompat.addDocumentStartJavaScript(view, script, setOf("*"))` (fallback a `evaluateJavascript` en `onPageStarted`/`onPageFinished` en main frame). |
| `doUpdateVisitedHistory` | Navegaciones SPA (`history.pushState`) | Notifica `PageState.HistoryUpdated` para disparar `PageVideoResolver` en sitios como YouTube sin recarga completa. |

### 2.2 Hooks JavaScript y sigilo (`assets/js/video_sniffer.js`)

El script evita doble inyección mediante la propiedad no enumerable `window.__castlySnifferActive = true` y protege sus wrappers contra comprobaciones anti-tampering envolviendo `Function.prototype.toString` mediante un `WeakMap` (`masked`) que conserva el nombre de función y el texto `"[native code]"` original.

**Hooks activos**:
1. **Propiedades `src` y `setAttribute`**: intercepta el setter `src` de `HTMLMediaElement.prototype` y `HTMLSourceElement.prototype` y `Element.prototype.setAttribute(..., 'src')`.
   - `<video>` o `<source>` dentro de `<video>` → `AndroidBridge.onMediaSource` (no exige extensión de ruta; captura redirecciones tipo `/p.php?v=...`).
   - `<audio>`, `<source>` dentro de `<audio>` y `new Audio(url)` (`Proxy` sobre `window.Audio`) → `AndroidBridge.onAudioSource` para descartar música/efectos de fondo.
2. **`window.fetch` y `XMLHttpRequest.prototype.open`**:
   - Reporta la URL al abrir; inspecciona `Content-Type` (`mpegurl` → `onHlsDetected`; `dash+xml` → `reportDashResponse` / `onDashDetected`). Usa un `WeakMap` (`xhrMeta`) en XHR para adjuntar un único listener `'load'` aunque la instancia se reutilice entre llamadas `open()`.
   - Omite cuerpos puramente binarios ya conocidos (`video/mp2t`, `video/mp4`, `video/webm`, `audio/*`, `font/*`, `event-stream`).
   - Si es `json`, XML o texto (`< 200 KB`), usa `readCappedText()` sobre `response.clone().body.getReader()` acotado a `MAX_INSPECT_BYTES = 200_000` incluso cuando falta `Content-Length` (`chunked`), y en XHR inspecciona también `responseType === 'json'` (`JSON.stringify`) o `responseXML`, buscando `#EXTM3U`, `<MPD` (`startsWithMpd`) o URLs embebidas (`\/` → `/`).
   - En tipos disfrazados (`octet-stream`, `image/png`, `text/css`) o buffers binarios, lee los primeros 64 bytes (saltando BOM UTF-8 y espacios) para detectar `#EXTM3U` o `<MPD` (`bytesStartWithMpd`) y cancela la lectura del stream clonado.
3. **`MutationObserver`**: observa nodos `video`, `audio`, `source` y `track` agregados o mutados. Para `<track kind="subtitles|captions">`, envía `AndroidBridge.onSubtitleSource(url, srclang, label)`.
4. **`window.WebSocket` (`Proxy`)**: inspecciona los primeros `4` mensajes binarios (hasta `32 KB`) serializando `Blob.arrayBuffer()` en una cadena FIFO por socket para no desordenar paquetes TS.
   - Exige longitud `>= 188` B con sincronización MPEG-TS (`0x47` en posición `0` y, si supera `188` B, en `188`), registra `onWebSocketStream` e inicia un único sondeo cada `1 s` sobre `AndroidBridge.isRelaying(url)` para reenviar chunks Base64 vía `onWebSocketData` (limpiando el timer en `close`, `error` y `pagehide`).
   - Si detecta cabecera legacy JSMpeg (`"jsmp"`, MPEG-1 sin TS) o supera 32 KB sin `0x47`, avisa `onUnsupportedPlayer("websocket", url)`.

> **Nota de alcance:** `video_sniffer.js` **no** hookea `window.MediaSource`, `SourceBuffer` ni `URL.createObjectURL`; descarta explícitamente URLs `blob:` y `data:`.

### 2.3 Clasificación, prioridades y protección anti-SSRF

- **Valores de `StreamType` (`VideoUrl.kt`)**: exactamente 5: `HLS`, `DASH`, `MP4`, `WEBSOCKET`, `UNKNOWN` (no existe `WEBM` en `StreamType`).
- **Análisis estricto por path**: tanto JS como Kotlin evalúan `pathOf(url)` (ignorando query string y fragmento), rechazando píxeles de tracking (`ping.gif?mu=...mpd`), players HTML (`player-m3u8.html?url=...m3u8`), nombres genéricos (`manifest.json`) y miniaturas (`video.mp4.jpg`). En subtítulos descarta URLs con `thumb`, `sprite`, `preview`, `storyboard`, `seg`, `chunk`, `fragment`.
- **Anti-SSRF en puente y sniffer pasivo (`VideoSnifferClient.isPublicMediaUrl`, `S-2`)**: tanto los métodos de `AndroidBridge` como `intercept()` validan esquema (`http`/`https`/`ws`/`wss`) y host, bloqueando `localhost`, `*.localhost`, `*.local`, `*.lan`, `*.internal`, `*.home.arpa`, IPv4 privadas/reservadas y notaciones no canónicas (octal, hex, decimal entero o abreviada), además de IPv6 locales (`::1`, `::/96`, `fe80*`, ULA `fc00::/7`, NAT64 y `::ffff:*` mapeadas).
- **Priorización, agrupación y selector múltiple (`BrowserViewModel.onVideoDetected`, `DetectedVideoCatalog.kt`, `DetectedVideosSheet.kt`, `CastDeviceSheet.kt`)**:
  - Ignora detecciones del sniffer si la página actual ya fue resuelta por `PageVideoResolver` (`setResolved`).
  - Filtra extensiones de segmentos/claves/subtítulos (`.ts`, `.m4s`, `.m4a`, `.m4v`, `.aac`, `.key`, `.vtt`, `.webvtt`, `.srt`).
  - `DetectedVideoCatalog` retiene hasta `MAX_DETECTED_VIDEOS = 12` candidatos por página ordenados por jerarquía y recencia (`WEBSOCKET (4) > HLS (3) == DASH (3) > MP4 (2) > UNKNOWN (0)`), vaciándose automáticamente al cambiar de página real incluso en SPAs (`shouldClearCatalogOnNavigation` vía `PageState.Loading`/`HistoryUpdated`, ignorando cambios solo de `#hash`), al recargar la página (`isReload` o menú *Recargar*) y manualmente con *"Limpiar"* o descartando ítems en `DetectedVideosSheet`.
  - Agrupa variantes HLS mediante `isSubvariantOfMaster` (mismo host y carpeta o subcarpeta) sin límite de tiempo cuando hay un `master`/`playlist`, y conserva la ventana `HLS_GROUPING_WINDOW_MS = 8_000 ms` entre variantes no-master de la misma carpeta (`sameHostAndParentDir`).
  - Enriquece con `requestHeaders` y `sourceFrame` si la misma URL reaparece entre hooks JS y red; elimina la detección si posteriormente `onAudioOnly` marca la URL como `<audio>`.
  - Preserva la selección manual del usuario (`selectDetectedVideo`) frente a nuevas detecciones y ante desalojo al alcanzar `MAX_DETECTED_VIDEOS`. Cuando se detectan **1 o más** videos, `BrowserScreen` muestra la **barra acoplada** al pie para enviar directo o abrir `DetectedVideosSheet` (con miniaturas 16:9 perezosas vía `VideoThumbnailFetcher`, duración/EN VIVO, badge `"Activo"`, **reproductor inline Media3 `1.5.1` (`InlineVideoPreview`)** y fila de chips visibles: **Preview/Ocultar**, **Enviar/A la cola**, **Verificar** `CastManager.probeStreamSummary`, **Externo** `ACTION_VIEW` y **Copiar**). Además, `CastDeviceSheet` muestra un resumen con miniatura y selector inline con mini-miniaturas (`"Cambiar (X/Y)"`, reiniciando opciones al cambiar de video).
  - Acumula hasta `MAX_PAGE_SUBTITLES = 12` subtítulos en memoria por pestaña y prioriza etiquetas `<track>` con idioma.

---

## 3. Bloqueador de anuncios (`core/adblocker/`, `ad_cleaner.js`)

### 3.1 `BlocklistParser` y listas (`assets/blocklists/` + `RemoteBlocklist.kt`)

- **`BlocklistParser.kt`**: lee líneas en streaming (sin regex por línea para procesar ~200 mil dominios rápido). Soporta formato `hosts` (`0.0.0.0 dom.com` / `127.0.0.1 dom.com`) y listas de dominios planos con comentarios `#`. No soporta sintaxis Adblock Plus / EasyList (`||dom^`, `$third-party`, `##`). Descarta IPs puras, `localhost`, `broadcasthost`, `local` y dominios inválidos.
- **Listas locales (`assets/blocklists/`)**:
  - `ad_networks.txt`: **46 reglas** (redes de anuncios, pop-unders, push, native ads, trackers).
  - `custom_blocklist.txt`: plantilla vacía (**0 reglas activas**) para reglas personalizadas locales.
- **Lista remota (`RemoteBlocklist.kt`)**: descarga **HaGeZi Pro** (`https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/pro-onlydomains.txt`) hacia `filesDir/adblock/hagezi-pro.txt` reutilizando el pool de `UpstreamClient.sharedOkHttpClient()` y con tope duro de descarga `MAX_DOWNLOAD_BYTES = 16 MiB`.
  - Se actualiza automáticamente en background al iniciar solo si `AppSettings.adBlockEnabled.value` está activo y supera `MAX_AGE_MS = 7 días` (o al activar el switch vía `refreshIfStale`), o manualmente desde Ajustes, serializado con `refreshMutex` (`Mutex`) y propagando `CancellationException`.
  - Usa temporal único (`File.createTempFile` + `Files.move(..., REPLACE_EXISTING, ATOMIC_MOVE)`) y exige al menos `MIN_DOMAINS = 1_000` dominios válidos antes de reemplazar el archivo activo.

### 3.2 Motor de evaluación y limpieza cosmética

- **`AdBlockEngine.kt`**: tras parsear en un `HashSet` temporal de carga, compacta la lista en `@Volatile blockedHosts: SortedDomainSet` (arreglo `Array<String>` ordenado + `Arrays.binarySearch`), ahorrando el overhead por nodo de ~200 mil entradas de `HashSet`. Al evaluar `isBlocked(host)`, recorre desde el subdominio completo hacia los padres (`a.b.c` → `b.c` → `c`): en cada nivel verifica **primero `allowed` y luego `blocked`**, logrando que a igual especificidad gane la whitelist (`allowHost()` añade en O(1) sin clonar el conjunto de bloqueados) mientras un subdominio más específico bloqueado (`adservice.google.com` vs `google.com`) sigue bloqueado.
  - **Whitelist base**: 14 dominios genéricos (`jwplatform.com`, `jwpcdn.com`, `akamaized.net`, `cloudfront.net`, `fastly.net`, `google.com`, `googleapis.com`, `gstatic.com`, `recaptcha.net`, `cloudflare.com`, `cdnjs.cloudflare.com`, `challenges.cloudflare.com`, `jsdelivr.net`, `unpkg.com`).
  - **Players conocidos**: `VideoSnifferClient.isKnownPlayer` exime de consultar al bloqueador a los players genéricos (JW Player: `jwplatform.com`, `jwpcdn.com`).
  - **Estado**: `AdBlockEngine.status` publica `domains`, `listUpdatedAt` y `updating` (no mantiene un contador global de bloqueos; el conteo por sesión existe en `RequestLogSheet`).
- **`assets/js/ad_cleaner.js`**: se inyecta en `onPageFinished` solo en el frame principal y únicamente cuando `AppSettings.adBlockEnabled.value` está activado y el sitio no está pausado. Inserta `<style id="castly-adblock-style">` usando `textContent` (compatible con Trusted Types) ocultando exclusivamente **11 selectores específicos** de redes publicitarias (`ins.adsbygoogle`, `[id^="google_ads_iframe"]`, `[id^="div-gpt-ad"]`, iframes de `doubleclick.net`, `googlesyndication.com`, `adnxs.com`, `amazon-adsystem.com`, `outbrain.com`, `taboola.com`, `[id^="taboola-"]`, `.OUTBRAIN`).
- **Pausa de AdBlock por sitio (`AppSettings.adBlockPausedSites`)**: `VideoSnifferClient` rastrea `currentPageHost` normalizado (`normalizeSiteHost`: minúsculas y sin `www.`) en el frame principal y omite tanto el bloqueo de peticiones como `ad_cleaner.js` cuando `isSiteAdBlockPaused(currentPageHost)` es verdadero (considerando también subdominios del dominio pausado). Se alterna en un toque desde el menú `MoreVert` del navegador (recargando la página) y se gestiona/limpia desde `SettingsScreen` (*"Sitios con AdBlock pausado"*).

---

## 4. Resolvers directos de sitios (`core/resolver/`)

`PageVideoResolver.kt` permite extraer videos directamente por HTTP sin depender de la reproducción en el WebView. Se ejecuta automáticamente cuando `BrowserViewModel` entra a una página compatible (incluidas navegaciones SPA), cuando el usuario comparte un enlace vía `ACTION_SEND`, y cuando `CastManager.fresh()` renueva enlaces vencidos desde `CastHistory` o `CastQueue` sin abrir navegador.

### 4.1 Sitios y patrones soportados

| Sitio | Hosts aceptados | Rutas / parámetros | Validación de ID | Implementación |
|---|---|---|---|---|
| **YouTube** | `youtube.com`, `m.youtube.com`, `www.youtube.com`, `music.youtube.com`, `youtu.be` | `youtu.be/<id>`, `/watch?v=`, `/shorts/`, `/live/`, `/embed/` | `^[A-Za-z0-9_-]{11}$` | `YoutubeResolver`: no se resuelve, avisa en castellano |
| **VK** | `vk.com`, `m.vk.com`, `vk.ru`, `m.vk.ru`, `vkvideo.ru`, `m.vkvideo.ru` | `/video...` (path o query `z` / `w`) | `video(-?\d+)_(\d+)` | `VkResolver.kt` |
| **Dailymotion** | `dailymotion.com`, `www.dailymotion.com`, `m.dailymotion.com`, `dai.ly`, `geo.dailymotion.com` | `dai.ly/<id>`, `/video/<id>`, `/embed/video/<id>`, `?video=<id>` | `^x[a-z0-9]{5,9}$` | `DailymotionResolver` (`SiteResolvers.kt`) |
| **Vimeo** | `vimeo.com`, `www.vimeo.com`, `player.vimeo.com` | `player.vimeo.com/video/<id>` o último segmento numérico | `^\d{5,12}$` | `VimeoResolver` (`SiteResolvers.kt`) |

### 4.2 Mecánica por sitio, timeouts y manejo de errores

- **`DailymotionResolver`**: consulta `https://www.dailymotion.com/player/metadata/video/<id>` (UA Chrome Desktop 130, `Referer: https://www.dailymotion.com/`), captura las `Set-Cookie` de respuesta en `VideoUrl.headers["Cookie"]` (obligatorias para no recibir HTTP 403 en el CDN) y extrae el master HLS (`"auto"`) + título vía parser JSON propio sin dependencias (`PlayerJson`).
- **`VimeoResolver`**: consulta `https://player.vimeo.com/video/<id>/config` (`Referer` adaptado para embeds restringidos). Prioriza el MP4 progresivo `<= 1080p` de mayor calidad, hace fallback al CDN por defecto en `"hls"`, detecta streams `/drm/` o `SAMPLE-AES` lanzando `ResolveException`, y extrae los `text_tracks` como `List<SubtitleTrack>`.
- **`VkResolver`**: descarga `https://vk.com/video_ext.php?oid=<owner>&id=<video>&hd=2` (UA Chrome Mobile), desescapa `\/` y selecciona en cascada descendente `1080` → `144` (MP4/URL) o fallback `hls_ondemand` / `hls` para vivos.
- **Cliente HTTP compartido y timeouts**: `PlayerJson.client` (`connectTimeout = 10s`, `readTimeout = 15s`) es reutilizado directamente por `DailymotionResolver`, `VimeoResolver` y `VkResolver`, que comparten el pool de conexiones y el `Dispatcher` de OkHttp, con `Dns.SYSTEM`.
- **Traducción de errores (`PageVideoResolver.explain`)**: relanza `CancellationException`; mapea `ResolveException` (video con clave/privado/403/404/DRM/YouTube), errores de red `IOException` y fallos de cambio de estructura del sitio en mensajes en castellano.

---

## 5. Registro diagnóstico (`RequestLog.kt`, `RequestLogSheet.kt`)

- `RequestLog` permanece **apagado por defecto** (`enabled = AppSettings.diagnosticsMode.value`).
- Cuando está activo, registra en un buffer circular `ArrayDeque` de hasta `CAPACITY = 400` entradas (`synchronized`) cada petición vista por el WebView (`PAGE`, `FRAME`, `WORKER`, `SCRIPT`), si fue bloqueada por AdBlock, si fue detectada como video y una nota breve.
- `looksLikeMedia` marca automáticamente filas sospechosas usando `20` pistas en la URL (`m3u8`, `.mpd`, `.mp4`, `.ts`, `.m4s`, `.aac`, `playlist`, `manifest`, `chunk`, `segment`, `/hls`, `/live`, `stream`, `/dash`, `.txt`, `index.`, `master`, `embed`, `player`, `source`).
- `RequestLogSheet` permite filtrar por **"Posibles videos"** (`looksLikeMedia || blocked`) o **"Todo"**, limpiar el log o exportar el listado cronológico inverso al portapapeles (`RequestLog.export`).
