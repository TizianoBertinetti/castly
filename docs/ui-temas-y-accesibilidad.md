# Interfaz, navegación, temas y accesibilidad

Castly utiliza **Jetpack Compose + Material 3** en una arquitectura de actividad única (`MainActivity`), combinando pantallas declarativas, hojas modales compartidas y un sistema de diseño de tres temas (`LIGHT`, `DARK` y `SYSTEM`).

---

## 1. Mapa de navegación y flujos de entrada

### 1.1 Grafo de navegación (`ui/navigation/CastlyNavHost.kt`)

```mermaid
flowchart TD
    START["Inicio en MainActivity"] -->|"onboardingCompleted = false"| ONB["Routes.ONBOARDING (OnboardingScreen)"]
    START -->|"onboardingCompleted = true"| MAIN["Routes.MAIN (MainScreen)"]
    ONB -->|"Saltar / Empezar"| MAIN

    MAIN -->|"Tocar sitio, buscar o abrir navegador"| BROW["Routes.BROWSER_WITH_URL (BrowserScreen)"]
    MAIN -->|"openBrowserOnStart = true (1ra vez tras arranque)"| BROW
    START -.->|"Intent ACTION_SEND (SharedLink + resolveInput)"| BROW

    subgraph MAIN_TABS["Pestanas de MainScreen"]
        T_INI["INICIO (HomeScreen)"]
        T_AJU["AJUSTES (SettingsScreen)"]
    end

    MAIN --- MAIN_TABS
    T_AJU -.->|"Politica de privacidad"| BROW
    BROW -->|"Boton Home o Atras"| MAIN
    START -.->|"Overlay global sobre todo el grafo"| FAIL["CastFailureDialog"]
```

| Ruta | Constante | Parámetros | Comportamiento |
|---|---|---|---|
| `"onboarding"` | `Routes.ONBOARDING` | — | Se muestra en el primer uso; al terminar navega a `main` con `popUpTo(..., inclusive = true)`. |
| `"main"` | `Routes.MAIN` | — | Contenedor principal con barra inferior (`MainTab`), `AnimatedContent` + `rememberSaveableStateHolder()`, `MiniPlayer` y `SnackbarHost`. |
| `"browser?url={url}"` | `Routes.BROWSER_WITH_URL` | `url: String?` (codificado con `Uri.encode`) | Abre `BrowserScreen` con transiciones direccionales en `CastlyNavHost`. Ante `ACTION_SEND`, hace `popUpTo` a la raíz para reemplazar cualquier instancia previa sin apilar dos `WebView`. |

### 1.2 Flujos especiales de arranque

- **Arranque sin parpadeo y Edge-to-Edge (`MainActivity.kt`)**: antes de `super.onCreate()`, invoca `setTheme(...)` con el estilo XML correspondiente (`Theme.Castly`, `Theme.Castly.Light`, `Theme.Castly.Dark` o el modo del sistema). En runtime, `applySystemBars(theme)` aplica barras transparentes e íconos oscuros o claros según corresponda.
- **Abrir directo en el navegador (`openBrowserOnStart`)**: `CastlyNavHost` controla la navegación automática con `rememberSaveable { mutableStateOf(false) }` para no reabrir el navegador al rotar la pantalla ni pisar un enlace compartido por `ACTION_SEND`.
- **Enlaces compartidos (`ACTION_SEND` con `text/plain`)**: `MainActivity` extrae el enlace con `SharedLink.find(text)` o lo resuelve como dominio/búsqueda vía `AppSettings.resolveInput`, y `CastlyNavHost` lo abre automáticamente en `BrowserScreen`.

---

## 2. Catálogo de pantallas, hojas y componentes

### 2.1 `OnboardingScreen` (`ui/onboarding/OnboardingScreen.kt`)

- Pager horizontal de 3 pasos estáticos (`Videos a tu Smart TV`, `Misma red Wi-Fi`, `Cómo mandar`).
- Botón superior `"Saltar"`, indicador animado por píldora, soporte de `BackHandler` para retroceder entre páginas y botón inferior de `48.dp` (`"Siguiente"` / `"Empezar"`).

### 2.2 `MainScreen` (`ui/main/MainScreen.kt`)

- **Pestañas**: `Inicio` y `Ajustes`. Preserva el estado de cada pestaña mediante `rememberSaveableStateHolder()` dentro de `AnimatedContent`.
- **`SnackbarHost` compartido**: inyecta `showSnackbar` a `HomeScreen` y `SettingsScreen`, descartando cualquier snackbar visible antes de mostrar el nuevo.
- **Barra inferior apilada**: muestra `AnimatedVisibility(castSession.isCasting) { MiniPlayer(...) }` encima de `NavigationBar`. Controla la apertura de `RemoteControlSheet` y `"Cambiar TV"` (`CastDeviceSheet`).

### 2.3 `HomeScreen`, `HomeViewModel`, `RecentCasts` y `FaviconStore` (`ui/home/`, `data/favicons/`)

- **Encabezado compacto (`HomeHeader`)**: fondo `themedHeader()`, marca `"CASTLY"` (`BrandTitle`), texto rotado estilo Minecraft (`SplashText`) y accesos rápidos circulares a **`Transmitir pantalla`** (`ScreenMirrorSheet`), **Video del celular** (SAF) y **Listas IPTV** (`.m3u`). Al tocar el splash cambia de frase (`Splashes.next`).
- **Grilla de 2 columnas con mini-logos web**: `SearchBar`, `RecentCastsRow`, `CategoryChipsRow`, tarjetas `SiteCard` y `AddSiteCard` comparten un único `LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 152.dp))` usando `GridItemSpan(maxLineSpan)` en las secciones superiores. Cada tarjeta muestra el favicon del sitio obtenido de forma perezosa y persistido por **`FaviconStore`** (`filesDir/favicons/`, excluido de backup).
- **Buscador (`SearchBar`)**: campo pill con `ImeAction.Go`, botón de envío explícito (`ArrowForward`) y botón limpiar (`Close`) al escribir, además de acceso directo para abrir el navegador.
- **Envíos recientes (`RecentCastsRow`)**: carrusel `LazyRow` alimentado por `CastHistory.entries` con miniatura/favicon, barra de progreso y `"Quedó en mm:ss"` cuando aplica `resumeAtMs`. Incluye botón visible `MoreVert` (`"Mandar al TV"` / `"Seguir desde mm:ss"`, `"Desde el principio"`, `"Agregar a la cola"`, `"Abrir la página"`, `"Sacar de la lista"`) además de pulsación larga. Si `castToLastTv` está activo y el último TV responde rápido, envía directo con Snackbar; si no, abre `CastDeviceSheet`.
- **Sitios guardados y edición**:
  - Usa `hasAnyFavorite: StateFlow<Boolean?>` inicializado en `null` para evitar parpadeo vacío mientras carga Room.
  - Menú contextual `MoreVert` en `SiteCard` con `"Editar"` y `"Eliminar"`; el diálogo `SiteDialog` (agregar/editar) usa `ExposedDropdownMenuBox` (`MenuAnchorType.PrimaryNotEditable`).

### 2.4 `BrowserScreen`, `BrowserViewModel`, `BrowserTabsSheet`, `DetectedVideosSheet` y `InlineVideoPreview` (`ui/browser/`)

- **`BrowserViewModel`**: coordina las pestañas (`BrowserTabManager`, hasta 6), el sniffer (`WEBSOCKET > HLS > MP4 > DASH > UNKNOWN`, tope 12 subtítulos), la resolución directa (`PageVideoResolver`) y la captura real de progreso (`onProgressChanged`) y favicons (`onReceivedIcon` -> `FaviconStore.save`).
- **`BrowserScreen`**:
  - `AndroidView(webView)` recreable ante crash de render (`key(renderGeneration)` + `restoreUrl`), barra de progreso real, badges en la barra URL visibles **solo cuando están activos** (modo sitio de escritorio o AdBlock pausado en el sitio), y gesto horizontal (`detectHorizontalDragGestures`) sobre la barra URL para cambiar rápido entre pestañas abiertas.
  - **Ahorro de batería y límite de RAM en WebViews**: las pestañas inactivas pausan `<video>`/`<audio>` del DOM y ejecutan `webView.onPause()` al cambiar de pestaña; `BrowserScreen` conserva como máximo **`MAX_LIVE_WEBVIEWS = 3`** WebViews vivos en paralelo (guardando la URL en `restoreUrls` al desalojar los más antiguos y sin evictar nunca mientras `PageRelay.isActive()` esté en curso); al iniciar un casteo pausan los reproductores multimedia de la página para no decodificar en pantalla simultáneamente; y ante `Lifecycle.Event.ON_PAUSE` pausan WebViews y timers globales (garantizando `resumeTimers()` en `ON_RESUME`/`onDispose`).
  - **Barra acoplada de videos detectados**: aparece acoplada al pie al detectar **1 o más** videos en la pestaña actual con acceso directo al envío rápido, contador tabular o apertura de `DetectedVideosSheet` (además de acceso al selector múltiple y `"A la cola"` cuando hay cast activo).
  - **`BrowserTabsSheet`**: grilla de **2 columnas** mostrando mini-logo, título, host, estado de video detectado y cierre rápido de pestañas.
- **`DetectedVideosSheet` + `InlineVideoPreview` + `VideoThumbnailFetcher`**:
  - Encabezado en tipo oración **`"Videos detectados"`** con contador `.tabular()` y botón **"Limpiar"** (además de botón individual para quitar un stream puntual de la lista).
  - **`VideoThumbnailFetcher`** (`core/stream/VideoThumbnailFetcher.kt`): caché LRU de 24 entradas, `Semaphore(2)`, timeout de `3,5 s` y descarga acotada a `2,5 MB` para extraer miniaturas 16:9 y duración de archivos locales, MP4 remotos y streams HLS no cifrados (eligiendo variantes `240p..480p` con `pickPreviewVariant`). Limpia cachés RAM (`VideoThumbnailFetcher.clearMemoryCache()` y `FaviconStore.clearMemoryCache()`) ante avisos de presión de memoria (`CastlyApp.onTrimMemory`/`onLowMemory`).
  - Cada tarjeta muestra miniatura 16:9 (`96×54.dp`) con overlay play/pause y píldora `m:ss` / `h:mm:ss` / `"EN VIVO"`, badge `"Activo"` cuando está seleccionado, estado de verificación si se sondeó y fila horizontal de chips visibles: **`Preview`/`Ocultar`**, **`Enviar`/`A la cola`**, **`Verificar`**, **`Externo`** y **`Copiar`**.
  - Al tocar **`Preview`** o la miniatura se despliega un único **`InlineVideoPreview`** basado en **Media3 (`1.5.1`) `ExoPlayer`** con `OkHttpDataSource` (reutilizando `UpstreamClient.sharedOkHttpClient()`, cookies de `CookieManager` y `CastManager.upstreamHeadersForPreview`), soporte de streams divididos (`MergingMediaSource`), arranque silenciado, botón **`+15s`**, reloj `.tabular()`, toggle `Mudo`/`Sonido`, observación de ciclo de vida (`ON_PAUSE`) y liberación garantizada antes de enviar al TV. Los streams `WEBSOCKET` muestran un recuadro informativo sin instanciar reproductor.

### 2.6 Hojas y diálogos de cast (`ui/cast/`, `ui/components/`)

- **`CastDeviceSheet`**: encabezado en tipo oración (**`"Enviar al TV"`** / **`"Cambiar TV"`**) y píldora `"Buscar"`; tarjeta resumen del video con miniatura 16:9 + botón `"Cambiar (idx/total)"` y selector inline con mini-miniaturas; tarjeta `"Opciones de reproducción"` envolviendo `StreamChoicePicker` (incluyendo archivo `.srt`/`.vtt` local y desfase en vivo); 2 tarjetas **skeleton** pulsantes durante el descubrimiento (respetando `ANIMATOR_DURATION_SCALE`); y lista de TVs con badge `"Último usado"`, calidad guardada (`"720p"`) y consejos de `NoTvHelp` si no aparecen dispositivos. Mantiene las banderas `qualityTouched`, `audioTouched` y `subtitlesTouched`.
- **`ScreenMirrorSheet`**: accesible desde el botón `Icons.AutoMirrored.Filled.ScreenShare` de `HomeHeader`; permite elegir resolución (`720p · fluida` o `540p · menos batería`), activar `"Incluir audio interno"` en Android 10+ (pidiendo `RECORD_AUDIO` bajo demanda con degradación limpia a solo video si se niega), advierte la latencia habitual de 2–6 s por DLNA y pantalla negra en apps con `FLAG_SECURE`, solicita permiso `MediaProjection` por TV y ofrece acceso rápido al `"Cast inalámbrico del sistema (Miracast)"` (`Settings.ACTION_CAST_SETTINGS`).
- **`RemoteControlSheet`**: encabezado con título y botón **`"Cambiar TV"`**, banner `"Siguió desde mm:ss"`, slider con burbuja flotante de tiempo al arrastrar (`.tabular()`), controles **`Anterior`** (`SkipPrevious`) / `Replay10` / Play-Pause / `Forward10` / **`Siguiente`** (`SkipNext`), volumen `0..100` con lectura tabular, dock compacto de **4 botones** (`Saltos`, `Pistas`, `Temporizador`, `Cola`) y botón fijo inferior de detención (`"Detener transmisión"`). Cuando `isScreenMirroring == true`, oculta `"Cambiar TV"`, Play/Pause, saltos y cola para mostrar estado `"Transmitiendo pantalla"`, volumen, timer de minutos y `"Detener transmisión"`.
  - **`Anterior` con memoria de 3 minutos (`CastSessionEngine`)**: al saltar manualmente a un video nuevo o usar `Siguiente`, guarda un `PreviousCastSnapshot` con el stream anterior y su posición durante `PREVIOUS_CAST_TTL_MS = 180_000L` ms (3 minutos), limpiándolo automáticamente al vencer o al detener la sesión. Al tocar `Anterior`, vuelve a ese stream desde su posición guardada y antepone el stream actual a la cola (`CastQueue.prepend`).
- **`MiniPlayer`**: barra estilo **cápsula** sobre la navegación inferior o barra del navegador, con acceso directo a `RemoteControlSheet` y botón Play/Pause (reemplazado por botón rojo `"Detener transmisión"` cuando `isScreenMirroring == true`).
- **`CastFailureDialog`**: modal global con diagnóstico `CastReport.diagnose()`, **`"Reintentar"`**, `"Compartir informe"` y `"Cerrar"`.

### 2.7 `SettingsScreen` (`ui/settings/SettingsScreen.kt`)

Organizado por grupos accesibles (`SwitchRow`, `ClickRow` y selector visual de tema con miniaturas de paleta y `leadingIcon`):

1. **Apariencia**: tarjetas visuales para elegir `"Tema"` (`LIGHT`, `DARK` y `SYSTEM`).
2. **Al abrir la app**: `"Abrir directo en el navegador"`.
3. **Envío al TV**: `"Mandar directo a la última TV"`, `"Subtítulos en español"` y `"Batería en segundo plano"` (muestra estado vía `PowerManager.isIgnoringBatteryOptimizations` refrescado en `ON_RESUME` y abre los ajustes del sistema sin solicitar permisos nuevos).
4. **Navegador**: `"Buscador"`, `"Bloquear publicidad"`, `"Actualizar lista de bloqueo"` y `"Borrar datos de navegación"`.
6. **Avanzado**: `"Mandar informe del último envío al TV"`, `"Modo diagnóstico"`.
7. **Acerca de**: versión + `BuildConfig.BUILD_ID`, `"Ayuda"`, `"Licencias"` (AndroidX, Compose, Media3, ZXing, mpegts.js, Coroutines y OkHttp) y `"Política de privacidad"`.

---

## 3. Sistema de diseño, temas y recursos (`ui/theme/`, `res/`)

### 3.1 Paletas y temas (`Color.kt`, `Palettes.kt`, `Theme.kt`, `themes.xml`)

Castly define **3 modos de tema** (`LIGHT`, `DARK` y `SYSTEM` con Material You / color dinámico en Android 12+ (`API 31+`) y respaldo automático en versiones anteriores):

| Token / Rol | `COLON` (en el código, no se ofrece) | `LIGHT` (Claro, default) | `DARK` (Oscuro) |
|---|---|---|---|
| **Ventana XML (`themes.xml`)** | `Theme.Castly` (`#000000`) | `Theme.Castly.Light` (`#F6F7FA`) | `Theme.Castly.Dark` (`#0B0E14`) |
| `background` | `#0B0B0B` (`ColonBlack`) | `#F6F7FA` (gris mineral) | `#0B0E14` (grafito azulado) |
| `surfaceContainer` / `surfaceVariant` | `#161616` / `#1C1C1C` | `#FFFFFF` / `#EDF0F7` | `#141923` / `#1D2432` |
| `primary` / `accentText` | `#D4001A` (`ColonRed`) / `#FF6B6B` | `#2563EB` (cobalto) / `#1D4ED8` | `#60A5FA` (azul luminoso) / `#7AB8FF` |
| `onSurface` / `onSurfaceVariant` | `#F2F2F2` / `#AFAFAF` | `#151923` / `#566074` | `#EEF2F8` / `#9BA7BE` |
| `Castly.colors.bar` / `field` | `#161616` / `#1C1C1C` | `#FFFFFF` / `#EFF2F8` | `#10141D` / `#19202D` |
| `Castly.colors.headerBg` / `headerAccent` | `#0B0B0B` (diagonal) / `#FFFFFF` | `#2563EB` / `#FFFFFF` | `#162238` / `#60A5FA` |
| `Castly.colors.hasSplitHeader` | `true` (corte diagonal rojinegro) | `false` | `false` |

- **`CastlyColors.kt`**: expone los 12 tokens en uso (`bar`, `field`, `divider`, `primaryPressed`, `accentText`, `headerBg`, `onHeader`, `headerAccent`, `headerMuted`, `fieldBorder`, `isLight`, `hasSplitHeader`); los esquemas fijan `surfaceTint = Color.Transparent`.
- **`Type.kt` y `Shapes.kt`**: mantiene `BrandTitle` (`sans-serif-condensed` `26.sp`, `letterSpacing = 2.sp`), incorpora **`TabularStyle` / `.tabular()`** (`fontFeatureSettings = "tnum"`) para relojes, contadores y badges numéricos, y define `CastlyShapes` (`12/16/24/32.dp`).

### 3.2 Recursos visuales (`app/src/main/res/`)

- **Ícono adaptativo de launcher (`mipmap-anydpi/`)**: fondo tinta oscuro (`#23211D`), celular emisor en coral (`#E06A50`) enviando ondas hacia el televisor receptor con botón Play en papel (`#F2EEE6`), más capa monocroma para íconos temáticos de Android 13+.
- **Íconos vectoriales de notificación (`drawable/`)**: `ic_stat_castly.xml`, `ic_notif_play.xml`, `ic_notif_pause.xml`, `ic_notif_stop.xml`, `ic_notif_rewind.xml` y `ic_notif_forward.xml`.
- **Textos (`values/strings.xml`)**: define `app_name = Castly`; las cadenas de interfaz están escritas en código Kotlin en castellano.

---

## 4. Accesibilidad y pulido UX

- **Contraste WCAG AA y legibilidad**: tokens calibrados en `LightPalette` y `DarkPalette`, controles de preview inline separados sobre superficie sólida fuera del viewport 16:9 y relojes tabulares `.tabular()`.
- **TalkBack y semántica**: descripciones y `stateDescription` dinámicas en sliders/controles de `RemoteControlSheet`, filas accesibles (`Role.Switch` / `Role.RadioButton`), `onClickLabel` en miniaturas de `DetectedVideosSheet`, tarjetas de `CastDeviceSheet`, `MiniPlayer` y `SplashText`.
- **Respeto por preferencias del sistema**: `SplashText`, `CastFab` y los skeletons de carga en `CastDeviceSheet` consultan `Settings.Global.ANIMATOR_DURATION_SCALE == 0f` para desactivar animaciones cuando se redujo el movimiento.
- **Áreas táctiles y adaptabilidad**: objetivo mínimo táctil de `48.dp` en botones principales y controles de reproducción, `verticalScroll` + `navigationBarsPadding()` en hojas modales y layouts adaptativos de 2 columnas en Inicio y Pestañas.
