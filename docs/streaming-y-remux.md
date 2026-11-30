# Motor de streaming local, HLS y remux (`core/stream/`)

El paquete `com.personal.castly.core.stream` y su subpaquete `remux/` conforman el servidor multimedia integrado en el teléfono. Su objetivo es convertir fuentes web heterogéneas (HLS TS, HLS fMP4/CMAF, DASH dividido estilo YouTube, progresivos MP4 y streams MPEG-TS sobre WebSocket) en un flujo HTTP limpio y compatible con los firmwares DLNA más exigentes.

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
| `/<id>/stream.ts` | `HLS_TS` | HLS (TS concatenado o fMP4/audio separado/split remuxeado) como flujo MPEG-TS continuo |
| `/<id>/stream.mp4` | `HLS_FMP4` | HLS fMP4 servido como MP4 fragmentado continuo cuando el códec (AV1/VP9) no entra en TS |
| `/<id>/video.mp4` | `PROGRESSIVE` | Proxy HTTP transparente hacia MP4/progresivo con soporte completo de `Range` |
| `/<id>/live.ts` | `WEBSOCKET_TS` | Flujo MPEG-TS en vivo procedente de WebSocket directo o `PageRelay` |
| `/<id>/sub.srt` | Cualquier `Kind` con subtítulos | Subtítulos WebVTT/SRT convertidos a SRT UTF-8 y desplazados por `startOffsetSec` |

`sessionIdOf(path)` recorta cualquier `?query` y exige exactamente dos segmentos no vacíos (`/<id>/<archivo>`). Si el `id` no coincide con la sesión activa única en `sessions`, responde `404 Not Found` (`Content-Length: 0`).

### 1.3 Seguridad de red y protección anti-DoS

- **Filtro de cliente (`allowedClient`)**: `@Volatile var allowedClient: String? = null` guarda la IP del TV seleccionado (`isAllowed` normaliza `/` y prefijos IPv4-mapped `::ffff:`).
  - Siempre permite direcciones de loopback (`127.0.0.1`, `::1`, `0:0:0:0:0:0:0:1`) y las IPs propias del teléfono (`NetworkInterface.getByInetAddress`).
  - Para cualquier cliente remoto, exige coincidencia exacta con `allowedClient`. Si aún no hay TV asignado (`null`), rechaza y cierra toda conexión externa sin responder HTTP.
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
| **Subtítulos (`serveSubtitles`)** | `200 OK`, `Content-Type: text/srt; charset=utf-8`, `Content-Length` exacto | `200 OK` con cuerpo SRT completo, `transferMode.dlna.org: Interactive` | — |

### 1.5 Ciclo de vida de conexiones y detección de corte del teléfono

- `activeStreams: ConcurrentHashMap<Socket, AtomicBoolean>` rastrea las conexiones activas y `closedByApp` distingue cancelaciones provocadas por `cancelActiveStreams()` (cierra sockets físicamente para destrabar hilos bloqueados en `out.write()` si el TV estaba en pausa).
- En Android (`java.vm.name` contiene `Dalvik`), si `out.write()` lanza `IOException` con `ECONNABORTED` o `"Software caused connection abort"` sin estar en `closedByApp`, registra `PHONE_NETWORK_DROP` e invoca `onPhoneNetworkDrop` para que `CastManager` active `NetworkDropRecovery`.

---

## 2. Cliente upstream y streaming por WebSocket

### 2.1 `UpstreamClient` (`UpstreamClient.kt`)

- Comparte un único `OkHttpClient` (`SHARED`) para reutilizar el pool de conexiones y hilos: `connectTimeout = 10s`, `readTimeout = 20s`, `followRedirects = true`, `followSslRedirects = true`.
- **Timeouts adaptados**: las descargas de playlists/segmentos pasan `timeoutMs` vía `.newBuilder().callTimeout(...)` (compartiendo el mismo pool); los flujos progresivos largos usan `timeoutMs = null`; el cliente WebSocket fija `readTimeout = 0` (el timeout lo controla `ByteQueueStream`).
- **Cabeceras y cookies**: elimina cabeceras hop-by-hop (`DROPPED_HEADERS`: `host`, `range`, `connection`, `content-length`, `accept-encoding`, `transfer-encoding`, `upgrade`, `cookie`, `if-range`, `if-none-match`, `if-modified-since` y cualquier `sec-websocket*`) para dejar que OkHttp negocie compresión gzip automáticamente y no choque con redirecciones. Combina la cabecera `Cookie` explícita (si la hubiera) con las cookies actuales de `CookieManager` (convirtiendo `ws://`/`wss://` en `http://`/`https://`).
- **Lectura acotada (`readCapped`)**: `fetchText()` retorna `Text(body, finalUrl)` (URL tras redirecciones 302) con tope `MAX_TEXT_BYTES = 4 MiB`; `fetchBytes()` soporta rangos `LongRange` con tope `MAX_SEGMENT_BYTES = 64 MiB`.

### 2.2 `WebSocketSource`, `PageRelay` y `ByteQueueStream` (`WebSocketSource.kt`)

Pensado para reproductores tipo JSMpeg que reciben MPEG-TS binario por WebSocket:

1. **Conexión directa (`WebSocketSource.open`)**: intenta abrir el WebSocket desde `UpstreamClient` usando los encabezados/cookies capturados. Espera hasta `WEBSOCKET_DIRECT_WAIT_MS = 6_000 ms` por el primer paquete válido.
2. **Fallback por el navegador (`PageRelay.open`)**: si el servidor rechaza la conexión directa (p. ej. token de sesión de un solo uso ligado al socket de la página), cierra el directo y activa `PageRelay` con la URL deseada (`wanted`). El hook `window.WebSocket` en `video_sniffer.js` detecta `AndroidBridge.isRelaying(url)` y reenvía cada frame binario en Base64 a `PageRelay.push(...)`. Espera hasta `WEBSOCKET_RELAY_WAIT_MS = 10_000 ms` y notifica `onPageRelay` para avisar al usuario que mantenga abierta la página.
3. **`ByteQueueStream`**:
   - Cola acotada `LinkedBlockingQueue<ByteArray>(MAX_CHUNKS = 2048)`: si se llena en vivo, descarta el chunk más antiguo para no acumular latencia.
   - `alignToTs()` descarta bytes iniciales hasta el primer byte de sincronización `0x47` seguido de otro `0x47` a +188 bytes.
   - Si transcurren `READ_TIMEOUT_MS = 20_000 ms` sin datos tras iniciar, falla con `IOException`.

---

## 3. Parsing y streaming HLS (`HlsPlaylist.kt`, `HlsStreamer.kt`, `StreamChoice.kt`)

### 3.1 Parsing HLS (`HlsPlaylist.kt`, lógica pura)

- **Master playlist (`#EXT-X-STREAM-INF`)**:
  - Parsea `BANDWIDTH`, `RESOLUTION` (`height`), `CODECS`, `AUDIO` y `SUBTITLES`.
  - Parsea `#EXT-X-MEDIA` (`TYPE`, `GROUP-ID`, `NAME`, `LANGUAGE`, `DEFAULT`, `URI`) resolviendo rutas relativas y escapando espacios.
  - **Preferencia de idioma (`HlsRendition.preference`)**: `3` = español latino (`latin` o `es-419`/`es-mx`/`es-ar`/`es-la`/`es-us`), `2` = español genérico (`es*`/`spa*`/`españ`/`castellano`), `1` = `DEFAULT=YES`, `0` = resto.
  - Asocia `audioUrl` solo a renditions `TYPE=AUDIO` que tengan `URI`; si el grupo no tiene `URI`, se asume audio muxeado en el segmento de video.
- **Media playlist (`parseMedia`)**:
  - Soporta `#EXT-X-TARGETDURATION` (default `6.0`), `#EXT-X-MEDIA-SEQUENCE`, `#EXT-X-ENDLIST` (`isLive = !endList`), `#EXT-X-DISCONTINUITY` (distinguiéndolo de `#EXT-X-DISCONTINUITY-SEQUENCE`), `#EXT-X-MAP` (`initSegmentUrl` + `initByteRange` → marca `isFragmentedMp4`), `#EXT-X-KEY` (`METHOD`, `URI`, `IV`) y `#EXTINF` / `#EXT-X-BYTERANGE` (llevando `lastRangeEnd` secuencial cuando se omite `@offset`).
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
| `PARALLEL_DOWNLOADS` / `PREFETCH_SEGMENTS` | `3` hilos descargando segmentos en paralelo (`hls-download`) + cola `ArrayBlockingQueue(2)` hacia el consumidor |
| `SegmentCache` | Caché LRU singleflight (`CompletableFuture`) de `6` segmentos de video + `4` de audio = `10` entradas; evita repetir descargas en `warmUp()` o reconexiones |
| `warmUp()` | Precarga en background los primeros 3 segmentos de video y 2 de audio antes de que el TV conecte |
| Timeout por segmento | `(targetDurationSec * 2000).coerceIn(10_000, 30_000)` ms |
| Reintentos de segmento | `3` intentos en VOD / `2` en vivo (backoff `400 ms * attempt`); `5` segmentos perdidos seguidos en VOD abortan el stream (`sourceEnded`) |
| `stripToTsSync()` | Busca 3 bytes `0x47` separados 188 B en los primeros 64 KiB para limpiar cabeceras falsas (PNG/JPG/GIF) inyectadas por algunos CDNs |
| Keepalive TS | Si la cola vence `500 ms` y pasaron `KEEPALIVE_AFTER_MS = 2000 ms` desde el último envío, inyecta un `NULL_PACKET` (`PID 0x1FFF`) de 188 B |
| Escritura por bloques | `WRITE_SLICE = 64 KiB` para registrar bytes parciales en `StreamStats` |
| Ventana deslizante (Live) | Empieza `LIVE_START_OFFSET = 3` segmentos detrás del final; recarga contra `mediaPlaylistUrl` original cada `max(1000, targetDuration * 500) ms` con hasta `6` reintentos cada `2 s`; detecta reinicio de `MEDIA-SEQUENCE` y finaliza tras `10` recargas sin segmentos nuevos |
| **Seek VOD (`seekHls`)** | Localiza el segmento para `targetSec` (`segmentAt`), crea una nueva `Session` con nuevo `id` y `startOffsetSec`, conserva `segmentCache`/`stats`/`subtitles`, lanza `warmUp()` y entrega la nueva URL al TV |
| **Reconexión `Range: bytes=N-` (`ResumeIndex`)** | En VOD TS (`ConcurrentSkipListMap`), ubica el segmento exacto y bytes a saltar dentro de él (`skip`); si `fromByte` cae sobre relleno de keepalive, arranca en `sequence + 1` con `skip = 0` |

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
  - Aplica `BASE_OFFSET = 900_000` ticks (10 s) + `editShift` de `elst` para evitar timestamps negativos.
- **`Sidx.kt`**: parsea cajas `sidx` v0/v1 para dividir MP4 DASH (`SplitStreams`) en rangos de bytes con duración exacta.
- **`TsDemuxer.kt`**: demuxa segmentos TS (PAT PID `0x0000`, PMT, video MPEG-1/2/4/H.264/HEVC, audio MPEG/AAC/AC-3/E-AC-3) ignorando pistas no AV (ID3, teletexto, SCTE-35).
- **`PackedAudio.kt`** (RFC 8216 §3.4): extrae timestamp de 64 bits (enmascarado a 33 bits) del frame `PRIV` `"com.apple.streaming.transportStreamTimestamp"` en ID3v2.3/2.4 y divide frames AAC ADTS usando tabla de 13 frecuencias de muestreo.

### 4.2 Muxer, audio separado y continuidad TS

- **`TsMuxer.kt`**:
  - Emite **PAT** (`PID 0x0000`) y **PMT** (`PID 0x1000`, `CRC-32` MPEG-2) al inicio de cada segmento; asigna PIDs elementales `0x100`, `0x101`, ... y fija `pcrPid` en la primera pista de video.
  - Escribe el reloj `PCR` en el primer paquete del `pcrPid` con `PCR_LEAD = 63_000` ticks (**0,7 s por detrás del DTS**) para evitar subdesbordamiento del buffer del decodificador en el TV.
- **`Remuxer.kt` & `AudioFeed`**:
  - `AudioFeed` descarga segmentos de audio aparte en paralelo (`PARALLEL = 2`, recarga en vivo con hasta `4` esperas) y autodetecta su formato (fMP4 → TS → `PackedAudio`).
  - Descarta la pista de audio interna del segmento de video cuando existe `AudioFeed`. Si la diferencia inicial `|videoStart - audioFirstDts| > 10 s`, alinea las líneas de tiempo; ante errores fatales del feed de audio, degrada a solo-video (`audioMissing = true`) sin cortar el video.
  - `stabilize()` reutiliza las instancias `EsTrack` y PIDs entre segmentos mientras no cambie el formato.
- **`TsContinuity.kt`**:
  - Se aplica *in-place* sobre toda salida `HLS_TS` por cada conexión HTTP.
  - Renumera `continuity_counter` (`0..15`) por PID (excepto `NULL_PID = 0x1FFF`), incrementando solo cuando hay payload.
  - Mide el fin real de lo ya enviado (`end = max(lastTime + lastDelta)`) y evalúa los primeros 8 PES del segmento entrante con aritmética circular de 33 bits: si hay `EXT-X-DISCONTINUITY`, reinicio de secuencia o salto fuera de `[-1 s, +3 s]`, recalcula el desplazamiento `offset = end + 10 ms - first` y reescribe todos los `PCR`, `PTS` y `DTS`.

---

## 5. Subtítulos (`Subtitles.kt`) y métricas (`StreamStats.kt`)

### 5.1 `Subtitles` (`Subtitles.kt` + `MediaStreamServer.loadSubtitles`)

- Acepta archivos únicos **WebVTT** o **SRT** y playlists **HLS VOD de WebVTT** (rechaza playlists en vivo o de más de `MAX_SUBTITLE_SEGMENTS = 600` segmentos; descarga con `6` hilos y mergea deduplicando por `(startMs, endMs, text)`).
- Normaliza BOM/CRLF/milisegundos (`1..3` dígitos → `padEnd(3, '0')`), limpia etiquetas (`<c>`, `<v>`, `<i>`, `<b>`, `<u>`, `<ruby>`, `<rt>`, `<lang>`, `<font>`, timestamps inline) y decodifica entidades (`&amp;`, `&lt;`, `&gt;`, `&nbsp;`).
- `Track.toSrt(offsetMs)` ajusta marcas de tiempo al inicio actual del stream HLS (`startOffsetSec * 1000`), omitiendo cues ya pasados y serializando en SRT estándar (`\r\n`).

### 5.2 `StreamStats` (`StreamStats.kt`)

Registra métricas compartidas entre todos los seeks/reconexiones de una misma sesión de cast para alimentar `CastReport`:

- **Por conexión HTTP del TV** (hasta `MAX_CONNECTIONS = 30`, conservando `totalConnections`): `number`, `atMs`, `method`, `range`, `userAgent`, `durationMs`, `bytes`, `firstByteMs`, `waitingSourceMs` (demora del upstream/cola), `sendingMs` (demora en `out.write()` al TV), `firstMegabyteSendingMs` (velocidad Wi-Fi real del primer MiB antes de que el TV estrangule lecturas) y motivo de cierre (`end`).
- **Globales del origen**: `segmentsLoaded`, `segmentsDropped`, `segmentBytesLoaded`, `slowestSegmentMs`, `firstSegmentMs`, `sourceKbps` (velocidad agregada de descarga en kbps), `sourceErrors` (tope `12`, conservando `totalSourceErrors`), `lastLoss` y `sourceEnded`.
