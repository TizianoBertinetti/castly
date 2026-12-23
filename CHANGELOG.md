# Cambios

La versión se define en `app/build.gradle.kts` (`versionName`) y se ve en Ajustes › Acerca de.

## 1.0.0

Primera versión pública.

- Navegador multipestaña con detección de video (HLS, MPEG-DASH sin DRM, MP4 y WebSocket) y bloqueo de publicidad.
- Envío a televisores DLNA/UPnP y Chromecast, y a un navegador de la red local (receptor web por QR o PIN).
- Videos del teléfono, listas IPTV `.m3u` propias, cola y control remoto.
- Elección de calidad, audio y subtítulos (WebVTT, SRT, ASS y TTML, sueltos o adentro del video), con preferencia por el español.
- Espejo de la pantalla del celular.
- Visita guiada sobre la propia app en el primer uso, que se puede repetir desde Ajustes.
- Aviso de versión nueva (se puede apagar).

Limitaciones: no manda videos de YouTube ni contenido con DRM y no recodifica. Los equipos probados están en el README.
