# Datos, persistencia, seguridad y privacidad

Este documento detalla cómo almacena información Castly en el dispositivo, las políticas de respaldo de Android, las protecciones de red y privacidad implementadas en código y la justificación de los permisos declarados.

---

## 1. Mapa completo de almacenamiento local

| Dato | Mecanismo | Ubicación / Archivo | Límite / Vigencia | Respaldo Android (`allowBackup`) |
|---|---|---|---|---|
| **Sitios favoritos** | Room (`AppDatabase` v2) | Base SQLite `"castly_database"` | Sin límite fijo | Incluido |
| **Preferencias de la app** | `SharedPreferences` | `"castly_settings"` (`MODE_PRIVATE`) | **13** claves (incl. `adblock_paused_sites`, últimas 5 TVs y calidad por TV) | Incluido |
| **Historial de envíos** | Archivo plano UTF-8 | `filesDir/historial_de_envios.txt` | Máximo `20` entradas (`MAX_ENTRIES`) | **Excluido** (`backup_rules.xml` y `data_extraction_rules.xml`) |
| **Cola de reproducción** | Archivo plano UTF-8 (`CastQueue`) | `filesDir/cola_de_reproduccion.txt` | Máximo `30` videos (sin cookies, escritura atómica) | **Excluido** (`backup_rules.xml` y `data_extraction_rules.xml`) |
| **Listas IPTV (`.m3u`) y favoritos** | `IptvStore` (`iptv/`) | `filesDir/iptv/{listas.tsv, favoritos.txt, <id>.m3u}` | Máximo `10` listas (8 MB c/u) y `500` favoritos; carga perezosa (`ensureLoaded()`) | **Excluido** (`backup_rules.xml` y `data_extraction_rules.xml`) |
| **Favicons web (mini-logos)** | `FaviconStore` (`favicons/`) | `filesDir/favicons/<sha256>.png` | Hasta `64` bitmaps en RAM y `200` PNG en disco (poda LRU), máx `96 px` / `256 KiB` | **Excluido** (`backup_rules.xml` y `data_extraction_rules.xml`) |
| **Temporales de miniaturas** | `VideoThumbnailFetcher` | `cacheDir/thumbs_tmp/thumb_*` | Tope `2,5 MB` por extracción; borrado en `finally` y barrido al arrancar | No respaldado (`cacheDir`) |
| **Último informe al TV** | Archivo plano UTF-8 (`CastReportStore`) | `filesDir/ultimo_envio_al_tv.txt` | Última sesión de cast (escritura atómica) | **Excluido** (`backup_rules.xml` y `data_extraction_rules.xml`) |
| **Lista remota AdBlock** | Archivo texto plano | `filesDir/adblock/hagezi-pro.txt` | Renovación cada `7 días`; descarga acotada a `16 MiB` (`UpstreamClient.SHARED`) | Incluido (regenerable) |
| **Sesión de navegación** | Android WebView | Cookies (`CookieManager`), `WebStorage`, caché HTTP | Limpiable desde Ajustes | — |

---

## 2. Base de datos Room (`data/db/`, `data/repository/`, `app/schemas/`)

### 2.1 `AppDatabase` y entidad `FavoriteEntity`

- **Configuración**: `@Database(entities = [FavoriteEntity::class], version = 2, exportSchema = true)`, singleton `@Volatile` + `synchronized`. KSP exporta el esquema a `app/schemas/com.personal.castly.data.db.AppDatabase/` (`1.json` y `2.json`, ambos con idéntico `identityHash`: `2979ffafddd474520bc816fb30ca3603`).
- **Política de migraciones (`C-4`)**: declara `.fallbackToDestructiveMigrationFrom(1)` y `.fallbackToDestructiveMigrationOnDowngrade()`. No destruye datos desde v2 en adelante: cualquier futuro cambio de v2 a v3+ exige definir una `Migration` explícita.

Tabla `favorites` (PK `id`, sin índices secundarios):

| Columna | Tipo Kotlin | SQLite | Nullable | Notas |
|---|---|---|---|---|
| `id` | `String` | `TEXT` | No | `PRIMARY KEY` (`normalizedUrl.hashCode().toString()`) |
| `title` | `String` | `TEXT` | No | Nombre mostrado en Inicio |
| `url` | `String` | `TEXT` | No | URL normalizada con `http://` o `https://` |
| `category` | `FavoriteCategory` | `TEXT` | No | `PELICULAS`, `SERIES`, `DEPORTES`, `TV_VIVO`, `OTROS` |
| `iconUrl` | `String?` | `TEXT` | Sí | Reservado (`null` actualmente) |
| `isPreloaded` | `Boolean` | `INTEGER` | No | Campo legado (default `false`) |
| `sortOrder` | `Int` | `INTEGER` | No | Orden de visualización (default `0`) |

### 2.2 `FavoritesRepository`

- **Sin sitios precargados**: la app no inserta sitios por defecto en la base de datos al primer arranque.
- `FavoritesRepository.normalizeUrl(url)` recorta espacios, antepone `"https://"` si falta esquema, convierte **esquema y host a minúsculas** (preservando mayúsculas/minúsculas de ruta/query) y elimina barras finales (`trimEnd('/')`). `addFavorite`, `updateFavorite` y `deleteFavoriteByUrl` deduplican por `normalizeUrl` (conservando el `id` existente y limpiando duplicados legados con distinto casing o barra final), manteniendo `rtrim(url, '/') = :normalizedUrl` en `FavoriteDao.deleteByUrl` como respaldo. Consultas ordenadas por `sortOrder ASC, title ASC`.

---

## 3. Historial, cola y preferencias (`data/history/`, `data/settings/`)

### 3.1 `CastHistory` (`filesDir/historial_de_envios.txt`)

- **Persistencia asíncrona y atómica**: actualiza `_entries: StateFlow` inmediatamente en memoria y serializa lectura/escritura fuera del hilo principal sobre un `SingleThreadExecutor` (`"cast-history-io"`) usando temporal + `Files.move(..., REPLACE_EXISTING, ATOMIC_MOVE)`.
- **Formato**: 1 línea por envío con 9 campos separados por `\t` (escapando `\`, `\t`, `\n` y `\r`):
  `castAtMs \t title \t pageUrl \t streamUrl \t type.name \t deviceName \t headers \t positionMs \t durationMs`
  (retrocompatible al leer líneas antiguas de 7 campos con progreso en `0`).
- **Identidad y reinicio (`sameVideo`, `resetProgress`)**: considera que dos envíos son el mismo video si coincide `streamUrl` o si coincide una `pageUrl` específica (`isSpecificPageUrl`: tiene path/query/fragment), evitando colisiones entre videos distintos en raíces SPA (`https://sitio.com/`). Al re-enviar desde el principio (`startMs == 0` o `"Desde el principio"`), `record(..., resetProgress = true)` reinicia `positionMs`/`durationMs` a `0`.
- **Sanitización de cookies (`S-4`)**: `KEPT_HEADERS = setOf("referer", "origin", "user-agent")`. Nunca guarda cabeceras `Cookie`. Al iniciar en `CastlyApp.onCreate()`, si detecta `"cookie\u0002"` de versiones antiguas en disco, reescribe el archivo eliminándolas.
- **Lógica de reanudación (`resumePoint`)**: retorna la posición guardada solo cuando `durationMs > 0 && positionMs >= 30_000L && positionMs < durationMs - 60_000L` (evita mostrar "continuar" en videos apenas empezados, en transmisiones en vivo o en videos ya terminados).
- **Exclusión de copias de seguridad**: `app/src/main/res/xml/backup_rules.xml` y `data_extraction_rules.xml` excluyen `historial_de_envios.txt`, `cola_de_reproduccion.txt`, `ultimo_envio_al_tv.txt`, `adblock`, `iptv` y `favicons`.
- **Borrado integrado**: la acción *"Borrar datos de navegación"* en `SettingsScreen` limpia `CastHistory.clear()`, `CastQueue.clear()`, `CookieManager.removeAllCookies`, `WebStorage.deleteAllData()` y la caché HTTP del `WebView` (conservando la configuración, las listas IPTV importadas, los sitios favoritos y sus mini-logos en `FaviconStore`).

### 3.2 `CastQueue`, `IptvStore` y `FaviconStore` (`filesDir/`)

- **`CastQueue` (`cola_de_reproduccion.txt`)**: persiste de forma asíncrona y atómica reutilizando `HistoryTsv` (sin guardar `Cookie`, máximo `MAX_ITEMS = 30`). Retorna `DUPLICATE (-1)` si ya existe o `FULL (-2)` si alcanzó el tope. Admite inserción al frente (`prepend`, usada al retomar el video previo desde `Anterior`), reordenamiento (`move`), extracción puntual (`take`) y eliminación segura por identidad (`remove`, `C-8`). Detener el cast con `stop()` conserva la cola pendiente para retomarla luego desde la barra *"Cola guardada"* de Inicio; solo se vacía manualmente o al borrar datos de navegación.
- **`IptvStore` (`filesDir/iptv/`)**: inicializado de forma perezosa en `CastlyApp.onCreate()` (sin leer ni parsear listas hasta abrir IPTV o ejecutar una acción sobre ellas vía `ensureLoaded()` / `ensureLoadedSync()`), persiste atómicamente hasta `MAX_PLAYLISTS = 10` listas (`.m3u` con tope `8 MB` y `5_000` canales c/u) y hasta `MAX_FAVORITES = 500` canales favoritos (`favoritos.txt`). La app no trae listas IPTV precargadas: cada usuario carga las suyas.
- **`FaviconStore` (`filesDir/favicons/`)**: inicializado en `CastlyApp.onCreate()`, cachea mini-logos web por host (`SHA-256` del dominio, hasta `64` bitmaps en RAM, poda LRU en disco a `MAX_DISK_FILES = 200` archivos `.png` al guardar —refrescando `lastModified` en lecturas tras 1 h— y archivos acotados a `96 px` / `256 KiB`), capturados desde `WebView` (`onReceivedIcon`) o descargados con `Semaphore(3)` sobre `UpstreamClient` y serializados en disco mediante `SingleThreadExecutor("favicon-io")`. Excluido de backup.

### 3.3 Catálogo de preferencias (`AppSettings` — `"castly_settings"`)

| Clave en `SharedPreferences` | Tipo | Default | Propósito |
|---|---|---|---|
| `open_browser_on_start` | `Boolean` | `false` | Abre directo en el buscador configurado si ya pasó el onboarding y no hay link compartido. |
| `search_engine` | `String` | `"GOOGLE"` | Buscador: `GOOGLE`, `DUCKDUCKGO` o `BING`. `resolveInput` antepone `https://` a dominios con punto sin espacios o busca en el motor elegido. |
| `adblock_enabled` | `Boolean` | `true` | Activa el bloqueo por dominio y CSS en `WebView`. |
| `adblock_paused_sites` | `String` (set) | vacío | Dominios normalizados (`normalizeSiteHost`) en los que se pausó AdBlock y `ad_cleaner.js` (subdominios incluidos). |
| `diagnostics_mode` | `Boolean` | `false` | Habilita `RequestLog` y el botón de inspección de peticiones en el navegador. |
| `app_theme` | `String` | `"LIGHT"` | Tema activo entre `LIGHT`, `DARK` y `SYSTEM` (Material You en Android 12+); cualquier otro valor guardado vuelve a `LIGHT`. |
| `send_subtitles` | `Boolean` | `true` | Busca y envía subtítulos en español al TV cuando el audio del video no es español. |
| `cast_to_last_tv` | `Boolean` | `true` | Envía directo al último TV si responde por unicast al tocar el botón de envío. |
| `onboarding_completed` | `Boolean` | `false` | Controla si se muestra `OnboardingScreen` en el arranque. |
| `known_tv_locations` | `String` | `""` | Lista LRU (separada por `\n`, máximo `5` URLs) de descriptores UPnP de TVs recientes. |
| `quality_for_<hashCode>` | `Int` | `0` (`null` = Auto) | Tope de resolución preferido guardado **por TV** (`locationUrl.hashCode()`). |
| `audio_key` | `String?` | `null` (Auto) | Idioma/clave de pista de audio preferida de forma global. |

---

## 4. Controles de seguridad y privacidad implementados

| ID | Área | Control implementado en código |
|---|---|---|
| **S-1** | Servidor HTTP local (`MediaStreamServer`) | Filtro estricto `allowedClient` normalizado (sin TV elegido —y tras `stop()`/`releaseCast()`— solo atiende loopback e IP propia; con TV elegido rechaza cualquier otra IP externa). IDs de sesión UUIDv4 de 128 bits. `ThreadPoolExecutor` acotado a `48` hilos. Tope de `100` cabeceras HTTP, líneas de `8192` caracteres y timeout de lectura de `15 s`. |
| **S-2** | Sniffer pasivo, puente JS (`VideoSnifferClient`) e IPTV (`M3uPlaylist`/`IptvStore`) | `isPublicMediaUrl()` valida esquema (`http`/`https`/`ws`/`wss`) tanto en el puente JS como en `intercept()` pasivo; rechaza `localhost`, `*.local`, `*.lan`, `*.internal`, `*.home.arpa`, IPv4 privadas/reservadas y notaciones no canónicas (octal, hex, entero decimal o abreviada tipo `127.1`), además de IPv6 locales (`::1`, `::/96`, `fe80*`, ULA `fc00::/7`, NAT64 local/privado y `::ffff:*` mapeadas). `M3uPlaylist` y `IptvStore` reutilizan esta validación limitando los enlaces IPTV a `http`/`https` públicos. |
| **S-4** | Historial, cola, IPTV, favicons y backup | Exclusión de `Cookie` en `CastHistory` y `CastQueue` (más migración automática de archivos legados en historial) y exclusión de archivos privados (`historial_de_envios.txt`, `cola_de_reproduccion.txt`, `ultimo_envio_al_tv.txt`, `adblock`, `iptv`, `favicons`) en `backup_rules.xml` y `data_extraction_rules.xml` separados por flavor. |
| **S-6** | Logs en release (`proguard-rules.pro`) | R8 aplica `-assumenosideeffects` para eliminar `Log.v`, `Log.d` y `Log.i` en builds `release` (conserva `w` y `e`). |
| **S-8** | Descubrimiento SSDP (`SsdpDiscovery`) | `sameDevice()` exige que todo `controlURL` resuelto pertenezca al mismo host que `locationUrl` o la IP del remitente SSDP, bloqueando redirecciones SOAP hacia terceros equipos de la LAN. |
| **WebView** | Navegador (`BrowserScreen`, `BrowserIdentity`) | Oculta `X-Requested-With`, desactiva `javaScriptCanOpenWindowsAutomatically`, bloquea esquemas no-HTTP (`intent://`, `market://`) en `shouldOverrideUrlLoading` y restringe popups en `onCreateWindow`. |
| **Sin telemetría** | General | Sin analíticas, sin crash reporting remoto, sin cuentas ni servidores del autor. `PhoneInfo` no lee SSID/BSSID para no requerir permisos de ubicación. |

---

## 5. Permisos de Android y conexiones de red (`AndroidManifest.xml`)

La aplicación declara **10 permisos** (y ningún bloque `<queries>`): para videos locales del teléfono, subtítulos `.srt`/`.vtt` y listas `.m3u` locales se usa el selector del sistema (**Storage Access Framework** vía `ActivityResultContracts.OpenDocument`, con `takePersistableUriPermission` cuando el proveedor lo admite), sin solicitar permisos amplios de almacenamiento (`READ_MEDIA_VIDEO` / `READ_EXTERNAL_STORAGE`).

| Permiso | Uso real en Castly |
|---|---|
| `INTERNET` | Navegación WebView, resolvers directos, descarga de streams para el TV, actualización semanal de HaGeZi Pro. |
| `ACCESS_NETWORK_STATE` | Verificar en `LanNetwork` la red Wi-Fi/Ethernet activa, detectar si hay VPN y mostrar el estado en `NoTvHelp`/`PhoneInfo`. |
| `ACCESS_WIFI_STATE` | Consultar banda Wi-Fi, RSSI y velocidad de enlace para `PhoneInfo`/`CastReport` (sin ubicación). |
| `CHANGE_WIFI_MULTICAST_STATE` | Adquirir `MulticastLock` durante `SsdpDiscovery.search` para recibir anuncios SSDP `239.255.255.250:1900`. |
| `FOREGROUND_SERVICE` y `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | Mantener vivo el servidor HTTP local y la `MediaSession` en `CastPlaybackService` en segundo plano (Android 15+ limita `dataSync`, por eso se usa `mediaPlayback`). |
| `FOREGROUND_SERVICE_MEDIA_PROJECTION` | Solo se activa dinámicamente en `CastPlaybackService` tras consentimiento explícito del usuario al transmitir la pantalla por `MediaProjection` (nunca en casts normales). |
| `RECORD_AUDIO` | Opcional: solo se solicita en runtime si el usuario activa *«Incluir audio interno»* en `ScreenMirrorSheet` (Android 10+ `AudioPlaybackCapture`). El audio viaja únicamente al TV por LAN y no se guarda. |
| `WAKE_LOCK` | Retener `PARTIAL_WAKE_LOCK` (renovado cada 2 h solo mientras hay cast activo) y `WIFI_MODE_FULL_HIGH_PERF` (relajado tras `2 min` continuos en pausa). |
| `POST_NOTIFICATIONS` | Mostrar la notificación multimedia con controles en Android 13+ (solicitado bajo demanda al presionar `"Enviar al TV"` o `"Transmitir pantalla"`). |

- **`network_security_config.xml` separado por flavor (`android:networkSecurityConfig="@xml/network_security_config"`)**: reemplaza el antiguo `android:usesCleartextTraffic="true"` global. Mantiene `<base-config cleartextTrafficPermitted="true">` con `<certificates src="system" />` (evita CAs de usuario en release) porque UPnP/DLNA en LAN privada, el servidor HTTP interno en loopback y diversas páginas/CDNs web requieren HTTP plano, mientras fija `cleartextTrafficPermitted="false"` en `<domain-config>` para endpoints conocidos:
  - **`app/src/main/res/xml/network_security_config.xml`**: `raw.githubusercontent.com`, `github.com`, `vimeo.com`, `dailymotion.com`, `vk.com`, `vk.ru`, `vkvideo.ru`.

### Conexiones salientes resumidas por edición

- Páginas web visitadas por el usuario (incluidos los buscadores Google/Bing/DuckDuckGo), `raw.githubusercontent.com` para actualizar la lista HaGeZi Pro, y las APIs públicas/embeds de VK, Dailymotion y Vimeo únicamente cuando el usuario reproduce un video de esos sitios (más la red local hacia los Smart TVs).
