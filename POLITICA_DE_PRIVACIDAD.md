# Política de privacidad — Castly

*Vigente desde el 23/10/2026.*

Castly manda al televisor (por DLNA, en tu red local) los videos que encontrás navegando en el celular. No tiene
cuentas, publicidad propia, analíticas ni servidores del autor: **no recopila datos personales**.

## Qué datos maneja y dónde quedan

| Dato | Para qué | Dónde queda |
|---|---|---|
| Historial de envíos, cola y favoritos (dirección de la página, título, posición) | Seguir donde quedaste y volver a mandar un video | Solo en el celular, en el almacenamiento privado de la app. El historial (`historial_de_envios.txt`) y la cola (`cola_de_reproduccion.txt`) quedan excluidos explícitamente de las copias de seguridad en la nube y transferencias de Android, y se borran con «Borrar datos de navegación» (Ajustes). Los favoritos y preferencias de Ajustes pueden incluirse en la copia de seguridad estándar de Android si la tenés activada en el teléfono, y se eliminan quitándolos o borrando los datos de la app. |
| Mini-logos web (`favicons`) | Mostrar el ícono de tus sitios guardados en Inicio | En caché privada por dominio (`favicons/`, excluida de las copias de seguridad de Android). No se eliminan al usar «Borrar datos de navegación» para conservar los íconos de tus favoritos; se eliminan al borrar los datos de la app o desinstalarla. |
| Archivos locales y miniaturas temporales de preview | Enviar videos, subtítulos (`.srt`/`.vtt`) o listas `.m3u` del teléfono y mostrar miniaturas 16:9 al previsualizar | Los archivos del teléfono se abren con el selector del sistema (SAF) sin permisos amplios de almacenamiento. Las miniaturas temporales de streams (`thumbs_tmp`) se guardan en caché y se eliminan inmediatamente al extraer el fotograma. |
| Lo que navegás (cookies, caché, sesiones) | Que las páginas funcionen como en un navegador | En el navegador interno de la app (WebView). «Borrar datos de navegación» en Ajustes lo limpia. |
| Dirección del video y encabezados de la página | Que el televisor pueda reproducirlo | Viajan solo dentro de tu red local, del celular al televisor. El celular hace de intermediario del video. |
| Televisores encontrados (nombre y dirección en la red) | Volver a conectarse al último televisor | Solo en el celular. |
| Informe de un envío (modelo del celular, versión de Android y de la app, red y direcciones IP locales) | Ayudarte si algo no anduvo | Se arma solo si tocás «Mandar informe» y lo compartís vos con la app que elijas. La app no lo manda sola a ningún lado. |

## Conexiones a internet que hace la app

- **Las páginas que visitás y tus sitios favoritos**, como cualquier navegador, incluidos los buscadores (Google, Bing o DuckDuckGo) si escribís una búsqueda, los favicons de tus sitios guardados y la carga de un video si elegís previsualizarlo antes de enviarlo.
- **La lista de bloqueo de publicidad** (HaGeZi), que se descarga de `raw.githubusercontent.com` y se actualiza sola; se puede apagar el bloqueo en Ajustes.
- **Los reproductores de VK, Dailymotion y Vimeo**, solo cuando mandás al televisor un video de esos sitios, para obtener la dirección del video.

Ninguna de estas conexiones manda tus datos al autor de la app.

## Permisos

- **Red, Wi-Fi y multicast local:** para descubrir televisores en tu red local y servirles el video por Wi-Fi.
- **Servicio multimedia y proyección en primer plano (`WAKE_LOCK`):** para que el celular no corte el envío al televisor cuando apagás la pantalla o cambiás de aplicación, y únicamente cuando iniciás una transmisión de pantalla en vivo.
- **Audio / grabación (`RECORD_AUDIO`):** permiso opcional que solo se solicita si activás manualmente «Incluir audio interno» al transmitir la pantalla en Android 10 o superior (`AudioPlaybackCapture`). El audio capturado se envía únicamente dentro de tu red Wi-Fi al televisor seleccionado; nunca se graba en disco ni se envía a internet.
- **Notificaciones:** para mostrar los controles de reproducción y el botón de detener mientras servís un video al televisor (opcional en Android 13 o superior).

## Borrar tus datos

Ajustes › «Borrar datos de navegación», o Ajustes de Android › Apps › Castly › Almacenamiento › Borrar datos.
Desinstalar la app borra todo.

## Contacto

Consultas en el repositorio del proyecto: <https://github.com/TizianoBertinetti/castly/issues>.