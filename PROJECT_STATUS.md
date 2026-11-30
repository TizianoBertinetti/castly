# Castly — Estado actual del proyecto

**Última actualización:** noviembre de 2026

---

## 1. Resumen

Castly es una aplicación Android (**Kotlin 2.1 + Jetpack Compose + Material 3**, `minSdk = 26`, `compileSdk = 36`, `targetSdk = 36`) que funciona como navegador web capaz de detectar o resolver flujos de video y enviarlos a un Smart TV por **DLNA/UPnP**. El teléfono actúa como servidor HTTP/1.1 local sobre `ServerSocket` (`:46000`), convirtiendo listas HLS (TS, fMP4/CMAF, audio separado, `AES-128`), streams divididos (`sidx`) y streams MPEG-TS sobre WebSocket en un flujo continuo compatible con televisores antiguos que rechazan HLS directo, `Transfer-Encoding: chunked` o URLs con `&`.

| Etapa | Qué está listo | Qué falta |
|---|---|---|
| **Pre-publicación** | Navegador endurecido, motor HLS/remux/WebSocket, casteo DLNA propio, control remoto con teclas físicas de volumen, diagnósticos, onboarding, ayuda y accesibilidad AA. Validado con **250** tests JVM, Android Lint, `tools/virtual_tv.py` y CI en cada push. | **Validación física en TVs reales** (Philips `43PFG5102` y `55PFL8008G`) de las últimas mejoras; firma de distribución, capturas y publicación (GitHub Releases / F-Droid). |

---

## 2. Trabajo cerrado

| Área | Cambio | Referencia en código |
|---|---|---|
| **Seguridad del servidor (`S-1`)** | `MediaStreamServer` restringido por `allowedClient` (sin TV elegido solo atiende al propio teléfono), session IDs UUIDv4 de 128 bits, `ThreadPoolExecutor` con techo de `48` hilos y tope de `100` headers. | `MediaStreamServer.kt` |
| **Cookies y backup (`S-4`)** | `CastHistory` descarta `Cookie` (`KEPT_HEADERS`), migra historiales viejos en `init()` y excluye `historial_de_envios.txt` en `backup_rules.xml` y `data_extraction_rules.xml`. | [docs/datos-y-seguridad.md](docs/datos-y-seguridad.md) |
| **SSRF en descubrimiento y puente (`S-2`, `S-8`)** | Validación `isPublicMediaUrl` en `AndroidBridge` y `sameDevice` en `SsdpDiscovery` para evitar `controlURL` hacia otros hosts. | `VideoSnifferClient.kt`, `SsdpDiscovery.kt` |
| **Persistencia Room (`C-4`)** | `AppDatabase` v2 con `exportSchema = true`, esquemas `1.json`/`2.json` versionados y `fallbackToDestructiveMigrationFrom(1)` (sin borrado silencioso desde v2). | `AppDatabase.kt`, `app/schemas/` |
| **Sincronización y estabilidad en Cast** | `commandMutex`, canal conflated para volumen, `generation: AtomicInteger` contra carreras con `stop()`, `CHOICE_DEBOUNCE_MS = 1500 ms` (`C-5`), renovación periódica de `WakeLock` (`C-6`), cliente `OkHttpClient` compartido en `UpstreamClient`. | `CastManager.kt`, `CastPlaybackService.kt` |
| **Volumen por teclas físicas e íconos** | `VolumeProvider` remoto en `MediaSession` (pasos de 5, 0..100) y 6 íconos vectoriales propios para la notificación. | `CastPlaybackService.kt` |
| **Navegador y players** | Streams MPEG-TS por WebSocket (`WebSocketSource` + `PageRelay`), carrera `.m3u8` directo resuelta, `onRenderProcessGone`, pantalla completa HTML5, `target=_blank` con gesto, permiso `POST_NOTIFICATIONS` bajo demanda. | `BrowserScreen.kt`, `BrowserViewModel.kt`, `WebSocketSource.kt` |
| **UI, onboarding y accesibilidad** | `OnboardingScreen` (3 pasos), contraste WCAG AA 4.5:1, semántica TalkBack en sliders/controles/tarjetas, botones `MoreVert` visibles, grilla adaptativa, `Snackbars`, calidad guardada por TV y Ayuda/Licencias/Privacidad. | [docs/ui-temas-y-accesibilidad.md](docs/ui-temas-y-accesibilidad.md) |
| **CI, Lint y stack** | `ci.yml` en cada push/PR (tests JVM, Lint, APK debug y `tools/tests`), firma release opcional (`keystore.properties`), `BUILD_ID` reproducible y stack actualizado (Gradle `9.3.0`, AGP `8.13.0`, Kotlin `2.1.0`, Compose BOM `2025.04.01`, Room `2.7.1`, `compileSdk`/`targetSdk = 36`). | [docs/desarrollo-testing-y-tools.md](docs/desarrollo-testing-y-tools.md) |

---

## 3. Mapa de funcionalidades

| Capacidad | Estado | Notas técnicas |
|---|---|---|
| Navegador WebView endurecido + AdBlock (`HaGeZi Pro`) | ✅ | Players genéricos (JW Player) en la lista blanca. |
| Detección en frames, iframes, Service Workers, JS y WebSocket | ✅ | Prioridad `WEBSOCKET > HLS > MP4 > DASH > UNKNOWN`. |
| Resolvers directos: VK, Dailymotion, Vimeo | ✅ | Extracción HTTP directa sin depender del DOM del WebView. |
| YouTube | ❌ | No se resuelve (términos de uso de YouTube); la app lo avisa. |
| HLS (TS, fMP4, AES-128, audio aparte, discontinuity) → MPEG-TS | ✅ | Remux en tiempo real con `TsContinuity` y keepalive `0x1FFF`. |
| MP4 progresivo con `Range` / 206 | ✅ | Proxy directo en `/<id>/video.mp4`. |
| Subtítulos WebVTT / SRT / HLS WebVTT → SRT | ✅ | Servidos en `/<id>/sub.srt` con `<res>` y `CaptionInfo.sec`. |
| DASH genérico (`.mpd`) y contenido con DRM (`SAMPLE-AES`/CENC) | ❌ | Rechazados con mensaje explicativo en `CastManager`/`HlsStreamer`. |
| Descubrimiento SSDP/UPnP + control DLNA SOAP + volumen físico | ✅ | Evasión VPN en `LanNetwork`; falta prueba física de lo último en Philips. |
| Historial local, retomar posición, cola, degradación automática y recuperación Wi-Fi | ✅ | Cola `CastQueue` en memoria (30 ítems); historial en archivo privado (20 ítems). |
| Informe de diagnóstico (`CastReport`) y registro de red (`RequestLog`) | ✅ | Exportables vía compartir / portapapeles. |
| Temas Claro y Oscuro + Onboarding + Ayuda/Privacidad | ✅ | |
| Google Cast / Chromecast, Roku, Fire TV, archivos locales, transcodificación | ❌ | Fuera del alcance actual (solo DLNA/UPnP desde web). |

---

## 4. Qué sigue pendiente o sin validar

### 4.1 Validación en hardware real
- **Prueba de campo en los TVs Philips (`43PFG5102` y `55PFL8008G`)**: el remux fMP4 → TS, el audio aparte, los subtítulos SRT (`CaptionInfo.sec` / segundo `<res>`), el seek en HLS, el cambio de calidad con debounce de `1,5 s`, `StallDetector`, `VolumeProvider` y la reanudación tras un corte de red están verificados con `ffmpeg`, `FakeRenderer` y `virtual_tv.py`, pero falta confirmarlos en los televisores.
- **Matriz de compatibilidad multi-marca**: hay evidencia en hardware Philips (`PHILIPS_ENGAGEMENT`), pruebas contra Kodi y un perfil virtual Samsung 6 Series (`UE55MU6170U`). Falta Samsung Tizen real, LG webOS, Sony y Android TV/Google TV con DLNA.

### 4.2 Capacidades no implementadas
- **Protocolos adicionales**: Google Cast / Chromecast, Roku y Fire TV (hoy solo DLNA/UPnP).
- **DASH genérico (`.mpd`)**: el motor `Sidx` + `Fmp4Demuxer` + `Remuxer` ya procesa segmentos fragmentados, pero `CastManager` rechaza `StreamType.DASH` mientras no haya parser MPD.
- **Transcodificación en el teléfono**: hoy solo hay remux; códecs como AV1 o VP9 caen a `HLS_FMP4` sin audio separado (que muchos TVs antiguos no abren).
- **Casteo de archivos locales del teléfono** (`MediaStore` / galería).
- **Cola persistente** (`CastQueue` vive solo en RAM y se pierde si Android mata el proceso).
- **Contenido DRM** (`SAMPLE-AES`, Widevine/CENC): incompatible por diseño en DLNA sin receptor autorizado.

### 4.3 Publicación y limitaciones de dispositivo
- **Publicación**: firma de distribución (`keystore.properties` fuera del repo), capturas reales en `docs/screenshots/` y ficha para GitHub Releases / F-Droid.
- **Limitaciones del dispositivo del usuario**: en Motorola moto g56 la configuración manual de IPv6 puede revertirse tras reiniciar; el ahorro agresivo de batería requiere exclusión manual para sesiones largas con pantalla apagada.

---

## 5. Deuda técnica (priorizada)

| Prioridad | Deuda | Esfuerzo |
|---|---|---|
| **P1** | **Modularizar `CastManager.kt` (~930 líneas)**: `object` singleton que mezcla estado reactivo, preparación de streams, polling, cola e historial; dificulta testear su orquestación sin el runtime Android. | L |
| **P1** | **`network_security_config` acotado**: `AndroidManifest.xml` mantiene `android:usesCleartextTraffic="true"` global. Conviene restringir el HTTP plano a la LAN (o justificar los dominios HTTP de streaming del navegador). | S |
| **P2** | **Textos e i18n**: `strings.xml` solo contiene `app_name`; los mensajes de UI y diagnóstico están en Kotlin, en castellano. | M |
| **P2** | **Tests instrumentados de UI (`androidTest`)**: falta `app/src/androidTest/` con pruebas de Compose/WebView en emulador. | M |
| **P2** | **Pulido menor de accesibilidad y UX**: área táctil de `48.dp` en los `MoreVert` de `SiteCard` y `RecentCastCard` (hoy `32.dp`), migrar los 3 `Toast` que quedan (`RequestLogSheet`, `CastFailureDialog`, `CastManager.showMessage`), guard de `ANIMATOR_DURATION_SCALE` en `CastFab` y dimensiones fijas ante escalado de fuente `>= 1.5x`. *(Detalle en [docs/ui-temas-y-accesibilidad.md](docs/ui-temas-y-accesibilidad.md#42-hallazgos-menores-conocidos-para-pulido-futuro).)* | S |
| **P3** | **Higiene menor**: KDoc viejo de `CastPlaybackService.kt` (todavía niega el control de volumen físico), referencias a `hosts_steven_black.txt` en `assets/blocklists/*.txt` y a un inexistente `tools/spy_renderer.py` en `MediaStreamServer.kt`, compartir clientes OkHttp entre resolvers y memoria del `HashSet` (~200k strings) de `AdBlockEngine`. | S–M |

---

## 6. Próximos pasos

1. **Checklist física en Philips 43" y 55"**: VOD/live, subtítulos SRT, cambio de calidad, teclas de volumen, seek HLS y recuperación tras bloquear la pantalla, guardando los `CastReport`.
2. **Capturas y publicación**: `docs/screenshots/`, keystore de firma y GitHub Releases / F-Droid.
3. **Refactorizar `CastManager` y sumar `androidTest` básicos**.
4. **Evaluar Google Cast y un parser DASH (`.mpd`)**, reutilizando `MediaStreamServer` y `Sidx`/`Fmp4Demuxer`/`Remuxer`.

---

## 7. Documentación relacionada

- [Portada del repositorio (`README.md`)](README.md)
- [Índice técnico completo (`docs/README.md`)](docs/README.md)
- [Política de privacidad (`POLITICA_DE_PRIVACIDAD.md`)](POLITICA_DE_PRIVACIDAD.md)
