# Castly

[![CI](https://github.com/TizianoBertinetti/castly/actions/workflows/ci.yml/badge.svg)](https://github.com/TizianoBertinetti/castly/actions/workflows/ci.yml)
![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)
![Licencia](https://img.shields.io/badge/licencia-MIT-blue)

Un navegador para Android que detecta los videos de las páginas web y los manda a un televisor de la misma red, por DLNA/UPnP o Chromecast.

Abrís una página (o compartís un enlace desde otra app), le das play al video y Castly lo envía a la tele sin instalar nada en ella: tiene que entender DLNA o ser un Chromecast. También puede mandarlo a un navegador de tu red (receptor web, con QR o PIN), espejar la pantalla del celular y enviar videos guardados en el teléfono. El celular queda en el medio: baja el video con la identidad del navegador, lo reempaqueta (sin recodificarlo, salvo que se lo pidas) y lo sirve por HTTP en la red local mientras controlás la reproducción desde la app, la notificación o los botones de volumen.

## Qué hace

- Navegador con hasta 6 pestañas que detecta HLS (TS o fMP4, con AES-128), MPEG-DASH sin DRM, MP4 y MPEG-TS por WebSocket, y bloquea publicidad por dominio.
- Resuelve por HTTP los videos de VK, Dailymotion y Vimeo, también al compartir un enlace desde otra app.
- Envía a televisores DLNA/UPnP, a Chromecast y a un navegador cualquiera de la red (receptor web por QR o PIN).
- Deja elegir la calidad, el audio y los subtítulos que trae cada video, con preferencia por el español, y lo recuerda para el próximo capítulo de la serie.
- Al terminar un capítulo busca el siguiente en la misma página y lo manda (se puede apagar), y si el enlace guardado en el historial venció, vuelve a abrir la página para sacar uno nuevo.
- En transmisiones en vivo deja retroceder lo que el canal conserve, volver al vivo y, si querés, reducir el atraso.
- Si una tele DLNA no muestra los subtítulos, el celular los dibuja sobre la imagen; así también se ven los de una transmisión en vivo.
- Si una tele DLNA no entiende el video, el celular lo convierte: solo el sonido (a AAC) o también la imagen (a H.264). Se elige por tele y viene apagado.
- Busca subtítulos en [OpenSubtitles.com](https://www.opensubtitles.com).
- Manda videos del teléfono, de a uno o varios a la cola (con subtítulos `.srt`, `.vtt`, `.ass` o `.ttml`) y listas IPTV `.m3u` propias.
- Espeja la pantalla del celular (720p o 540p, con audio interno opcional en Android 10 o superior).
- Control remoto en la app, la notificación, un widget y los ajustes rápidos; cola, historial para retomar, favoritos y temporizador de apagado.
- Saca el sonido por el celular o un auricular Bluetooth, sincronizado con la tele, que queda en silencio.
- Maneja los menús, el encendido y el volumen de un televisor con Google TV o Android TV, después de vincularlo con el código que muestra.
- Avisa cuando un sitio que andaba empieza a fallar seguido.
- Copia de seguridad en un archivo con tus sitios, el historial y las listas de canales.
- Se adapta a tablets: el control remoto queda fijo al lado de la página.
- Si un envío falla, arma un informe con tiempos de red, del origen y del televisor para ver dónde está el problema.

## Requisitos

- Celular con **Android 8.0 o superior**.
- El celular y el televisor **en la misma red Wi-Fi o cable**: no sirven los datos móviles ni las redes de invitados que aíslan los equipos.
- Un televisor con DLNA/UPnP activado, un Chromecast, o cualquier equipo con navegador en la misma red.

## Descargar e instalar

La app no está en Play Store. Se baja de [Releases](https://github.com/TizianoBertinetti/castly/releases); si todavía no hay ninguna publicada, podés [compilarla](#compilar-y-probar).

1. Desde el celular, abrí la última release y descargá `castly-X.Y.Z.apk`. Un archivo que termina en `-sin-firmar.apk` **no se puede instalar**: Android lo rechaza.
2. (Recomendado) Verificá la descarga: el SHA-256 del archivo tiene que ser el de `SHA256SUMS.txt`. En Windows: `Get-FileHash .\castly-X.Y.Z.apk`; en Linux o macOS: `sha256sum castly-X.Y.Z.apk`.
3. Abrí el APK. Android va a avisar que no podés instalar apps de **origen desconocido** desde ese navegador o gestor de archivos: tocá «Ajustes», activá «Permitir de esta fuente», volvé e instalá.
4. Si Play Protect pregunta, es porque la app no viene de una tienda: podés elegir «Instalar de todas formas» si la bajaste de este repositorio y el SHA-256 coincide.

Para actualizar, instalá el APK nuevo encima: se conservan tus datos. Si Android dice que la firma no coincide, tenés una compilación de otro origen y hay que desinstalarla antes (se borran los datos).

Castly avisa cuando hay una versión nueva (un punto sobre «Ajustes»); se puede apagar en Ajustes.

## Primer uso

1. La primera vez, una visita guiada te señala en la app qué tocar y avanza sola a medida que lo hacés. Se puede saltar y repetir desde Ajustes › Ver la visita guiada.
2. En Inicio, escribí una búsqueda o pegá la dirección de una página con video. También podés «Compartir» un enlace o un video desde otra app hacia Castly.
3. Dale play al video en la página. Cuando aparezca la barra de videos detectados, tocá «Enviar al TV» y elegí tu equipo. Android puede pedir permiso de notificaciones: sirve para los controles en la pantalla bloqueada.
4. Manejalo desde el control remoto de la app. Si el TV no aparece, está la ayuda en Ajustes › Ayuda.

## Cómo funciona por dentro

Un televisor DLNA no suele poder abrir por su cuenta el video de una página: el CDN pide `Referer`, `User-Agent` o cookies que la tele no manda, muchos equipos no aceptan HLS (el Philips probado contesta error UPnP 714) y algunos fallan con HTTPS o con `Transfer-Encoding: chunked`. Por eso el televisor nunca recibe la URL original: pide el video al celular.

```mermaid
flowchart LR
    subgraph Celular["Celular Android"]
        WV["WebView + video_sniffer.js"] -->|"URL detectada"| VM["BrowserViewModel"]
        VM --> CM["CastManager / CastSessionEngine"]
        CM --> CTRL["DlnaController (SOAP)<br/>ChromecastController<br/>WebReceiverController"]
        CM --> SRV["MediaStreamServer :46000"]
        SRV --> HLS["HlsStreamer + Remuxer + TsContinuity"]
        HLS --> UP["UpstreamClient (OkHttp)"]
    end
    UP -->|"segmentos / MP4 / WebSocket"| WEB["Sitio web o CDN"]
    CTRL -->|"órdenes"| TV["Televisor, Chromecast o navegador"]
    TV -->|"GET del video"| SRV
```

Decisiones técnicas, con su porqué y su costo:

- **Todo pasa por el celular.** Evita los problemas de headers, cookies, HTTPS y formatos. Costo: el teléfono tiene que seguir encendido y en la red, y gasta batería y Wi-Fi.
- **Remux propio a MPEG-TS, sin recodificar por defecto.** HLS y DASH se convierten en un MPEG-TS continuo porque el Philips rechaza el `.m3u8`, y no se toca la calidad. Costo: hay que mantener los demuxers y el muxer, y un salto en HLS rearma el stream.
- **Conversión con los códecs del propio celular** (`MediaCodec` y OpenGL), sin sumar ffmpeg. La app sigue pesando poco y usa el hardware. Costo: gasta más batería, y qué se puede convertir depende de lo que decodifique cada celular.
- **Servidor HTTP sobre `ServerSocket` en el puerto 46000** (uno libre si está ocupado), en lugar de Ktor: Ktor agrega `chunked` solo y eso rompe televisores viejos. Costo: un HTTP mínimo escrito a mano, con sus propios tests. El servidor solo sirve el video a la IP del televisor elegido y al propio celular.
- **Cast V2 implementado a mano.** La app no depende de Google Play Services. Costo: el protocolo (Protobuf y JSON) es propio y hay que mantenerlo; además el TLS no verifica la identidad del equipo, solo que la IP sea local.
- **Receptor web con long-poll** sobre el mismo servidor HTTP, sin recursos de internet. Costo: un hilo ocupado por cada navegador que espera.

## Compilar y probar

Hace falta Android Studio (Narwhal 3 Feature Drop, 2025.1.3, o superior) o el SDK de Android con API 36 y JDK 17 o superior. `ffmpeg` y `ffprobe` en el `PATH` son opcionales: los usan los tests del laboratorio HLS.

```bash
git clone https://github.com/TizianoBertinetti/castly.git
cd castly
./gradlew :app:assembleDebug                         # APK en app/build/outputs/apk/debug/
./gradlew :app:installDebug                          # instalar en un dispositivo conectado
./gradlew :app:testDebugUnitTest                     # tests JVM (564 @Test)
./gradlew lintDebug
python -m unittest discover -s tools/tests -t . -v   # tests de las herramientas (105)
```

La build de desarrollo lleva el sufijo `.debug` y se instala al lado de la de release. Los 21 tests instrumentados de `app/src/androidTest/` necesitan un emulador: `python tools/prueba_completa.py` los corre todos, incluido el recorrido entero desde la página hasta una tele simulada.

El buscador de subtítulos necesita una clave de aplicación de OpenSubtitles.com, en `CASTLY_OPENSUBTITLES_KEY` o como `opensubtitles.key` en `local.properties`. Sin ella la app compila igual y no lo muestra.

Algunos tests opcionales contra equipos reales se activan con `CASTLY_RENDERER` y `CASTLY_VIRTUAL_TV`; sin televisor a mano, `python tools/virtual_tv.py --no-vlc` simula uno y registra lo que recibe.

Para armar un paquete de release:

```bash
python tools/empaquetar_release.py   # assembleRelease + dist/ con APK, licencias y SHA-256
```

- La versión sale de `versionName` y `versionCode` en `app/build.gradle.kts`, y el texto de la release, de [CHANGELOG.md](CHANGELOG.md).
- Firma: variables `CASTLY_STORE_FILE`, `CASTLY_STORE_PASSWORD`, `CASTLY_KEY_ALIAS` y `CASTLY_KEY_PASSWORD`, o un `keystore.properties` en la raíz (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`; ignorado por Git). Sin esos datos el APK sale **sin firmar**.
- Al subir un tag `vX.Y.Z` que coincida con `versionName`, [`release.yml`](.github/workflows/release.yml) arma lo mismo y deja la release en borrador.

Stack: Kotlin 2.1.0, Jetpack Compose con Material 3 (BOM 2025.04.01), Room 2.7.1, OkHttp 4.12.0, Media3 1.5.1 (vista previa), Gradle 9.3.0 y AGP 8.13.0 (`compileSdk 36`, `minSdk 26`).

## Limitaciones

- **YouTube no**: Castly no manda videos de YouTube (por sus términos de uso).
- **Contenido con DRM no** (Netflix, Disney+, Prime Video y similares; Widevine, CENC, SAMPLE-AES): se rechaza.
- No todas las páginas funcionan: algunas usan reproductores que no se pueden detectar o atan el video a la sesión. Los resolvers de VK, Dailymotion y Vimeo dependen de respuestas que pueden cambiar sin aviso.
- **La conversión y los subtítulos sobre la imagen son solo para teles DLNA.** Con Chromecast y el receptor web el equipo tiene que entender los códecs. Todavía no se probaron en un televisor real, solo en un emulador con una tele simulada.
- Si no se elige convertir, los videos se mandan tal cual están: que se vean depende del televisor.
- **El control de Google TV y el sonido por Bluetooth** se probaron con equipos simulados, no con esos aparatos. El sonido puede necesitar un ajuste fino a mano y no está para los streams por WebSocket.
- El siguiente episodio se encuentra por los enlaces de la página: si el sitio no lo enlaza o lo abre con un botón sin dirección, no aparece.
- Una sola sesión a la vez: no se puede mandar a dos televisores.
- Chromecast no recibe el espejo de pantalla ni los streams por WebSocket. En los videos por WebSocket hay que dejar abierta la página de origen.
- No todos los televisores muestran los subtítulos. Los de una transmisión en vivo solo se ven si los dibuja el celular, y los `.ass` pierden sus estilos.
- Algunos celulares cortan el envío al apagar la pantalla: Ajustes › «Batería en segundo plano» › «Sin restricciones».

### Televisores y receptores probados

| Equipo | Estado |
|---|---|
| Philips 43PFG5102 / Saphi (DLNA) | Probado en el televisor real. |
| Kodi (DLNA) | Probado. |
| Chromecast | Probado en el equipo real. |
| Samsung, LG, Sony, Android TV / Google TV | Sin modelos anotados todavía. El Samsung 6 Series que aparece en las pruebas es una TV virtual de pruebas (`tools/virtual_tv.py`). |
| Receptor web en televisores | No hay pruebas registradas. |

Si la probás en otro equipo, contá cómo te fue (abajo).

## Datos y privacidad

No hay cuentas, analíticas ni servidores del autor. El historial, los favoritos y las listas se guardan en el celular (solo los favoritos pueden entrar en la copia de seguridad de Android). La app se conecta a las páginas que visitás, baja la lista de bloqueo de publicidad y, una vez por día, consulta en GitHub si hay una versión nueva sin enviar la versión instalada. Si buscás subtítulos, le manda a OpenSubtitles.com el nombre que escribiste. El receptor web y el servidor del video usan HTTP sin cifrar dentro de tu red: quien pueda capturar ese tráfico ve el video. El detalle completo está en la [Política de privacidad](POLITICA_DE_PRIVACIDAD.md).

## Reportar un problema

Abrí un [issue](https://github.com/TizianoBertinetti/castly/issues) contando qué hiciste, qué esperabas y qué pasó, la versión (Ajustes › Acerca de), el modelo del celular y el del televisor. Si falló un envío, adjuntá el informe de Ajustes › «Mandar informe del último envío al TV»: **los issues son públicos y el informe muestra qué estabas viendo**. Incluye el título del video, la dirección de la página, la del reproductor y la del video (pueden traer tokens de sesión), el nombre de tu televisor y direcciones IP de tu red. Antes de pegarlo, borrá o tapá esas líneas.

## Licencia

[MIT](LICENSE) © Tiziano Bertinetti. Detalle de componentes de terceros en [NOTICE](NOTICE) y textos completos en [`licenses/`](licenses); van también dentro del APK (Ajustes › Licencias).

Este repositorio arranca en noviembre de 2026: la app se desarrolló antes en un repositorio privado que incluye funciones de uso personal, por eso los primeros commits son grandes.
