# Cast, descubrimiento SSDP y protocolo DLNA

El paquete `com.personal.castly.cast` implementa toda la pila de descubrimiento local, control DLNA/UPnP por SOAP, orquestación de sesiones, recuperación ante cortes de red, servicio multimedia en primer plano y generación de informes explicables para el usuario.

---

## 1. Inventario de componentes (`cast/`)

| Archivo | Símbolo principal | Rol |
|---|---|---|
| `LanNetwork.kt` | `object LanNetwork` | Enlace explícito de sockets UDP/HTTP a Wi-Fi o Ethernet para evadir rutas VPN y consultar estado de la red local. |
| `SsdpDiscovery.kt` | `object SsdpDiscovery` | Descubrimiento multicast SSDP + sondeo directo de TVs conocidas + descarga y parseo XML de descriptores DMR. |
| `DlnaController.kt` | `object DlnaController` | Cliente SOAP UPnP (`AVTransport:1`, `RenderingControl:1`, `ConnectionManager:1`), constructor DIDL-Lite y negociación MIME. |
| `CastManager.kt` | `object CastManager` | Orquestador central de sesiones, estado, cola, historial, seeks, calidad por TV y fallbacks. |
| `CastPlaybackService.kt` | `class CastPlaybackService` | Servicio `foregroundServiceType="mediaPlayback"` con `MediaSession`, `VolumeProvider`, notificación y locks de CPU/Wi-Fi. |
| `PlaybackWatcher.kt` | `internal class PlaybackWatcher` | Lógica pura que monitorea los polls para detectar TV perdido, fallo al abrir, secuestro por otra app o paro en TV. |
| `StallDetector.kt` | `internal class StallDetector` | Lógica pura que detecta trabas repetidas o prolongadas y dispara degradación automática de calidad. |
| `NetworkDropRecovery.kt` | `internal class NetworkDropRecovery` | Lógica pura (`@Synchronized`) que coalesca múltiples cierres de socket de un mismo corte de Wi-Fi y limita reintentos. |
| `CastReport.kt` | `class CastReport` | Registro cronológico por sesión y motor heurístico de diagnóstico (`diagnose()` + `toText()`). |
| `PhoneInfo.kt` | `internal fun phoneInfo` | Recolecta modelo de dispositivo, versión de app/build y métricas de red Wi-Fi sin permisos de ubicación. |

---

## 2. Red local y descubrimiento SSDP (`LanNetwork`, `SsdpDiscovery`)

### 2.1 Evasión de VPN (`LanNetwork.kt`)

Cuando el teléfono tiene una VPN activa, el socket por defecto de Android intenta enviar tráfico local por el túnel. `LanNetwork` resuelve esto consultando `ConnectivityManager`:

- `current(): Network?` busca en `cm.allNetworks` la primera red con `TRANSPORT_WIFI` o `TRANSPORT_ETHERNET`.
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
2. **MulticastLock**: adquiere `WifiManager.MulticastLock("castly_ssdp_discovery")` con conteo de referencias y lo libera en `finally`.
3. **Sockets**: abre un socket `M-SEARCH` en puerto efímero `0` ligado vía `LanNetwork.bind()` y, si el puerto `1900` no está ocupado por otro proceso, abre un socket opcional unido al grupo multicast para escuchar anuncios `NOTIFY` (`ssdp:alive`).
4. **Lectura acotada**: ajusta `soTimeout = (deadline - now)` en cada lectura para terminar puntualmente a los 3,5 s aunque la red esté ruidosa.
5. **Actualización progresiva**: cada `LOCATION` HTTP única dispara una descarga XML en `Dispatchers.IO`; a medida que responden los renderers válidos, emite `onUpdate` ordenado alfabéticamente por `friendlyName`.

**Parsing XML y defensas (`parseDeviceDescription`)**:
- **Parsing bloque por bloque `<service>...</service>`**: evita el bug presente en descriptores Samsung donde `RenderingControl` aparece antes que `AVTransport` y una búsqueda global capturaría el `controlURL` equivocado.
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
| `GetPositionInfo` | `AVTransport:1` | `InstanceID` | `PositionInfo(positionMs, durationMs, trackUri)` vía `parseUpnpTime` |
| `GetVolume` | `RenderingControl:1` | `InstanceID`, `Channel = "Master"` | `Int?` (`null` si el TV no expone `RenderingControl`) |
| `SetVolume` | `RenderingControl:1` | `InstanceID`, `Channel = "Master"`, `DesiredVolume` (`0..100`) | `Boolean` |
| `GetProtocolInfo` | `ConnectionManager:1` | *(Sin argumentos)* | `String?` (`Sink`, cacheado por `device.id`) |

> **Nota:** `SetMute` y `GetMute` no están implementados en `DlnaController`.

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
  3. **Espera pre-Play**: consulta hasta 8 veces (cada 500 ms) `GetTransportInfo` hasta que `state != "TRANSITIONING"`.
  4. **`Play` con reintentos 701**: intenta hasta 4 veces cada 1 s si el decodificador aún está abriendo el flujo y devuelve UPnP `701`.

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

## 5. Orquestación completa (`CastManager.kt`)

### 5.1 Estados expuestos y constantes principales

- `sessionState: StateFlow<CastSessionState>`: `isCasting`, `deviceName`, `videoTitle`, `isPlaying`, `isBuffering`, `positionMs`, `durationMs`, `canSeek`, `volume`, `error`, `quality`, `resumedFromMs`.
- `failure: StateFlow<CastFailure?>`: dispara `CastFailureDialog` cuando falla el envío sin haber sido cancelado.
- `options: StateFlow<StreamOptions>` y `choice: StateFlow<StreamChoice>`: calidades/audios/subtítulos detectados para el video actual y selección activa.

| Constante | Valor | Significado |
|---|---|---|
| `SKIP_MS` | `10_000L` | Salto de adelanto/retroceso (±10 s) |
| `POLL_INTERVAL_MS` | `1000L` | Frecuencia de sondeo al TV (1 Hz) |
| `VOLUME_POLL_EVERY` / `VOLUME_HOLD_MS` | `5` ticks / `3000L` | Consulta volumen cada ~5 s sin pisar cambios recientes del usuario |
| `SEEK_DEBOUNCE_MS` | `700L` | Agrupa toques rápidos de ±10 s en un solo seek |
| `CHOICE_DEBOUNCE_MS` | `1500L` | Evita colgar el TV al cambiar calidad/audio/subtítulos |
| `RESUME_REWIND_MS` | `3000L` | Retroceso de seguridad al retomar tras corte de red |
| `WIFI_SETTLE_MS` / `WIFI_WAIT_MS` | `1000L` / `15_000L` | Espera a que vuelva el Wi-Fi tras una caída |
| `PROGRESS_SAVE_EVERY` | `10` ticks | Persiste progreso en `CastHistory` cada ~10 s |
| `NATURAL_END_MS` | `30_000L` | Margen antes del fin en VOD para avanzar automático en `CastQueue` |
| `MIN_AUTO_HEIGHT` | `360` | Piso de bajada automática de calidad ante trabas |
| `REPORT_FILE` | `"ultimo_envio_al_tv.txt"` | Último diagnóstico guardado en `filesDir` |

### 5.2 Flujo de envío, reanudación, cola y parada

1. **Elección inicial**: toma `choice` manual si viene de la hoja, o `savedChoiceFor(device)` (calidad recordada para ese `device.locationUrl` en `AppSettings.qualityFor` + `audioKey` global). Resetea `autoCapHeight = null`.
2. **Preparación (`prepareStream`)**:
   - Arranca `MediaStreamServer` (con `CookieManager`) y `CastPlaybackService`.
   - Rechaza `StreamType.DASH` genérico (explica que aún no se soporta).
   - Reconstruye `User-Agent`, `Referer` (`sourceFrame`) y `Origin` si faltan.
   - Aplica tope `min(choice.maxHeight, autoCapHeight)`. Si es `SplitStreams` (YouTube) llama a `prepareSplit` con fallback automático al MP4 360p progresivo si falla el muxing; si es `WEBSOCKET`, llama a `prepareWebSocket`; si es HLS (o lo confirma `isHlsPlaylist`), llama a `prepareHls`; si no, `prepareProgressive`.
   - Si el stream resultante tiene `audioMissing == true`, muestra un aviso en pantalla.
3. **Reanudación y subtítulos**:
   - Toma `startMs` explícito o `CastHistory.resumeAtFor(video)` (activo entre `30 s` y `duración - 60 s`, excepto vivos). En HLS posiciona el stream de entrada directamente con `seekHls`; en MP4 programa `seekWhenPlaying` (espera hasta 15 s a que pase a `PLAYING` y manda `Seek`).
   - Carga subtítulos en español si están habilitados (priorizando español latino, hasta 2 intentos) y los asocia en `/<id>/sub.srt`.
4. **Envío al TV y seguimiento**:
   - Fija `MediaStreamServer.allowedClient` al IP del TV, registra el stream en `CastReport` y ejecuta `DlnaController.cast(...)`.
   - Si acepta (`Ok`): memoriza la TV en `AppSettings.rememberTv`, guarda entrada en `CastHistory` e inicia `pollJob`.
5. **Cola (`CastQueue`) y fin natural**:
   - Al terminar un VOD a `<= 30 s` del final y reportar el TV `STOPPED_ON_TV`, `CastManager` marca la entrada como completada (`100%`) y lanza automáticamente el siguiente elemento de `CastQueue`, refrescando enlaces efímeros mediante `fresh()` (`PageVideoResolver.resolve`).
6. **Parada rápida (`stop`)**:
   - Incrementa `generation`, limpia `sessionState`, cierra `CastReport`, cierra streams activos y detiene `CastPlaybackService` **al instante** sin esperar a que el TV responda al `DlnaController.stop(device)` enviado en background.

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

- **Tipo de servicio**: `foregroundServiceType="mediaPlayback"` (evita el límite de 6 horas diarias de `dataSync` en Android 15+).
- **Canal de notificación**: `"cast_playback"` (`IMPORTANCE_LOW`, sin badge); elimina en `onCreate()` el canal heredado `"ProxyChannel"`.
- **`MediaSession` (`"CastlyCast"`) y `VolumeProvider`**:
  - Usa `setPlaybackToRemote(tvVolume)` con `VOLUME_CONTROL_ABSOLUTE` (`0..100`, paso `VOLUME_STEP = 5`). **Las teclas físicas de volumen del celular controlan el volumen del TV** mientras dura el cast (nota: el KDoc de cabecera del archivo aún conserva un comentario antiguo diciendo lo contrario).
  - Expone `PlaybackState` (`STATE_BUFFERING`, `STATE_PLAYING`, `STATE_PAUSED`, `STATE_CONNECTING`) con posición y duración (oculta duración y seek en transmisiones en vivo).
  - Acciones estándar (`PLAY`, `PAUSE`, `PLAY_PAUSE`, `STOP`, más `SEEK_TO`, `REWIND`, `FAST_FORWARD` si `canSeek`) y acciones custom con íconos vectoriales propios (`ic_notif_rewind`, `ic_notif_play`, `ic_notif_pause`, `ic_notif_forward`, `ic_notif_stop`, small icon `ic_stat_castly`).
  - Optimiza `notificationManager.notify` usando `NotificationKey` para no republicar la notificación cada segundo.
- **Locks de energía y Wi-Fi**:
  - `PowerManager.PARTIAL_WAKE_LOCK` (`"Castly:cast"`, timeout `4 horas`, renovado automáticamente cada `2 horas` mientras el servicio esté activo).
  - `WifiManager.WIFI_MODE_FULL_HIGH_PERF` (`"Castly:cast"`) para evitar microcortes con la pantalla apagada. Ambos se liberan en `onDestroy()`.

---

## 8. Diagnóstico y reporte explicable (`CastReport.kt`, `PhoneInfo.kt`)

`CastReport` se arma durante la sesión y se guarda al cerrar en `filesDir/ultimo_envio_al_tv.txt` (accesible desde `CastFailureDialog` y desde Ajustes → *"Mandar informe del último envío al TV"*).

- **Qué incluye `toText()`**:
  - Fecha, resultado y diagnóstico principal.
  - Identidad del TV, header `Server`, URL de descripción, MIME types y hasta 40 perfiles `DLNA.ORG_PN` del `Sink`, y `User-Agent` con el que se presentó el TV al pedir el video.
  - Datos de `phoneInfo(context)`: fabricante/modelo, Android/SDK, versión/paquete/`BUILD_ID`/fecha de instalación, estado Wi-Fi/VPN/datos móviles, banda (2,4 / 5 / 6 GHz), RSSI, `linkSpeed`, IP local y estado de AdBlock. **No lee SSID ni BSSID**, evitando pedir permisos de ubicación.
  - Datos del video, stream preparado (`Kind`, segmentos, encriptación, discontinuidades, variante, audio aparte/remux, subtítulos) y URL local.
  - Hasta **60 eventos** cronológicos relativos (`+X.X s`), hasta **30 conexiones HTTP** del TV (`Range`, bytes, tiempo al 1er byte, tiempo esperando al origen, tiempo enviando, 1er MB, motivo de cierre) y métricas upstream (segmentos bajados/perdidos, Mbps, hasta **12 errores** de origen).
- **Árbol de diagnóstico heurístico (`diagnose()`)**: prioriza en orden estricto (1) errores al preparar (DASH, DRM, 401/403 vencido, 404/410), (2) error SOAP (`TV_LOCKED` 705 vs otros), (3) cierres normales, (4) caída de red del teléfono (`PHONE_NETWORK_DROP`), (5) TV sin respuesta (`LOST`), (6) análisis previo a `PLAYING` (`differentSubnets()` /24 si 0 GETs, `tvLeftWithVideoReady` vs 401/403 si 0 bytes, comparación `waitingSourceMs` vs `sendingMs` > 3 s para distinguir origen lento vs Wi-Fi lento vs formato/fMP4), y (7) cortes tras haber reproducido (`laterError` vs `TV_ERROR` vs corte inesperado).
