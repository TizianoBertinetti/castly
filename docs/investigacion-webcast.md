# Ingeniería inversa de Web Video Cast: cómo castea HLS a la Philips

**Fecha:** 2026-10-06 *(nota técnica histórica)*

> **Vigencia:** este documento conserva las notas originales de investigación e ingeniería inversa de octubre de 2026. Para ver la arquitectura y capacidades actuales del servidor local, remux y protocolo DLNA, consultá [Motor de streaming, HLS y remux](streaming-y-remux.md) y [Cast, SSDP y protocolo DLNA](cast-y-dlna.md).

## Por qué no andaba el cast
1. La TV (Philips Saphi, `PHILIPS_ENGAGEMENT`, DMR en `:2870`) **no tiene ningún perfil HLS**. Si en el DIDL se manda `application/vnd.apple.mpegurl`, responde con el error UPnP **714 (Illegal MIME type)**. Casi todos los sitios de streaming usan HLS, así que mandar el `.m3u8` directo no puede funcionar nunca.
2. El proxy Ktor (`LocalProxyServer`) no convertía HLS: solo reenviaba el `.m3u8` a la TV. Además Ktor responde con `Transfer-Encoding: chunked`, que los firmwares DLNA viejos manejan mal.
3. En el sniffer, cada URL detectada reemplazaba a la anterior: un segmento `.ts` o la pista de audio `.m3u8` podía pisar al master.

## Evidencia de cómo lo hace la app original
Un `GetMediaInfo` contra la TV devolvió lo último que le había mandado el celular (`192.168.0.233`):

```
CurrentURI: http://192.168.0.233:46000/stream.ts?t=1789761839554
<res protocolInfo="http-get:*:video/mpeg:*">…/stream.ts?t=…</res>
DIDL: xmlns:sec, item id="0" parentID="0" restricted="0", dc:creator "Unknown Artist"
```

- **HLS → MPEG-TS continuo servido desde el celular** (`/stream.ts`, puerto ~46000, `?t=<epoch>` para que la TV no use caché).
- MIME `video/mpeg` con protocolInfo comodín `http-get:*:video/mpeg:*` (sin `DLNA.ORG_PN`).
- El DIDL tiene la forma de **Connect SDK** (`xmlns:sec`, `parentID="0" restricted="0"`); SOAPAction entre comillas, `text/xml; charset=utf-8`.
- La investigación con Gemini (agy) llega a la misma conclusión. Sus citas son genéricas, así que se toman como apoyo y no como prueba.

## Lo que se implementó en Castly
| Archivo | Rol |
|---|---|
| `core/stream/HlsPlaylist.kt` | Parser HLS: master/variantes, media playlist, AES-128, BYTERANGE, EXT-X-MAP, live |
| `core/stream/HlsStreamer.kt` | Baja segmentos con prefetch, desencripta, quita cabeceras PNG falsas y escribe un stream continuo |
| `core/stream/UpstreamClient.kt` | OkHttp con Referer/Origin/UA y cookies del WebView en cada pedido |
| `core/stream/MediaStreamServer.kt` | Servidor con sockets crudos en `:46000`: actualmente sirve rutas con ID de sesión sin `&` (`/<id>/stream.ts`, `/<id>/stream.mp4`, `/<id>/video.mp4`, `/<id>/live.ts`, `/<id>/sub.srt`) |
| `cast/CastManager.kt` | Todo pasa por el celular. HLS se manda como `video/mpeg`, MP4 con el perfil probado |
| `ui/browser/BrowserViewModel.kt` | No deja que segmentos o variantes pisen al master |

Los headers DLNA de respuesta están juntos en `MediaStreamServer.DlnaHeaders` para ajustarlos con la captura.

## TV virtual (cambio de plan: 2026-10-06)
La Philips es demasiado vieja: ni la app original funciona bien en ella. Las pruebas pasan a hacerse contra un **TV virtual** que imita una **Samsung 6 Series 55"** (Tizen) y reproduce de verdad en VLC.

```
python tools/virtual_tv.py                 # Samsung 6 Series + VLC
python tools/virtual_tv.py --hls reject    # Samsung estricta (HLS directo -> 714)
python tools/virtual_tv.py --no-vlc        # sin video, solo registra
python tools/test_virtual_tv_client.py     # "app" de prueba desde la PC
```

Perfil en `tools/tv_profiles/samsung6/`. Fuentes de cada dato (en `profile.json`):
- **Verificados con dumps reales:** descriptor y SCPD de AVTransport (de una "[TV] Samsung 6 Series (65)"), SSDP `SERVER: SHP, UPnP/1.0, Samsung UPnP SDK/1.0`, puerto 9197, User-Agent `DLNADOC/1.50 SEC_HHP_[TV] …/1.0 UPnP/1.0`, error 704 en `PrepareForConnection`, acciones `X_GetStoppedReason`, `X_PrefetchURI`, `X_PlayerAppHint` y `X_DLNA_GetBytePositionInfo`.
- **Inferidos:** la lista de formatos (Sink), armada con los perfiles de Universal Media Server; si acepta HLS directo; los SCPD de ConnectionManager y RenderingControl (estándar UPnP).

Para cada cast, el TV virtual guarda en `tools/virtual_tv_captures/<fecha>/report.md` los SOAP y el DIDL recibidos, los headers del servidor del celular y el análisis del stream. Sirve igual para probar Castly que para espiar a Web Video Cast.

## Limitaciones conocidas *(estado frente al código actual)*
- ~~HLS con audio en un grupo separado (`EXT-X-MEDIA TYPE=AUDIO`): se prefiere una variante con audio muxeado; si no hay ninguna, sale sin audio.~~ **Resuelto:** `HlsStreamer.kt` y `core/stream/remux/` (`Remuxer` + `AudioFeed`) descargan y muxean pistas de audio aparte (TS, fMP4 y Packed Audio).
- ~~fMP4/CMAF se sirve como MP4 fragmentado concatenado; no se probó en la TV.~~ **Resuelto:** `Fmp4Demuxer` + `Remuxer` convierten fMP4/CMAF a MPEG-TS continuo (`HLS_TS`); solo cae a `HLS_FMP4` si el códec (AV1/VP9) no entra en MPEG-TS.
- ~~Las `EXT-X-DISCONTINUITY` se concatenan crudas; con anuncios insertados pueden cortar la reproducción (habría que remuxear, por ejemplo con FFmpeg).~~ **Resuelto:** `TsContinuity.kt` renumera contadores CC y reescribe PTS/DTS/PCR en discontinuidades y saltos de reloj.
- ~~Todavía no hay seek en HLS (el stream no tiene largo conocido).~~ **Resuelto:** `MediaStreamServer.seekHls` y `HlsStreamer.segmentAt` permiten seek en HLS VOD creando una nueva sesión desplazada (además de reconexiones `Range: bytes=N-` vía `ResumeIndex`).
- **Pendiente / sin soporte:** DRM (`SAMPLE-AES`, CENC/Widevine) sigue rechazándose explícitamente.
- El envelope SOAP lleva `s:encodingStyle` (UPnP Device Architecture 1.0 §3.2.1): así anda en los Philips probados y los tests lo exigen (`DlnaControllerTest`, `DlnaStressTest`). Lo de `docs/philips-dlna-payload.md` sin ese atributo queda como alternativa si algún TV lo rechaza.
