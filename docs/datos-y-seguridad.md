# Datos, persistencia, seguridad y privacidad

Este documento detalla cómo almacena información Castly en el dispositivo, las políticas de respaldo de Android, las protecciones de red y privacidad implementadas en código y la justificación de los permisos declarados.

---

## 1. Mapa completo de almacenamiento local

| Dato | Mecanismo | Ubicación / Archivo | Límite / Vigencia | Respaldo Android (`allowBackup`) |
|---|---|---|---|---|
| **Sitios favoritos** | Room (`AppDatabase` v2) | Base SQLite `"castly_database"` | Sin límite fijo | Incluido |
| **Preferencias de la app** | `SharedPreferences` | `"castly_settings"` (`MODE_PRIVATE`) | 13 claves (incl. últimas 5 TVs y calidad por TV) | Incluido |
| **Historial de envíos** | Archivo plano UTF-8 | `filesDir/historial_de_envios.txt` | Máximo `20` entradas (`MAX_ENTRIES`) | **Excluido** (`backup_rules.xml` y `data_extraction_rules.xml`) |
| **Último informe al TV** | Archivo plano UTF-8 | `filesDir/ultimo_envio_al_tv.txt` | Última sesión de cast | Incluido (en `filesDir`) |
| **Lista remota AdBlock** | Archivo texto plano | `filesDir/adblock/hagezi-pro.txt` | Renovación automática cada `7 días` | Incluido (regenerable) |
| **Sesión de navegación** | Android WebView | Cookies (`CookieManager`), `WebStorage`, caché HTTP | Limpiable desde Ajustes | — |
| **Cola de reproducción** | `CastQueue` (memoria) | `StateFlow` en proceso | Máximo `30` videos (no persistente) | — |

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
- `addFavorite(title, url, category)` recorta espacios, antepone `"https://"` si falta esquema y guarda con `OnConflictStrategy.REPLACE` (consultas ordenadas por `sortOrder ASC, title ASC`).

---

## 3. Historial, cola y preferencias (`data/history/`, `data/settings/`)

### 3.1 `CastHistory` (`filesDir/historial_de_envios.txt`)

- **Formato**: 1 línea por envío con 9 campos separados por `\t` (escapando `\`, `\t` y `\n`):
  `castAtMs \t title \t pageUrl \t streamUrl \t type.name \t deviceName \t headers \t positionMs \t durationMs`
  (retrocompatible al leer líneas antiguas de 7 campos con progreso en `0`).
- **Sanitización de cookies (`S-4`)**: `KEPT_HEADERS = setOf("referer", "origin", "user-agent")`. Nunca guarda cabeceras `Cookie`. Al iniciar en `CastlyApp.onCreate()`, si detecta `"cookie\u0002"` de versiones antiguas en disco, reescribe el archivo eliminándolas.
- **Lógica de reanudación (`resumePoint`)**: retorna la posición guardada solo cuando `durationMs > 0 && positionMs >= 30_000L && positionMs < durationMs - 60_000L` (evita mostrar "continuar" en videos apenas empezados, en transmisiones en vivo o en videos ya terminados).
- **Exclusión de copias de seguridad**: `app/src/main/res/xml/backup_rules.xml` (Android ≤ 11) y `app/src/main/res/xml/data_extraction_rules.xml` (Android 12+, `cloud-backup` y `device-transfer`) excluyen explícitamente `<exclude domain="file" path="historial_de_envios.txt" />`.
- **Borrado integrado**: la acción *"Borrar datos de navegación"* en `SettingsScreen` limpia simultáneamente `CastHistory.clear()`, `CookieManager.removeAllCookies`, `WebStorage.deleteAllData()` y la caché HTTP del `WebView`.

### 3.2 `CastQueue` (en memoria)

- Lista FIFO atómica (`MutableStateFlow<List<VideoUrl>>`) con tope `MAX_ITEMS = 30`.
- Deduplica por `pageUrl` (si existe) o por `url`; `remove(video)` compara por `url` para evitar desfasajes de índice ante avances concurrentes (`C-8`).

### 3.3 Catálogo de preferencias (`AppSettings` — `"castly_settings"`)

| Clave en `SharedPreferences` | Tipo | Default | Propósito |
|---|---|---|---|
| `open_browser_on_start` | `Boolean` | `false` | Abre directo en el buscador configurado si ya pasó el onboarding y no hay link compartido. |
| `search_engine` | `String` | `"GOOGLE"` | Buscador: `GOOGLE`, `DUCKDUCKGO` o `BING`. `resolveInput` antepone `https://` a dominios con punto sin espacios o busca en el motor elegido. |
| `adblock_enabled` | `Boolean` | `true` | Activa el bloqueo por dominio y CSS en `WebView`. |
| `diagnostics_mode` | `Boolean` | `false` | Habilita `RequestLog` y el botón de inspección de peticiones en el navegador. |
| `app_theme` | `String` | `"LIGHT"` | Tema activo (`LIGHT` o `DARK`; cualquier otro valor guardado vuelve a `LIGHT`). |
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
| **S-1** | Servidor HTTP local (`MediaStreamServer`) | Filtro estricto `allowedClient` (sin TV elegido solo atiende loopback e IP propia; con TV elegido rechaza cualquier otra IP externa). IDs de sesión UUIDv4 de 128 bits. `ThreadPoolExecutor` acotado a `48` hilos. Tope de `100` cabeceras HTTP, líneas de `8192` caracteres y timeout de lectura de `15 s`. |
| **S-2** | Puente JS (`VideoSnifferClient`) | `isPublicMediaUrl()` valida esquema (`http`/`https`/`ws`/`wss`) y bloquea `localhost`, `*.local`, `*.lan`, IPv4 privadas/reservadas (`10/8`, `127/8`, `0/8`, `169.254/16`, `172.16/12`, `192.168/16`, `100.64/10`, `>=224/4`) e IPv6 locales (`::1`, `fe80*`, `fc*`/`fd*`, `::ffff:*`). |
| **S-4** | Historial y backup | Exclusión de `Cookie` en `CastHistory` (más migración automática de archivos legados) y exclusión de `historial_de_envios.txt` en `backup_rules.xml` y `data_extraction_rules.xml`. |
| **S-6** | Logs en release (`proguard-rules.pro`) | R8 aplica `-assumenosideeffects` para eliminar `Log.v`, `Log.d` y `Log.i` en builds `release` (conserva `w` y `e`). |
| **S-8** | Descubrimiento SSDP (`SsdpDiscovery`) | `sameDevice()` exige que todo `controlURL` resuelto pertenezca al mismo host que `locationUrl` o la IP del remitente SSDP, bloqueando redirecciones SOAP hacia terceros equipos de la LAN. |
| **WebView** | Navegador (`BrowserScreen`, `BrowserIdentity`) | Oculta `X-Requested-With`, desactiva `javaScriptCanOpenWindowsAutomatically`, bloquea esquemas no-HTTP (`intent://`, `market://`) en `shouldOverrideUrlLoading` y restringe popups en `onCreateWindow`. |
| **Sin telemetría** | General | Sin analíticas, sin crash reporting remoto, sin cuentas ni servidores del autor. `PhoneInfo` no lee SSID/BSSID para no requerir permisos de ubicación. |

---

## 5. Permisos de Android y conexiones de red (`AndroidManifest.xml`)

La aplicación declara exactamente **8 permisos** (y ningún bloque `<queries>`):

| Permiso | Uso real en Castly |
|---|---|
| `INTERNET` | Navegación WebView, resolvers directos, descarga de streams para el TV y actualización semanal de HaGeZi Pro. |
| `ACCESS_NETWORK_STATE` | Verificar en `LanNetwork` la red Wi-Fi/Ethernet activa, detectar si hay VPN y mostrar el estado en `NoTvHelp`/`PhoneInfo`. |
| `ACCESS_WIFI_STATE` | Consultar banda Wi-Fi, RSSI y velocidad de enlace para `PhoneInfo`/`CastReport` (sin ubicación). |
| `CHANGE_WIFI_MULTICAST_STATE` | Adquirir `MulticastLock` durante `SsdpDiscovery.search` para recibir anuncios SSDP `239.255.255.250:1900`. |
| `FOREGROUND_SERVICE` y `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | Mantener vivo el servidor HTTP local y la `MediaSession` en `CastPlaybackService` en segundo plano (Android 15+ limita `dataSync`, por eso se usa `mediaPlayback`). |
| `WAKE_LOCK` | Retener `PARTIAL_WAKE_LOCK` (renovado cada 2 h) durante un envío para que la CPU no suspenda el streaming mientras la pantalla está apagada. |
| `POST_NOTIFICATIONS` | Mostrar la notificación multimedia con controles en Android 13+ (solicitado bajo demanda al presionar `"Enviar al TV"`). |

- **Tráfico en texto plano (`android:usesCleartextTraffic="true"`)**: habilitado en `<application>` sin `network_security_config` restringido debido a que el protocolo UPnP/DLNA y el servidor local `MediaStreamServer` en la LAN operan sobre HTTP plano, al igual que diversas fuentes web reproducidas en el navegador. (Está registrado como punto de endurecimiento futuro acotarlo mediante `network_security_config` para la LAN.)

### Conexiones salientes

- Páginas web visitadas por el usuario (incluidos los buscadores Google/Bing/DuckDuckGo), `raw.githubusercontent.com` para actualizar la lista HaGeZi Pro, y las APIs públicas/embeds de VK, Dailymotion y Vimeo únicamente cuando el usuario reproduce un video de esos sitios (más la red local hacia los Smart TVs).
