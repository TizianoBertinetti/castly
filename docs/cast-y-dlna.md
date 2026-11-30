# Cast, descubrimiento SSDP y protocolo DLNA

El paquete `com.personal.castly.cast` implementa toda la pila de descubrimiento local, control DLNA/UPnP por SOAP, orquestación de sesiones, recuperación ante cortes de red, servicio multimedia en primer plano y generación de informes explicables para el usuario.

---

## 1. Inventario de componentes (`cast/`)

| Archivo | Símbolo principal | Rol |
|---|---|---|
| `LanNetwork.kt` | `object LanNetwork` | Enlace explícito de sockets UDP/HTTP a Wi-Fi o Ethernet para evadir rutas VPN y consultar estado de la red local. |
| `SsdpDiscovery.kt` | `object SsdpDiscovery` | Descubrimiento multicast SSDP + sondeo directo de TVs conocidas + descarga y parseo XML de descriptores DMR. |
| `DlnaController.kt` | `object DlnaController` | Cliente SOAP UPnP (`AVTransport:1`, `RenderingControl:1`, `ConnectionManager:1`), constructor DIDL-Lite y negociación MIME. |
| `CastManager.kt` | `object CastManager` | Fachada pública del subsistema de casteo y transmisión de pantalla: descubrimiento SSDP y enlace entre el entorno Android (`PowerManager`, `Context`, `MediaStreamServer`, `ScreenMirrorController`, `DlnaController`, `AppSettings`, `CastHistory`, `CastQueue`) y los módulos internos. |
| `CastSessionEngine.kt` | `internal class CastSessionEngine` | Máquina de estados y orquestación de sesiones (polling adaptativo `1 s`/`4 s`, límite `720p` en ahorro de batería, debounces de seek/calidad, degradación automática, cola, espejo de pantalla y recuperación Wi-Fi) desacoplada vía `CastEnvironment` y `EngineConfig`. |
| `CastStreamPreparer.kt` | `internal class CastStreamPreparer` | Construcción pura en JVM de headers (`User-Agent`, `Referer`, `Origin`), caché 60 s de `probeOptions`, preparación de streams, carga de subtítulos y renovación vía `StreamBackend`. |
| `CastReportStore.kt` | `internal class CastReportStore` | Ciclo de vida del `CastReport` activo y escritura atómica (`createTempFile` + `Files.move`) en `filesDir/ultimo_envio_al_tv.txt`. |
| `CastPlaybackService.kt` | `class CastPlaybackService` | Servicio `mediaPlayback\|mediaProjection` (promovido a `mediaProjection` **solo** durante espejo de pantalla tras consentimiento) con `MediaSession`, `VolumeProvider`, notificación y relajación inteligente de `WifiLock` tras `2 min` de pausa. |
| `ScreenMirrorController.kt` | `internal class ScreenMirrorController` | Captura de pantalla con `MediaProjection` + `VirtualDisplay` + `MediaCodec` H.264 (`1 s` repeat-frame, buffers reutilizables y rotación automática vía `DisplayListener` / `onCapturedContentResize` con debounce de `250 ms` sin cortar la sesión) y audio interno opcional en API 29+ (`AudioPlaybackCapture` + AAC) hacia `ScreenMirrorHub`. |
| `PlaybackWatcher.kt` | `internal class PlaybackWatcher` | Lógica pura que monitorea los polls para detectar TV perdido, fallo al abrir, secuestro por otra app o paro en TV. |
| `StallDetector.kt` | `internal class StallDetector` | Lógica pura que detecta trabas repetidas o prolongadas y dispara degradación automática de calidad. |
| `NetworkDropRecovery.kt` | `internal class NetworkDropRecovery` | Lógica pura (`@Synchronized`) que coalesca múltiples cierres de socket de un mismo corte de Wi-Fi y limita reintentos. |
| `CastReport.kt` | `class CastReport` | Registro cronológico por sesión y motor heurístico de diagnóstico (`diagnose()` + `toText()`). |
| `PhoneInfo.kt` | `internal fun phoneInfo` | Recolecta modelo de dispositivo, versión de app/build y métricas de red Wi-Fi sin permisos de ubicación. |

---

## 2. Red local y descubrimiento SSDP (`LanNetwork`, `SsdpDiscovery`)

### 2.1 Evasión de VPN (`LanNetwork.kt`)

Cuando el teléfono tiene una VPN activa, el socket por defecto de Android intenta enviar tráfico local por el túnel. `LanNetwork` resuelve esto consultando `ConnectivityManager`:

- `current(): Network?` busca en `cm.allNetworks` la primera red con `TRANSPORT_WIFI` o `TRANSPORT_ETHERNET` que **no** tenga `TRANSPORT_VPN` (con fallback si no existe alternativa).
- `bind(socket: DatagramSocket)` llama a `network.bindSocket(socket)` antes de enlazar el puerto local.
- `openConnection(url: String)` abre conexiones HTTP mediante `network.openConnection(URL(url))`.
- `status()` devuelve `LanNetwork.Status(onWifi, vpnActive, ipv4)` extrayendo la primera dirección `Inet4Address` de `LinkProperties`.
- `networkInterface()` obtiene la `NetworkInterface` por nombre de interfaz de `LinkProperties` (con fallback a la primera interfaz `isUp && !isLoopback && supportsMulticast() && name.startsWith("wlan")`).

### 2.2 Descubrimiento SSDP/UPnP (`SsdpDiscovery.kt`)

| Parámetro | Valor exacto | Propósito |
|---|---|---|
| Dirección y puerto SSDP | `239.255.255.250:1900` | Multicast estándar UPnP/SSDP |
| `MX` | `2` segundos | Ventana máxima de respuesta en `M-SEARCH` |
| `LISTEN_MS` | `3500` ms | Tiempo total de escucha activa |
| `SEARCH_ROUNDS` / `SEARCH_INTERVAL_MS` | `3` rondas cada `400` ms | Redundancia frente a pérdida de datagramas UDP |
| `SEARCH_TARGETS` | `MediaRenderer:1`, `AVTransport:1`, `ssdp:all` | Cubre TVs que ignoran targets específicos (9 datagramas por búsqueda) |
| `timeToLive` / `UDP_BUFFER_SIZE` | `4` saltos / `8192` bytes | Alcance LAN / buffer de lectura |
| `DESCRIPTION_TIMEOUT_MS` | `3000` ms (connect y read) | Descarga del XML descriptor del TV |

**Mecánica de `search()`**:
1. **Sondeo directo previo**: antes de abrir multicast, consulta en paralelo hasta las últimas **5** URLs de `AppSettings.knownTvLocations()` por HTTP unicast directo (sortea routers mesh con *IGMP snooping* o aislamiento multicast).
2. **MulticastLock**: adquiere `WifiManager.MulticastLock("castly_ssdp_discovery")` con conteo de referencias y garantiza su liberación junto con los sockets en `finally`.
3. **Sockets**: abre un socket `M-SEARCH` en puerto efímero `0` ligado vía `LanNetwork.bind()` y, si el puerto `1900` no está ocupado por otro proceso, abre un socket opcional unido al grupo multicast para escuchar anuncios `NOTIFY` (`ssdp:alive`).
4. **Lectura acotada**: ajusta `soTimeout = (deadline - now)` en cada lectura para terminar puntualmente a los 3,5 s aunque la red esté ruidosa.
5. **Actualización progresiva**: cada `LOCATION` HTTP única dispara una descarga XML en `Dispatchers.IO`; a medida que responden los renderers válidos, emite `onUpdate` ordenado alfabéticamente por `friendlyName`.

**Parsing XML y defensas (`parseDeviceDescription`)**:
- **Parsing bloque por bloque `<service>...</service>` (tolerante a prefijos de namespace, atributos y tags autocerrables)**: evita el bug presente en descriptores Samsung donde `RenderingControl` aparece antes que `AVTransport` y una búsqueda global capturaría el `controlURL` equivocado.
- **Filtro obligatorio**: exige un servicio con `:service:AVTransport:`. Dispositivos auxiliares que comparten `friendlyName` (Samsung `RemoteControlReceiver`, `MainTVServer2`, `DIAL`, routers, NAS) se agregan a la caché negativa `notRenderers` para no volver a pedir su XML.
- **Resolución de URLs RFC**: si `controlURL` es relativa (como `control/AVTransport` en Philips), la resuelve con `URL(URL(baseUrl), controlUrl)` respetando puerto y subrutas.
- **Defensa anti-SSRF (`sameDevice`, `S-8`)**: todo `controlURL` resuelto debe apuntar al mismo host que `locationUrl` o que la IP del remitente (`senderIp`), bloqueando redirecciones SOAP maliciosas hacia otro equipo de la LAN.
- **Identidad (`DiscoveredDevice`)**: agrupa por `UDN` (fallback `locationUrl`) para evitar duplicados cuando un TV responde por múltiples interfaces o targets.

---

## 3. Control DLNA por SOAP (`DlnaController.kt`)

### 3.1 Cabeceras HTTP, Envelope y Timeouts

Todas las peticiones SOAP se envían como `POST` sobre `LanNetwork.openConnection(controlUrl)` con `setFixedLengthStreamingMode`:

```http
POST <controlURL> HTTP/1.1
Content-Type: text/xml; charset=utf-8
SOAPAction: "<serviceType>#<ActionName>"
User-Agent: DLNADOC/1.50 UPnP/1.0 Castly/1.5
Connection: close
```

- El envelope incluye `s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"` (UPnP DA 1.0 §3.2.1), probado con éxito en los Philips y requerido por la suite de tests.
- Los nombres de argumentos hijos (`<InstanceID>0</InstanceID>`, etc.) van sin prefijo de namespace para evitar Error 402.

| Constante | Valor | Uso |
|---|---|---|
| `COMMAND_TIMEOUT_MS` | `6000` ms | `Play`, `Pause`, `Stop`, `Seek` en control remoto |
| `POLL_TIMEOUT_MS` | `3000` ms | `GetTransportInfo`, `GetPositionInfo`, `GetVolume`, `SetVolume`, `GetProtocolInfo` |
| `LOAD_TIMEOUT_MS` | `15000` ms | `SetAVTransportURI` y `Play` dentro de `cast()` (margen para diálogos en pantalla en TVs Samsung) |
| `STOP_POLL_MS` / `STOP_WAIT_MS` | `500` ms / `3000` ms | Espera hasta 6 consultas tras `Stop` a que salga de estado activo |
| `stopSettleMs` | `1500` ms | Pausa extra tras `Stop` antes de `SetAVTransportURI` (evita cuelgue del Philips 43") |
| `LOAD_POLLS` | `8` intentos × `500` ms | Espera hasta 4 s tras `SetAVTransportURI` a que salga de `TRANSITIONING` |
| `PLAY_ATTEMPTS` | `4` intentos × `1000` ms | Reintentos de `Play` cuando el TV responde error UPnP `701` |

### 3.2 Matriz de acciones SOAP implementadas

| Acción | Servicio UPnP | Argumentos enviados | Retorno / Comportamiento |
|---|---|---|---|
| `SetAVTransportURI` | `AVTransport:1` | `InstanceID`, `CurrentURI`, `CurrentURIMetaData` (DIDL-Lite escapado) | `SoapResponse`; reintenta siguiente MIME solo en error `714` |
| `Play` | `AVTransport:1` | `InstanceID`, `Speed = "1"` | `Boolean` en control remoto; en `cast()` reintenta hasta 4 veces ante `701` |
| `Pause` | `AVTransport:1` | `InstanceID` | `Boolean` (`httpCode in 200..299`) |
| `Stop` | `AVTransport:1` | `InstanceID` | `Boolean` |
| `Seek` | `AVTransport:1` | `InstanceID`, `Unit = "REL_TIME"`, `Target = "HH:MM:SS"` (`Locale.US`) | `Boolean` |
| `GetTransportInfo` | `AVTransport:1` | `InstanceID` | `TransportInfo(state, status)` |
| `GetPositionInfo` | `AVTransport:1` | `InstanceID` | `PositionInfo(positionMs, durationMs, trackUri)?` (`null` si falla) vía `parseUpnpTimeOrNull` |
| `GetVolume` | `RenderingControl:1` | `InstanceID`, `Channel = "Master"` | `Int?` (`null` si el TV no expone `RenderingControl`) |
| `SetVolume` | `RenderingControl:1` | `InstanceID`, `Channel = "Master"`, `DesiredVolume` (`0..100`) | `Boolean` |
| `GetMute` | `RenderingControl:1` | `InstanceID`, `Channel = "Master"` | `Boolean?` (`null` si falla o no expone `Mute`) |
| `SetMute` | `RenderingControl:1` | `InstanceID`, `Channel = "Master"`, `DesiredMute` (`1`/`0`) | `Boolean` |
| `GetProtocolInfo` | `ConnectionManager:1` | *(Sin argumentos)* | `String?` (`Sink`, cacheado por `device.id`) |

> **Nota de Mute:** Cuando un televisor no implementa `SetMute`, `CastSessionEngine.toggleMute()` realiza fallback automático bajando el volumen a `0` y recordando el volumen previo para restaurarlo al desmutear (`muteFallbackActive`).

### 3.3 Metadatos DIDL-Lite y subtítulos

```xml
<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
           xmlns:dc="http://purl.org/dc/elements/1.1/"
           xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"
           xmlns:dlna="urn:schemas-dlna-org:metadata-1-0/"
           xmlns:sec="http://www.sec.co.kr/">
  <item id="0" parentID="-1" restricted="1">
    <dc:title>{escapeXml(title)}</dc:title>
    <upnp:class>object.item.videoItem</upnp:class>
    <res protocolInfo="http-get:*:{mimeType}:{features}">{escapeXml(videoUrl)}</res>
    <!-- Si hay subtitulos SRT locales: -->
    <res protocolInfo="http-get:*:text/srt:*">{escapeXml(subtitlesUrl)}</res>
    <sec:CaptionInfoEx sec:type="srt">{escapeXml(subtitlesUrl)}</sec:CaptionInfoEx>
  </item>
</DIDL-Lite>
```

- **Omisión intencional de `DLNA.ORG_PN`**: declarar un perfil estricto (ej. `AVC_MP4_HP_HD_AAC`) provoca rechazos en TVs cuando el stream difiere en nivel o audio.
- **`features`**: usa `DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000` para archivos progresivos (`seekable = true`), y `*` en DIDL-Lite para streams continuos TS/fMP4 (`seekable = false`).
- **Subtítulos**: combina `<res protocolInfo="http-get:*:text/srt:*">` (LG/Sony/Philips) con `<sec:CaptionInfoEx sec:type="srt">` (Samsung) y la cabecera HTTP `CaptionInfo.sec` en `MediaStreamServer`. El namespace `pv:` (PacketVideo) no se utiliza.

### 3.4 Negociación MIME, secuencia `cast()` y errores

- **Listas base**: `TS_MIME_TYPES = ["video/mpeg", "video/mp2t", "video/vnd.dlna.mpeg-tts"]` y `MP4_MIME_TYPES = ["video/mp4"]`.
- **Ordenamiento por TV**: consulta y cachea `Sink` de `GetProtocolInfo` y prioriza: (1) el último MIME que funcionó con ese `device.id` (`workingMimeTypes`), (2) los listados en `Sink`, y (3) el resto como respaldo (porque muchos TVs anuncian un `Sink` incompleto).
- **Secuencia en 4 pasos de `DlnaController.cast()`**:
  1. **Stop condicional + settle**: consulta `GetTransportInfo`; solo envía `Stop` si el TV no responde o no está en `{"NO_MEDIA_PRESENT", "STOPPED"}`, espera hasta 3 s a que quede libre y reposa `stopSettleMs = 1500 ms`.
  2. **`SetAVTransportURI` con fallback 714**: recorre los MIMEs ordenados, sincroniza el `Content-Type` en `MediaStreamServer` vía callback `onMimeType` y prueba; si recibe UPnP `714` pasa al siguiente MIME; con cualquier otro error aborta.
  3. **Espera pre-Play**: consulta hasta 8 veces (cada 500 ms) `GetTransportInfo` hasta que `state != "TRANSITIONING"`; si el TV inició reproducción automática (`state == "PLAYING"`), omite el `Play` redundante.
  4. **`Play` con reintentos 701**: intenta hasta 4 veces cada 1 s si el decodificador aún está abriendo el flujo y devuelve UPnP `701` (con `upnpError` y `escapeXml`/`unescapeXml` seguros para XML 1.0 y codepoints Unicode válidos).

| Código recibido | Significado mapeado en `describeFailure` |
|---|---|
| `httpCode == 0` | El TV no contestó (red o aviso de permiso en pantalla sin aceptar) |
| UPnP `701` | El TV estaba ocupado o en transición |
| UPnP `705` (`TV_LOCKED`) | El TV quedó bloqueado con la sesión anterior (requiere apagar/desenchufar) |
| UPnP `714` | Formato / tipo MIME no aceptado por el TV |
| UPnP `716` | El TV no pudo abrir la URL del stream |
| HTTP `401` / `403` | Permiso denegado al controlar el TV |
| HTTP `404` | Endpoint de control antiguo (volver a buscar TVs) |

---

## 4. Compatibilidad y quirks verificados por hardware

| Dispositivo | Comportamiento observado | Mitigación implementada en Castly |
|---|---|---|
| **Philips 43PFG5102 (43")** | Se cuelga en `TRANSITIONING` (requiere desenchufar) con `&` en la URL, con `Stop` → `SetAVTransportURI` en <1,5 s o ante re-casteos rápidos. Rechaza HLS con `714`. | URLs de stream `/<id>/archivo` sin query string ni `&`; `stopSettleMs = 1500 ms`; `CHOICE_DEBOUNCE_MS = 1500 ms`; `noRequestTimeoutMs = 30_000 ms`; HLS → `video/mpeg` TS. |
| **Philips Saphi (`PHILIPS_ENGAGEMENT`, :2870)** | Exige `SOAPAction` entrecomillada (si no → 500/401) y `DIDL-Lite` no vacío; `controlURL` relativa sin `/` inicial. | Comillas dobles en `SOAPAction`, DIDL-Lite completo, `URL(URL(base), rel)`. |
| **Samsung (6 Series virtual / Tizen)** | Expone 4 dispositivos con igual `friendlyName`; ordena `RenderingControl` antes que `AVTransport`; pide permiso en TV; exige `sec:CaptionInfoEx` y `CaptionInfo.sec`. | Filtro obligatorio de `AVTransport`, parsing XML por bloque `<service>`, `LOAD_TIMEOUT_MS = 15 s`, headers/DIDL Samsung. |
| **LG / Sony** | Leen subtítulos desde un segundo `<res protocolInfo="http-get:*:text/srt:*">` dentro de DIDL-Lite. | Incluido junto con `sec:CaptionInfoEx`. |
| **Kodi** | Tras ~20 s sin recibir datos cierra y reconecta con `Range: bytes=N-`. | Paquetes TS nulos keepalive cada 2 s y soporte `206 Partial Content` vía `ResumeIndex`. |
| **Motorola moto g56** | Con pantalla apagada puede rearmar la interfaz Wi-Fi (IPv6) cortando sockets activos (`ECONNABORTED`). | Detección de caída del teléfono en `MediaStreamServer` + `NetworkDropRecovery` y reconexión automática. |

---

## 5. Orquestación modular (`CastManager`, `CastSessionEngine`, `CastStreamPreparer`, `CastReportStore`)

`CastManager` actúa como fachada pública delgada (~411 líneas) delegando en componentes internos instanciables y testeables en JVM pura (`CastSessionEngineTest`, `CastStreamPreparerTest`), y expone además `upstreamHeadersForPreview(video)` para reutilizar los encabezados de sesión desde el reproductor inline Media3:

- **`CastSessionEngine`** (parametrizado con `EngineConfig` e interfaz `CastEnvironment`): concentra las primitivas de concurrencia (`generation`, `seekToken`, `commandMutex`, `volumeRequests`), el polling de estado, el control remoto, las carreras `stop()` vs `castTo()`, la auto-degradación, el avance de cola y la recuperación Wi-Fi.
- **`CastStreamPreparer`** (desacoplado mediante `StreamBackend`): reconstruye `User-Agent`, `Referer` y `Origin` con `java.net.URI` sin depender de `android.net.Uri`, sondea opciones con caché de 60 s (unificando subtítulos de la página y HLS/DASH), prepara streams (`SplitStreams`, archivos locales `LOCAL_FILE`, HLS, DASH sin DRM, progresivo, WebSocket), descarga o lee subtítulos locales (`content://`) aplicando `shiftMs` y renueva enlaces desde resolvers.
- **`CastReportStore`**: mantiene el informe abierto y guarda `ultimo_envio_al_tv.txt` de forma atómica bajo `writeMutex`.

### 5.1 Estados expuestos y constantes principales

- `sessionState: StateFlow<CastSessionState>`: `isCasting`, `deviceName`, `videoTitle`, `isPlaying`, `isBuffering`, `positionMs`, `durationMs`, `canSeek`, `volume`, `isMuted`, `sleepTimerEndMs`, `sleepAfterCurrent`, `error`, `quality`, `resumedFromMs`, `previousVideoTitle`, `previousVideoPositionMs`, `previousVideoExpiresAtMs`.
- `failure: StateFlow<CastFailure?>`: dispara `CastFailureDialog` cuando falla el envío sin haber sido cancelado.
- `options: StateFlow<StreamOptions>` y `choice: StateFlow<StreamChoice>`: calidades/audios/subtítulos detectados para el video actual y selección activa (incluyendo `subtitleUrl`, `subtitleLabel` y `subtitleOffsetMs`).

| Constante | Valor | Significado |
|---|---|---|
| `SKIP_MS` | `10_000L` | Salto rápido de adelanto/retroceso (±10 s; UI añade píldoras `±30 s` y `±1 m`) |
| `POLL_INTERVAL_MS` | `1000L` | Frecuencia de sondeo al TV (1 Hz) |
| `VOLUME_POLL_EVERY` / `VOLUME_HOLD_MS` | `5` ticks / `3000L` | Consulta volumen cada ~5 s sin pisar cambios recientes del usuario |
| `SEEK_DEBOUNCE_MS` | `700L` | Agrupa toques rápidos de ±10 s en un solo seek |
| `CHOICE_DEBOUNCE_MS` | `1500L` | Evita colgar el TV al cambiar calidad/audio/subtítulos |
| `RESUME_REWIND_MS` | `3000L` | Retroceso de seguridad al retomar tras corte de red |
| `WIFI_SETTLE_MS` / `WIFI_WAIT_MS` | `1000L` / `15_000L` | Espera a que vuelva el Wi-Fi tras una caída |
| `PROGRESS_SAVE_EVERY` | `10` ticks | Persiste progreso en `CastHistory` cada ~10 s |
| `NATURAL_END_MS` | `30_000L` | Margen antes del fin en VOD para avanzar automático en `CastQueue` |
| `PREVIOUS_CAST_TTL_MS` | `180_000L` | Ventana de 3 minutos para volver al video anterior desde el control remoto |
| `MIN_AUTO_HEIGHT` | `360` | Piso de bajada automática de calidad ante trabas |
| `PROBE_CACHE_MS` | `60_000L` | Vigencia del caché de `probeOptions` por URL |
| `REPORT_FILE` | `"ultimo_envio_al_tv.txt"` | Último diagnóstico guardado en `filesDir` |

### 5.2 Flujo de envío, reanudación, cola, temporizador y parada

1. **Elección inicial y MIME**: toma `choice` manual o `savedChoiceFor(device)` y resetea `autoCapHeight = null`. En `LOCAL_FILE`, prioriza el MIME real detectado del archivo (MKV, WebM, TS, MOV, AVI, MP4) con fallback a `video/mp4` y habilita `seekable = true`.
2. **Preparación (`CastStreamPreparer.prepareStream`)**:
   - Arranca `MediaStreamServer` (con `CookieManager`) y `CastPlaybackService`.
   - Reconstruye `User-Agent`, `Referer` (`sourceFrame` o `pageUrl` cuando el sniffer pasivo no tuvo `Referer`) y `Origin` (vía `java.net.URI` + fallback regex) si faltan.
   - Aplica tope `min(choice.maxHeight, autoCapHeight)`. Si es `SplitStreams` (YouTube) llama a `prepareSplit` con fallback automático al MP4 360p progresivo si falla el muxing; si es `WEBSOCKET`, llama a `prepareWebSocket`; si es `content://`/`file://`, llama a `prepareLocalFile`; si es DASH sin DRM (`.mpd` o confirmado por `isDashManifest`), llama a `prepareDash`; si es HLS (o lo confirma `isHlsPlaylist`), llama a `prepareHls`; si no, `prepareProgressive`.
   - Si el stream resultante tiene `audioMissing == true`, muestra un aviso en pantalla.
3. **Reanudación y subtítulos**:
   - Toma `startMs` explícito o `CastHistory.resumeAtFor(video)` (activo entre `30 s` y `duración - 60 s`, excepto vivos). En HLS/DASH posiciona el stream de entrada directamente con `seekHls`; en MP4 y `LOCAL_FILE` programa `seekWhenPlaying` fuera del `commandMutex` (con guard `generation`).
   - Carga subtítulos explícitos (`choice.subtitleUrl`, remoto o `.srt`/`.vtt` local `content://`) o busca automáticamente en español (hasta 2 intentos), aplicando el desfase `choice.subtitleOffsetMs` (`±30 s`, editable en vivo con `RemoteControlSheet` sin reiniciar el video).
4. **Envío al TV y seguimiento**:
   - Fija `MediaStreamServer.allowedClient` al IP del TV, registra el stream en `CastReport` y ejecuta `DlnaController.cast(...)`.
   - Si acepta (`Ok`): memoriza la TV en `AppSettings.rememberTv`, guarda entrada en `CastHistory` (`resetProgress = startMs == 0L`) e inicia `pollJob` (consultando transporte, posición y `GetVolume`/`GetMute`).
   - Si falla: `fail()` guarda progreso, limpia `allowedClient` y emite `CastFailure` con `canRetry` para habilitar `retryLastCast()` en `CastFailureDialog`.
5. **Cola persistida (`CastQueue`), botón `Anterior` (memoria 3 min) / `Siguiente`, temporizador y fin natural**:
   - La cola persiste en `cola_de_reproduccion.txt`, admite inserción al frente (`prepend`), reordenamiento (`move`) desde `RemoteControlSheet`, salto directo (`playFromQueue`) y reproducción diferida desde la barra *"Cola guardada"* de `HomeScreen` (`startQueued`).
   - Al avanzar manualmente con `playNext()` (`Siguiente`) o saltar a otro video mientras hay una reproducción activa, `rememberPreviousCastLocked()` guarda un `PreviousCastSnapshot` con el video anterior y su posición durante `PREVIOUS_CAST_TTL_MS = 180_000L` ms (3 minutos), limpiándolo automáticamente al vencer o al ejecutar `stop()`. Al tocar **`Anterior`** (`playPrevious()`), retoma el stream previo desde la posición guardada y antepone el video actual a la cola mediante `CastQueue.prepend()`.
   - `RemoteControlSheet` ofrece Temporizador de apagado (`15/30/45/60 min` o *"Al terminar"* el video actual): el temporizador sobrevive a `playNext()` / `playPrevious()` al cambiar de episodio y detiene la sesión al cumplirse (respetando *"Al terminar"* sin avanzar al siguiente ítem).
   - Al terminar un VOD a `<= 30 s` del final y reportar el TV `STOPPED_ON_TV`, si no está activo `sleepAfterCurrent`, `CastManager` marca la entrada como completada (`100%`) y lanza automáticamente el siguiente elemento de `CastQueue`, refrescando enlaces efímeros mediante `fresh()`.
6. **Parada rápida (`stop`) y `releaseCast()`**:
   - Incrementa `generation`, limpia `MediaStreamServer.allowedClient`, limpia `sessionState`, cierra `CastReport`, cierra streams activos y detiene `CastPlaybackService` **al instante** sin esperar a que el TV responda al `DlnaController.stop(device)` enviado en background (conservando los ítems pendientes en `CastQueue`).

---

## 6. Resiliencia (`PlaybackWatcher`, `StallDetector`, `NetworkDropRecovery`)

### 6.1 `PlaybackWatcher`

Evalúa cada muestra `(now, Sample(state, status, trackUri, tvReceiving, tvAsked), ownHost)`:

| Condición / Regla | Umbral | Resultado emitido |
|---|---|---|
| TV sin respuesta SOAP (salvo si `tvReceiving == true`) | `15_000 ms` (`lostAfterMs`) | `LOST` |
| TV nunca hizo ningún HTTP `GET` antes de reproducir | `30_000 ms` (`noRequestTimeoutMs`) | `NEVER_REQUESTED` |
| `trackUri` HTTP ajeno a `ownHost` mientras está activo | `3_000 ms` (`stoppedAfterMs`) | `OTHER_CONTENT` |
| `STOPPED` / `NO_MEDIA_PRESENT` tras haber reproducido | `3_000 ms` (`stoppedAfterMs`) | `TV_ERROR` (si `ERROR_OCCURRED`) o `STOPPED_ON_TV` |
| `ERROR_OCCURRED` antes de reproducir | `3_000 ms` (`stoppedAfterMs`) | `COULD_NOT_PLAY` |
| `STOPPED` / `NO_MEDIA_PRESENT` antes de reproducir | `20_000 ms` (`openTimeoutMs`) | `COULD_NOT_PLAY` |
| `TRANSITIONING` infinito sin llegar a `PLAYING` | `90_000 ms` (`loadingTimeoutMs`) | `COULD_NOT_PLAY` |

Si falla con `COULD_NOT_PLAY` por `STOPPED`/`NO_MEDIA_PRESENT` sin `ERROR_OCCURRED`, `CastManager` intenta **un único reenvío** automático (`resent = true`) aprovechando los segmentos ya cacheados.

### 6.2 `StallDetector`

- Solo actúa tras haber observado progreso real de `positionMs` (`sawProgress`) y estando en reproducción activa (ignora `PAUSED_PLAYBACK`, `STOPPED`, `NO_MEDIA_PRESENT` o `null`).
- Cuenta una traba si `positionMs` no avanza en `stallMs = 5_000 ms`.
- Dispara acción cuando hay **`2` trabas** dentro de una ventana deslizante de **`3 minutos` (`180_000 ms`)**, o una única traba prolongada de **`15_000 ms`**.
- **Reacción en `CastManager`**: solo en modo de calidad automática (`choice.maxHeight == null`), reduce `autoCapHeight` al siguiente escalón en `options.lowerThan(quality)` que sea `>= 360p` y reenvía el stream desde la posición actual.

### 6.3 `NetworkDropRecovery`

- Cuando `MediaStreamServer` detecta `ECONNABORTED` / `"Software caused connection abort"` en Android (no cerrado por la app), invoca `onPhoneNetworkDrop()`.
- `NetworkDropRecovery.onDrop(now)` agrupa múltiples sockets caídos en el mismo evento dentro de `minIntervalMs = 20_000 ms` (`SAME_DROP`) y limita a `maxPerCast = 30` recuperaciones por sesión (`GIVE_UP`).
- Cuando decide `RESUME`, `CastManager` retrocede `3 s`, espera hasta `15 s` a que `LanNetwork.current()` y la IP Wi-Fi vuelvan, y reenvía el stream bajo `commandMutex` (en HLS genera nuevo stream con `seekHls`; en MP4 reenvía y hace `seekWhenPlaying`).

---

## 7. Servicio en primer plano (`CastPlaybackService.kt`)

- **Tipo de servicio y ciclo de vida**: declarado como `foregroundServiceType="mediaPlayback|mediaProjection"` en el manifest; en casts normales solo se promueve con `FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK` (evita el límite diario de `dataSync` en Android 15+), y **únicamente** cuando `CastManager.startScreenMirror` recibe el permiso `EXTRA_MEDIA_PROJECTION = true` se promueve dinámicamente añadiendo `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` antes de invocar `getMediaProjection()` (requisito obligatorio de Android 14+). Al salir del espejo hacia un cast normal o detenerse, vuelve a `mediaPlayback`. Invoca `promoteToForeground()` en `onCreate()` y `onStartCommand()`, con resguardo `IDLE_STOP_MS = 5_000 ms` + `stopSelfCleanly()`.
- **Polling SOAP adaptativo y ahorro de energía**: `CastSessionEngine` consulta `GetTransportInfo` / `GetPositionInfo` a `pollIntervalMs = 1_000 ms` mientras el teléfono está activo (`PowerManager.isInteractive`) y el TV está en reproducción/transición, pero baja automáticamente a `idlePollIntervalMs = 4_000 ms` cuando la pantalla está apagada o el TV figura en `PAUSED_PLAYBACK` (escalando también la cadencia de volumen). Además, si `PowerManager.isPowerSaveMode` está activo al iniciar un cast sin resolución fija elegida, limita la calidad automática inicial a `720p` (`powerSaveAutoHeight`).
- **Canal de notificación y controles**: `"cast_playback"` (`IMPORTANCE_LOW`, sin badge); en transmisión de pantalla (`isScreenMirroring`) muestra `"Transmitiendo pantalla en …"` y expone únicamente la acción `"Detener"`.
- **Locks de energía y Wi-Fi inteligentes**:
  - `PowerManager.PARTIAL_WAKE_LOCK` (`"Castly:cast"`, timeout `4 horas`, renovado automáticamente cada `2 horas` solo mientras `isCasting`).
  - `WifiManager.WIFI_MODE_FULL_HIGH_PERF` (`"Castly:cast"`) mientras reproduce, hace buffering o transmite la pantalla; se relaja automáticamente tras `PAUSE_WIFI_RELAX_MS = 120_000 ms` continuos en pausa y se re-adquiere al instante al presionar Play. Ambos se liberan en `onDestroy()`.

---

## 8. Diagnóstico y reporte explicable (`CastReport.kt`, `PhoneInfo.kt`)

`CastReport` se arma durante la sesión y se guarda al cerrar en `filesDir/ultimo_envio_al_tv.txt` (accesible desde `CastFailureDialog` y desde Ajustes → *"Mandar informe del último envío al TV"*).

- **Qué incluye `toText()`**:
  - Fecha, resultado y diagnóstico principal.
  - Identidad del TV, header `Server`, URL de descripción, MIME types y hasta 40 perfiles `DLNA.ORG_PN` del `Sink`, y `User-Agent` con el que se presentó el TV al pedir el video.
  - Datos de `phoneInfo(context)`: fabricante/modelo, Android/SDK, versión/paquete/`BUILD_ID`/fecha de instalación, estado Wi-Fi/VPN/datos móviles, banda (2,4 / 5 / 6 GHz), RSSI, `linkSpeed`, IP local, estado de AdBlock. **No lee SSID ni BSSID**, evitando pedir permisos de ubicación.
  - Datos del video, stream preparado (`Kind`, segmentos, encriptación, discontinuidades, variante, audio aparte/remux, subtítulos) y URL local.
  - Hasta **60 eventos** cronológicos relativos (`+X.X s`), hasta **30 conexiones HTTP** del TV (`Range`, bytes, tiempo al 1er byte, tiempo esperando al origen, tiempo enviando, 1er MB, motivo de cierre) y métricas upstream (segmentos bajados/perdidos, Mbps, hasta **12 errores** de origen).
- **Árbol de diagnóstico heurístico (`diagnose()`)**: prioriza en orden estricto (1) errores al preparar (DASH, DRM, 401/403 vencido, 404/410), (2) error SOAP (`TV_LOCKED` 705 vs otros), (3) cierres normales, (4) caída de red del teléfono (`PHONE_NETWORK_DROP`), (5) TV sin respuesta (`LOST`), (6) análisis previo a `PLAYING` (`differentSubnets()` /24 si 0 GETs, `tvLeftWithVideoReady` vs 401/403 si 0 bytes, comparación `waitingSourceMs` vs `sendingMs` > 3 s para distinguir origen lento vs Wi-Fi lento vs formato/fMP4), y (7) cortes tras haber reproducido (`laterError` vs `TV_ERROR` vs corte inesperado).
