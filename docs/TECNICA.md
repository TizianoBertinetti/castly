# Castly: documentación técnica

Describe el código de la versión `1.0.0` (`versionName` en `app/build.gradle.kts`).

Las rutas que empiezan con `cast/`, `core/`, `data/` o `ui/` son relativas a `app/src/main/java/com/personal/castly/`. El resto parte de la raíz del repo.

## 1. Qué resuelve

Castly es un navegador para Android que detecta los videos de las páginas y los manda a un televisor de la misma red. El problema de fondo es que un televisor DLNA no suele poder abrir por su cuenta el video de una página:

- el CDN pide `Referer`, `User-Agent` o cookies que el televisor no manda;
- muchos televisores no aceptan HLS (el Philips probado contesta error UPnP 714) ni pistas de audio separadas;
- algunos no abren HTTPS o fallan con `Transfer-Encoding: chunked`.

Por eso **el celular queda siempre en el medio**: baja el video con la identidad del navegador, lo reempaqueta si hace falta y lo sirve por HTTP en la red local. El televisor nunca recibe la URL original.

Está pensado para quien tiene un Android 8.0 o superior y un televisor DLNA, un Chromecast o cualquier equipo con navegador en la misma red. No hay cuentas ni servidor propio.

Queda afuera a propósito: YouTube (se reconoce y se avisa, `core/resolver/YoutubeResolver.kt`), contenido con DRM y transcodificación de videos web.

## 2. Mapa de componentes

```mermaid
flowchart LR
    subgraph Celular
        UI["ui/ (Compose)"]
        WV["WebView + video_sniffer.js"]
        SN["VideoSnifferClient"]
        VM["BrowserViewModel"]
        CM["CastManager (fachada)"]
        ENG["CastSessionEngine"]
        PREP["CastStreamPreparer"]
        CTRL["DlnaController / ChromecastController / WebReceiverController"]
        SRV["MediaStreamServer :46000"]
        HLS["HlsStreamer + Remuxer + TsContinuity"]
        UP["UpstreamClient (OkHttp)"]
        SVC["CastPlaybackService"]
    end
    WEB["Página / CDN"]
    TV["TV DLNA, Chromecast o navegador"]

    WV --> SN --> VM --> UI
    UI --> CM --> ENG
    ENG --> PREP --> SRV
    ENG --> CTRL
    CM --> SVC
    SRV --> HLS --> UP
    SRV --> UP
    UP --> WEB
    CTRL -->|"órdenes"| TV
    TV -->|"GET del video"| SRV
```

| Pieza | Archivo | Responsabilidad |
|---|---|---|
| Arranque | `CastlyApp.kt`, `MainActivity.kt`, `SharedLink.kt` | Inicializa ajustes, historial, cola y bloqueador. Recibe enlaces y videos compartidos (`SEND`) y «Abrir con» (`VIEW` de `video/*`). |
| Detección | `core/sniffer/VideoSnifferClient.kt`, `app/src/main/assets/js/video_sniffer.js` | Mira la red del WebView y engancha las API de la página. |
| Resolvers | `core/resolver/PageVideoResolver.kt` | Obtiene el video de VK, Dailymotion y Vimeo por HTTP, sin esperar a que se reproduzca. |
| Fachada | `cast/CastManager.kt` | API que usa la UI. Implementa `CastEnvironment` con las piezas reales de Android y elige el controlador según el destino. |
| Sesión | `cast/CastSessionEngine.kt` | Máquina de estados: envío, sondeo, saltos, cola, reintentos, cortes de red. No depende de `Context`. |
| Preparación | `cast/CastStreamPreparer.kt` | Arma los headers para el CDN y decide qué tipo de stream preparar. |
| Servidor | `core/stream/MediaStreamServer.kt` | HTTP/1.1 sobre `ServerSocket`. Lo que ven el televisor y el receptor web. |
| Conversión | `core/stream/HlsStreamer.kt`, `core/stream/remux/` | HLS y DASH a un MPEG-TS continuo. |
| Servicio | `cast/CastPlaybackService.kt` | Foreground service: notificación, `MediaSession`, volumen, wake lock y Wi-Fi lock. |

Los tres destinos comparten la interfaz `CastEnvironment`, así que `CastSessionEngine` casi no distingue entre un televisor, un Chromecast y un navegador. Para sumar un destino hay que escribir un controlador como `cast/ChromecastController.kt` y agregar su rama en `AndroidCastEnvironment`, dentro de `cast/CastManager.kt`.

## 3. Flujos de punta a punta

### 3.1 De la página al televisor DLNA

```mermaid
sequenceDiagram
    participant P as Página (WebView)
    participant V as BrowserViewModel
    participant E as CastSessionEngine
    participant S as MediaStreamServer
    participant T as Televisor

    P->>V: URL detectada (red o puente JS)
    V->>E: startCast(equipo, video, calidad)
    E->>S: start() y prepareHls / prepareDash / prepareProgressive
    S-->>E: Session con id nuevo
    E->>S: allowedClient = IP del televisor
    E->>T: SetAVTransportURI + Play (SOAP)
    T->>S: GET /<id>/stream.ts
    S-->>T: MPEG-TS continuo
    loop cada 1 s (4 s en reposo)
        E->>T: GetTransportInfo y GetPositionInfo
    end
```

1. **Detección.** `VideoSnifferClient` recibe cada pedido del WebView, incluidos iframes y Service Workers, y aplica primero el bloqueador. `video_sniffer.js` corre antes que los scripts de la página cuando el WebView lo permite, y avisa por el puente JavaScript lo que la red no muestra: `src` de `<video>`, respuestas de `fetch` y `XMLHttpRequest`, y WebSockets con MPEG-TS. Las URLs que se van a poder enviar pasan por `isPublicMediaUrl`.
2. **Selección.** `ui/browser/DetectedVideoCatalog.kt` guarda hasta 12 candidatos por pestaña y los ordena: WebSocket, HLS y DASH, MP4, desconocido. Agrupa las variantes de un mismo playlist maestro.
3. **Envío.** `BrowserViewModel.onCastButton` prueba si contesta el último equipo usado (`cast/LastTv.kt`, vigente 30 minutos sin uso y olvidado al cerrar la app); si no, abre la lista. `videoToCast` agrega título, página, subtítulos, `nextPage` y `User-Agent` al `VideoUrl`.
4. **Preparación.** `CastStreamPreparer.prepareStream` completa `Referer` y `Origin`. Si la URL no dice qué es, pide el primer KB para reconocer HLS o DASH; si no es ninguno, lo trata como archivo progresivo.
5. **Conversión.** Para HLS y DASH, `HlsStreamer` elige la variante (tope 1080p, prefiere H.264), baja el playlist y empieza a precargar segmentos antes de avisarle al televisor.
6. **Orden.** `cast/DlnaController.kt` manda `Stop` solo si el televisor está ocupado, espera 1,5 s, prueba los tipos MIME hasta que uno no dé 714 y reintenta `Play` si recibe 701.
7. **Entrega.** El televisor pide `/<id>/stream.ts`. Un hilo productor baja hasta 3 segmentos a la vez, los pasa por `Remuxer` si son fMP4 o traen audio aparte, y `TsContinuity` corrige contadores y relojes para que el empalme no se note.
8. **Seguimiento.** El sondeo alimenta `PlaybackWatcher` (¿sigue vivo?) y `StallDetector` (¿se traba?), actualiza la UI y guarda el progreso cada 10 consultas.

**Saltos.** En un MP4 el televisor salta solo, con `Seek` y `Range`. Un TS continuo no tiene largo, así que `seekHls` crea otra sesión que arranca en el segmento pedido, y el motor vuelve a mandar la URL. Los toques de ±10 s se juntan durante 700 ms.

### 3.2 Vincular un navegador y reproducir ahí

1. `CastManager.openWebReceiverPairing` levanta el servidor y `core/stream/WebReceiverHub.kt` genera un token para el QR y un PIN de 4 dígitos.
2. El navegador abre `/tv` o `/tv/<token>`. La página sale de `app/src/main/assets/web_receiver/`, sin recursos de internet.
3. `POST /tv/pair` con el token o el PIN devuelve un token de sesión, que queda atado a la IP del navegador.
4. El navegador pide `GET /tv/poll?since=<seq>`. El servidor retiene la respuesta hasta 15 s o hasta que haya un comando.
5. Al enviar un video, `cast/WebReceiverController.kt` encola un comando `load` y espera hasta 6 s a que el navegador lo retire. Si no lo hace, el envío falla con un aviso.
6. `app/src/main/assets/web_receiver/receiver.js` reproduce según el modo:

| Modo | Cuándo | Cómo reproduce |
|---|---|---|
| `native` | MP4, archivos del teléfono, fMP4 sin convertir | `<video src>` |
| `mpegts_vod` | HLS o DASH convertidos | `mpegts.js` sobre MSE |
| `mpegts_live` | Vivos, WebSocket, espejo de pantalla | `mpegts.js` sobre MSE |

Sin MSE pero con HLS nativo (Safari en iPhone), los modos `mpegts_*` pasan a `/<id>/playlist.m3u8`, que arma `core/stream/HlsNativeProxy.kt`.

7. El navegador informa su estado con `POST /tv/state`. Esa telemetría ocupa el lugar de las respuestas SOAP, y por eso el sondeo del motor funciona igual.

### 3.3 El celular pierde la red en medio de una película

Algunos teléfonos rearman el Wi-Fi con la pantalla apagada y cortan todos los sockets. El comentario de `MediaStreamServer.kt` lo documenta en un moto g56. El televisor no se reconecta solo.

1. `MediaStreamServer.handle` recibe una `IOException` con `ECONNABORTED`. Si el socket no lo cerró la app, llama a `onPhoneNetworkDrop`.
2. `cast/NetworkDropRecovery.kt` junta los cierres del mismo corte (ventana de 20 s) y permite hasta 30 recuperaciones por envío.
3. `CastSessionEngine.onPhoneNetworkDrop` retrocede 3 s, espera hasta 15 s a que vuelva el Wi-Fi y vuelve a mandar el video. Mientras tanto suspende el sondeo, para no dar por terminada la sesión.
4. Si `accept()` falla 5 veces seguidas, `reopen` vuelve a abrir el mismo puerto para que la URL que tiene el televisor siga sirviendo.

## 4. Modelo de datos y almacenamiento

Objetos que conviene conocer antes de tocar nada:

| Tipo | Archivo | Qué representa |
|---|---|---|
| `VideoUrl` | `core/sniffer/VideoUrl.kt` | Video detectado: URL, tipo (`HLS`, `DASH`, `MP4`, `WEBSOCKET`, `UNKNOWN`), headers, página, subtítulos y `nextPage`. |
| `StreamChoice`, `StreamOptions` | `core/stream/StreamChoice.kt` | Lo que eligió el usuario y lo que ofrece el video. |
| `MediaStreamServer.Session` | `core/stream/MediaStreamServer.kt` | Lo que se está sirviendo. Hay una sola a la vez: registrar otra descarta la anterior. |
| `CastSessionState` | `cast/CastManager.kt` | Estado observable (`StateFlow`) que consumen la UI y la notificación. |
| `DiscoveredDevice` | `cast/SsdpDiscovery.kt` | Destino. Un Chromecast usa ubicación `cast://` y el receptor web, `castly-web://`. |

Todo lo persistente queda en el almacenamiento privado de la app:

| Dato | Dónde | Límite | Copia de Android |
|---|---|---|---|
| Favoritos | Room, `castly_database` v2, tabla `favorites` | Sin tope | Sí |
| Ajustes, últimos 5 equipos, calidad y conversión por equipo, credencial de OpenSubtitles, desfase de audio y soporte de siguiente episodio | `SharedPreferences` `castly_settings` | — | No |
| Vínculo con Google TV / Android TV (huella del certificado) | `SharedPreferences` `android_tv_remote` y clave RSA en `AndroidKeyStore` | — | No |
| Historial y posición | `historial_de_envios.txt` | 20 | No |
| Cola | `cola_de_reproduccion.txt` | 30 | No |
| Elecciones por serie | `elecciones_por_serie.txt` | 150 | No |
| Estado de sitios | `estado_de_sitios.txt` | 60 | No |
| Subtítulos bajados | `subtitulos/` | 40 archivos | No |
| Listas IPTV y canales favoritos | `iptv/` | 10 listas de 8 MB, 500 favoritos | No |
| Íconos de sitios | `favicons/` | 200 archivos | No |
| Lista de bloqueo | `adblock/hagezi-pro.txt` | 16 MiB, se renueva cada 7 días | No |
| Último informe de envío | `ultimo_envio_al_tv.txt` | 1 | No |
| Cookies y sesiones | WebView (`app_webview`) | — | No |

- Las exclusiones están en `app/src/main/res/xml/data_extraction_rules.xml` (Android 12+) y `app/src/main/res/xml/backup_rules.xml`. **Un archivo nuevo con datos del usuario hay que sumarlo en los dos**, y en el primero en sus dos secciones.
- Historial y cola guardan solo `Referer`, `Origin` y `User-Agent`; nunca `Cookie`. Ver `data/history/CastHistory.kt`.
- El historial ofrece retomar si se vieron más de 30 s y falta más de un minuto.
- La copia manual (`data/backup/Backup.kt`) es un ZIP con esos mismos textos. Restaurar suma, nunca borra; el archivo se lee con tope por entrada y solo acepta nombres conocidos.
- Room borra los datos solo si viene de la versión 1 o ante un downgrade. Pasar de la 2 a la 3 exige escribir una `Migration`: sin ella la app falla en lugar de perder los favoritos en silencio (`data/db/AppDatabase.kt`). Los esquemas exportados están en `app/schemas/`.

## 5. Protocolos, puertos y contratos

### 5.1 Red

| Puerto | Protocolo | Quién inicia | Uso |
|---|---|---|---|
| UDP 1900, `239.255.255.250` | SSDP | Celular | Buscar televisores: 3 rondas y 3,5 s de escucha. |
| El que anuncie el televisor | HTTP + SOAP | Celular | `AVTransport:1`, `RenderingControl:1`, `ConnectionManager:1`. |
| mDNS (lo maneja `NsdManager`) | DNS-SD `_googlecast._tcp.` | Celular | Buscar Chromecast. |
| TCP 8009 (o el que anuncie) | Cast V2 sobre TLS | Celular | Controlar el Chromecast con el receptor de Google `CC1AD845`. |
| TCP 6467 | Android TV Remote v2 sobre TLS | Celular | Vincular con un Google TV / Android TV (código de 6 caracteres). |
| TCP 6466 | Android TV Remote v2 sobre TLS | Celular | Control remoto de Google TV / Android TV y detección de soporte en `ChromecastDiscovery`. |
| **TCP 46000** | HTTP/1.1 sin cifrar | Televisor o navegador | Video, subtítulos y receptor web. Si está ocupado se usa uno libre. |

`cast/LanNetwork.kt` ata la búsqueda SSDP y el SOAP a la red Wi-Fi o Ethernet, para que una VPN activa no se lleve ese tráfico.

### 5.2 Rutas del video

La forma es `http://<ip>:46000/<id>/<archivo>`. El `id` es un UUID nuevo por video y por salto.

| Archivo | Contenido | `Range` |
|---|---|---|
| `stream.ts` | HLS o DASH convertido a MPEG-TS | Retoma con 206 si el índice ubica el byte |
| `stream.mp4` | fMP4 cuyo códec no entra en TS (AV1, VP9) | No |
| `video.mp4` | Proxy del archivo original | Sí, se reenvía al origen |
| `video.<ext>` | Archivo del teléfono | Sí, 206 y 416 |
| `live.ts` | MPEG-TS que llega por WebSocket | Sigue desde el vivo |
| `screen.ts` | Espejo de pantalla | Sigue desde el vivo |
| `sub.srt`, `sub.vtt` | Subtítulos, corridos al inicio del stream | No |
| `playlist.m3u8`, `video.m3u8`, `audio.m3u8`, `seg_N`, `aseg_N`, `init_N.mp4` | HLS para Chromecast y navegadores sin MSE | Sí, en segmentos e init |

Reglas que el televisor obliga a respetar:

- **Sin `&` ni query en la URL.** El Philips 43PFG5102 recién prendido la acepta y nunca va a buscar el video.
- **Sin `chunked` ni `Content-Length` en los streams continuos.** El fin del video es el cierre del socket.
- **Sin `DLNA.ORG_PN`.** Un perfil que el video no cumple hace que los televisores estrictos lo rechacen.
- **El `Content-Type` tiene que ser el que se aceptó por SOAP.** Lo sincroniza `setContentType`.

### 5.3 Receptor web

| Ruta | Método | Contrato |
|---|---|---|
| `/`, `/tv`, `/tv/<token>` | GET | Página del receptor. |
| `/tv/assets/<nombre>` | GET | Solo `style.css`, `receiver.js` y `mpegts.js`. |
| `/tv/pair` | POST | `{token}` o `{pin}`. Responde 200, 400, 401, 403 o 429. |
| `/tv/poll?since=N` | GET | `{seq, commands[]}`, con espera de hasta 15 s. |
| `/tv/state` | POST | Estado, posición, volumen, `trackUri`, soporte de MSE y HLS. |
| `/tv/disconnect` | POST | Cierra la sesión. |

`poll`, `state` y `disconnect` exigen el token en `X-Castly-Token` (o en la query, para el `sendBeacon` de cierre) y la misma IP que se vinculó. Un navegador que no aparece durante 25 s se considera desconectado. Los comandos (`load`, `play`, `pause`, `seek`, `volume`, `mute`, `rate`, `display`, `stop`, `disconnect`) están en `core/stream/WebReceiverProtocol.kt`; el otro lado del contrato es `receiver.js`, y hay que cambiarlos juntos.

### 5.4 Formatos

| Entrada | Salida DLNA | Condición |
|---|---|---|
| HLS con TS | MPEG-TS | Descifra AES-128 en el celular |
| HLS fMP4, DASH, audio aparte | MPEG-TS remuxado | El códec tiene que existir en TS |
| fMP4 con AV1 o VP9 | MP4 fragmentado | Si el audio viene aparte, se pierde y la app avisa |
| MP4, archivos locales | Sin tocar | Depende del televisor |
| Cualquiera de los anteriores, con «Convertir» o «Los muestra: El celular» | MPEG-TS con H.264 y AAC | Solo DLNA. El celular tiene que decodificar el códec de origen |
| SAMPLE-AES, `encv`/`enca`, `ContentProtection` | Error | DRM |

### 5.5 Detección, audio y subtítulos

- **Partes de un playlist:** el script lee cada HLS que pide la página y avisa qué calidades y pedazos nombra (`onPlaylistParts`). Nada de eso se lista como otro video. Las listas de canales `#EXTM3U` quedan afuera: se reconocen porque no traen `TARGETDURATION` ni `STREAM-INF`.
- **Playlists en memoria:** un `blob:` o `data:` HLS se guarda en `InlinePlaylists` con una dirección `https://playlist.castly.invalid/…`, que contesta un interceptor de OkHttp. Solo VOD y con direcciones completas; lo que nombra adentro pasa por el mismo control de red local.
- **Audio:** la clave guardada es el idioma ("es") para la pista preferida y "es|nombre" para las demás. La audiodescripción se ofrece pero no se elige sola. Entre el mismo video con AAC o Dolby va el AAC.
- **Subtítulos (`SubtitleLoader`):** archivo suelto, HLS en pedazos o pista de un DASH (`<mpd>#castly-sub=<id>`), en WebVTT, SRT, ASS, TTML, `wvtt` o `stpp`. Topes: 4.000 pedazos, 16 descargas a la vez y 20 s; si no llega, se usan los que bajaron. Sin idioma declarado, `TrackLanguage.guess` lo reconoce por las palabras. Los forzados no se eligen solos.
- **Conversión (`core/stream/convert/`):** `MediaCodec` decodifica, `FrameRenderer` dibuja el cuadro y el subtítulo con OpenGL y otro `MediaCodec` codifica. Una a la vez (`withConversionSlot`). Los archivos entran por `ConvertibleFile` (`FileConversion.kt`), que los trata como un HLS para que saltar rearme el stream. Se recuerda por equipo.
- **Subtítulos en vivo (`LiveSubtitles`):** baja los pedazos nuevos mientras alguien pida líneas y se apaga al minuto sin uso. Los tiempos quedan en el reloj del video (90 kHz, da la vuelta cada 26,5 h). Solo sirven dibujados: por DLNA la tele baja el `.srt` una vez.
- **OpenSubtitles (`core/subtitles/OpenSubtitles.kt`):** la clave es de la aplicación, como piden sus términos; no se le puede pedir una al usuario. Para publicar, va en el secreto `CASTLY_OPENSUBTITLES_KEY` de GitHub; sin él, la release se frena. Sin cuenta hay 5 descargas por día y por IP. Hay que mostrar el crédito donde se busca.
- **Prueba contra videos públicos:** `CASTLY_PUBLIC_STREAMS=1 ./gradlew :app:testDebugUnitTest --tests '*PublicStreams*'`.

### 5.6 Siguiente episodio, vivos, sonido en el celular y Google TV

- **Siguiente episodio** (`core/episodes/`, `EpisodePageLoader`): `NextEpisodeFinder` compara el número de capítulo entre los enlaces de la página; `VideoUrl.nextPage` lo lleva hasta la cola y el historial. Al terminar, el motor abre esa página en un WebView oculto y espera el video. El mismo camino renueva un enlace vencido (`mayReopen` / `reopenPage`), una sola vez por envío.
- **Vivos** (`HlsStreamer.liveDvrDurationSec` / `liveSequenceBehind`): se ofrece retroceder con 20 s o más de ventana. Baja latencia arranca más cerca del borde y recarga antes; viene apagada.
- **Sonido en el celular** (`PhoneAudioSync`): ExoPlayer reproduce solo el audio con el cliente limitado a direcciones públicas, silencia la tele y corrige la deriva (`PhoneAudioDrift`, umbral 450 ms, rango ±5 s). No funciona con streams por WebSocket ni espejo de pantalla.
- **Google TV** (`AndroidTvRemote*`): protocolo Android TV Remote v2 propio, puertos 6467 (vincular) y 6466 (control), TLS con clave en AndroidKeyStore y huella del televisor fijada.
- **Sitios** (`SiteHealth`): tres fallas seguidas de la página en un sitio que andaba disparan el aviso.
- **WebSocket con gzip**: cada mensaje se descomprime en el celular con un tope de 16 MB.

## 6. Concurrencia

| Mecanismo | Dónde | Qué evita |
|---|---|---|
| `generation` (`AtomicInteger`) | `CastSessionEngine` | Que un `stop` lento apague el envío que empezó después. Cada tarea larga revisa `isCurrent(gen)` antes de tocar el estado. |
| `commandMutex` | `CastSessionEngine` | Que se crucen órdenes de transporte (`play`, `pause`, saltos, reenvíos). |
| `seekToken` | `CastSessionEngine` | Que el `finally` de un salto viejo pise uno nuevo. |
| Canales `CONFLATED` | `CastSessionEngine` | Que arrastrar el volumen acumule pedidos. Van por fuera del mutex para no esperar un salto. |
| Pool de hasta 48 hilos | `MediaStreamServer` | Que un equipo de la red cree hilos sin límite. Lo que excede se cierra. |
| `closedByApp` | `MediaStreamServer` | Confundir un corte propio con uno del televisor o de la red. |
| `SegmentCache` con `CompletableFuture` | `HlsStreamer` | Bajar dos veces el mismo segmento entre la precarga y las reconexiones. |
| Escritores de un hilo | `data/history/`, `data/favicons/FaviconStore.kt`, `cast/CastReportStore.kt` | Escrituras cruzadas y trabajo de disco en el hilo principal. Los archivos se reemplazan con uno temporal. |

Cada `GET` de un stream convertido usa un hilo del pool y un productor propio. Las descargas de video de todas las conexiones comparten 6 hilos.

**Al agregar una operación larga al motor:** tomá la generación al empezar, volvé a verificarla después de cada espera y no cierres nada si ya no es la tuya.

## 7. Manejo de errores

| Situación | Reacción | Dónde |
|---|---|---|
| Falla un segmento | 3 intentos en VOD y 2 en vivo; después se saltea | `HlsStreamer` |
| 5 segmentos perdidos seguidos (VOD) | Termina el stream | `HlsStreamer` |
| Más de 2 s sin datos para mandar | Paquetes TS nulos: Kodi corta cerca de los 20 s | `HlsStreamer` |
| El televisor se reconecta a mitad | 206 desde el byte pedido, con `ResumeIndex` | `HlsStreamer` |
| Falla el audio aparte | Sigue el video sin sonido | `core/stream/remux/Remuxer.kt` |
| El televisor no contesta en 15 s | Fin de sesión, salvo que siga recibiendo video | `cast/PlaybackWatcher.kt` |
| El televisor acepta y no pide el video en 30 s | Fin de sesión con aviso | `PlaybackWatcher` |
| Quedó libre sin haber reproducido | Un solo reenvío automático | `CastSessionEngine` |
| 2 trabas en 3 minutos, o una de 15 s | Baja un escalón de calidad, hasta 360p, si está en automática | `cast/StallDetector.kt` |
| El sitio rechaza el WebSocket del celular | El video pasa por la página abierta (`PageRelay`) | `core/stream/WebSocketSource.kt` |

Cuando un envío falla, `cast/CastReport.kt` junta eventos, conexiones del televisor, tiempos del origen y tiempos de entrega, y arma un diagnóstico en castellano. Es lo primero para mirar ante un problema: separa una página lenta de un Wi-Fi lento y de un formato no soportado.

## 8. Seguridad y privacidad

**Quién puede pedir el video.** El servidor escucha en todas las interfaces porque el televisor tiene que llegar. `allowedClient` limita el video a la IP del equipo elegido, más el propio celular. Mientras hay una vinculación web abierta o activa, el resto de la red llega a las rutas `/tv`, pero no a los videos.

**Vinculación web.** Cada 5 PIN errados se genera otro código, con una espera que se duplica desde 2 s. A los 25 errores el PIN se bloquea y queda solo el QR. Las comparaciones son en tiempo constante.

**Páginas hostiles.** Cualquier iframe puede llamar al puente JavaScript. `isPublicMediaUrl` rechaza direcciones locales, privadas y escritas en octal, hexadecimal o decimal, para que una página no use el celular como puente hacia la red de la casa. La navegación solo acepta `http` y `https`.

**Televisores hostiles.** `SsdpDiscovery` descarta un `controlURL` que apunte a un host distinto del que contestó.

**XML ajeno.** `core/stream/DashManifest.kt` rechaza `DOCTYPE` y entidades externas.

**Archivos propios.** Un `file://` hacia la carpeta de datos de la app se rechaza, porque otra app puede mandar cualquier ruta. La única excepción es `subtitulos/`, y solo para leer subtítulos (`LocalMediaReader`).

**Entradas acotadas.** 100 headers por pedido, 16 KB de cuerpo, 4 MiB por playlist y 64 MiB por segmento.

Límites que conviene tener presentes:

- El tráfico en la LAN va sin cifrar: quien pueda capturarlo ve el video y el token del receptor.
- El TLS con Chromecast no valida la identidad del equipo. Solo exige que la IP sea local y que haya un certificado, porque la CA de Google Cast no está en el sistema (`cast/ChromecastClient.kt`). En cambio, el control remoto de Google TV (`cast/AndroidTvRemoteClient.kt`) exige IP local y fija la huella SHA-256 del certificado del televisor al emparejar.
- Con `publicOnly = true` (streams de páginas web y `PhoneAudioSync`), `core/stream/UpstreamClient.kt` verifica la IP resuelta en cada salto —incluidas las redirecciones— mediante `addNetworkInterceptor`, y en WebSockets filtra las direcciones al resolver DNS (`PUBLIC_DNS`). Si hay un proxy HTTP configurado, solo puede revisar la URL con `isPublicMediaUrl`.
- R8 quita `Log.v`, `Log.d` y `Log.i` del release (`app/proguard-rules.pro`), pero algunos `Log.w` y `Log.e` incluyen la URL del origen, que puede llevar tokens.
- El informe de envío contiene página, URL del video e IP locales. Sale del celular solo si el usuario lo comparte.

Las conexiones salientes y el detalle de datos están en [`POLITICA_DE_PRIVACIDAD.md`](../POLITICA_DE_PRIVACIDAD.md). El aviso de versión nueva (`core/update/UpdateChecker.kt`) consulta GitHub una vez por día, no manda la versión instalada y se puede apagar.

## 9. Decisiones técnicas

| Decisión | Alternativa descartada | Por qué | Costo |
|---|---|---|---|
| Todo pasa por el celular | Mandarle al televisor la URL original | Headers, cookies, HTTPS y formatos | El celular tiene que seguir encendido y en la red; gasta batería y Wi-Fi |
| Remux propio a MPEG-TS | Mandar el `.m3u8` por DLNA | El Philips lo rechaza con 714 | Demuxers y muxer para mantener; cada salto en HLS rearma el stream |
| Reempaquetar sin recodificar, y convertir solo si se elige | Convertir siempre | Convertir gasta batería y baja la calidad; casi siempre no hace falta | La persona tiene que saber que existe: el informe de un envío fallido lo sugiere |
| `MediaCodec` y OpenGL | ffmpeg | Usa el hardware, no agranda la app ni suma licencias | Depende de los códecs de cada celular |
| Widget y ajustes rápidos llaman directo a `CastManager` | Arrancar el servicio | La sesión solo existe mientras el proceso vive | Si Android cerró la app, el botón solo la abre |
| Servidor sobre `ServerSocket` | Ktor | Ktor agrega `chunked` solo y rompe televisores viejos (comentario de `MediaStreamServer.kt`) | HTTP mínimo escrito a mano, con sus propios tests |
| Protocolo Cast V2 propio | SDK de Google Cast | Motivo no documentado. En la práctica, la app no depende de Google Play Services | Codec Protobuf y JSON propios |
| Long-poll para el receptor web | WebSocket | Motivo no documentado. Reutiliza el servidor HTTP existente | Un hilo ocupado por navegador que espera |
| `foregroundServiceType` `mediaPlayback` | `dataSync` | Android 15 limita `dataSync` a 6 horas por día (comentario del manifest) | Requiere una notificación multimedia permanente |
| Lista de dominios ordenada con búsqueda binaria | `HashSet` | Menos memoria con listas grandes (`core/adblocker/AdBlockEngine.kt`) | Hay que ordenar al cargar |

## 10. Rendimiento

El repo no trae un benchmark de velocidad, memoria ni batería. Lo que hay:

| Dato | Valor | Origen y fecha |
|---|---|---|
| Carga de la lista de bloqueo | 200 a 400 ms en un moto g56 | Comentario en `CastlyApp.kt`, sin fecha ni método |
| Pausa entre `Stop` y el video nuevo | 0,3 s colgaba el Philips; 3 s no. Se usa 1,5 s | Comentario en `DlnaController.kt`, sin fecha |
| Paciencia del Philips al abrir | Corta si en unos 2 s no recibe suficiente video | Comentario en `HlsStreamer.kt`, sin fecha |

Topes que cuidan recursos:

- **Memoria:** 28 MiB de segmentos en caché, 3 WebViews vivos aunque haya 6 pestañas, y cachés de imágenes que se vacían en `onTrimMemory`.
- **Red:** 3 segmentos de video y 2 de audio en paralelo.
- **Batería:** sondeo cada 4 s con la pantalla apagada o en pausa, Wi-Fi lock liberado a los 2 minutos de pausa y tope automático de 720p con el ahorro de energía activo.

## 11. Pruebas

| Suite | Cantidad | Qué necesita |
|---|---|---|
| JVM, `app/src/test/` | 564 `@Test` | JDK 17; `ffmpeg` y `ffprobe` para los del laboratorio |
| Instrumentada, `app/src/androidTest/` | 21 `@Test` | Emulador con `adb root`: `tools/prueba_completa.py` |
| Python, `tools/tests/` | 105 | Python 3.12, sin red externa |

`FullJourneyInstrumentedTest` recorre página, detección, elección de la tele, video recibido y salto al próximo episodio contra una tele simulada (`app/src/sharedTest/`), y `EpisodePageLoaderInstrumentedTest` prueba la carga oculta del siguiente capítulo en un WebView real.

**Cubierto:** SOAP y descubrimiento contra un televisor falso (`app/src/sharedTest/java/com/personal/castly/cast/FakeRenderer.kt`), motor de sesión con entorno simulado, parsers de HLS, DASH y M3U, remux, continuidad TS, rangos HTTP, control de acceso, vinculación web, cliente Cast contra un servidor local, protocolo y cliente Android TV Remote v2 contra `FakeGoogleTv`, búsqueda de siguiente episodio, sincronización de audio en el celular, estado de sitios, bloqueador, historial y cola. El laboratorio de `app/src/test/java/com/personal/castly/core/stream/lab/` genera streams reales con `ffmpeg` y revisa la salida con `TsAnalyzer`.

**No cubierto:**

- La UI de Compose y `video_sniffer.js` solo tienen el recorrido principal automatizado. Para el script hay una página manual en `tools/sniffer_test/`.
- La CI no corre ni compila los tests instrumentados.
- El reproductor `receiver.js` no se prueba en un navegador; sí las rutas del servidor.
- En equipos reales, según el README: Philips 43PFG5102 / Saphi (DLNA), Kodi (DLNA) y Chromecast están probados. Samsung, LG, Sony y Android TV / Google TV reales siguen sin modelos anotados, no hay registros del receptor web en televisores, y el control de Google TV y el sonido por Bluetooth solo se probaron con equipos simulados.

Tests optativos contra equipos: `CASTLY_RENDERER=<url del descriptor>` habilita `RendererLabTest`, `CASTLY_VIRTUAL_TV=<url base>` habilita `VirtualTvIntegrationTest` y `-Dcastly.gtv=<host:puerto>` habilita `GoogleTvEmulatorLabTest` contra el emulador de Google TV. Sin televisor a mano, `tools/virtual_tv.py` simula uno y registra lo que recibe.

## 12. Compilar, empaquetar y publicar

Hace falta JDK 17 o superior y el SDK de Android con API 36. Las versiones de las dependencias están en `gradle/libs.versions.toml`.

```bash
./gradlew :app:assembleDebug            # APK de desarrollo, id con sufijo .debug
./gradlew :app:testDebugUnitTest        # tests JVM
./gradlew lintDebug
python -m unittest discover -s tools/tests -t . -v
python tools/empaquetar_release.py      # compila el release y arma dist/
```

- **Versión.** Sale solo de `versionName` y `versionCode` en `app/build.gradle.kts`. `CHANGELOG.md` tiene que tener una sección con ese número o el empaquetado falla.
- **Firma.** Cuatro variables `CASTLY_*` o un `keystore.properties` local, que está ignorado por Git. Si falta un dato, el APK sale sin firmar y Android no lo instala.
- **Identidad del build.** `BUILD_ID` es el commit, con `*` si había cambios sin commitear. Se ve en Ajustes y en el informe.
- **Paquete.** `dist/` recibe el APK, las licencias, las notas y `SHA256SUMS.txt`. El script verifica que las licencias viajen dentro del APK.
- **CI** (`.github/workflows/ci.yml`). En cada push a `main` y en cada pull request corre tests JVM, lint, compilación debug y release, y los tests de Python.
- **Publicación** (`.github/workflows/release.yml`). Un tag `vX.Y.Z` que coincida con `versionName` prueba, empaqueta y crea la release **en borrador**. Publicarla es un paso manual.

El `applicationId` es `com.personal.castly.publica` y difiere del `namespace`. No se puede cambiar sin que Android la trate como otra app.

## 13. Limitaciones y deuda conocida

- **Una sesión a la vez.** Registrar un video descarta el anterior; no se puede mandar a dos televisores.
- **Chromecast** no recibe el espejo de pantalla ni los streams por WebSocket.
- **Videos por WebSocket retransmitidos:** hay que dejar abierta la página de origen.
- **Resolvers frágiles.** Dependen de respuestas de VK, Dailymotion y Vimeo que pueden cambiar sin aviso.
- **Conversión sin probar en equipos reales.** Tampoco se probó con AC-3 ni DTS: el emulador no los decodifica.
- **Camino sin uso.** `SplitStreams` y `prepareSplit` siguen en el motor, pero en esta edición ningún resolver los produce. Varios comentarios todavía hablan de YouTube en alta calidad.
- **Control de Google TV y sonido por Bluetooth sin probar en equipos reales.** Se probaron con equipos simulados; el sonido en el celular puede necesitar ajuste fino de desfase y no funciona con streams por WebSocket ni espejo de pantalla.
- **Textos en el código.** `app/src/main/res/values/strings.xml` solo tiene el nombre de la app; traducirla exige extraer el resto.
- **Archivos grandes.** `MediaStreamServer.kt`, `CastSessionEngine.kt` y `ui/browser/BrowserScreen.kt` superan las 1.200 líneas.

## 14. Mapa del repo

```text
app/
  build.gradle.kts          versión, firma, BUILD_ID, copia de licencias
  proguard-rules.pro        reglas de R8
  schemas/                  esquemas de Room exportados
  src/main/
    AndroidManifest.xml     permisos, intents y servicio
    assets/js/              sniffer y limpieza de publicidad
    assets/blocklists/      listas locales
    assets/web_receiver/    página del receptor y mpegts.js
    java/com/personal/castly/
      cast/                 destinos, sesión, servicio, informe
      core/stream/          servidor, HLS, DASH, subtítulos, receptor web
      core/stream/convert/  conversión con MediaCodec y subtítulos dibujados
      core/stream/remux/    demuxers y muxer MPEG-TS
      core/episodes/        detección de siguiente episodio
      core/sniffer/         detección en el WebView
      core/resolver/        VK, Dailymotion, Vimeo
      core/subtitles/       buscador de OpenSubtitles
      core/adblocker/       bloqueo por dominio
      core/update/          aviso de versión nueva
      data/                 Room, ajustes, historial, cola, IPTV, íconos
      ui/                   pantallas Compose
  src/test/                 tests JVM
  src/androidTest/          tests instrumentados
tools/                      TV virtual, probador DLNA, empaquetado
licenses/                   textos que viajan en el APK
.github/workflows/          CI y release
```

Por dónde empezar según lo que quieras cambiar:

| Cambio | Archivos |
|---|---|
| Una página no detecta el video | `video_sniffer.js`, `VideoSnifferClient.kt`, `DetectedVideoCatalog.kt` |
| Un televisor rechaza el video | `DlnaController.kt`, `MediaStreamServer.kt` y el informe del envío |
| Se corta o se desincroniza | `HlsStreamer.kt`, `core/stream/TsContinuity.kt`, `Remuxer.kt` |
| Controles, saltos o cola | `CastSessionEngine.kt` y `CastSessionEngineTest.kt` |
| Receptor web | `WebReceiverHub.kt`, `WebReceiverProtocol.kt`, `receiver.js` |
| Un ajuste nuevo | `data/settings/AppSettings.kt`, `ui/settings/SettingsScreen.kt` |
