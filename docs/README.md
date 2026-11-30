# Documentación de Castly

Índice central de toda la documentación técnica, de estado, privacidad e investigación del proyecto **Castly**.

---

## Documentación técnica principal

| Documento | Qué cubre |
|---|---|
| [README principal](../README.md) | Presentación del proyecto, capacidades, compilación rápida, tests y resumen de `tools/`. |
| [Estado del proyecto (`PROJECT_STATUS.md`)](../PROJECT_STATUS.md) | Estado real actual tras las Olas 1–4, funciones 1–6 y renovación UI v5 con preview Media3; pendientes validables en TV física, deuda técnica y roadmap. |
| [Arquitectura general](arquitectura.md) | Principios de diseño, diagrama de subsistemas, arranque (`CastlyApp`, `MainActivity`, `ACTION_SEND`), paquetes, flujos de secuencia y primitivas de concurrencia. |
| [Cast, SSDP y protocolo DLNA](cast-y-dlna.md) | `LanNetwork` anti-VPN, descubrimiento SSDP/XML anti-SSRF, matriz SOAP de `DlnaController`, DIDL-Lite/subtítulos, quirks de Philips/Samsung/Kodi, `CastManager`, `Anterior` (3 min) / `Siguiente`, resiliencia (`PlaybackWatcher`, `StallDetector`, `NetworkDropRecovery`), `CastPlaybackService` y `CastReport`. |
| [Motor de streaming, HLS y remux](streaming-y-remux.md) | Servidor HTTP `ServerSocket` (`:46000`), seguridad `allowedClient`, cabeceras DLNA, `UpstreamClient`, `WebSocketSource`/`PageRelay`, `HlsStreamer`, MPEG-DASH `.mpd`, IPTV `.m3u`, miniaturas 16:9 (`VideoThumbnailFetcher`) + preview `InlineVideoPreview` (Media3), remux fMP4/TS/PackedAudio/SIDX, `TsContinuity`, `Subtitles` y `StreamStats`. |
| [Navegador, sniffer, AdBlock y resolvers](navegador-sniffer-y-resolvers.md) | Endurecimiento del `WebView`, `BrowserIdentity`, multipestaña (grilla 2 col), barra acoplada, `video_sniffer.js`, anti-SSRF en `AndroidBridge`, prioridades del sniffer, selector múltiple y preview Media3, `AdBlockEngine` + HaGeZi Pro (pausa por sitio), `PageVideoResolver` (VK, Dailymotion, Vimeo) y `RequestLog`. |
| [UI, navegación, temas y accesibilidad](ui-temas-y-accesibilidad.md) | Grafo `CastlyNavHost`, catálogo de pantallas/sheets/diálogos (`FaviconStore`, barra acoplada, preview Media3, `CastDeviceSheet`, `RemoteControlSheet`), 3 modos de tema (`LIGHT`, `DARK`, `SYSTEM`), `ColonSplit`, `TabularStyle` y accesibilidad. |
| [Datos, persistencia y seguridad](datos-y-seguridad.md) | Room `AppDatabase` v2 (`favorites`), `CastHistory`, `CastQueue` persistida, `IptvStore`, `FaviconStore` (favicons excluidos de backup), catálogo completo de `AppSettings`, controles de seguridad (`S-1` a `S-8`) y permisos de `AndroidManifest.xml`. |
| [Desarrollo, testing y herramientas (`tools/`)](desarrollo-testing-y-tools.md) | Toolchain, versiones exactas (incl. Media3 `1.5.1`), firma con `keystore.properties`, reglas R8 (`proguard-rules.pro`), inventario de tests Kotlin/Python, CI/CD en GitHub Actions y catálogo de los 32 archivos de `tools/`. |
| [Auditoría de bugs (Ola 4)](auditoria-bugs-ola-4.md) | Registro histórico completo de errores reales confirmados tras Ola 3 (Críticos, Altos, Medios y Bajos) y estado de corrección por lote (`4A`, `4B`, `4C`, `4D`). |

---

## Privacidad, licencias y notas históricas

| Documento | Qué cubre |
|---|---|
| [Política de privacidad](../POLITICA_DE_PRIVACIDAD.md) | Política de privacidad enlazada desde la app (datos locales, conexiones, permisos y borrado). |
| [Licencia (`LICENSE`)](../LICENSE) | Licencia MIT del repositorio. |
| [Aviso de licencias de terceros (`NOTICE`)](../NOTICE) | Licencias de las dependencias (Apache-2.0) y de las herramientas de prueba. |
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
