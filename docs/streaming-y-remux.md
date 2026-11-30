# Motor de streaming local, HLS y remux (`core/stream/`)

El paquete `com.personal.castly.core.stream` y su subpaquete `remux/` conforman el servidor multimedia integrado en el teléfono. Su objetivo es convertir fuentes web heterogéneas (HLS TS, HLS fMP4/CMAF, MPEG-DASH `.mpd` sin DRM, DASH dividido estilo YouTube, progresivos MP4 y streams MPEG-TS sobre WebSocket) en un flujo HTTP limpio y compatible con los firmwares DLNA más exigentes.

---

## 1. Arquitectura del servidor local (`MediaStreamServer.kt`)

### 1.1 Por qué sockets crudos y puerto `:46000`

`MediaStreamServer` es un singleton escrito directamente sobre **`java.net.ServerSocket` y `java.net.Socket`** (no utiliza NanoHTTPD ni Ktor), con un parser/serializador HTTP/1.1 mínimo en `ISO-8859-1`. Esta decisión responde a tres requisitos críticos de interoperabilidad DLNA:

1. **Prohibir `Transfer-Encoding: chunked`**: múltiples TVs antiguos (entre ellos los Philips Saphi) fallan o cortan la reproducción si el servidor usa transferencia fragmentada en lugar de `Connection: close` sin `Content-Length`.
2. **Control exacto de cabeceras DLNA**: `transferMode.dlna.org`, `contentFeatures.dlna.org`, `CaptionInfo.sec` y `Content-Range` sin normalizaciones automáticas del framework HTTP.
3. **Resiliencia ante cambios de red**: intenta enlazar `PREFERRED_PORT = 46000` (con `reuseAddress = true`, fallback a puerto efímero `0`). Si `accept()` falla `MAX_ACCEPT_FAILURES = 5` veces seguidas (p. ej., tras rearmarse la interfaz Wi-Fi), espera `ACCEPT_RETRY_MS = 200 ms` entre intentos y ejecuta `reopen()` sobre el mismo puerto cuando es posible para no invalidar la URL ya enviada al TV.

La IP local expuesta (`localIpAddress()`) consulta primero `LanNetwork.status().ipv4` y, como respaldo, recorre `NetworkInterface.getNetworkInterfaces()` priorizando `wlan*` y descartando `rmnet*` y `tun*`.

### 1.2 Endpoints exactos y formato de URL

Las URLs generadas (`urlFor(session)`) tienen siempre la forma `http://<localIp>:<port>/<sessionId>/<archivo>`, **sin parámetros de consulta ni carácter `&`** (los Philips 43PFG5102 se cuelgan si la URL contiene `&`). Cada sesión y cada seek HLS genera un nuevo `sessionId` (UUIDv4 de 128 bits sin guiones) para evitar que el TV reproduzca caché antigua.

| Ruta | `MediaStreamServer.Kind` | Contenido servido |
|---|---|---|
| `/<id>/stream.ts` | `HLS_TS` | HLS (TS concatenado o fMP4/audio separado/split) y MPEG-DASH `.mpd` sin DRM remuxeados como flujo MPEG-TS continuo |
| `/<id>/stream.mp4` | `HLS_FMP4` | HLS fMP4 servido como MP4 fragmentado continuo cuando el códec (AV1/VP9) no entra en TS |
| `/<id>/video.mp4` | `PROGRESSIVE` | Proxy HTTP transparente hacia MP4/progresivo con soporte completo de `Range` |
| `/<id>/local.<ext>` | `LOCAL_FILE` | Archivo de video del teléfono (`content://`/`file://` vía SAF) servido con `Range` |
| `/<id>/live.ts` | `WEBSOCKET_TS` | Flujo MPEG-TS en vivo procedente de WebSocket directo o `PageRelay` |
| `/<id>/screen.ts` | `SCREEN_MIRROR` | Transmisión en vivo de la pantalla del teléfono (H.264 + AAC opcional en MPEG-TS desde `ScreenMirrorHub`) |
| `/<id>/sub.srt` | Cualquier `Kind` con subtítulos | Subtítulos WebVTT/SRT convertidos a SRT UTF-8 y desplazados por `startOffsetSec` |

`sessionIdOf(path)` recorta cualquier `?query` y exige exactamente dos segmentos no vacíos (`/<id>/<archivo>`). Si el `id` no coincide con la sesión activa única en `sessions`, responde `404 Not Found` (`Content-Length: 0`).

### 1.3 Seguridad de red y protección anti-DoS

- **Filtro de cliente (`allowedClient`)**: `@Volatile var allowedClient: String? = null` guarda la IP del TV seleccionado (`isAllowed` normaliza `/` y prefijos IPv4-mapped `::ffff:`), y se limpia en `stop()` y `releaseCast()`.
  - Siempre permite direcciones de loopback (`127.0.0.1`, `::1`, `0:0:0:0:0:0:0:1`) y las IPs propias del teléfono (`NetworkInterface.getByInetAddress`).
  - Para cualquier cliente remoto, exige coincidencia exacta con `allowedClient`. Si aún no hay TV asignado (`null`), rechaza y cierra toda conexión externa sin responder HTTP.
- **Estado de arranque (`start`)**: verifica `serverSocket?.takeIf { !it.isClosed }` para evitar devolver el puerto de un socket ya cerrado.
- **Precarga cancelable (`warmUp`)**: `cancelWarmUp` detiene las descargas de precarga pendientes al registrar una nueva sesión, cancelar streams activos o detener el servidor.
- **Pool acotado**: `ThreadPoolExecutor(0, MAX_THREADS = 48, 60s, SynchronousQueue())`; ante saturación captura `RejectedExecutionException` y cierra el socket inmediatamente.
- **Límites de parseo**: máximo `MAX_HEADERS = 100` cabeceras por petición, máximo `8192` caracteres por línea, `REQUEST_TIMEOUT_MS = 15_000 ms` solo mientras lee la cabecera HTTP (luego pasa a `soTimeout = 0` para tolerar pausas largas del TV) y `tcpNoDelay = true`.

### 1.4 Cabeceras DLNA, manejo de `Range` y respuestas

Constantes de `MediaStreamServer.DlnaHeaders`:
- `SERVER = "Linux/4.4 UPnP/1.0 DLNADOC/1.50 Castly/1.5"`
- `TS_MIME = "video/mpeg"` (actualizable por sesión según el MIME que aceptó el TV en `DlnaController`)
- `STREAM_FEATURES = "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"`
- `SEEKABLE_FEATURES = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"`

| Endpoint | `HEAD` | `GET` normal | `GET` con `Range` |
|---|---|---|---|
| **HLS (`serveHls`)** | `200 OK` sin body | `200 OK`, sin `Content-Length` ni `chunked`, `STREAM_FEATURES`, `Cache-Control: no-cache`, `CaptionInfo.sec` | Si `isTs` y `fromByte > 0`: **`206 Partial Content`** con `Content-Range: bytes <from>-<from + 10^12 - 1>/*` (`OPEN_ENDED_LENGTH`) para reconexiones (ej. Kodi) vía `ResumeIndex`. |
| **WebSocket (`serveWebSocket`)** | `200 OK` sin abrir socket upstream | Abre WebSocket/relay; `200 OK`, mismas cabeceras base de TS | Si `fromByte > 0`: `206 Partial Content` con `OPEN_ENDED_LENGTH` entregando desde el vivo actual. |
| **Progresivo (`serveProgressive`)** | Consulta upstream con `GET Range: bytes=0-0` (evita 403/405 de CDNs a `HEAD`) y deduce `Content-Length` | Proxy directo (`COPY_BUFFER = 64 KiB`), `Accept-Ranges: bytes`, `SEEKABLE_FEATURES`, `CaptionInfo.sec`; `502` si upstream falla | Reenvía `Range` al origen; devuelve `206 Partial Content` con `Content-Range` si el origen responde `206`. |
| **Archivo local (`serveLocalFile`)** | `200 OK`, `Content-Length`, `Accept-Ranges: bytes`, `SEEKABLE_FEATURES`, MIME deducido de `LocalMediaReader` | Stream directo vía `LocalMediaSource.open(0)` (`COPY_BUFFER = 64 KiB`), `CaptionInfo.sec` | Parsea `parseHttpByteRange`: responde `206 Partial Content` con `Content-Range` acotado por `maxBytes`, o **`416 Range Not Satisfiable`** con `Content-Range: bytes */<size>` si el rango es inválido. |
| **Subtítulos (`serveSubtitles`)** | `200 OK`, `Content-Type: text/srt; charset=utf-8`, `Content-Length` exacto | `200 OK` con cuerpo SRT completo, `transferMode.dlna.org: Interactive` | — |

### 1.5 Ciclo de vida de conexiones y detección de corte del teléfono

- `activeStreams: ConcurrentHashMap<Socket, AtomicBoolean>` rastrea las conexiones activas y `closedByApp` distingue cancelaciones provocadas por `cancelActiveStreams()` (cierra sockets físicamente para destrabar hilos bloqueados en `out.write()` si el TV estaba en pausa).
- En Android (`java.vm.name` contiene `Dalvik`), si `out.write()` lanza `IOException` con `ECONNABORTED` o `"Software caused connection abort"` sin estar en `closedByApp`, registra `PHONE_NETWORK_DROP` e invoca `onPhoneNetworkDrop` para que `CastManager` active `NetworkDropRecovery`.

---

## 2. Cliente upstream y streaming por WebSocket

### 2.1 `UpstreamClient` (`UpstreamClient.kt`)

- Comparte un único `OkHttpClient` (`SHARED`) para reutilizar el pool de conexiones y hilos: `connectTimeout = 10s`, `readTimeout = 20s`, `followRedirects = true`, `followSslRedirects = true`. Expone además `internal companion object` (`sharedOkHttpClient()` y `droppedRequestHeaders`) para que el preview inline (`InlineVideoPreview`) y `VideoThumbnailFetcher` compartan exactamente el mismo pool.
- **Timeouts adaptados**: las descargas de playlists/segmentos pasan `timeoutMs` vía `.newBuilder().callTimeout(...)` (compartiendo el mismo pool); los flujos progresivos largos usan `timeoutMs = null`; el cliente WebSocket fija `readTimeout = 0` (el timeout lo controla `ByteQueueStream`).
- **Cabeceras y cookies**: elimina cabeceras hop-by-hop (`DROPPED_HEADERS`: `host`, `range`, `connection`, `content-length`, `accept-encoding`, `transfer-encoding`, `upgrade`, `cookie`, `if-range`, `if-none-match`, `if-modified-since` y cualquier `sec-websocket*`) para dejar que OkHttp negocie compresión gzip automáticamente y no choque con redirecciones. Combina la cabecera `Cookie` explícita (si la hubiera) con las cookies actuales de `CookieManager` (convirtiendo `ws://`/`wss://` en `http://`/`https://`).
- **Lectura acotada (`readCapped`)**: `fetchText()` retorna `Text(body, finalUrl)` (URL tras redirecciones 302) con tope `MAX_TEXT_BYTES = 4 MiB`; `fetchBytes()` soporta rangos `LongRange` con tope `MAX_SEGMENT_BYTES = 64 MiB`.

### 2.2 `WebSocketSource`, `PageRelay` y `ByteQueueStream` (`WebSocketSource.kt`)

Pensado para reproductores tipo JSMpeg que reciben MPEG-TS binario por WebSocket:

1. **Conexión directa (`WebSocketSource.open`)**: intenta abrir el WebSocket desde `UpstreamClient` usando los encabezados/cookies capturados. Espera hasta `WEBSOCKET_DIRECT_WAIT_MS = 6_000 ms` por el primer paquete válido.
2. **Fallback por el navegador (`PageRelay.open`)**: si el servidor rechaza la conexión directa (p. ej. token de sesión de un solo uso ligado al socket de la página), cierra el directo y activa `PageRelay` con la URL deseada (`wanted`). El hook `window.WebSocket` en `video_sniffer.js` detecta `AndroidBridge.isRelaying(url)` y reenvía cada frame binario en Base64 a `PageRelay.push(...)`. Espera hasta `WEBSOCKET_RELAY_WAIT_MS = 10_000 ms` y notifica `onPageRelay` para avisar al usuario que mantenga abierta la página.
- `ByteQueueStream`:
  - Cola acotada `LinkedBlockingQueue<ByteArray>(MAX_CHUNKS = 2048)`: si se llena en vivo, descarta el chunk más antiguo para no acumular latencia; `fail()` vacía un espacio si hace falta para asegurar que `END` entre siempre, y `close()` encola `END` y baja `firstData` para despertar al instante hilos bloqueados en `read()` o `awaitData()`.
  - `alignToTs()` descarta mensajes menores a `188` B y bytes iniciales hasta el primer `0x47` seguido de otro `0x47` a +188 bytes (o completando un paquete exacto de 188 B, sin aceptar un `0x47` aislado cerca del final).
  - Si transcurren `READ_TIMEOUT_MS = 20_000 ms` sin datos tras iniciar, falla con `IOException`.

---

## 3. Parsing y streaming HLS / DASH (`HlsPlaylist.kt`, `DashManifest.kt`, `HlsStreamer.kt`, `StreamChoice.kt`)

### 3.1 Parsing HLS (`HlsPlaylist.kt`, lógica pura)

- **Master playlist (`#EXT-X-STREAM-INF`)**:
  - Parsea `BANDWIDTH`, `RESOLUTION` (`height`), `CODECS`, `AUDIO` y `SUBTITLES`.
  - Parsea `#EXT-X-MEDIA` (`TYPE`, `GROUP-ID`, `NAME`, `LANGUAGE`, `DEFAULT`, `URI`) resolviendo rutas relativas y escapando espacios.
  - **Preferencia de idioma (`HlsRendition.preference`)**: `3` = español latino (`latin` o `es-419`/`es-mx`/`es-ar`/`es-la`/`es-us`), `2` = español genérico (`es*`/`spa*`/`españ`/`castellano`), `1` = `DEFAULT=YES`, `0` = resto.
  - Asocia `audioUrl` solo a renditions `TYPE=AUDIO` que tengan `URI`; si el grupo no tiene `URI`, se asume audio muxeado en el segmento de video.
- **Media playlist (`parseMedia`)**:
  - Soporta `#EXT-X-TARGETDURATION` (default `6.0`), `#EXT-X-MEDIA-SEQUENCE`, `#EXT-X-ENDLIST` (`isLive = !endList`), `#EXT-X-DISCONTINUITY` (distinguiéndolo de `#EXT-X-DISCONTINUITY-SEQUENCE`), `#EXT-X-MAP` por segmento (`HlsSegment.initMap: HlsInitMap?`, conservando el inicial en `initSegmentUrl`/`initByteRange` y propagando `isFragmentedMp4`), `#EXT-X-KEY` (`METHOD`, `URI`, `IV`) y `#EXTINF` / `#EXT-X-BYTERANGE` (llevando `lastRangeEnd` secuencial cuando se omite `@offset`).
- **Encriptación**:
  - **`AES-128`**: soportado (`AES/CBC/PKCS5Padding`), con `IV` explícito o calculado por secuencia (`HlsPlaylist.sequenceIv`), cacheando claves por URI con `ConcurrentHashMap.computeIfAbsent`.
  - **`SAMPLE-AES` u otro DRM**: rechazado inmediatamente al preparar (`checkSupported`) con error legible.

### 3.2 Selección de calidad y opciones (`StreamChoice.kt`, `HlsPlaylist`)

- **`MediaStreamServer.isHlsPlaylist(url, headers)`**: realiza `GET Range: bytes=0-1023` (`PROBE_TIMEOUT_MS = 15_000 ms`) y detecta HLS por `Content-Type` (`mpegurl`) o por `#EXTM3U` en los primeros 64 bytes (saltando BOM UTF-8).
- **Filtro de variantes (`castableVariants` + `pickVariant`)**:
  1. Excluye códecs incompatibles con Smart TVs: `UNCASTABLE_CODECS = ["av01", "vp09", "vp9", "vp8", "dvh1", "dvhe", "opus"]` (con fallback a todas si no hay alternativa).
  2. Prefiere H.264 (`avc` o codecs nulos) sobre HEVC para compatibilidad con televisores anteriores a 2016.
  3. Filtra por `(height ?: 0) <= maxHeight` (`DEFAULT_MAX_HEIGHT = 1080`) y elige el mayor `bandwidth`.
- **`StreamOptions`**: expone `heights` (en `1..1080`, orden descendente), `audios` (deduplicados por `key`) y `hasSpanishSubtitles`, además de `lowerThan(height)` para el escalón inferior de `StallDetector`.
- **`prepareSplit(SplitStreams, headers)`**: pensado para streams fMP4 divididos (YouTube), descarga `indexRange` de video y audio, extrae los segmentos mediante `Sidx.parse()` y construye media playlists VOD sintéticos con byte-ranges para remuxearlos con `Remuxer`.

### 3.3 Flujo continuo, prefetch, live y seek (`HlsStreamer.kt`)

| Parámetro / Componente | Valor / Comportamiento |
|---|---|
| `PARALLEL_DOWNLOADS` / `PREFETCH_SEGMENTS` | `3` descargas simultáneas por conexión sobre un pool compartido (`downloadPool` de `6` hilos daemon con expiración de inactivos) + cola `ArrayBlockingQueue(2)` hacia el consumidor (cancelando futuros en `finally`) |
| `SegmentCache` | Caché LRU singleflight (`CompletableFuture`) acotada tanto en cantidad (`10` entradas: `6` video + `4` audio) como en memoria (`SEGMENT_CACHE_MAX_BYTES = 28 MiB`) para no disparar RAM en streams 1080p |
| `warmUp()` | Precarga en background los primeros 3 segmentos de video y 2 de audio antes de que el TV conecte; retorna un cancelador invocado al registrar otra sesión o detener el servidor |
| Timeout por segmento | `(targetDurationSec * 2000).coerceIn(10_000, 30_000)` ms |
| Reintentos de segmento | `3` intentos en VOD / `2` en vivo (backoff `400 ms * attempt`); `5` segmentos perdidos seguidos en VOD abortan el stream (`sourceEnded`) |
| `stripToTsSync()` | Busca 3 bytes `0x47` separados 188 B en los primeros 64 KiB para limpiar cabeceras falsas (PNG/JPG/GIF) inyectadas por algunos CDNs |
| Keepalive TS | Si la cola vence `500 ms` y pasaron `KEEPALIVE_AFTER_MS = 2000 ms` desde el último envío, inyecta un `NULL_PACKET` (`PID 0x1FFF`) de 188 B |
| Escritura por bloques | `WRITE_SLICE = 64 KiB` para registrar bytes parciales en `StreamStats` |
| Ventana deslizante (Live) | Empieza `LIVE_START_OFFSET = 3` segmentos detrás del final; recarga contra `mediaPlaylistUrl` original cada `max(1000, targetDuration * 500) ms` con hasta `6` reintentos cada `2 s`; detecta reinicio de `MEDIA-SEQUENCE` y finaliza tras `10` recargas sin segmentos nuevos |
| **Seek VOD (`seekHls`)** | Localiza el segmento para `targetSec` (`segmentAt`), crea una nueva `Session` con nuevo `id` y `startOffsetSec`, conserva `segmentCache`/`stats`/`subtitles`, reinicia `warmUp()` y entrega la nueva URL al TV |
| **Reconexión `Range: bytes=N-` (`ResumeIndex`)** | En VOD TS (`ConcurrentSkipListMap`), ubica el segmento exacto y bytes a saltar dentro de él (`skip`); si `fromByte` cae sobre relleno de keepalive, arranca en `sequence + 1` con `skip = 0` |

### 3.4 Soporte MPEG-DASH sin DRM (`DashManifest.kt`, `HlsStreamer.prepareDash`)

- **Parser XML seguro en JVM (`DashManifest.parse`)**: bloquea declaraciones `<!DOCTYPE`/`<!ENTITY` (`DOCTYPE_OR_ENTITY_REGEX`) y desactiva DTD/entidades externas en `DocumentBuilderFactory` (`FEATURE_SECURE_PROCESSING`, `disallow-doctype-decl`, `external-general-entities`, `external-parameter-entities`, `load-external-dtd`) antes de construir el DOM `<MPD>`. Expone `looksLikeDash()`, `parseIsoDuration()`, `parseIsoInstantEpochSec()`, `expandTemplate()` (soporta `$$` y formatos `%0Nd` en una pasada), `options()` y `selectAndBuild()`.
- **Modos de direccionamiento soportados**:
  - `SegmentTemplate` + `SegmentTimeline` (soporta `t`, `d`, repeticiones `r >= 0` y `r = -1`, y usa `curT` como `sequence` en vivos `dynamic` con `$Time$` y sin `$Number$`).
  - `SegmentTemplate` de duración fija en VOD y en vivo (`type="dynamic"` calculando el borde en vivo con `availabilityStartTime` + `presentationTimeOffset` sobre una ventana de `LIVE_WINDOW_SEGMENTS = 8`).
  - `SegmentList` (`Initialization` + `SegmentURL` con `media`/`mediaRange`).
  - `SegmentBase` + `BaseURL`: descarga `indexRange` (o los primeros `DEFAULT_SIDX_PROBE_BYTES = 65_536` B) vía `Sidx.parse()` y construye `HlsInitMap` por rango.
  - Soporta `<BaseURL>` en cascada (MPD → Period → AdaptationSet → Representation) y múltiples `<Period>` VOD propagando `discontinuity = true` e `HlsInitMap` por segmento.
- **Pistas, códecs y subtítulos**:
  - **Video**: descarta pistas `UNCASTABLE_CODECS` (`av01`, `vp09`, `vp9`, `vp8`, `dvh1`, `dvhe`, `stpp`) si hay alternativa y prioriza `avc` por encima de HEVC, filtrando por `maxHeight` (`<= 1080p` por defecto).
  - **Multi-audio (`AudioOption`)**: descarta `opus`/`vorbis`/`flac` si existen pistas `mp4a`/`ac-3`/`ec-3`/`mp3`, deduplica por idioma/etiqueta quedando el mayor `bandwidth` y prioriza Latino (`3`) > Español (`2`) > `Role="main"` (`1`) > resto (`0`); se reproduce por `AudioFeed` y admite cambio de pista desde UI.
  - **Subtítulos**: extrae URLs directas WebVTT/SRT declaradas como `AdaptationSet`/`Representation` de texto (`contentType="text"`, `text/vtt`, `application/x-subrip`, `wvtt`).
  - **Rechazo explícito de DRM**: detecta `<ContentProtection>` en `AdaptationSet` y `Representation` ignorando únicamente `value="clear"`; permite reproducir si coexiste al menos una pista clara y falla con error no reintentable (`"DRM"`) cuando todas las pistas de video o audio están cifradas.
- **Integración en servidor (`MediaStreamServer` / `HlsStreamer`)**: `MediaStreamServer.isDashManifest()` inspecciona `dash+xml` o los primeros 1024 bytes (`looksLikeDash`); `MediaStreamServer.prepareDash()` y `HlsStreamer.prepareDash()` reutilizan `AudioFeed` + `Remuxer` + `TsMuxer` + `TsContinuity`, con recarga periódica (`reloadPlaylist` en `Prepared` y `AudioTrack`) para manifiestos `dynamic`.

- **`LocalMediaReader.kt` (`LocalMediaSource`)**: lee de forma buscable archivos `content://` (vía `ParcelFileDescriptor` + `FileInputStream.channel.position` y cierre conjunto) y `file://`, resuelve tamaño/nombre (`OpenableColumns`), negocia MIME propio (`video/mp4`, `video/x-matroska`, `video/webm`, `video/mp2t`, `video/quicktime`, `video/x-msvideo`) y expone lectura acotada `readTextBounded()` para `.srt`/`.vtt` y listas `.m3u`.

### 3.5 Parser de listas IPTV (`M3uPlaylist.kt`)

- Parser JVM puro para listas `#EXTM3U` aportadas por el usuario (URL o archivo local SAF, sin listas precargadas).
- Distingue un playlist HLS simple (`#EXT-X-TARGETDURATION`, `#EXT-X-STREAM-INF`, `#EXT-X-MEDIA-SEQUENCE` → `IsSingleHlsStream`) de una lista de canales IPTV.
- Soporta `#EXTINF` con atributos entre comillas (`tvg-name`, `group-title`, `tvg-logo`, `http-user-agent`, `http-referrer`), `#EXTGRP:`, `#EXTVLCOPT:`, sufijos estilo Kodi (`url|User-Agent=...&Referer=...`) y resolución de rutas relativas contra `baseUrl`.
- Aplica filtro anti-SSRF (`isPublicHttpUrl` → esquema `http`/`https` + `VideoSnifferClient.isPublicMediaUrl`), deduplica por URL y limita a `MAX_CHANNELS = 5_000`. Cada `IptvChannel.toVideoUrl()` conserva `User-Agent`/`Referer` y deja `StreamType.UNKNOWN` cuando no hay extensión conocida para que `CastStreamPreparer` sondee HLS/DASH/progresivo.

### 3.6 Miniaturas 16:9 y preview inline con Media3 (`VideoThumbnailFetcher.kt`, `InlineVideoPreview.kt`)

- **`VideoThumbnailFetcher`** (`core/stream/`): extrae miniaturas 16:9 (`320×180`) y duración de forma perezosa y acotada para `DetectedVideosSheet` y `CastDeviceSheet`:
  - Caché LRU en memoria de **24** entradas (`peek()` instantáneo sin reciclar bitmaps aún dibujados en Compose), `Semaphore(2)`, timeout total `withTimeoutOrNull(3_500L)` y tope de descarga `2_500_000L` bytes por muestra.
  - **Por tipo de stream**: `WEBSOCKET` retorna `isLive = true`; `DASH` delega la reproducción al preview inline sin usar `MediaMetadataRetriever`; archivos locales (`content://`/`file://`) y MP4 progresivos remotos consultan duración y fotograma escalado (con ruta de compatibilidad para API 26 y liberación garantizada en `finally`); playlists **HLS** no cifrados eligen una variante liviana `240p..480p` con menor `bandwidth` (`pickPreviewVariant`), descargan `#EXT-X-MAP` + primer segmento en `cacheDir/thumbs_tmp` (siempre borrado en `finally`, con barrido de huérfanos `cleanupOrphanTempFiles` al arrancar en `CastlyApp`) y toman la duración acumulada de la lista (`EXT-X-ENDLIST`).
- **`InlineVideoPreview`** (`ui/browser/`): reproduce el stream seleccionado con **Media3 `1.5.1` (`ExoPlayer` + `OkHttpDataSource`)** sobre `UpstreamClient.sharedOkHttpClient()`, reutilizando cookies de `CookieManager` y encabezados filtrados de `CastManager.upstreamHeadersForPreview(video)` (y `MergingMediaSource` cuando `video.split != null`). Arranca silenciado (`volume = 0f`), añade botón `+15s`, barra de progreso VOD, reloj tabular, pausa en `ON_PAUSE` del ciclo de vida y liberación inmediata antes de enviar el stream al TV (`WEBSOCKET` muestra un placeholder informativo sin instanciar reproductor).

---

## 4. Motor de remux (`core/stream/remux/`) y continuidad (`TsContinuity.kt`)

```mermaid
flowchart LR
    IN_FMP4["Segmento fMP4 / CMAF (moov + moof/mdat)"] --> FDEMUX["Fmp4Demuxer"]
    IN_TS["Segmento MPEG-TS"] --> TDEMUX["TsDemuxer"]
    IN_PACK["Packed Audio (ID3 PRIV + ADTS)"] --> PDEMUX["PackedAudio"]
    AUD["AudioFeed paralelo (fMP4 / TS / Packed)"] --> REMUX

    FDEMUX --> REMUX["Remuxer (estabiliza tracks, alinea lineas de tiempo, ordena por DTS)"]
    TDEMUX --> REMUX
    PDEMUX --> REMUX

    REMUX --> MUX["TsMuxer (PAT, PMT + CRC-32, PES, PCR_LEAD = 0.7 s)"]
    PASS["Passthrough MPEG-TS (sin audio aparte)"] --> CONT["TsContinuity (CC 0..15 por PID + PTS/DTS/PCR 33-bit)"]
    MUX --> CONT
    CONT --> OUT["Salida MPEG-TS continua al TV"]
```

### 4.1 Tipos elementales y contenedores de entrada

- **`EsTypes.kt`**: trabaja internamente en **ticks de 90 kHz** sin recortar a 33 bits hasta escribir en TS. Mapea video H.264 (`0x1B`) / HEVC (`0x24`) a `streamId = 0xE0`, audio AAC (`0x0F`, `0x11`) / MP3 (`0x03`) / MP2 (`0x04`) a `0xC0`, y AC-3 (`0x81`) / E-AC-3 (`0x87`) / DVB `0x06` a `0xBD`. `Nal` inserta AUD (`00 00 00 01 09 F0` H.264, `00 00 00 01 46 01 50` HEVC) e inyecta SPS/PPS/VPS en keyframes.
- **`Fmp4Demuxer.kt`**: parsea ISO BMFF (`moov`, `mvex/trex`, `trak/tkhd`, `mdia/mdhd`, `edts/elst`, `stsd` + `moof`/`mdat` con `tfhd`, `tfdt` y `trun` v0/v1).
  - Soporta video `avc1`/`avc3` (`avcC`), `hvc1`/`hev1` (`hvcC`), audio `mp4a` (`esds` → emite cabecera ADTS de 7 bytes; emite HE-AAC v1/v2 `5`/`29` como perfil AAC-LC `2`), MP3, `ac-3` y `ec-3`.
  - Lanza `UnsupportedMediaException` con `"DRM"` ante `encv`/`enca` o para códecs no-TS (`av01`, `vp09`, `Opus`), haciendo que `HlsStreamer` rechace DRM o caiga a `Kind.HLS_FMP4` en códecs incompatibles con TS.
  - Aplica `BASE_OFFSET = 900_000` ticks (10 s) + `editShift` de `elst` para evitar timestamps negativos, convirtiendo escalas temporales con `scaleTo90k()` mediante división/resto sin desborde de `Long`.
- **`Sidx.kt`**: parsea cajas `sidx` v0/v1 para dividir MP4 DASH (`SplitStreams`) en rangos de bytes con duración exacta.
- **`TsDemuxer.kt`**: demuxa segmentos TS (PAT PID `0x0000`, PMT, video MPEG-1/2/4/H.264/HEVC, audio MPEG/AAC/AC-3/E-AC-3) ignorando pistas no AV (ID3, teletexto, SCTE-35).
- **`PackedAudio.kt`** (RFC 8216 §3.4): extrae timestamp de 64 bits (enmascarado a 33 bits) del frame `PRIV` `"com.apple.streaming.transportStreamTimestamp"` en ID3v2.3/2.4 y divide frames AAC ADTS usando tabla de 13 frecuencias de muestreo.

### 4.2 Muxer, audio separado y continuidad TS

- **`TsMuxer.kt`**:
  - Emite **PAT** (`PID 0x0000`) y **PMT** (`PID 0x1000`, `CRC-32` MPEG-2, con `version_number` configurable de 5 bits) al inicio de cada segmento; asigna PIDs elementales `0x100`, `0x101`, ... y fija `pcrPid` en la primera pista de video.
  - Serializa encabezado PES y datos elementales directo hacia un búfer reutilizable de paquete TS de 188 bytes (sin asignar un array PES intermedio por cuadro) y expone `writePatPmt(out)` + `writeSample(...)` (incluyendo overload con `length` explícito) para transmisión en vivo de baja latencia reutilizando arreglos entre cuadros.
  - Escribe el reloj `PCR` en el primer paquete del `pcrPid` con `PCR_LEAD = 63_000` ticks (**0,7 s por detrás del DTS**) para evitar subdesbordamiento del buffer del decodificador en el TV.
- **`ScreenMirrorMuxer.kt` y `ScreenMirrorHub.kt`** (`core/stream/`):
  - `ScreenMirrorMuxer(withAudio)` empaqueta H.264 Annex-B (y audio AAC crudo con cabecera ADTS de 7 bytes escrita sobre búfer reutilizable vía `writeAdtsHeader`) sobre `TsMuxer` (`writePatPmt` + `writeSample` con `length`), descartando frames P previos al primer IDR, cacheando SPS/PPS e insertando AUD + SPS/PPS al inicio de cada IDR, reutilizando arreglos internos entre cuadros, reiniciando solo la cabecera de video tras rotaciones vía `onVideoReset()` (manteniendo audio y timestamps monótonos) y escalando dimensiones pares múltiplos de 16 mediante `orientedSize` + `computeTargetSize`.
  - `ScreenMirrorHub` distribuye paquetes TS hacia conexiones del TV en `/<id>/screen.ts` (`Kind.SCREEN_MIRROR`): almacena el último keyframe para arranque rápido en reconexiones, solicita sync frame (`onRequestKeyframe`) si algún cliente se atrasa y emite paquetes TS nulos (`0x1FFF`) cada `1,5 s` cuando la pantalla permanece estática.
- **`Remuxer.kt` & `AudioFeed`**:
  - Soporta cambios de `#EXT-X-MAP` entre discontinuidades cargando y cacheando `Fmp4Demuxer` por cada `HlsInitMap`, tanto en video como en `AudioFeed`.
  - `AudioFeed` descarga segmentos de audio aparte en paralelo (`PARALLEL = 2`, recarga en vivo con hasta `4` esperas) y autodetecta su formato (fMP4 → TS → `PackedAudio`).
  - Descarta la pista de audio interna del segmento de video cuando existe `AudioFeed`. Resetea desfasaje al cruzar discontinuidades y, en VOD con contenedores mixtos (video fMP4 + audio TS o viceversa), alinea el audio respecto al instante real de inicio del segmento en el playlist aunque el desfasaje inicial sea `< 10 s`; en el resto aplica corrección si `|videoStart - audioFirstDts| > 10 s`. Ante errores fatales del feed de audio, degrada a solo-video (`audioMissing = true`) sin cortar el video.
  - `stabilize()` reutiliza las instancias `EsTrack` y PIDs entre segmentos mientras no cambie el formato; cuando cambia, crea un `TsMuxer` nuevo incrementando `pmtVersion` (`0..31`).
- **`TsContinuity.kt`**:
  - Se aplica *in-place* sobre toda salida `HLS_TS` por cada conexión HTTP (y si un segmento passthrough viene de `SegmentCache`, trabaja sobre `data.copyOf()` para no mutar el array compartido).
  - Renumera `continuity_counter` (`0..15`) por PID (excepto `NULL_PID = 0x1FFF`), incrementando solo cuando hay payload.
  - Mide el fin real de lo ya enviado (`end = max(lastTime + lastDelta)`) con comparación circular de 33 bits y evalúa los primeros 8 PES del segmento entrante respetando límites por paquete: si hay `EXT-X-DISCONTINUITY`, reinicio de secuencia, salto tras caída de segmento o salto fuera de `[-1 s, +3 s]`, recalcula el desplazamiento `offset = (end + 10 ms - first) and WRAP` y reescribe todos los `PCR`, `PTS` y `DTS`.

---

## 5. Subtítulos (`Subtitles.kt`) y métricas (`StreamStats.kt`)

### 5.1 `Subtitles` (`Subtitles.kt`, `LocalMediaReader.kt`, `StreamChoice.kt`)

- Decodifica bytes recibidos mediante `Subtitles.decodeBytes`: detecta BOM **UTF-8**, **UTF-16LE** y **UTF-16BE**, intenta decodificación estricta UTF-8 (`CodingErrorAction.REPORT`) y hace fallback automático a **Windows-1252** cuando un `.srt` en español llega sin UTF-8.
- Acepta archivos únicos **WebVTT** o **SRT**, playlists **HLS VOD de WebVTT** (rechaza playlists en vivo o de más de `MAX_SUBTITLE_SEGMENTS = 600` segmentos; descarga con `6` hilos usando tope total `SUBTITLES_TOTAL_TIMEOUT_MS = 10_000 ms`, `5_000 ms` por segmento, cancelación cooperativa desde `CastManager` y tolerancia ante segmentos sueltos fallidos) y archivos locales `.srt`/`.vtt` cargados por SAF (`LocalMediaReader.readSubtitleCues`, tope `MAX_LOCAL_SUBTITLE_BYTES = 4 MiB`, excluidos de selección automática cuando la URL es `content://` sin elección explícita).
- Omite bloques WebVTT `NOTE`, `STYLE` y `REGION`; normaliza CRLF/milisegundos (`1..3` dígitos → `padEnd(3, '0')`), convierte `<br/>` en saltos de línea, limpia etiquetas HTML case-insensitive (`<c>`, `<v>`, `<i>`, `<b>`, `<u>`, `<ruby>`, `<rt>`, `<lang>`, `<font>`, timestamps inline) y decodifica entidades (`&amp;`, `&lt;`, `&gt;`, `&nbsp;`, `&quot;`, `&apos;`, `&#39;`).
- **Selector multi-idioma y desfase en vivo**: `StreamOptions.subtitles` (`SubtitleOption`) unifica pistas detectadas en la página y renditions del master HLS/DASH con etiqueta legible (`readableLanguageLabel`), seleccionables desde `CastDeviceSheet` y `RemoteControlSheet` (o mediante `"+ .srt/.vtt"`). `Track.shiftMs` permite adelantar o atrasar subtítulos en vivo (`±30_000 ms` en pasos de `±0,5 s` / `±1 s`, formateado con `formatOffset()`), y `Track.toSrt(offsetMs)` aplica `startMs + shiftMs - offsetMs` ajustando además al inicio de seek HLS (`startOffsetSec * 1000`).

### 5.2 `StreamStats` (`StreamStats.kt`)

Registra métricas compartidas entre todos los seeks/reconexiones de una misma sesión de cast para alimentar `CastReport`:

- **Por conexión HTTP del TV** (hasta `MAX_CONNECTIONS = 30`, conservando `totalConnections`): `number`, `atMs`, `method`, `range`, `userAgent`, `durationMs`, `bytes`, `firstByteMs`, `waitingSourceMs` (demora del upstream/cola), `sendingMs` (demora en `out.write()` al TV), `firstMegabyteSendingMs` (velocidad Wi-Fi real del primer MiB antes de que el TV estrangule lecturas) y motivo de cierre (`end`).
- **Globales del origen**: `segmentsLoaded`, `segmentsDropped`, `segmentBytesLoaded`, `slowestSegmentMs`, `firstSegmentMs`, `sourceKbps` (velocidad agregada de descarga en kbps), `sourceErrors` (tope `12`, conservando `totalSourceErrors`), `lastLoss` y `sourceEnded`.
