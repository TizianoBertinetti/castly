# Documentación de Castly

Índice central de toda la documentación técnica, de estado, privacidad e investigación del proyecto **Castly**.

---

## Documentación técnica principal

| Documento | Qué cubre |
|---|---|
| [README principal](../README.md) | Presentación del proyecto, capacidades, compilación rápida, tests y resumen de `tools/`. |
| [Estado del proyecto (`PROJECT_STATUS.md`)](../PROJECT_STATUS.md) | Estado real actual tras los PRs #2–#15, hitos resueltos, pendientes validables en TV física, deuda técnica priorizada y roadmap. |
| [Arquitectura general](arquitectura.md) | Principios de diseño, diagrama de subsistemas, arranque (`CastlyApp`, `MainActivity`, `ACTION_SEND`), paquetes, flujos de secuencia y primitivas de concurrencia. |
| [Cast, SSDP y protocolo DLNA](cast-y-dlna.md) | `LanNetwork` anti-VPN, descubrimiento SSDP/XML anti-SSRF, matriz SOAP de `DlnaController`, DIDL-Lite/subtítulos, quirks de Philips/Samsung/Kodi, `CastManager`, resiliencia (`PlaybackWatcher`, `StallDetector`, `NetworkDropRecovery`), `CastPlaybackService` y `CastReport`. |
| [Motor de streaming, HLS y remux](streaming-y-remux.md) | Servidor HTTP `ServerSocket` (`:46000`), seguridad `allowedClient`, cabeceras DLNA, `UpstreamClient`, `WebSocketSource`/`PageRelay`, `HlsStreamer`, remux fMP4/TS/PackedAudio/SIDX, `TsContinuity`, `Subtitles` y `StreamStats`. |
| [Navegador, sniffer, AdBlock y resolvers](navegador-sniffer-y-resolvers.md) | Endurecimiento del `WebView`, `BrowserIdentity`, `video_sniffer.js`, anti-SSRF en `AndroidBridge`, prioridades del sniffer, `AdBlockEngine` + HaGeZi Pro, `PageVideoResolver` (VK, Dailymotion, Vimeo, YouTube en `hogar`) y `RequestLog`. |
| [UI, navegación, temas y accesibilidad](ui-temas-y-accesibilidad.md) | Grafo `CastlyNavHost`, catálogo de pantallas/sheets/diálogos, paletas (`LIGHT`, `DARK`), `ColonSplit`, recursos vectoriales y estado de accesibilidad. |
| [Datos, persistencia y seguridad](datos-y-seguridad.md) | Room `AppDatabase` v2 (`favorites`), `CastHistory` (sin cookies ni backup), `CastQueue`, catálogo completo de `AppSettings`, controles de seguridad (`S-1` a `S-8`) y permisos de `AndroidManifest.xml`. |
| [Desarrollo, testing y herramientas (`tools/`)](desarrollo-testing-y-tools.md) | Toolchain, versiones exactas, firma con `keystore.properties`, ProGuard, inventario de los 294 tests Kotlin + 100 tests Python, CI/CD en GitHub Actions y catálogo de los 32 archivos de `tools/`. |

---

## Privacidad, licencias y notas históricas

| Documento | Qué cubre |
|---|---|
| [Política de privacidad](../POLITICA_DE_PRIVACIDAD.md) | Política de privacidad enlazada desde la app (datos locales, conexiones, permisos y borrado). |
| [Licencia (`LICENSE`)](../LICENSE) | Licencia MIT del repositorio. |
| [Investigación inicial Web Video Cast](investigacion-webcast.md) | Nota histórica (06/10/2026) sobre la ingeniería inversa inicial de HLS → MPEG-TS y TV virtual. |
| [Payload DLNA en Philips (`PHILIPS_ENGAGEMENT`)](philips-dlna-payload.md) | Captura empírica de hardware real Philips y anotación de divergencias frente a la implementación vigente. |
| [Guía de capturas](screenshots/README.md) | Lista de capturas pendientes para el README principal. |

---

## Por dónde empezar según lo que necesites

- **Compilar o instalar la app:** leé [README principal](../README.md#cómo-compilar).
- **Entender el código desde cero:** empezá por [Arquitectura general](arquitectura.md) y seguí por [Cast y DLNA](cast-y-dlna.md) y [Streaming y remux](streaming-y-remux.md).
- **Depurar un Smart TV o correr tests:** consultá [Desarrollo, testing y herramientas](desarrollo-testing-y-tools.md) y [Cast y DLNA (quirks por fabricante)](cast-y-dlna.md#4-compatibilidad-y-quirks-verificados-por-hardware).
- **Revisar privacidad y seguridad:** leé [Datos y seguridad](datos-y-seguridad.md) y [Política de privacidad](../POLITICA_DE_PRIVACIDAD.md).
- **Ver qué falta para publicar o validar en hardware:** revisá [Estado del proyecto](../PROJECT_STATUS.md).
