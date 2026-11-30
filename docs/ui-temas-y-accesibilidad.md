# Interfaz, navegación, temas y accesibilidad

Castly utiliza **Jetpack Compose + Material 3** en una arquitectura de actividad única (`MainActivity`), combinando pantallas declarativas, hojas modales compartidas y un sistema de diseño propio de tres temas.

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
| `"main"` | `Routes.MAIN` | — | Contenedor principal con barra inferior (`MainTab`), `MiniPlayer` y `SnackbarHost`. |
| `"browser?url={url}"` | `Routes.BROWSER_WITH_URL` | `url: String?` (codificado con `Uri.encode`) | Abre `BrowserScreen`. Ante `ACTION_SEND`, hace `popUpTo` a la raíz para reemplazar cualquier instancia previa sin apilar dos `WebView`. |

### 1.2 Flujos especiales de arranque

- **Arranque sin parpadeo y Edge-to-Edge (`MainActivity.kt`)**: antes de `super.onCreate()`, invoca `setTheme(...)` con el estilo XML correspondiente (`Theme.Castly`, `Theme.Castly.Light` o `Theme.Castly.Dark`). En runtime, `applySystemBars(theme)` aplica barras transparentes e íconos oscuros (`LIGHT`) o claros (`DARK`).
- **Abrir directo en el navegador (`openBrowserOnStart`)**: `CastlyNavHost` controla la navegación automática con `rememberSaveable { mutableStateOf(false) }` para no reabrir el navegador al rotar la pantalla ni pisar un enlace compartido por `ACTION_SEND`.
- **Enlaces compartidos (`ACTION_SEND` con `text/plain`)**: `MainActivity` extrae el enlace con `SharedLink.find(text)` o lo resuelve como dominio/búsqueda vía `AppSettings.resolveInput`, y `CastlyNavHost` lo abre automáticamente en `BrowserScreen`.

---

## 2. Catálogo de pantallas, hojas y componentes

### 2.1 `OnboardingScreen` (`ui/onboarding/OnboardingScreen.kt`)

- Pager horizontal de 3 pasos estáticos (`Videos a tu Smart TV`, `Misma red Wi-Fi`, `Cómo mandar`).
- Botón superior `"Saltar"`, indicador animado por píldora, soporte de `BackHandler` para retroceder entre páginas y botón inferior de `48.dp` (`"Siguiente"` / `"Empezar"`).

### 2.2 `MainScreen` (`ui/main/MainScreen.kt`)

- **Pestañas**: `Inicio` y `Ajustes`.
- **`SnackbarHost` compartido**: inyecta `showSnackbar` a `HomeScreen` y `SettingsScreen`, descartando cualquier snackbar visible antes de mostrar el nuevo.
- **Barra inferior apilada**: muestra `AnimatedVisibility(castSession.isCasting) { MiniPlayer(...) }` encima de `NavigationBar`. Controla la apertura de `RemoteControlSheet`.

### 2.3 `HomeScreen`, `HomeViewModel`, `RecentCasts` y `Splashes` (`ui/home/`)

- **Encabezado (`HomeHeader`)**: fondo diagonal `themedHeader()` (`104.dp` + `statusBarsPadding`), marca `"CASTLY"` (`BrandTitle`) y texto rotado estilo Minecraft (`SplashText`, en `SplashYellow #FFEB3B` con sombra dura). Al tocar el splash cambia de frase en días comunes (`Splashes.next`).
- **Buscador (`SearchBar`)**: campo pill con `ImeAction.Go` (resuelve URL o búsqueda vía `AppSettings.resolveInput`) y botón rápido para abrir el navegador.
- **Envíos recientes (`RecentCastsRow`)**: carrusel `LazyRow` (`240.dp` por tarjeta) alimentado por `CastHistory.entries`. Muestra barra de progreso y `"Quedó en mm:ss"` cuando aplica `resumeAtMs`, o `"host · dispositivo"`. Incluye botón visible `MoreVert` (`"Mandar al TV"` / `"Seguir desde mm:ss"`, `"Desde el principio"`, `"Agregar a la cola"`, `"Abrir la página"`, `"Sacar de la lista"`) además de pulsación larga. Si `castToLastTv` está activo y el último TV responde en `< 1-3 s`, envía directo con Snackbar; si no, abre `CastDeviceSheet`.
- **Sitios guardados**:
  - Usa `hasAnyFavorite: StateFlow<Boolean?>` inicializado en `null` para evitar que parpadee la pantalla vacía mientras carga Room.
  - Estado vacío: ofrece `"Abrir el buscador"` + `"Agregar a mano"`.
  - Con sitios guardados: fila de chips de `FavoriteCategory` (`Todos`, `Películas`, `Series`, `Deportes`, `TV en vivo`, `Otros`) + grilla adaptativa `LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 100.dp))` con `SiteCard` (avatar circular, botón visible `MoreVert`, menú/diálogo de borrado) + `AddSiteCard`.


### 2.5 `BrowserScreen`, `BrowserViewModel` y `RequestLogSheet` (`ui/browser/`)

- **`BrowserViewModel`**: recibe `PageState` y callbacks del sniffer, resuelve sitios soportados (`PageVideoResolver`), aplica las prioridades del sniffer (`WEBSOCKET > HLS > MP4 > DASH > UNKNOWN`, ventana HLS 8 s, tope 12 subtítulos) y emite eventos de un solo disparo (`ShowError`, `StartCasting`, `ChooseTv`, `SentToLastTv`).
- **`BrowserScreen`**:
  - Barra de progreso superior de `3.dp`, `AndroidView(webView)` recreable ante crash de render (`key(renderGeneration)`), `SnackbarHost` en la parte inferior (con acción `"Cambiar TV"` al enviar directo a última TV), píldora `"Buscando el video…"` mientras resuelve un sitio soportado.
  - Botón flotante dinámico (`BottomEnd`): `CastFab` (`"Enviar al TV"` / `"Buscando la TV…"`, con pulso de 3 latidos al aparecer un video) o `QueueFab` (`"A la cola"`) cuando ya hay una sesión activa.
  - Al tocar `"Enviar al TV"` en Android 13+, solicita `POST_NOTIFICATIONS` la primera vez (`askNotificationsThen`), procediendo igualmente aunque el usuario lo deniegue.
  - **Barra inferior (`BrowserBottomBar`)**: línea superior de `2.dp` en `primary`, botones `Home`, `ArrowBack`, `ArrowForward` (aparece solo si `canGoForward`), campo URL pill (oculta `https://`, `http://` y `www.`), botón condicional `BugReport` (solo si `diagnosticsMode == true` → abre `RequestLogSheet`), toggle favorito `Star`/`StarBorder` y `Close`/`Refresh`.

### 2.6 Hojas y diálogos de cast (`ui/cast/`, `ui/components/`)

- **`CastDeviceSheet`**: encabezado `"ENVIAR AL TV"`, subtítulo descriptivo (`"Video en vivo · dominio"` / `"Video · dominio"`), sondeo en paralelo de `StreamOptions` (`CastManager.probeOptions`), selector `StreamChoicePicker` y lista de TVs en descubrimiento progresivo (colocando arriba `lastLocation` con `"La última que usaste"`). El flag `choiceTouched` preserva la calidad recordada individualmente por cada TV en `AppSettings.qualityFor` salvo que el usuario haya movido manualmente el selector en la hoja. Si no aparecen TVs, renderiza los consejos contextuales de **`NoTvHelp`** (sin Wi-Fi, VPN activa, distinta subred `/24`, bandas 2.4/5 GHz).
- **`StreamChoicePicker`**: renderiza solo opciones disponibles (oculta filas vacías): `Calidad` (`Auto` + alturas), `Audio` (`Auto` + idiomas), `Subtítulos` (`No` / `Español`).
- **`RemoteControlSheet`**: `ModalBottomSheet` con `verticalScroll` (usable en horizontal), header diagonal, badge de calidad (muestra `"· automática"` si `choice.maxHeight == null`), banner `"Siguió desde mm:ss"` + `"Desde el principio"`, `Slider` de tiempo (dispara `seekTo` solo en `onValueChangeFinished` para no rearmar HLS durante el arrastre; reemplaza por punto + `"EN VIVO"` cuando `!canSeek`), controles `Replay10` / Play-Pause `88.dp` / `Forward10`, `Slider` de volumen `0..100` en vivo (o `"--"` si falta `RenderingControl`), desplegable `"Calidad, audio y subtítulos"`, sección `"A continuación"` (`CastQueue`) y `"Detener transmisión"`.
- **`MiniPlayer`**: barra compacta persistente sobre la navegación inferior o barra del navegador; muestra estado (`"Cargando en …"`, `"En vivo · …"`, `"En …"`), botones Play/Pause y Stop, progreso y acceso directo a `RemoteControlSheet`.
- **`CastFailureDialog`**: modal global ante fallos con título, consejo explicativo de `CastReport.diagnose()` y botón `"Mandar informe"` (`ACTION_SEND`).

### 2.7 `SettingsScreen` (`ui/settings/SettingsScreen.kt`)

Sin ViewModel propio (observa directamente `AppSettings`, `AdBlockEngine.status` ), organizado en 6 grupos:

1. **Apariencia**: selector modal de `"Tema"` (Claro u Oscuro).
2. **Al abrir la app**: `"Abrir directo en el navegador"`.
3. **Envío al TV**: `"Mandar directo a la última TV"`, `"Subtítulos en español"`.
4. **Navegador**: `"Buscador"` (Google, DuckDuckGo, Bing), `"Bloquear publicidad"`, `"Actualizar lista de bloqueo"` (conteo de dominios en `Locale("es", "AR")` + antigüedad HaGeZi Pro) y `"Borrar datos de navegación"` (limpia `CastHistory`, `CookieManager`, `WebStorage` y caché del `WebView`).
6. **Avanzado**: `"Mandar informe del último envío al TV"`, `"Modo diagnóstico"`.
7. **Acerca de**: versión + `BuildConfig.BUILD_ID`, diálogo `"Ayuda"`, diálogo `"Licencias"` y `"Política de privacidad"` (abre `POLITICA_DE_PRIVACIDAD.md` de GitHub en el navegador interno).

---

## 3. Sistema de diseño, temas y recursos (`ui/theme/`, `res/`)

### 3.1 Paletas y temas (`Color.kt`, `Palettes.kt`, `Theme.kt`, `themes.xml`)

Castly define **3 temas explícitos** (sin Dynamic Color / Material You ni seguimiento automático del tema del sistema):

| Token / Rol | `COLON` (en el código, no se ofrece) | `LIGHT` (Claro, default) | `DARK` (Oscuro) |
|---|---|---|---|
| **Ventana XML (`themes.xml`)** | `Theme.Castly` (`#000000`) | `Theme.Castly.Light` (`#F2EEE6`) | `Theme.Castly.Dark` (`#0F0F10`) |
| `background` | `#0B0B0B` (`ColonBlack`) | `#F2EEE6` (papel cálido) | `#0F0F10` |
| `surface` / `surfaceContainer` | `#161616` / `#1C1C1C` | `#FCFAF6` / `#E8E2D6` | `#181819` / `#222224` |
| `primary` | `#D4001A` (`ColonRed`) | `#2D4C74` (índigo) | `#8EA8CB` (índigo claro) |
| `onSurface` / `onSurfaceVariant` | `#F2F2F2` / `#B5B5BA` | `#23211D` / `#524C42` | `#EDEDED` / `#B5B5BA` |
| `Castly.colors.bar` / `field` | `#161616` / `#1C1C1C` | `#E8E2D6` / `#FFFFFEFB` | `#181819` / `#1F1F21` |
| `Castly.colors.hasSplitHeader` | `true` (corte diagonal rojinegro) | `false` (fondo sólido `primary`) | `false` (fondo sólido `primary`) |

- **`CastlyColors.kt`**: expone vía `Castly.colors` los tokens activos (`bar`, `field`, `divider`, `primaryPressed`, `accentText`, `headerAccent`, `fieldBorder`, `hasSplitHeader`) y reserva roles adicionales (`pressed`, `headerMuted`, `muted`, `link`, `ok*`, `warn*`, `err*`, `isLight`) para futuras pantallas.
- **`ColonSplit.kt`**: dibuja el fondo trapezoidal diagonal mediante `drawBehind` en `HomeHeader` (`0.62f / 0.38f`), `MiniPlayer` (`0.30f / 0.18f`) y `RemoteControlSheet` (`0.55f / 0.40f`).
- **Tipografía y Formas (`Type.kt`, `Shapes.kt`)**: usa fuente de sistema `"sans-serif-condensed"` en negrita (`BrandTitle` `26.sp`, `letterSpacing = 2.sp`), sobreescribe 4 ranuras M3 en `sp` (`titleLarge`, `titleMedium`, `bodyMedium`, `labelSmall`) y define `CastlyShapes` (`12/16/24/32.dp`).

### 3.2 Recursos visuales (`app/src/main/res/`)

- **Ícono adaptativo de launcher (`mipmap-anydpi-v26/`)**: fondo sólido `#F2EEE6` (`ic_launcher_background.xml`), silueta de Smart TV con ondas de emisión en `#23211D` (`ic_launcher_foreground.xml`) y capa monocroma `#000000` (`ic_launcher_monochrome.xml`) para íconos temáticos de Android 13+.
- **Íconos vectoriales de notificación (`drawable/`)**: `ic_stat_castly.xml` (barra de estado), `ic_notif_play.xml`, `ic_notif_pause.xml`, `ic_notif_stop.xml`, `ic_notif_rewind.xml` y `ic_notif_forward.xml` (`24×24dp` monocromos).
- **Textos (`values/strings.xml`)**: únicamente define `app_name = Castly`; todas las cadenas de interfaz están escritas en código Kotlin.

---

## 4. Accesibilidad y pulido UX

### 4.1 Mejoras implementadas (PRs #14 y #15)

- **Contraste WCAG AA (≥ 4,5:1)**: textos secundarios (`onSurfaceVariant`) calibrados en los tres temas (`#B5B5BA` en Colón/Oscuro, `#524C42` en Claro) y títulos de sección en Ajustes usando rojo legible `#FF6B6B` en Colón.
- **TalkBack y semántica**:
  - Sliders de `RemoteControlSheet` con `contentDescription` y `stateDescription` dinámicos (`"Posición mm:ss de mm:ss"`, `"Volumen N por ciento"` / `"Volumen no disponible"`).
  - Filas enteras con `clickable(role = Role.Switch)` / `selectable(role = Role.RadioButton)` en `SettingsScreen` evitando lecturas duplicadas.
  - `onLongClickLabel` en tarjetas de Inicio y recientes (`"Borrar sitio"`, `"Más opciones"`).
- **Descubribilidad sin gestos ocultos**: botones visibles `MoreVert` en `SiteCard` y `RecentCastCard`.
- **Respeto por preferencias del sistema**: `SplashText` consulta `Settings.Global.ANIMATOR_DURATION_SCALE == 0f` para desactivar la animación y pulsa una sola vez.
- **Adaptabilidad y feedback**: uso generalizado de `SnackbarHost`, grilla adaptativa `GridCells.Adaptive(100.dp)`, `verticalScroll` en `RemoteControlSheet`, chips con ancho mínimo adaptable (`widthIn(min = 72.dp)`) y etiquetas de volumen en el control remoto adaptables a escalado de fuente.

### 4.2 Hallazgos menores conocidos para pulido futuro

1. Los botones `MoreVert` en `SiteCard` y `RecentCastCard` miden `32.dp` (por debajo del mínimo recomendado de `48.dp`).
2. Quedan tres usos puntuales de `Toast`: `"Copiado"` en `RequestLogSheet`, fallback sin app para compartir en `CastFailureDialog` y `CastManager.showMessage(...)` para eventos en segundo plano.
3. En `RemoteControlSheet`, el ícono junto al slider de volumen repite la descripción `"Volumen del TV"`, el botón Play/Pause no anuncia `"Cargando"` durante `isBuffering` y `MiniPlayer`/`SplashText` no definen `onClickLabel`.
4. Algunas dimensiones fijas (`HomeHeader` `104.dp`, `RecentCastCard` `240.dp`, lectura de volumen `32.dp`, etiqueta de origen `52.dp` en `RequestLogSheet`) pueden ajustar su espacio con `fontScale >= 1.5x`.
5. La animación de 3 pulsos de `CastFab` aún no verifica `ANIMATOR_DURATION_SCALE`.
