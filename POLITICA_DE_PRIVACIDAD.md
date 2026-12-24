# Política de privacidad — Castly

*Actualizada el 22/12/2026.*

Castly manda al televisor (por DLNA o Chromecast, en tu red local) o a un navegador de tu red (receptor web) los
videos que encontrás navegando en el celular. No tiene cuentas, publicidad propia, analíticas ni servidores del
autor: **el autor no recopila datos personales**.

## Qué datos maneja y dónde quedan

| Dato | Para qué | Dónde queda |
|---|---|---|
| Historial de envíos, cola y favoritos (dirección de la página, título, posición) | Seguir donde quedaste y volver a mandar un video | Solo en el celular, en el almacenamiento privado de la app. El historial (`historial_de_envios.txt`) y la cola (`cola_de_reproduccion.txt`) quedan excluidos explícitamente de las copias de seguridad en la nube y transferencias de Android, y se borran con «Borrar datos de navegación» (Ajustes). Los favoritos pueden incluirse en la copia de seguridad estándar de Android si la tenés activada en el teléfono, y se eliminan quitándolos o borrando los datos de la app. Las preferencias de Ajustes quedan excluidas de esas copias. |
| Lo que elegiste en cada serie (audio, subtítulos, desfase y calidad) y los subtítulos que bajaste | Que el próximo capítulo arranque igual y no haya que bajarlos otra vez | En el almacenamiento privado de la app, excluidos de las copias de seguridad de Android. Se borran con «Borrar datos de navegación». |
| Cómo anduvo cada sitio desde el que enviaste videos (dominio, cuántos envíos salieron bien y cuántos fallaron seguidos) y en cuáles hay siguiente episodio | Avisarte si un sitio deja de andar y mostrar los que más usás | Solo en el celular, excluido de las copias de seguridad de Android. Se borra con «Borrar datos de navegación». |
| Vínculo con un televisor Google TV o Android TV | Manejar sus menús sin volver a escribir el código | La clave queda en el almacén seguro de Android, y la identificación del televisor en las preferencias privadas de la app, excluidas de las copias de seguridad. Se borran con los datos de la app. |
| Sesión de OpenSubtitles.com, si entrás con tu cuenta | Tener más descargas por día | Se guarda solo la credencial que devuelve el servicio, en las preferencias privadas de la app; **la contraseña no se guarda**. Se borra con «Borrar datos de navegación». |
| Copia de seguridad en un archivo | Pasar tus cosas a otro celular | Solo si la pedís en Ajustes, en el lugar que elijas. Tiene tus sitios, el historial, lo elegido en cada serie y las listas de canales, **sin cifrar**: guardala donde solo vos la veas. No lleva cookies, sesiones ni la cuenta de OpenSubtitles. |
| Mini-logos web (`favicons`) | Mostrar el ícono de tus sitios guardados en Inicio | En caché privada por dominio (`favicons/`, excluida de las copias de seguridad de Android). No se eliminan al usar «Borrar datos de navegación» para conservar los íconos de tus favoritos; se eliminan al borrar los datos de la app o desinstalarla. |
| Archivos locales y miniaturas temporales de preview | Enviar videos, subtítulos (`.srt`/`.vtt`) o listas `.m3u` del teléfono y mostrar miniaturas 16:9 al previsualizar | Los archivos del teléfono se abren con el selector del sistema (SAF) sin permisos amplios de almacenamiento. Las miniaturas temporales de streams (`thumbs_tmp`) se guardan en caché y se eliminan inmediatamente al extraer el fotograma. |
| Lo que navegás (cookies, caché, sesiones) | Que las páginas funcionen como en un navegador | En el navegador interno de la app (WebView), excluido de las copias de seguridad de Android. «Borrar datos de navegación» en Ajustes lo limpia. |
| Dirección del video y encabezados de la página | Que el televisor pueda reproducirlo | El celular los usa para pedirle el video al sitio y hace de intermediario: al televisor (o al navegador receptor) le llega, por tu red local, una dirección del propio celular. |
| Listas IPTV que importás, con sus canales y favoritos | Volver a abrirlas sin importarlas de nuevo | En el almacenamiento privado de la app, excluidas de las copias de seguridad de Android. Se borran desde la pantalla de listas o borrando los datos de la app; «Borrar datos de navegación» no las toca. |
| Televisores usados (dirección en tu red) y sitios con el bloqueo de publicidad pausado | Volver a conectarse al último televisor y respetar tus excepciones | En las preferencias privadas de la app, excluidas de las copias de seguridad de Android. «Borrar datos de navegación» no las toca; se eliminan borrando los datos de la app. |
| Informe del último envío al TV (título del video; dirección de la página, del reproductor y del video, que pueden traer tokens de sesión; nombre, modelo y dirección IP del televisor; modelo del celular, versión de Android y de la app, red y direcciones IP locales; detalle técnico y errores) | Ayudarte si algo no anduvo | Se guarda automáticamente después de cada envío en el almacenamiento privado de la app (solo el último), excluido de las copias de seguridad de Android. Se borra con «Borrar datos de navegación» (Ajustes). Solo sale del celular si lo compartís vos con «Mandar informe» y la app que elijas. |

## Conexiones a internet que hace la app

- **Las páginas que visitás y tus sitios favoritos**, como cualquier navegador, incluidos los buscadores (Google, Bing o DuckDuckGo) si escribís una búsqueda, los favicons de tus sitios guardados y la carga de un video si elegís previsualizarlo antes de enviarlo.
- **Las listas IPTV por dirección web**: cuando importás o actualizás una, la app la descarga del servidor que indicaste; al reproducir un canal, le pide el video a su servidor.
- **El aviso de versión nueva**: como mucho una vez por día (cuando abrís la app) consulta en `api.github.com` cuál es la última versión publicada. No manda la versión que tenés ni ningún dato tuyo; como en cualquier conexión, GitHub ve tu dirección IP. Se apaga en Ajustes › «Avisar versiones nuevas».
- **La lista de bloqueo de publicidad** (HaGeZi), que se descarga de `raw.githubusercontent.com` y se actualiza sola; se puede apagar el bloqueo en Ajustes.
- **OpenSubtitles.com**, solo cuando buscás subtítulos: recibe el nombre de la película o serie que escribiste, el idioma, qué archivo elegiste y tu dirección IP. Si decidís entrar con una cuenta, también tu usuario y contraseña, por conexión cifrada.
- **La página del próximo episodio**, o la de un video del historial cuyo enlace venció: la app la abre sin mostrarla para encontrar el video. Lo primero se apaga en Ajustes › «Siguiente episodio automático».
- **Los reproductores de VK, Dailymotion y Vimeo**, solo cuando mandás al televisor un video de esos sitios, para obtener la dirección del video.

Ninguna de estas conexiones manda tus datos al autor de la app.

## Conexiones dentro de tu red local

- **DLNA:** la app busca televisores por SSDP y les sirve el video desde el celular por HTTP (sin cifrar), aceptando solo la dirección del televisor elegido.
- **Chromecast:** la app lo busca por DNS-SD, lo controla por una conexión cifrada dentro de tu red (no verifica la identidad del certificado, porque el de Chromecast no está en el almacén del sistema) y le sirve el video desde el celular. Para reproducir, el Chromecast carga el receptor multimedia de Google, que tiene las condiciones y la política de privacidad de Google.
- **Google TV / Android TV:** si vinculás uno, la app le manda las teclas del control remoto por una conexión cifrada dentro de tu red y recuerda su certificado para reconocerlo la próxima vez.
- **Receptor web (QR / PIN):** mientras lo usás, el celular levanta un servidor HTTP en tu red. Un navegador se vincula escaneando el QR o con un PIN de 4 dígitos (los intentos están limitados). La página la sirve el celular, sin recursos de internet. El tráfico va sin cifrar: no lo uses en redes compartidas o públicas.
- **Espejo de pantalla:** todo lo que se ve en la pantalla (incluidas notificaciones) viaja al televisor o navegador elegido hasta que lo detenés.

## Permisos

- **Red, Wi-Fi y multicast local:** para descubrir televisores en tu red local y servirles el video por Wi-Fi.
- **Servicio multimedia y proyección en primer plano (`WAKE_LOCK`):** para que el celular no corte el envío al televisor cuando apagás la pantalla o cambiás de aplicación, y únicamente cuando iniciás una transmisión de pantalla en vivo.
- **Audio / grabación (`RECORD_AUDIO`):** permiso opcional que solo se solicita si activás manualmente «Incluir audio interno» al transmitir la pantalla en Android 10 o superior (`AudioPlaybackCapture`). El audio capturado se envía únicamente dentro de tu red Wi-Fi al televisor o navegador seleccionado; nunca se graba en disco ni se envía a internet.
- **Notificaciones:** para mostrar los controles de reproducción y el botón de detener mientras servís un video al televisor (opcional en Android 13 o superior).

## Borrar tus datos

Ajustes › «Borrar datos de navegación», o Ajustes de Android › Apps › Castly › Almacenamiento › Borrar datos.
Desinstalar la app borra todo.

## Contacto

Consultas en el repositorio del proyecto: <https://github.com/TizianoBertinetti/castly/issues>.