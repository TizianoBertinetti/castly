# Desarrollo, compilación, testing y herramientas (`tools/`)

Guía técnica para compilar Castly, ejecutar todas las suites de pruebas, entender la integración continua y usar las herramientas auxiliares en Python y PowerShell.

---

## 1. Requisitos, toolchain y dependencias exactas

### 1.1 Requisitos del entorno

- **JDK 17** (`JavaVersion.VERSION_17` / `jvmTarget = "17"`).
- **Android SDK** con plataforma **API 36** (`compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`).
- **Gradle Wrapper `9.3.0`** incluido en el repositorio (`./gradlew` / `.\gradlew.bat`).
- **`ffmpeg` y `ffprobe`** *(opcional)* en el `PATH` para ejecutar los tests del laboratorio HLS/end-to-end (`HlsStreamerLabTest`, `MediaStreamServerTest`, `CastEndToEndTest`; se omiten automáticamente con `Assume` si no están disponibles).
- **Python 3.12+** para ejecutar los tests de `tools/` y scripts de diagnóstico. Solo `simulador_tv.py` requiere la dependencia externa declarada en `tools/requirements.txt` (`flask>=3.0`); el resto usa únicamente la biblioteca estándar de Python.

### 1.2 Versiones exactas (`gradle/libs.versions.toml` y `app/build.gradle.kts`)

| Componente / Librería | Versión exacta | Alcance |
|---|---|---|
| Gradle | `9.3.0` | Build system (`configuration-cache = false`) |
| Android Gradle Plugin (`com.android.application`) | `8.13.0` | Build |
| Kotlin / Kotlin Compose Plugin | `2.1.0` | Todo el proyecto |
| KSP (`com.google.devtools.ksp`) | `2.1.0-1.0.29` | Procesador de Room |
| `androidx-core-ktx` | `1.15.0` | `implementation` |
| `androidx-activity-compose` | `1.10.1` | `implementation` |
| `androidx-compose-bom` | `2025.04.01` | `implementation` (`ui`, `ui-graphics`, `ui-tooling-preview`, `material3`, `material-icons-extended`) |
| `androidx-navigation-compose` | `2.8.9` | `implementation` |
| `androidx-lifecycle-viewmodel-compose` / `runtime-compose` | `2.8.7` | `implementation` |
| `kotlinx-coroutines-android` / `kotlinx-coroutines-test` | `1.9.0` | `implementation` / `testImplementation` (`libs.kotlinx.coroutines.test`) |
| `androidx-webkit` | `1.13.0` | `implementation` |
| `androidx-room-runtime` / `ktx` / `compiler` | `2.7.1` | `implementation` + `ksp` |
| `okhttp` / `mockwebserver` | `4.12.0` | `implementation` / `testImplementation` (`libs.okhttp.mockwebserver`) |
| `androidx-media3` (`exoplayer`, `exoplayer-hls`, `exoplayer-dash`, `datasource-okhttp`, `ui`) | `1.5.1` | `implementation` (preview inline de streams en `DetectedVideosSheet`) |
| `junit:junit` | `4.13.2` | `testImplementation` (`libs.junit`) |
| `androidx.test.ext:junit` | `1.2.1` | `androidTestImplementation` (`libs.androidx.test.ext.junit`, suite base `app/src/androidTest/`) |

---

## 2. Compilación, firma de release y ProGuard/R8

### 2.1 Comandos Gradle por variante

```bash
# Compilar APKs Debug
./gradlew :app:assembleDebug            # app/build/outputs/apk/debug/

# Instalar directamente en dispositivo conectado por ADB
./gradlew :app:installDebug

# Compilar Release (R8 minifyEnabled = true, shrinkResources = true)
./gradlew :app:assembleRelease

# Lint de Android
./gradlew lintDebug
```

### 2.2 Firma de release y `BUILD_ID`

- **Firma opcional con `keystore.properties`**: `app/build.gradle.kts` busca un archivo `keystore.properties` en la raíz del proyecto (ignorado en `.gitignore`) con las claves `storeFile`, `storePassword`, `keyAlias` y `keyPassword`. Si está presente, el release sale firmado; si falta, compilan sin firmar (útil para CI y verificación estática).
- **`BuildConfig.BUILD_ID` reproducible**: se calcula con `git rev-parse --short HEAD` más `"*"` si el árbol tiene cambios sin commitear (sin marcas de fecha/hora para conservar builds reproducibles).

### 2.3 Reglas R8 / ProGuard (`app/proguard-rules.pro`)

- **`proguard-rules.pro` (compartido)**:
  - Conserva clases de Room (`com.personal.castly.data.db.**` y `androidx.room.**`).
  - Conserva todos los métodos anotados con `@android.webkit.JavascriptInterface` (`AndroidBridge`).
  - Silencia warnings opcionales de `okhttp3.**` y `okio.**`.
  - Elimina llamadas a `android.util.Log.v/d/i` en compilaciones `release` mediante `-assumenosideeffects` (`S-6`), manteniendo `w` y `e`.

---

## 3. Suite de tests

### 3.1 Resumen cuantitativo por sourceSet

| Suite / SourceSet | Archivos de test | Helpers / Fakes | Total tests | Ejecutados en CI offline | Opt-in / `ffmpeg` / local |
|---|---:|---:|---:|---:|---:|
| `app/src/test` | 49 | 4 | **416** | 410 | 6 |
| `app/src/androidTest` (instrumentado) | 1 (`AppSmokeInstrumentedTest`) | 0 | **3** | Compilación verificada | Requiere emulador/dispositivo (`connectedAndroidTest`) |
| `tools/tests/test_dlna_tester.py` | 1 (24 clases) | 1 (`MockUpstreamHttpServer` inline) | **100** | 100 | 0 |

Al ejecutar `:app:testDebugUnitTest` corren **416** `@Test` (`410` pasados + `6` saltados opt-in/red). La compilación de `app/src/androidTest/` se valida con `:app:compileDebugAndroidTestKotlin`.

### 3.2 Cobertura por subsistema (Kotlin)

| Subsistema | Archivos | Tests | Qué valida principalmente |
|---|---:|---:|---|
| `cast/` | 14 + `FakeRenderer` | 156 | Descubrimiento SSDP/descriptores reales (Samsung/Philips), parsing XML/SOAP (namespaces/escapes), estrés XML/URLs, `DlnaController.cast` con fallbacks 714/701 y auto-play, orquestación modular (`CastSessionEngineTest` incl. `Anterior` 3 min / `Siguiente`, polling adaptativo, ahorro 720p y `startScreenMirror`, `CastStreamPreparerTest`), `PlaybackWatcher`, `StallDetector`, `NetworkDropRecovery`, `CastReport`, `CastEndToEndTest` (`ffmpeg`), `RendererLabTest` y `VirtualTvIntegrationTest`. |
| `core/stream/` + `lab/` + `remux/` | 17 + 3 de lab | 149 | `MediaStreamServer` (`Range` 200/206/416, `allowedClient`, `LOCAL_FILE`, `SCREEN_MIRROR`, URLs sin `&`, corte de red, `HEAD`), `SegmentCacheTest` (presupuesto de bytes), `ScreenMirrorTest` (`ScreenMirrorMuxer` H.264/ADTS incl. buffers reutilizados con `length`, `onVideoReset` y `orientedSize`, `ScreenMirrorHub` keepalive/keyframes y `/screen.ts`), `HlsPlaylist` (incl. `EXT-X-MAP` por segmento), `DashManifestTest`, `M3uPlaylistTest` (incl. carga perezosa `IptvStore.ensureLoaded`), `VideoThumbnailFetcherTest` (incl. limpieza de huérfanos en `thumbs_tmp`), `HlsProbeTest`, `PlaylistRedirectTest`, `TsContinuity` (wrap 33-bit), `Subtitles` (mayúsculas/NOTE/`decodeBytes`), `StreamStats`, `WebSocketSourceTest` (`MockWebServer`, `close()`/`fail()`), `RemuxUnitTest` (`scaleTo90k`, `pmtVersion`, streaming `writePatPmt`/`writeSample`) y `HlsStreamerLabTest` (escenarios reales con `ffmpeg` y `TsAnalyzer`). |
| `core/resolver/` | 3 | 12 | Parsing offline de VK/Dailymotion/Vimeo y `YoutubeResolverTest` (YouTube se rechaza con aviso y no hay extractor de YouTube en la app). |
| `core/sniffer/` | 4 | 14 | `BrowserIdentity` (incl. modo escritorio), `PublicMediaUrlTest` (octal/hex/NAT64/ULA), `RequestLogTest`, `VideoUrlDetectionTest` (tracking pixels y falsos positivos). |
| `data/history/` | 2 | 14 | `CastHistoryTest` (escape `\r`/`\n`/`\t`, strip cookies, dedup SPA, `resetProgress`) y `CastQueueAndChoiceTest` (incl. `prepend`, `move` y persistencia). |
| `data/settings/` | 3 | 10 | `AppThemeTest` (incl. `AppTheme.SYSTEM`), `OnboardingTest`, `ResolveInputTest`. |
| `data/repository/` | 1 | 5 | `FavoritesUrlNormalizationTest` (`FavoritesRepository.normalizeUrl`). |
| `data/favicons/` | 1 | 4 | `FaviconStoreTest` (normalización de claves por dominio, parsing HTML y poda LRU en disco `pruneDiskCache`). |
| `core/adblocker/` | 1 | 11 | `AdBlockTest` (`BlocklistParser`, `SortedDomainSet`, jerarquía + precedencia whitelist, pausa por sitio y descarga atómica acotada a `16 MiB` en `RemoteBlocklist`). |
| Raíz (`SharedLink` + `androidTest`) | 2 | 9 | `SharedLinkTest` (`6` JVM) y `AppSmokeInstrumentedTest` (`3` instrumentados: paquete de la app, Room SQLite real y assets reales de AdBlock). |
| `ui/` (`ui/`, `ui/browser/`, `ui/home/`) | 3 | 13 | `BrowserTabManagerTest` (incl. desalojo LRU `pickTabHoldersToEvict`), `DetectedVideoCatalogTest` (incl. agrupación HLS por `master` y `shouldClearCatalogOnNavigation`) y `HomeAndHelpTest` (`Splashes` + `NoTvHelp`). |

### 3.3 Infraestructura de laboratorio y fakes

| Helper | Ubicación | Propósito |
|---|---|---|
| `FakeRenderer` | `app/src/test/.../cast/FakeRenderer.kt` | TV DLNA falso en `127.0.0.1` con soporte SOAP `/avt`, `/rc`, `/cm`, fallos configurables (`714`, `701`, `TRANSITIONING`), `Sink` y descarga HTTP simulada al recibir `Play`. |
| `FixtureServer` | `app/src/test/.../core/stream/lab/FixtureServer.kt` | CDN HTTP local en `127.0.0.1` con soporte `Range` 206, log de peticiones y overrides para 302, latencias y errores 403/404/503. |
| `HlsFixtures` | `app/src/test/.../core/stream/lab/HlsFixtures.kt` | Genera y cachea con `ffmpeg` streams de prueba en `app/build/hls-lab/fixtures`: TS VOD/live, master multi-resolución, AES-128, fMP4/CMAF, byterange, audio TS/AAC packed (ID3 `PRIV`), DASH `sidx`, `EXT-X-DISCONTINUITY` y `SAMPLE-AES`. |
| `TsAnalyzer` | `app/src/test/.../core/stream/lab/TsAnalyzer.kt` | Verificador MPEG-TS propio (sync `0x47`, PAT/PMT, `continuity_counter` por PID, timestamps 90 kHz y detección de saltos). |

### 3.4 Comandos de ejecución y tests opt-in

```bash
# Todas las suites unitarias JVM
./gradlew :app:testDebugUnitTest

# Tests de las herramientas Python (100 tests)
python -m unittest discover -s tools/tests -t . -v
```

Tests opcionales de red o contra equipos reales (desactivados por defecto mediante `Assume`):

| Variable / Propiedad | Qué habilita |
|---|---|
| `CASTLY_RENDERER=<url_dmr>` | `RendererLabTest` contra un TV físico, Kodi o `virtual_tv.py` (admite `CASTLY_SOURCE`, `CASTLY_REFERER`, `CASTLY_STREAM_PORT`; genera `app/build/renderer-lab/report.md`). |
| `CASTLY_VIRTUAL_TV=1` | `VirtualTvIntegrationTest` contra `tools/virtual_tv.py` corriendo en la red. |
| `java.io.tmpdir/castly-hagezi-pro.txt` | Si existe ese archivo local, `AdBlockTest` ejecuta el benchmark/sanidad sobre >100k dominios reales. |

---

## 4. Integración continua (GitHub Actions)

### 4.1 `.github/workflows/ci.yml` (`CI`)

Se dispara en `push` a `main` y en cada `pull_request` (con `concurrency: cancel-in-progress: true`):

1. **Job `android`** (Ubuntu + Java 17 + `ffmpeg`):
   - Ejecuta `:app:testDebugUnitTest --stacktrace`.
   - Ejecuta `--no-daemon lintDebug`.
   - Compila `:app:assembleDebug`.
   - Sube artefactos por 7 días (`castly-debug-apk`, `test-report`, y `lint-report` si falla; si la cuota está llena, la CI no falla por eso) y publica anotaciones `::error` por cada caso JUnit XML fallido.
2. **Job `tools`** (Ubuntu + Python 3.12):
   - Ejecuta `python -m unittest discover -s tools/tests -t . -v`.

---

## 5. Catálogo de herramientas en `tools/` (32 archivos)

### 5.1 Herramientas principales

| Archivo | Lenguaje / Requisito | Propósito y uso principal |
|---|---|---|
| `virtual_tv.py` | Python stdlib (+ VLC opcional) | Simula una TV DLNA completa con perfil configurable (`--profile samsung6`) o clonando un TV real (`--clone <url>`). Soporta SSDP, SOAP (`AVTransport` incl. acciones `X_*` de Samsung, `RenderingControl`, `ConnectionManager`), GENA `SUBSCRIBE`/`NOTIFY`, sonda HTTP/TS y reproducción en VLC. Opciones: `--no-vlc`, `--hls reject`, `--single-device`, `--require-metadata`. Guarda evidencias en `tools/virtual_tv_captures/`. |
| `dlna_tester.py` | Python stdlib | Herramienta standalone de prueba, cliente DLNA, proxy reverso HTTP/HLS y generador sintético MP4/TS/HLS (`/synthetic/*`, `/proxy/*`). Incluye **`BombardmentEngine`** con **6 suites / 50 casos** (`mime`, `profiles`, `flags`, `classes`, `headers`, `thirdparty`; `--quick` corre 10 casos) y reportes Markdown/JSON. |
| `find_renderers.py` | Python stdlib | Descubre por SSDP los renderers con `AVTransport` en la red e imprime las URLs listas para `CASTLY_RENDERER` (`--all` lista todos los dispositivos UPnP). |
| `kodi_renderer.py` | Python stdlib | Habilita UPnP/DLNA en `%APPDATA%\Kodi\userdata\guisettings.xml` (crea `.castly-bak`), lanza Kodi y devuelve su URL de renderer. |
| `capture_stream.py` | Python stdlib + `ffprobe` | Graba N segundos (`--seconds 60`) del stream servido por Castly en `tools/stream_captures/` y analiza saltos PTS/DTS y desfase A/V con `ffprobe`. |
| `test_virtual_tv_client.py` | Python stdlib | Cliente DLNA desde PC para probar el ciclo completo (`SetAVTransportURI`, `Play`, `Pause`, `Seek`, `Stop`) contra `virtual_tv.py`. |
| `simulador_tv.py` | Python + `flask>=3.0` | Simulador DLNA temprano minimalista sobre Flask (`:5000`) que loguea peticiones SOAP; reemplazado en pruebas avanzadas por `virtual_tv.py`. |
| `requirements.txt` | pip | Declara únicamente `flask>=3.0` (necesario solo para `simulador_tv.py`). |

### 5.2 Harness del sniffer JS, perfil `samsung6` y tests Python

- **`tools/sniffer_test/` (`server.py` + `test.html`)**: servidor HTTP en `127.0.0.1:8765` que sirve el `app/src/main/assets/js/video_sniffer.js` real contra rutas trampa (`/stream.png`, `/api/playlist` con BOM UTF-8, redirecciones 302 `/p.php`, JSON escapado, falsos positivos en query, `<video>`/`<audio>`, robo de setters desde iframe y pruebas de sigilo `toString()`).
- **`tools/tv_profiles/samsung6/`** (`profile.json`, `dmr.xml`, `AVTransport_1.xml`, `ConnectionManager_1.xml`, `RenderingControl_1.xml`): perfil de una Samsung Smart TV 6 Series 55" (`UE55MU6170U`, Tizen 2017, puerto `9197`, `Sink` de 25 entradas y 3 dispositivos auxiliares sin `AVTransport`), documentando qué campos provienen de dumps reales y cuáles fueron inferidos.
- **`tools/tests/test_dlna_tester.py`**: **100 tests** deterministas offline en `24` clases `unittest.TestCase` (+ `MockUpstreamHttpServer`) que validan escapes XML, DIDL-Lite, SOAP, parseo de descriptores, estrés adversarial, generadores MP4/TS/HLS, proxy reverso, rangos 206/416 y suites de bombardeo.

### 5.3 Scripts ad-hoc de diagnóstico Philips y Windows UPnP (`tools/`)

Scripts auxiliares usados durante la ingeniería inversa inicial contra el TV Philips (`192.168.0.21:2870` desde `192.168.0.64`) y la pila COM de Windows:
- **Python**: `capture_http.py` (sniffer raw socket `SIO_RCVALL` + COM), `listen_ssdp.py`, `probe_tv.py`, `read_fault.py`, `test_actions_tv.py`, `test_high_ports.py`, `test_soap_tv.py` (más los marcadores de paquete `tools/__init__.py` y `tools/tests/__init__.py`).
- **PowerShell (COM `UPnP.UPnPDeviceFinder`)**: `find_upnp.ps1`, `get_tv_port.ps1`, `inspect_service_com.ps1`, `inspect_tv_device.ps1`, `invoke_com_action.ps1`.
