# Navegador, Video Sniffer, AdBlock y Resolvers

Este documento cubre la pila de navegación web y extracción de streams de Castly: endurecimiento del `WebView`, interceptación pasiva y en JavaScript para detectar videos y subtítulos, el bloqueador de anuncios por dominio/CSS, los resolvers directos por sitio y el registro diagnóstico de peticiones.

---

## 1. Navegador WebView e identidad (`BrowserScreen.kt`, `BrowserIdentity.kt`)

### 1.1 Configuración y endurecimiento del `WebView`

- **Identidad de navegador (`BrowserIdentity.kt`)**: no existen perfiles separados móvil/escritorio ni selector de modo escritorio. Se toma `WebSettings.getDefaultUserAgent(context)` y se eliminan las marcas de WebView (`; wv)` → `)` y `\s*Version/\d+(\.\d+)*`), cacheándose en memoria. Se utiliza **exactamente el mismo User-Agent** tanto en el `WebView` como al descargar segmentos desde `CastManager`/`UpstreamClient`, evitando invalidez de tokens ligados al UA.
- **Supresión de cabecera identificadora**: cuando el WebView soporta `WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST`, configura `setRequestedWithHeaderOriginAllowList(settings, emptySet())` para ocultar `X-Requested-With: com.personal.castly`.
- **Cookies y contenido mixto**: habilita `setAcceptThirdPartyCookies(webView, true)` (esencial para iframes cross-origin y desafíos Cloudflare) y `MIXED_CONTENT_COMPATIBILITY_MODE`. Activa `javaScriptEnabled = true`, `domStorageEnabled = true` y `mediaPlaybackRequiresUserGesture = false`.
- **Popups y navegación segura (`shouldOverrideUrlLoading` + `onCreateWindow`)**:
  - Bloquea incondicionalmente cualquier esquema distinto de `http`/`https` (`intent://`, `market://`, etc.) para frenar redirecciones forzadas a Play Store o apps externas, incluso con AdBlock apagado.
  - Configura `setSupportMultipleWindows(true)` y `javaScriptCanOpenWindowsAutomatically = false`. `onCreateWindow` devuelve `false` (bloquea `window.open` / popups) salvo cuando proviene de un gesto real del usuario sobre un enlace (`isUserGesture == true` y `SRC_ANCHOR_TYPE` con URL `http*`), en cuyo caso carga ese enlace `target="_blank"` en el mismo WebView.
- **Recuperación del proceso de render y pantalla completa**:
  - `onRenderProcessGone`: remueve y destruye el WebView caído e incrementa `renderGeneration` en `BrowserScreen` para recrearlo automáticamente sobre la última URL.
  - `onShowCustomView` / `onHideCustomView` + `BackHandler`: soporta reproducción HTML5 en pantalla completa dentro de la app.

---

## 2. Video Sniffer (`VideoSnifferClient.kt`, `video_sniffer.js`, `VideoUrl.kt`)

### 2.1 Puntos de interceptación en Android (`VideoSnifferClient.kt`)

| Canal | Alcance | Qué hace |
|---|---|---|
| `shouldInterceptRequest` | Frame principal + todos los `<iframe>` | Aplica AdBlock; si no bloquea y es `GET`, detecta URLs de video (`VideoUrl` con `requestHeaders` y `sourceFrame`) o subtítulos (`.vtt`/`.srt`/`.webvtt`). Nunca altera ni intercepta la descarga legítima. |
| `ServiceWorkerClientCompat` | Peticiones en segundo plano de Service Workers (`RequestLog.Source.WORKER`) | Aplica las mismas reglas de AdBlock y detección pasiva cuando el WebView soporta `SERVICE_WORKER_BASIC_USAGE` y `SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST`. |
| `DOCUMENT_START_SCRIPT` | Todos los frames (incluyendo cross-origin) antes de que corran los scripts de la página | Inyecta `assets/js/video_sniffer.js` mediante `WebViewCompat.addDocumentStartJavaScript(view, script, setOf("*"))` (fallback a `evaluateJavascript` en `onPageStarted`/`onPageFinished` en main frame). |
| `doUpdateVisitedHistory` | Navegaciones SPA (`history.pushState`) | Notifica `PageState.HistoryUpdated` para disparar `PageVideoResolver` en sitios como YouTube sin recarga completa. |

### 2.2 Hooks JavaScript y sigilo (`assets/js/video_sniffer.js`)

El script evita doble inyección mediante la propiedad no enumerable `window.__castlySnifferActive = true` y protege sus wrappers contra comprobaciones anti-tampering envolviendo `Function.prototype.toString` mediante un `WeakMap` (`masked`) que conserva el nombre de función y el texto `"[native code]"` original.

**Hooks activos**:
1. **Propiedades `src` y `setAttribute`**: intercepta el setter `src` de `HTMLMediaElement.prototype` y `HTMLSourceElement.prototype` y `Element.prototype.setAttribute(..., 'src')`.
   - `<video>` o `<source>` dentro de `<video>` → `AndroidBridge.onMediaSource` (no exige extensión de ruta; captura redirecciones tipo `/p.php?v=...`).
   - `<audio>`, `<source>` dentro de `<audio>` y `new Audio(url)` (`Proxy` sobre `window.Audio`) → `AndroidBridge.onAudioSource` para descartar música/efectos de fondo.
2. **`window.fetch` y `XMLHttpRequest.prototype.open`**:
   - Reporta la URL al abrir; inspecciona `Content-Type` (`mpegurl` → `onHlsDetected`).
   - Omite cuerpos puramente binarios ya conocidos (`video/mp2t`, `video/mp4`, `video/webm`, `audio/*`, `font/*`, `text/event-stream`).
   - Si es `json` o `text/plain` (`< 200 KB`), clona el body y verifica `#EXTM3U` al inicio o busca URLs de video embebidas tras desescapar `\/` → `/`.
   - En tipos disfrazados (`octet-stream`, `image/png`, `text/css`), lee únicamente los primeros 64 bytes (saltando BOM UTF-8 y espacios) para detectar `#EXTM3U` y cancela la lectura del stream clonado.
3. **`MutationObserver`**: observa nodos `video`, `audio`, `source` y `track` agregados o mutados. Para `<track kind="subtitles|captions">`, envía `AndroidBridge.onSubtitleSource(url, srclang, label)`.
4. **`window.WebSocket` (`Proxy`)**: inspecciona los primeros `4` mensajes binarios (hasta `32 KB`).
   - Si ve sincronización MPEG-TS (`0x47` en posición `0` y `188`), registra `onWebSocketStream` e inicia sondeo cada `1 s` sobre `AndroidBridge.isRelaying(url)` para reenviar chunks Base64 vía `onWebSocketData` si `PageRelay` necesita hacer de puente desde la página.
   - Si detecta cabecera legacy JSMpeg (`"jsmp"`, MPEG-1 sin TS) o supera 32 KB sin `0x47`, avisa `onUnsupportedPlayer("websocket", url)`.

> **Nota de alcance:** `video_sniffer.js` **no** hookea `window.MediaSource`, `SourceBuffer` ni `URL.createObjectURL`; descarta explícitamente URLs `blob:` y `data:`.

### 2.3 Clasificación, prioridades y protección anti-SSRF

- **Valores de `StreamType` (`VideoUrl.kt`)**: exactamente 5: `HLS`, `DASH`, `MP4`, `WEBSOCKET`, `UNKNOWN` (no existe `WEBM` en `StreamType`).
- **Análisis estricto por path**: tanto JS como Kotlin evalúan `pathOf(url)` (ignorando query string y fragmento), rechazando píxeles de tracking (`ping.gif?mu=...mpd`), players HTML (`player-m3u8.html?url=...m3u8`), nombres genéricos (`manifest.json`) y miniaturas (`video.mp4.jpg`). En subtítulos descarta URLs con `thumb`, `sprite`, `preview`, `storyboard`, `seg`, `chunk`, `fragment`.
- **Anti-SSRF en el puente JS (`VideoSnifferClient.isPublicMediaUrl`, `S-2`)**: todo URL reportado desde JS (`onVideoDetected`, `onHlsDetected`, `onMediaSource`, `onSubtitleSource`, `onWebSocketStream`) debe usar esquema `http`/`https`/`ws`/`wss` y **no** apuntar a `localhost`, `*.local`, `*.lan`, IPv4 privadas/reservadas (`10.0.0.0/8`, `127.0.0.0/8`, `0.0.0.0/8`, `169.254.0.0/16`, `172.16.0.0/12`, `192.168.0.0/16`, `100.64.0.0/10`, `>= 224.0.0.0`) ni IPv6 locales (`::1`, `::`, `fe80*`, `fc*`, `fd*`, `::ffff:*`).
- **Priorización y agrupación (`BrowserViewModel.onVideoDetected`)**:
  - Ignora detecciones del sniffer si la página actual ya fue resuelta por `PageVideoResolver`.
  - Filtra extensiones de segmentos/claves/subtítulos (`.ts`, `.m4s`, `.m4a`, `.m4v`, `.aac`, `.key`, `.vtt`, `.webvtt`, `.srt`).
  - Jerarquía: `WEBSOCKET (4) > HLS (3) > MP4 (2) > DASH (1) > UNKNOWN (0)`.
  - Si ya se capturó un `HLS`, ignora otros `.m3u8` durante `HLS_GROUPING_WINDOW_MS = 8_000 ms` para evitar que variantes o pistas de audio pisen al master playlist.
  - Enriquece con `requestHeaders` si llega primero por JS y luego por red; elimina la detección si posteriormente `onAudioOnly` marca la URL como `<audio>`.
  - Acumula hasta `MAX_PAGE_SUBTITLES = 12` subtítulos en memoria por página y prioriza etiquetas `<track>` con idioma.

---

## 3. Bloqueador de anuncios (`core/adblocker/`, `ad_cleaner.js`)

### 3.1 `BlocklistParser` y listas (`assets/blocklists/` + `RemoteBlocklist.kt`)

- **`BlocklistParser.kt`**: lee líneas en streaming (sin regex por línea para procesar ~200 mil dominios rápido). Soporta formato `hosts` (`0.0.0.0 dom.com` / `127.0.0.1 dom.com`) y listas de dominios planos con comentarios `#`. No soporta sintaxis Adblock Plus / EasyList (`||dom^`, `$third-party`, `##`). Descarta IPs puras, `localhost`, `broadcasthost`, `local` y dominios inválidos.
- **Listas locales (`assets/blocklists/`)**:
  - `ad_networks.txt`: **46 reglas** (redes de anuncios, pop-unders, push, native ads, trackers).
  - `custom_blocklist.txt`: plantilla vacía (**0 reglas activas**) para reglas personalizadas locales.
  - *(Nota: la cabecera en comentarios de ambos archivos aún cita `hosts_steven_black.txt`, ya reemplazado por `RemoteBlocklist`.)*
- **Lista remota (`RemoteBlocklist.kt`)**: descarga **HaGeZi Pro** (`https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/pro-onlydomains.txt`) hacia `filesDir/adblock/hagezi-pro.txt`.
  - Se actualiza automáticamente en background al iniciar si la copia supera `MAX_AGE_MS = 7 días`, o manualmente desde Ajustes.
  - Usa descarga atómica a `.tmp` y exige al menos `MIN_DOMAINS = 1_000` dominios válidos antes de reemplazar el archivo activo.

### 3.2 Motor de evaluación y limpieza cosmética

- **`AdBlockEngine.kt`**: almacena `@Volatile blockedHosts: Set<String>` (`HashSet(250_000)`). Al evaluar `isBlocked(host)`, recorre desde el subdominio completo hacia los padres (`a.b.c` → `b.c` → `c`): en cada nivel verifica **primero `blocked` y luego `allowed`**, logrando que una excepción específica (`allowed`) o un subdominio bloqueado más específico gane al padre.
  - **Whitelist base**: 14 dominios genéricos (`jwplatform.com`, `jwpcdn.com`, `akamaized.net`, `cloudfront.net`, `fastly.net`, `google.com`, `googleapis.com`, `gstatic.com`, `recaptcha.net`, `cloudflare.com`, `cdnjs.cloudflare.com`, `challenges.cloudflare.com`, `jsdelivr.net`, `unpkg.com`).
  - **Players conocidos**: `VideoSnifferClient.isKnownPlayer` exime de consultar al bloqueador a los players genéricos (JW Player: `jwplatform.com`, `jwpcdn.com`).
  - **Estado**: `AdBlockEngine.status` publica `domains`, `listUpdatedAt` y `updating` (no mantiene un contador global de bloqueos; el conteo por sesión existe en `RequestLogSheet`).
- **`assets/js/ad_cleaner.js`**: se inyecta en `onPageFinished` solo en el frame principal. Es deliberadamente conservador: inserta `<style id="castly-adblock-style">` usando `textContent` (compatible con Trusted Types) ocultando exclusivamente **11 selectores específicos** de redes publicitarias (`ins.adsbygoogle`, `[id^="google_ads_iframe"]`, `[id^="div-gpt-ad"]`, iframes de `doubleclick.net`, `googlesyndication.com`, `adnxs.com`, `amazon-adsystem.com`, `outbrain.com`, `taboola.com`, `[id^="taboola-"]`, `.OUTBRAIN`).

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
- **Timeouts**: `PlayerJson.client` y `VkResolver.client` usan `connectTimeout = 10s` y `readTimeout = 15s`, con `Dns.SYSTEM`.
- **Traducción de errores (`PageVideoResolver.explain`)**: relanza `CancellationException`; mapea `ResolveException` (video con clave/privado/403/404/DRM/YouTube), errores de red `IOException` y fallos de cambio de estructura del sitio en mensajes en castellano.

---

## 5. Registro diagnóstico (`RequestLog.kt`, `RequestLogSheet.kt`)

- `RequestLog` permanece **apagado por defecto** (`enabled = AppSettings.diagnosticsMode.value`).
- Cuando está activo, registra en un buffer circular `ArrayDeque` de hasta `CAPACITY = 400` entradas (`synchronized`) cada petición vista por el WebView (`PAGE`, `FRAME`, `WORKER`, `SCRIPT`), si fue bloqueada por AdBlock, si fue detectada como video y una nota breve.
- `looksLikeMedia` marca automáticamente filas sospechosas usando `20` pistas en la URL (`m3u8`, `.mpd`, `.mp4`, `.ts`, `.m4s`, `.aac`, `playlist`, `manifest`, `chunk`, `segment`, `/hls`, `/live`, `stream`, `/dash`, `.txt`, `index.`, `master`, `embed`, `player`, `source`).
- `RequestLogSheet` permite filtrar por **"Posibles videos"** (`looksLikeMedia || blocked`) o **"Todo"**, limpiar el log o exportar el listado cronológico inverso al portapapeles (`RequestLog.export`).
