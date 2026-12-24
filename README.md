# Castly

[![CI](https://github.com/TizianoBertinetti/castly/actions/workflows/ci.yml/badge.svg)](https://github.com/TizianoBertinetti/castly/actions/workflows/ci.yml)
![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)
![Licencia](https://img.shields.io/badge/licencia-MIT-blue)

**Navegador para Android que encuentra el video de una página y lo manda a la tele, sin instalar nada en ella.** Funciona con televisores DLNA/UPnP, con Chromecast y con cualquier navegador de tu red.

[Versiones](https://github.com/TizianoBertinetti/castly/releases) · [Documentación técnica](docs/TECNICA.md) · [Cambios](CHANGELOG.md) · [Reportar un problema](https://github.com/TizianoBertinetti/castly/issues)

<p align="center">
  <img src="docs/capturas/navegador.webp" width="31%" alt="Una página abierta en Castly, con el aviso de dos videos encontrados y el botón Enviar al TV">
  <img src="docs/capturas/videos.webp" width="31%" alt="Lista de videos detectados en la página, con vista previa, enviar y agregar a la cola">
  <img src="docs/capturas/control.webp" width="31%" alt="Control remoto: pausa, saltos, volumen, pistas, temporizador y cola">
</p>
<p align="center"><sub>Abrís la página, elegís el video y lo manejás desde el celular. La «Samsung» de la captura es una tele simulada para las pruebas.</sub></p>

## Por qué existe

Encontraste un video en una página y lo querés ver en la tele. El botón de transmitir muchas veces no está, y si le pasás el enlace a la tele, no lo abre: el sitio le pide datos que ella no manda, o el formato no le sirve.

Castly pone el celular en el medio. Baja el video como si lo estuvieras mirando ahí y se lo entrega a la tele de una forma que entiende.

## Qué hace

- **Encuentra el video por vos** mientras navegás, y bloquea la publicidad de la página.
- **Lo manda sin perder calidad.** Si una tele DLNA no entiende el sonido o la imagen, podés activar la conversión para ese equipo.
- **Elegís calidad, idioma y subtítulos una vez** y los recuerda para el resto de la serie. También puede pasar solo al siguiente episodio.
- **Trae subtítulos** del video, de un archivo tuyo o de [OpenSubtitles.com](https://www.opensubtitles.com). Si la tele DLNA no sabe mostrarlos, los dibuja sobre la imagen.
- **El celular queda de control remoto,** también con la app cerrada: pausa, volumen, cola de videos y apagado con temporizador.
- **También manda** videos del teléfono, listas IPTV `.m3u` propias y la pantalla del celular.
- **Mirás en la tele y escuchás en el auricular,** para no despertar a nadie.

No manda videos de YouTube ni contenido con DRM (Netflix, Disney+ y similares).

## Instalar

Necesitás Android 8.0 o superior, y el celular y la tele en la misma red.

**Todavía no hay una versión publicada.** Cuando salga va a estar en [Releases](https://github.com/TizianoBertinetti/castly/releases); hasta entonces hay que [compilarla](#compilar).

1. Bajá `castly-X.Y.Z.apk` desde el celular y abrilo.
2. Android te va a pedir permiso para «instalar apps desconocidas», y Play Protect puede avisar: pasa con toda app que no viene de Play Store. Aceptá solo si la bajaste de acá. Desde una PC podés comprobar que es la original con `Get-FileHash .\castly-X.Y.Z.apk` en PowerShell, comparándolo con `SHA256SUMS.txt`.
3. Al abrirla, una visita guiada te muestra qué tocar: entrás a una página, le das play al video y tocás **Enviar al TV**.

Las versiones nuevas se instalan encima y conservan tus datos.

<details>
<summary><b>Si algo no anda</b></summary>

| Qué pasa | Qué probar |
|---|---|
| La tele no aparece | Misma red Wi-Fi o cable, no la de invitados, y DLNA/UPnP activado en la tele |
| El video se corta con la pantalla apagada | Ajustes › «Batería en segundo plano» › «Sin restricciones» |
| La tele no entiende el video o no tiene sonido | Activá la conversión para esa tele (solo DLNA; viene apagada) |
| No se detecta el video | Algunas páginas usan reproductores que no se pueden leer o atan el video a la sesión |
| Android dice que la firma no coincide | Tenés una compilación de otro origen: hay que desinstalarla antes, y se borran los datos |

Para reportar un envío que falló, adjuntá Ajustes › «Mandar informe del último envío al TV». Los issues son públicos y ese informe incluye la página, la dirección del video y las IP de tu red: tapá lo que no quieras mostrar.

</details>

## Dónde se probó

| Equipo | Estado |
|---|---|
| Philips 43PFG5102 (DLNA), Chromecast y Kodi | Funciona, probado en equipos reales |
| Conversión, subtítulos dibujados, Google TV y sonido por Bluetooth | Solo con equipos simulados |
| Samsung, LG, Sony y el receptor web en televisores | Sin pruebas registradas |

¿La probaste en otra tele? [Contame cómo te fue](https://github.com/TizianoBertinetti/castly/issues).

## Cómo funciona

La tele nunca recibe la dirección original del video: se lo pide al celular, que lo baja, lo reempaqueta y se lo sirve por la red de tu casa.

```mermaid
flowchart LR
    WEB["Sitio web"] --> CEL["Celular: detecta, baja y reempaqueta"]
    CEL -->|"video por HTTP local"| TV["Tele, Chromecast o navegador"]
    CEL -->|"play, pausa, volumen"| TV
```

- **Reempaquetado propio a MPEG-TS, sin recodificar.** No se pierde calidad y funciona en teles que rechazan HLS. A cambio, hay que mantener los demuxers y el muxer.
- **Servidor HTTP propio en vez de Ktor.** Ktor responde con `chunked`, que rompe televisores viejos.
- **Chromecast implementado a mano.** La app no depende de Google Play Services.

Los protocolos, la concurrencia, la seguridad y el resto de las decisiones están en la [documentación técnica](docs/TECNICA.md).

## Compilar

Con Android Studio, o el SDK de Android (API 36) y JDK 17 o superior:

```bash
git clone https://github.com/TizianoBertinetti/castly.git
cd castly
./gradlew :app:installDebug        # compila e instala en el celular conectado
./gradlew :app:testDebugUnitTest   # 564 tests
```

Kotlin, Jetpack Compose, Room, OkHttp y Media3. Las pruebas en emulador, la firma y el armado de una versión están en la [documentación técnica](docs/TECNICA.md).

## Privacidad y licencia

Sin cuentas, analíticas ni servidores propios. El historial queda en el celular, y los favoritos pueden entrar en la copia de seguridad de Android. Si buscás subtítulos, el nombre que escribas va a OpenSubtitles.com. Dentro de tu red, el video viaja por HTTP sin cifrar. El detalle está en la [política de privacidad](POLITICA_DE_PRIVACIDAD.md).

[MIT](LICENSE) © Tiziano Bertinetti. Componentes de terceros en [NOTICE](NOTICE) y [`licenses/`](licenses).
