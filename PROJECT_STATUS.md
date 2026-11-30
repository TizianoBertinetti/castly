# Castly — Estado actual del proyecto

**Línea base:** rama `fix/ola-4-estabilidad-remux-y-ui` (Olas 1–4, funciones 1–6 y renovación UI v5 con preview Media3 sobre `a004466`)  
**Última actualización documental:** noviembre de 2026

---

## 1. Resumen ejecutivo y estado actual

Castly es una aplicación Android (**Kotlin 2.1 + Jetpack Compose + Material 3**, `minSdk = 26`, `compileSdk = 36`, `targetSdk = 36`) que funciona como navegador web integrado capaz de detectar o resolver flujos de video y enviarlos a un Smart TV por **DLNA/UPnP**. El teléfono actúa como servidor HTTP/1.1 local sobre `ServerSocket` (`:46000`), convirtiendo listas HLS (TS, fMP4/CMAF, audio separado, `AES-128`), manifiestos MPEG-DASH (`.mpd` sin DRM), streams divididos (`sidx`) y streams MPEG-TS sobre WebSocket en un flujo continuo compatible con televisores antiguos que rechazan HLS directo, `Transfer-Encoding: chunked` o URLs con `&`.

Tras la auditoría documental inicial (`c660547`) y el pulido pre-release (`87eb56f`), se completaron las **Olas 1, 2, 3 y 4** de correcciones estructurales, arquitectura, seguridad de red, streaming/remux, accesibilidad, eficiencia de memoria, y estabilidad forense (`B4-01`..`B4-67`).

### Estado

| Etapa | Qué está listo | Qué falta |
|---|---|---|
| **Pre-publicación** | Navegador multipestaña (hasta 6, grilla de 2 columnas) con pausa automática de pestañas y timers, modo escritorio y pausa de AdBlock por sitio; temas Claro/Oscuro/Sistema (Material You); inicio con mini-logos (`FaviconStore`); **preview inline Media3 `1.5.1` + miniaturas 16:9**; motor HLS/DASH sin DRM/remux/WebSocket; **transmisión de pantalla por DLNA (`MediaProjection`, audio interno opcional)**; receptor web por QR; envío de videos locales (SAF); listas IPTV `.m3u` del usuario; control remoto con `Anterior` (3 min) / `Siguiente`, `Mute`, `Sleep Timer` y saltos; cola persistente y reordenable; teclas físicas de volumen; onboarding, ayuda y accesibilidad AA. | **Validación física en TVs reales** (Philips `43PFG5102` y `55PFL8008G`) de las mejoras acumuladas; firma de distribución, capturas y publicación (GitHub Releases / F-Droid). |

---

## 2. Avances y cierres recientes (PRs #2–#15 + Olas 1–4)

Todo lo que figuraba como bloqueo P0/P1, los bugs de estabilidad/protocolo de **Ola 1**, las mejoras de interfaz, flujos, sniffer y remux de **Ola 2**, los objetivos arquitectónicos, de seguridad de red, accesibilidad y eficiencia de **Ola 3**, y los **67** errores reales + **4** ajustes post-revisión de **Ola 4** ya están implementados y verificados en código:

| Área | Cambios cerrados | Referencia en código |
|---|---|---|
| **Funciones 1–6 (Subtítulos, Control remoto/Cola, Acciones rápidas + AdBlock, Archivos locales SAF, IPTV y Multipestaña)** | **1)** Selector de subtítulos multi-idioma + carga `.srt`/`.vtt` locales (`LocalMediaReader`) + desfase en vivo (`shiftMs ±30 s`); **2)** Control remoto con `GetMute`/`SetMute` (+ fallback volumen 0), Sleep Timer (`15/30/45/60 m` + *"Al terminar"*), saltos `±30 s`/`±1 m` y `CastQueue` persistida (`cola_de_reproduccion.txt`) reordenable + barra en Inicio; **3)** Acciones rápidas en `DetectedVideosSheet` (verificar stream, abrir externo, copiar URL) + pausa de AdBlock por sitio (`adBlockPausedSites`); **4)** Envío de videos locales vía SAF (`Kind.LOCAL_FILE` con HTTP `Range`); **5)** Importador/reproductor IPTV `.m3u` (`M3uPlaylist` anti-SSRF, `IptvStore` atómico, `IptvSheet`); **6)** Navegador multipestaña (`BrowserTabManager`, hasta 6 pestañas) y modo sitio de escritorio (`BrowserIdentity.desktopUserAgent` sincronizado con streams). | [docs/streaming-y-remux.md](docs/streaming-y-remux.md), [docs/navegador-sniffer-y-resolvers.md](docs/navegador-sniffer-y-resolvers.md), [docs/cast-y-dlna.md](docs/cast-y-dlna.md), [docs/datos-y-seguridad.md](docs/datos-y-seguridad.md) |
| **MPEG-DASH (`.mpd`) sin DRM y selector múltiple de videos** | Parser DOM anti-XXE en `DashManifest.kt` (`SegmentTemplate`/`SegmentTimeline`/`SegmentList`/`SegmentBase`+`sidx`, multi-audio, multi-período, vivos `dynamic`, subtítulos y rechazo DRM) conectado a `HlsStreamer.prepareDash()`/`MediaStreamServer.prepareDash()` + detección JS `onDashDetected`; y selector múltiple de videos en página (`DetectedVideoCatalog.kt`, chip + `DetectedVideosSheet.kt` y selector inline en `CastDeviceSheet.kt`). | [docs/streaming-y-remux.md](docs/streaming-y-remux.md), [docs/navegador-sniffer-y-resolvers.md](docs/navegador-sniffer-y-resolvers.md) |
| **Ola 4 — Estabilidad forense, R8 y regresión (`B4-01`..`B4-67` + `4D`)** | **67 errores reales** + **4 ajustes post-revisión** corregidos en 4 lotes atómicos (`4A`/`4B`/`4C`/`4D`): serialización/generación en `CastSessionEngine` + `MediaStreamServer` + `CastPlaybackService` + `CastReportStore`; endurecimiento de `remux/` (`Box.children`, `Fmp4Demuxer` con `resetTimeline`, `Sidx`, `TsDemuxer`, `TsMuxer`, `PackedAudio`, `Remuxer`/`AudioFeed`, `SegmentCache`), `HlsStreamer`, `Subtitles`, `WebSocketSource`, sniffer JS/Java, `AdBlockEngine`, resolvers y fixes de navegación/reentrada/gestión de estado en UI. | — |
| **Seguridad del servidor, red y proxy (`S-1`..`S-8`)** | `network_security_config.xml` reemplazando `usesCleartextTraffic` global (CAs del sistema en release y HTTPS obligatorio en resolvers/HaGeZi, manteniendo HTTP en LAN/WebView); `MediaStreamServer` restringido por `allowedClient` normalizado, session IDs UUIDv4, pool acotado; `isPublicMediaUrl()` endurecido contra IPs privadas/no canónicas. | [docs/datos-y-seguridad.md](docs/datos-y-seguridad.md), `network_security_config.xml` |
| **Historial, favoritos, informes y backup (`S-4`)** | `CastHistory` desacoplado de Main Thread y atómico (sin cookies, sin colisión en raíces SPA, reinicio en `fromStart`); `CastReportStore` con persistencia atómica de `ultimo_envio_al_tv.txt`; `FavoritesRepository` con normalización de esquema+host, inyección de DAO testeable y desduplicación; exclusión de archivos sensibles en backup por flavor. | [docs/datos-y-seguridad.md](docs/datos-y-seguridad.md), `CastReportStore.kt`, `FavoritesRepository.kt` |
| **Arquitectura de cast, estabilidad y DLNA** | Descomposición de `CastManager` en fachada delgada + `CastSessionEngine`, `CastStreamPreparer` (headers puros en JVM) y `CastReportStore`, con **13** nuevos tests JVM (`CastSessionEngineTest` + `CastStreamPreparerTest`); `LanNetwork` evade VPNs; `CastPlaybackService` con `promoteToForeground`, auto-parada y `VolumeProvider` condicional; `DlnaController` y `SsdpDiscovery` endurecidos. | [docs/cast-y-dlna.md](docs/cast-y-dlna.md), [docs/arquitectura.md](docs/arquitectura.md) |
| **Streaming, HLS, WebSocket y subtítulos** | `HlsStreamer` con precarga `warmUp()` cancelable; `HlsPlaylist`/`Remuxer`/`AudioFeed` con `#EXT-X-MAP` por segmento, incremento `version_number` del PMT (`TsMuxer`), contenedores mixtos fMP4+TS y discontinuidades; `Fmp4Demuxer.scaleTo90k`; `TsContinuity` 33-bit; `ByteQueueStream.close()`/`fail()`; `Subtitles.decodeBytes()` y descarga acotada/cancelable. | [docs/streaming-y-remux.md](docs/streaming-y-remux.md) |
| **Navegador, Sniffer, AdBlock y Resolvers** | `video_sniffer.js` con tope 200 KB en `fetch()`, `WeakMap` único en XHR y cola FIFO `Blob` en WebSocket; `VideoSnifferClient` con liberación estática de `ServiceWorkerClientCompat` y `Referer` real; `AdBlockEngine` con precedencia de whitelist, `SortedDomainSet` compacto (~200k dominios sin overhead de `HashSet`), `allowHost` O(1) y descargas atómicas; resolvers compartiendo `PlayerJson.client`. | [docs/navegador-sniffer-y-resolvers.md](docs/navegador-sniffer-y-resolvers.md) |
| **UI, temas, navegación y preview Media3 (v5)** | Paletas modernas Claro/Oscuro (`#2563EB`/`#60A5FA`), tema dinámico **Sistema (Material You)**, `TabularStyle` (`tnum`), `MiniPlayer` cápsula, `AnimatedContent` + `SaveableStateHolder` y transiciones `CastlyNavHost`, `SettingsScreen` visual, Inicio 2 columnas con `FaviconStore` + `SplashText`, barra acoplada + gesto de pestañas y grilla 2 col en navegador, control remoto con **`Anterior` (memoria 3 min)** y **`Siguiente`**, **`VideoThumbnailFetcher` + `InlineVideoPreview` (Media3 `1.5.1`)** en `DetectedVideosSheet`, y `CastDeviceSheet` con skeletons y `"Último usado"`. | [docs/ui-temas-y-accesibilidad.md](docs/ui-temas-y-accesibilidad.md) |
| **CI, Lint, TOML y testing** | `ci.yml`, stack Gradle `9.3.0`, AGP `8.13.0`, Kotlin `2.1.0`, Compose BOM `2025.04.01`, Room `2.7.1`, `compileSdk`/`targetSdk = 36`, dependencias de test centralizadas en `libs.versions.toml` (sin avisos `UseTomlInstead`) y base `AppSmokeInstrumentedTest` compilable en `app/src/androidTest/`. | [docs/desarrollo-testing-y-tools.md](docs/desarrollo-testing-y-tools.md) |

---

## 3. Mapa de funcionalidades vigente

| Capacidad | Estado | Notas técnicas |
|---|---|---|
| Navegador WebView endurecido multipestaña + modo escritorio + AdBlock (`HaGeZi Pro`) con pausa por sitio | ✅ | Hasta 6 pestañas aisladas (`BrowserTabManager`), modo escritorio sincronizado en UA y pausa de AdBlock por dominio. |
| Detección en frames, iframes, Service Workers, JS y WebSocket + selector múltiple, miniaturas 16:9 y preview Media3 | ✅ | Prioridad `WEBSOCKET > HLS == DASH > MP4 > UNKNOWN`; catálogo `DetectedVideoCatalog` de hasta 12 videos por pestaña con `VideoThumbnailFetcher`, reproductor inline `InlineVideoPreview` (Media3 `1.5.1`), verificación de stream, apertura externa y copia de URL. |
| Resolvers directos: VK, Dailymotion, Vimeo | ✅ | Extracción HTTP directa sin depender del DOM del WebView. |
| HLS (TS, fMP4, AES-128, audio aparte, discontinuity) → MPEG-TS | ✅ | Remux en tiempo real con `TsContinuity` y keepalive `0x1FFF`. |
| MP4 progresivo y videos locales del teléfono (SAF) con `Range` / `206` | ✅ | Proxy remoto en `/<id>/video.mp4` (`PROGRESSIVE`) y archivos `content://`/`file://` en `/<id>/local.<ext>` (`LOCAL_FILE` con negociación MIME). |
| Listas IPTV (`.m3u` / `.m3u8` aportadas por el usuario) | ✅ | `M3uPlaylist` + `IptvStore` atómico (sin listas precargadas, filtro de grupos/favoritos y validación anti-SSRF). |
| Subtítulos WebVTT / SRT / HLS multi-idioma + locales SAF + desfase | ✅ | Servidos en `/<id>/sub.srt` (`CaptionInfo.sec` + `<res>`); selector de pistas, archivos `.srt`/`.vtt` locales y ajuste `shiftMs` (`±30 s`). |
| MPEG-DASH (`.mpd`) sin DRM (VOD, vivo, multi-audio, subtítulos) → MPEG-TS | ✅ | `DashManifest` (`SegmentTemplate`, `SegmentTimeline`, `SegmentList`, `SegmentBase`+`sidx`) remuxeado vía `HlsStreamer.prepareDash()`. |
| Transmisión de pantalla del teléfono al TV (`MediaProjection` → MPEG-TS) | ✅ | Codificación hardware H.264 (`720p`/`540p`) con rotación automática (`DisplayListener`/`onCapturedContentResize`) sin cortar la sesión + audio interno opcional AAC (Android 10+) servidos en `/<id>/screen.ts` (`ScreenMirrorHub`/`ScreenMirrorMuxer`), más acceso rápido a Miracast del sistema. |
| Ahorro de batería y gestión de RAM / disco | ✅ | Pausa automática de pestañas inactivas/timers respetando `PageRelay`, tope LRU de **`3` WebViews vivos** (`MAX_LIVE_WEBVIEWS`), polling SOAP adaptativo (`1 s`/`4 s`), relajación de `WifiLock` tras `2 min` en pausa, límite `720p` en ahorro de batería, caché `SegmentCache` acotada (`28 MiB`), `IptvStore` perezoso (`ensureLoaded()`), cuota LRU de `200` favicons en disco (`FaviconStore`), topes de descarga en `RemoteBlocklist` con `UpstreamClient.SHARED`, limpieza de `thumbs_tmp` al arrancar, buffers reutilizados en espejo de pantalla (`1 s` repeat-frame) y acceso directo a exclusión de batería en Ajustes. |
| Contenido con DRM (`SAMPLE-AES`, Widevine/CENC) | ❌ | Rechazado con mensaje explicativo en `CastManager`/`HlsStreamer`/`DashManifest`. |
| Descubrimiento SSDP/UPnP + control DLNA SOAP (`Mute`, `Volume`, `Seek`) | ✅ | Evasión VPN en `LanNetwork`; `GetMute`/`SetMute` con fallback a volumen 0, Sleep Timer y saltos `±30 s`/`±1 m`; falta prueba física post-PRs en Philips. |
| Historial local, retomar posición, cola persistida/reordenable, degradación y recuperación Wi-Fi | ✅ | Cola `CastQueue` persistida atómicamente en `cola_de_reproduccion.txt` (30 ítems, reordenable, salto directo); historial en archivo privado (20 ítems). |
| Informe de diagnóstico (`CastReport`) y registro de red (`RequestLog`) | ✅ | Exportables vía compartir / portapapeles. |
| Temas Claro, Oscuro y Sistema (Material You) + Onboarding + Ayuda/Privacidad | ✅ | |
| Google Cast / Chromecast, Roku, Fire TV, transcodificación de archivos web | ❌ | Fuera del alcance actual (DLNA/UPnP desde web, archivos locales SAF, IPTV y pantalla en vivo). |

---

## 4. Qué sigue pendiente o sin validar

### 4.1 Validación en hardware real (prioridad operativa)
- **Prueba de campo integral en los TVs Philips (`43PFG5102` y `55PFL8008G`)**: toda la lógica de remux fMP4 → TS, transmisión de pantalla por DLNA (`/screen.ts`), mezcla de audio aparte, subtítulos SRT (`CaptionInfo.sec` / segundo `<res>`), seek en HLS, cambio de calidad con debounce de `1,5 s`, `StallDetector`, `VolumeProvider` y reanudación tras corte de red está verificada con tests unitarios, `ffmpeg`, `FakeRenderer` y `virtual_tv.py`, pero falta confirmar cada punto en ambos televisores físicos.
- **Matriz de compatibilidad multi-marca**: actualmente hay evidencia directa en hardware Philips (`PHILIPS_ENGAGEMENT`), pruebas contra Kodi y un perfil virtual Samsung 6 Series (`UE55MU6170U`). Falta validar contra Samsung Tizen real, LG webOS, Sony y Android TV/Google TV con DLNA.

### 4.2 Capacidades de producto no implementadas
- **Protocolos adicionales**: Google Cast / Chromecast, Roku y Fire TV (hoy DLNA/UPnP, más acceso directo al Cast inalámbrico Miracast del sistema desde `ScreenMirrorSheet`).
- **Transcodificación en el teléfono de streams web**: los streams web solo se remuxean sin recodificación; códecs como AV1 o VP9 caen a `HLS_FMP4` sin audio separado (que muchos TVs antiguos no abren). Para capturar pantalla sí se codifica H.264/AAC por hardware.
- **Contenido DRM** (`SAMPLE-AES`, Widevine/CENC) — incompatible por diseño en DLNA sin receptor autorizado.

### 4.3 Publicación y limitaciones de dispositivo
- **Publicación**: firma de distribución (`keystore.properties` fuera del repo), capturas reales en `docs/screenshots/` y ficha para GitHub Releases / F-Droid.
- **Limitaciones externas del dispositivo del usuario**: en Motorola moto g56 la configuración manual de IPv6 del sistema puede revertirse tras reiniciar el teléfono; el ahorro agresivo de batería requiere elegir `"Sin restricciones"` desde el nuevo atajo *"Batería en segundo plano"* en Ajustes para sesiones largas con pantalla apagada.

---

## 5. Deuda técnica vigente (priorizada)

| Prioridad | Deuda real en el código actual | Esfuerzo |
|---|---|---|
| **P2** | **Externalización de textos e i18n**: `app/src/main/res/values/strings.xml` solo contiene `app_name`; los mensajes de UI y diagnóstico residen en código Kotlin en castellano (diferido intencionalmente hasta definir el branding final para no exponer cadenas innecesarias en `resources.arsc`). | M |
| **P2** | **Ejecución y ampliación de `androidTest`**: existe la suite base `AppSmokeInstrumentedTest.kt`, pero aún falta ejecutarla en emulador/CI (`connectedAndroidTest`) y sumar pruebas instrumentadas de `Compose` y `WebView`. | M |

---

## 6. Roadmap recomendado y próximos pasos

1. **Checklist física en Philips 43" y 55"**: validar reproducción VOD/live, subtítulos SRT, cambio de calidad con debounce, teclas de volumen físicas, seek HLS y recuperación ante bloqueo de pantalla, archivando los `CastReport` resultantes.
2. **Capturas y publicación**: `docs/screenshots/`, keystore de firma y GitHub Releases / F-Droid.
3. **Ejecutar `androidTest` en emulador/CI y ampliar cobertura UI/WebView**: incorporar la ejecución de `AppSmokeInstrumentedTest` y añadir tests instrumentados de navegación Compose y sniffer WebView.
4. **Evaluar soporte de Google Cast**: reutilizando `MediaStreamServer` como siguiente salto funcional (el parser MPEG-DASH `.mpd` sin DRM ya quedó integrado sobre `Fmp4Demuxer`/`Remuxer`).

---

## 7. Documentación relacionada

- [Portada del repositorio (`README.md`)](README.md)
- [Índice técnico completo (`docs/README.md`)](docs/README.md)
- [Política de privacidad (`POLITICA_DE_PRIVACIDAD.md`)](POLITICA_DE_PRIVACIDAD.md)
