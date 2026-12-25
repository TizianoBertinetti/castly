/**
 * video_sniffer.js
 *
 * Script inyectado en cada página (y sus iframes) para capturar URLs de video
 * que se asignan dinámicamente via JavaScript — ANTES de que hagan la petición de red.
 *
 * Técnicas cubiertas:
 * 1. HTMLVideoElement.src / HTMLVideoElement.setAttribute('src')
 * 2. HTMLSourceElement.src / setAttribute('src')
 * 3. window.fetch() — URL, JSON con URLs adentro y playlists HLS por contenido
 * 4. XMLHttpRequest — ídem (texto y arraybuffer)
 * 5. MutationObserver — <video>/<source> agregados al DOM o con el atributo src cambiado
 * 6. WebSocket — players que reciben MPEG-TS por un socket y lo dibujan en un <canvas> (JSMpeg)
 *
 * Los sitios de deportes suelen servir el .m3u8 disfrazado (.txt, .css, .png, sin extensión,
 * con Content-Type falso): por eso se mira si la respuesta EMPIEZA con "#EXTM3U".
 * Lo que se le asigna a un <video> es video aunque la URL no lo diga (p.ej. /p.php?v=… que
 * redirige a un MP4): eso se reporta siempre, sin mirar la extensión.
 *
 * Lo que se le asigna a un <audio> (música de fondo, aunque sea un .mp4) se avisa aparte para
 * que nunca se tome como el video.
 *
 * Comunicación con Kotlin: AndroidBridge.onVideoDetected(url, frameUrl),
 * AndroidBridge.onHlsDetected(url, frameUrl) para playlists reconocidos por contenido,
 * AndroidBridge.onMediaSource(url, frameUrl) para el src de un <video> y
 * AndroidBridge.onAudioSource(url, frameUrl) para el de un <audio> y
 * AndroidBridge.onSubtitleSource(url, lang, label) para los subtítulos de un <track>, de la
 *   configuración del player o reconocidos por contenido,
 * AndroidBridge.onSubtitleDiscarded(url) para un .vtt que resultó ser de miniaturas,
 * AndroidBridge.onPlaylistParts(urls) con las calidades y los pedazos que nombra un playlist,
 * AndroidBridge.onInlinePlaylist(text, frameUrl, report) para un playlist HLS armado en memoria,
 * AndroidBridge.onWebSocketStream(url, frameUrl) para un WebSocket que trae MPEG-TS,
 * AndroidBridge.onWebSocketData(url, base64) con sus datos cuando isRelaying(url) y
 * AndroidBridge.onUnsupportedPlayer(kind, url) para un video que no se puede mandar.
 *
 * NOTA: Se registra como document-start script (WebViewCompat.addDocumentStartJavaScript),
 * así corre antes que los scripts de la página y también dentro de los iframes del player.
 * Si el WebView no lo soporta, se inyecta con evaluateJavascript en el frame principal.
 */
(function castlySniffer() {
    'use strict';

    // Evitar doble inyección en la misma página
    if (window.__castlySnifferActive) return;
    Object.defineProperty(window, '__castlySnifferActive', { value: true, enumerable: false });

    // ── Ganchos invisibles ───────────────────────────────────────────────────
    // Algunos players (anti-adblock / anti-devtools) revisan que fetch y XHR sigan siendo
    // "[native code]" y se niegan a arrancar si no. Hacemos que toString devuelva el original.
    const nativeToString = Function.prototype.toString;
    const masked = new WeakMap();
    function toStringProxy() {
        return nativeToString.call(masked.has(this) ? masked.get(this) : this);
    }
    masked.set(toStringProxy, nativeToString);
    try { Object.defineProperty(toStringProxy, 'name', { value: 'toString' }); } catch (e) {}
    Function.prototype.toString = toStringProxy;
    function mask(fake, original) {
        masked.set(fake, original);
        try { Object.defineProperty(fake, 'name', { value: original.name }); } catch (e) {}
        return fake;
    }

    // ── Patrones de URLs de video ────────────────────────────────────────────
    // Solo extensiones/rutas inequívocas: "manifest", "playlist" o "/stream/" a secas
    // matchean manifest.json, playlists de música, APIs, etc.
    // Se miran contra la ruta: en los parámetros suele venir otra URL que no es el video (el ping
    // de estadísticas de JW Player lleva "…mpd", la página de un player lleva "?url=…m3u8").
    const VIDEO_PATTERNS = [
        /\.m3u8(\/|$)/i,
        /\.mpd(\/|$)/i,
        /\.mp4(\/|$)/i,
        // En esas carpetas también hay .js, .css e imágenes: solo lo que no tiene extensión
        /\/(hls|dash)\/(.*\/)?[^\/.]+$/i,
    ];
    // Pedazos de un MP4 cortado ("init.mp4", "seg-12-v1.mp4"): el video es el manifiesto que los nombra
    const MP4_PIECE = /\/(init([-_.]?(stream|video|audio)?[-_]?\w{0,4})?|(seg|segment|chunk|frag|fragment)[-_.]?\d+([-_.][^\/]*)?)\.mp4$/i;

    function isVideoUrl(url) {
        if (!url || typeof url !== 'string') return false;
        if (url.startsWith('blob:') || url.startsWith('data:')) return false;
        let path;
        try {
            path = new URL(url, document.baseURI || window.location.href).pathname;
        } catch (e) {
            return false;
        }
        return VIDEO_PATTERNS.some(pattern => pattern.test(path)) && !MP4_PIECE.test(path);
    }

    /** Los players suelen usar rutas relativas: el TV necesita la URL absoluta. */
    function toAbsolute(url) {
        try {
            return new URL(url, document.baseURI || window.location.href).href;
        } catch (e) {
            return null;
        }
    }

    function urlOf(input) {
        if (!input) return null;
        if (typeof input === 'string') return input;
        return input.url || input.href || String(input);
    }

    const reported = new Set();
    const hlsReported = new Set();
    const hlsMasterReported = new Set();
    const dashReported = new Set();

    function bridge(method, absolute) {
        try {
            if (window.AndroidBridge && window.AndroidBridge[method]) {
                window.AndroidBridge[method](absolute, window.location.href);
            }
        } catch (e) {
            // AndroidBridge no disponible
        }
    }

    function reportUrl(url) {
        url = urlOf(url);
        if (!isVideoUrl(url)) return;
        const absolute = toAbsolute(url);
        if (!absolute || !absolute.startsWith('http') || reported.has(absolute) || parts.has(absolute)) return;
        reported.add(absolute);
        bridge('onVideoDetected', absolute);
    }

    /** src de un <video> (o de un <source> dentro de uno): se reporta sin importar la extensión. */
    function reportMediaSource(url) {
        url = urlOf(url);
        if (!url || typeof url !== 'string') return;
        if (/^data:(application|audio)\/(vnd\.apple\.|x-)?mpegurl/i.test(url)) {
            readInMemory(url).then(function(text) { reportInlinePlaylist(text, url); }).catch(function() {});
            return;
        }
        if (url.startsWith('blob:') || url.startsWith('data:')) return;
        const absolute = toAbsolute(url);
        if (!absolute || !absolute.startsWith('http') || reported.has(absolute)) return;
        reported.add(absolute);
        bridge('onMediaSource', absolute);
    }

    /** src de un <audio>: se avisa para descartarlo, aunque ya se haya reportado como video. */
    const audioReported = new Set();
    function reportAudioSource(url) {
        url = urlOf(url);
        if (!url || typeof url !== 'string' || url.startsWith('blob:') || url.startsWith('data:')) return;
        const absolute = toAbsolute(url);
        if (!absolute || !absolute.startsWith('http') || audioReported.has(absolute)) return;
        audioReported.add(absolute);
        reported.add(absolute); // que fetch/XHR no lo reporten después como video
        bridge('onAudioSource', absolute);
    }

    function isVideoSource(el) {
        if (el instanceof HTMLVideoElement) return true;
        return el instanceof HTMLSourceElement && el.parentNode instanceof HTMLVideoElement;
    }

    function isAudioSource(el) {
        if (el instanceof HTMLAudioElement) return true;
        return el instanceof HTMLSourceElement && el.parentNode instanceof HTMLAudioElement;
    }

    /**
     * Elementos <video>/<audio>/<source>: los de video se reportan siempre, los de audio se
     * descartan y un <source> todavía suelto, por patrón.
     */
    function reportElementSource(el, value) {
        if (isVideoSource(el)) reportMediaSource(value);
        else if (isAudioSource(el)) reportAudioSource(value);
        else reportUrl(value);
    }

    function reportHlsResponse(url) {
        const absolute = toAbsolute(urlOf(url));
        if (!absolute || !absolute.startsWith('http') || audioReported.has(absolute) || hlsReported.has(absolute) || parts.has(absolute)) return;
        hlsReported.add(absolute);
        reported.add(absolute);
        bridge('onHlsDetected', absolute);
    }

    function reportHlsMasterResponse(url) {
        const absolute = toAbsolute(urlOf(url));
        if (!absolute || !absolute.startsWith('http') || audioReported.has(absolute) || hlsMasterReported.has(absolute)) return;
        hlsMasterReported.add(absolute);
        hlsReported.add(absolute);
        reported.add(absolute);
        bridge('onHlsMasterDetected', absolute);
    }

    // Lo que nombra un playlist (calidades, audios, pedazos .mp4 o .vtt) es parte del mismo video. Sin
    // esto, un HLS cortado en .mp4 aparecía como una docena de videos.
    const MAX_PARTS = 6000;
    const parts = new Set();
    const partsRead = new Set();

    function reportPlaylistParts(url, text) {
        // Una lista de canales también empieza con #EXTM3U, pero ahí cada renglón es otro video
        if (text.indexOf('#EXT-X-TARGETDURATION') < 0 && text.indexOf('#EXT-X-STREAM-INF') < 0) return;
        const base = isInMemory(url) ? undefined : toAbsolute(urlOf(url));
        const live = text.indexOf('#EXT-X-STREAM-INF') < 0 && text.indexOf('#EXT-X-ENDLIST') < 0;
        if (!live && partsRead.has(base)) return;
        if (!live && base) partsRead.add(base);
        const found = [];
        function add(ref) {
            if (parts.size >= MAX_PARTS || isInMemory(ref)) return;
            let absolute;
            try { absolute = new URL(ref, base).href; } catch (e) { return; }
            if (!absolute.startsWith('http') || absolute === base || parts.has(absolute)) return;
            parts.add(absolute);
            found.push(absolute);
        }
        text.split(/\r?\n/).forEach(function(raw) {
            const line = raw.trim();
            if (!line) return;
            if (line.charAt(0) !== '#') { add(line); return; }
            const uri = /^#EXT-X-(MEDIA|MAP|I-FRAME-STREAM-INF|PART|PRELOAD-HINT)\b/.test(line) && line.match(/URI="([^"]+)"/);
            if (uri) add(uri[1]);
        });
        if (found.length) bridge('onPlaylistParts', found.join('\n'));
    }

    function reportHlsText(url, text) {
        if (!startsWithM3u(text)) return;
        reportPlaylistParts(url, text);
        if (isHlsMasterText(text)) reportHlsMasterResponse(url);
        else reportHlsResponse(url);
    }

    function reportDashResponse(url) {
        const absolute = toAbsolute(urlOf(url));
        if (!absolute || !absolute.startsWith('http') || audioReported.has(absolute) || dashReported.has(absolute)) return;
        dashReported.add(absolute);
        reported.add(absolute);
        bridge('onDashDetected', absolute);
    }

    // ── Playlists armados en memoria ─────────────────────────────────────────
    // Algunos players bajan un JSON con las direcciones y arman el .m3u8 ahí mismo, en un blob: o
    // data: que solo existe en la página. Se le pasa el texto al celular, que lo guarda y lo sirve.
    const MAX_INLINE_CHARS = 2000000;
    const MAX_INLINE_CHILDREN = 20;
    const inlineSeen = new Set();
    /** blob: que nombra un master ya visto: son sus calidades, no otros videos. */
    const inlineChildren = new Set();

    function isInMemory(url) {
        return typeof url === 'string' && (url.startsWith('blob:') || url.startsWith('data:'));
    }

    function readInMemory(url) {
        return origFetch ? origFetch.call(window, url).then(function(r) { return r.text(); }) : Promise.reject();
    }

    function sendInline(text, report) {
        try {
            if (window.AndroidBridge && window.AndroidBridge.onInlinePlaylist) {
                return window.AndroidBridge.onInlinePlaylist(text, window.location.href, report) || '';
            }
        } catch (e) {}
        return '';
    }

    function reportInlinePlaylist(text, url) {
        if (inlineChildren.has(url)) return;
        if (!startsWithM3u(text) || text.length > MAX_INLINE_CHARS || inlineSeen.has(text)) return;
        // Un vivo lo va rearmando la página: guardado quedaría congelado
        if (text.indexOf('#EXT-X-STREAM-INF') < 0 && text.indexOf('#EXT-X-ENDLIST') < 0) return;
        inlineSeen.add(text);
        reportPlaylistParts(url, text);
        // Un master que nombra otros playlists en memoria: primero se guardan esos
        const children = Array.from(new Set(text.match(/blob:[^"\s]+/g) || []));
        if (!children.length) {
            sendInline(text, true);
            return;
        }
        children.forEach(function(child) { inlineChildren.add(child); });
        if (children.length > MAX_INLINE_CHILDREN) return;
        Promise.all(children.map(function(child) {
            return readInMemory(child).then(function(body) {
                if (body.indexOf('#EXT-X-ENDLIST') < 0) return [child, ''];
                return [child, sendInline(body, false)];
            });
        })).then(function(saved) {
            if (saved.some(function(pair) { return !pair[1]; })) return;
            let whole = text;
            saved.forEach(function(pair) { whole = whole.split(pair[0]).join(pair[1]); });
            sendInline(whole, true);
        }).catch(function() {});
    }

    // ── Subtítulos ───────────────────────────────────────────────────────────
    const SUBTITLE_FILE = /\.(vtt|webvtt|srt|ass|ssa|ttml|dfxp)$/i;
    const subtitlesReported = new Set();

    function reportSubtitle(url, lang, label) {
        const absolute = toAbsolute(url);
        if (!absolute || !absolute.startsWith('http')) return;
        const key = absolute + '|' + (lang || '') + '|' + (label || '');
        if (subtitlesReported.has(key) || subtitlesReported.size > 200) return;
        subtitlesReported.add(key);
        try {
            if (window.AndroidBridge && window.AndroidBridge.onSubtitleSource) {
                window.AndroidBridge.onSubtitleSource(absolute, lang || '', label || '');
            }
        } catch (e) {
            // AndroidBridge no disponible
        }
    }

    /** Valor de una clave en un objeto de JSON o de JavaScript: "file": "x", file: 'x'. */
    const fieldPatterns = {};
    function fieldOf(object, names) {
        const pattern = fieldPatterns[names] || (fieldPatterns[names] =
            new RegExp('(?:^|[{,\\s"\'])(?:' + names + ')["\']?\\s*:\\s*(?:"([^"]*)"|\'([^\']*)\')', 'i'));
        const match = object.match(pattern);
        return match ? (match[1] || match[2] || '') : '';
    }

    /** Las pistas de la configuración de un player: {file: "es.vtt", label: "Español", kind: "captions"}. */
    function reportTracksInText(text) {
        if (!/\.(vtt|srt|ass|ssa|ttml|dfxp)\b/i.test(text)) return;
        const objects = text.match(/\{[^{}]{1,2000}\}/g) || [];
        objects.forEach(function(object) {
            const file = fieldOf(object, 'file|src|url|link|path|vtt|srt');
            if (!file || !SUBTITLE_FILE.test(file.split(/[?#]/)[0])) return;
            if (/thumb|sprite|storyboard|preview|metadata|chapters/i.test(fieldOf(object, 'kind|type') + ' ' + file.split(/[?#]/)[0].split('/').pop())) return;
            reportSubtitle(file, fieldOf(object, 'srclang|lang|language|code|locale'), decodeEscapes(fieldOf(object, 'label|name|title')));
        });
    }

    function decodeEscapes(text) {
        return text.replace(/\\u([0-9a-f]{4})/gi, function(_, code) { return String.fromCharCode(parseInt(code, 16)); });
    }

    /** Un WebVTT reconocido por contenido. true si lo era, aunque no sirva como subtítulos. */
    function reportVttResponse(url, text) {
        if (typeof text !== 'string' || !/^\uFEFF?\s*WEBVTT/.test(text.slice(0, 64))) return false;
        const absolute = toAbsolute(urlOf(url));
        if (!absolute || !absolute.startsWith('http') || parts.has(absolute)) return true;
        if (/#xywh=|\.(jpe?g|png|webp)\s*(\n|$)/i.test(text.slice(0, 2000))) {
            // Las miniaturas de la barra también vienen en WebVTT
            bridge('onSubtitleDiscarded', absolute);
        } else if (text.indexOf('X-TIMESTAMP-MAP') < 0 && !/(seg|chunk|frag)[^/]*$|\d{3,}\.(web)?vtt$/i.test(absolute.split(/[?#]/)[0])) {
            // Los pedazos de un HLS no: esa pista sale del playlist
            reportSubtitle(absolute, '', '');
        }
        return true;
    }

    function reportUrlsInText(text) {
        if (!text || text.length > 200000) return; // Evitar procesar respuestas enormes
        // JSON suele escapar las barras: "https:\/\/cdn\/video.m3u8"
        const unescaped = text.split('\\/').join('/');
        reportTracksInText(unescaped);
        const matches = unescaped.match(/https?:\/\/[^"'\s\\<>]+/g) || [];
        matches.filter(isVideoUrl).forEach(reportUrl);
    }

    function startsWithM3u(text) {
        return typeof text === 'string' && text.replace(/^﻿/, '').trimStart().startsWith('#EXTM3U');
    }

    function isHlsMasterText(text) {
        return startsWithM3u(text) && /#EXT-X-STREAM-INF\b/i.test(text);
    }

    function startsWithMpd(text) {
        if (typeof text !== 'string') return false;
        const head = text.replace(/^﻿/, '').trimStart().slice(0, 1024)
            .replace(/^(?:<\?[\s\S]*?\?>\s*|<!--[\s\S]*?-->\s*)*/, '');
        return /^<mpd(?=[\s>/])/i.test(head);
    }

    const M3U_BYTES = [0x23, 0x45, 0x58, 0x54, 0x4D, 0x33, 0x55]; // "#EXTM3U"
    function bytesStartWithM3u(buffer) {
        try {
            let bytes = new Uint8Array(buffer, 0, Math.min(buffer.byteLength, 64));
            let i = 0;
            if (bytes[0] === 0xEF && bytes[1] === 0xBB && bytes[2] === 0xBF) i = 3; // BOM
            while (i < bytes.length && (bytes[i] === 0x20 || bytes[i] === 0x0A || bytes[i] === 0x0D || bytes[i] === 0x09)) i++;
            return M3U_BYTES.every((b, k) => bytes[i + k] === b);
        } catch (e) {
            return false;
        }
    }

    function bytesStartWithMpd(buffer) {
        try {
            const bytes = new Uint8Array(buffer, 0, Math.min(buffer.byteLength, 512));
            let text = '';
            for (let i = 0; i < bytes.length; i++) text += String.fromCharCode(bytes[i]);
            return startsWithMpd(text);
        } catch (e) {
            return false;
        }
    }

    /** Tipos que nunca son un playlist: no vale la pena mirar el contenido. */
    function isSurelyMedia(contentType) {
        return /^(video\/(mp2t|mp4|webm)|audio\/|font\/)/i.test(contentType) || contentType.includes('event-stream');
    }

    // ── 1-2. Interceptar el setter de src de <video>/<audio> y de <source> ───
    function hookSrcSetter(proto) {
        const descriptor = Object.getOwnPropertyDescriptor(proto, 'src');
        if (!descriptor || !descriptor.set) return;
        const origSet = descriptor.set;
        Object.defineProperty(proto, 'src', {
            set: mask(function(val) {
                reportElementSource(this, val);
                origSet.call(this, val);
            }, origSet),
            get: descriptor.get,
            configurable: true,
            enumerable: descriptor.enumerable
        });
    }
    hookSrcSetter(HTMLMediaElement.prototype);
    hookSrcSetter(HTMLSourceElement.prototype);

    // new Audio(url) carga la URL sin pasar por el setter de src
    const OrigAudio = window.Audio;
    if (typeof OrigAudio === 'function') {
        window.Audio = mask(new Proxy(OrigAudio, {
            construct(target, args, newTarget) {
                if (args.length) reportAudioSource(args[0]);
                return Reflect.construct(target, args, newTarget);
            }
        }), OrigAudio);
    }

    // ── 2. Interceptar setAttribute para src ─────────────────────────────────
    const origSetAttribute = Element.prototype.setAttribute;
    Element.prototype.setAttribute = mask(function setAttribute(name, value) {
        if (String(name).toLowerCase() === 'src' &&
            (this instanceof HTMLMediaElement || this instanceof HTMLSourceElement)) {
            reportElementSource(this, value);
        }
        return origSetAttribute.apply(this, arguments);
    }, origSetAttribute);

    // ── 3. Interceptar fetch() ───────────────────────────────────────────────
    const MAX_INSPECT_BYTES = 200000;

    function readCappedText(res, maxBytes) {
        if (!res.body || typeof res.body.getReader !== 'function') {
            return res.text().then(function(text) {
                return text && text.length > maxBytes ? text.slice(0, 64) : text;
            });
        }
        const reader = res.body.getReader();
        const decoder = new TextDecoder('utf-8');
        let text = '';
        let total = 0;
        function step() {
            return reader.read().then(function(chunk) {
                if (!chunk || chunk.done) return text + decoder.decode();
                total += chunk.value.byteLength;
                if (total > maxBytes) {
                    reader.cancel().catch(function() {});
                    return text.length >= 64 ? text.slice(0, 64) : (text + decoder.decode(chunk.value, { stream: false })).slice(0, 64);
                }
                text += decoder.decode(chunk.value, { stream: true });
                return step();
            });
        }
        return step();
    }

    /** El texto entero de una respuesta de la que ya se leyó el primer pedazo. */
    function readRest(reader, first) {
        const decoder = new TextDecoder('utf-8');
        let text = decoder.decode(first, { stream: true });
        function step() {
            return reader.read().then(function(chunk) {
                if (chunk.done) return text + decoder.decode();
                text += decoder.decode(chunk.value, { stream: true });
                return step();
            });
        }
        return step();
    }

    const origFetch = window.fetch;
    if (origFetch) {
        window.fetch = mask(function fetch(input, init) {
            const url = urlOf(input);
            reportUrl(url);

            return origFetch.apply(this, arguments).then(function(response) {
                try {
                    inspectFetchResponse(response, url);
                } catch (e) {}
                return response;
            });
        }, origFetch);
    }

    function inspectFetchResponse(response, requestUrl) {
        const url = response.url || requestUrl;
        if (isInMemory(url)) {
            response.clone().text().then(function(text) { reportInlinePlaylist(text, url); }).catch(function() {});
            return;
        }
        const contentType = (response.headers.get('content-type') || '').toLowerCase();
        if (contentType.includes('mpegurl')) {
            response.clone().text().then(function(text) {
                if (startsWithM3u(text)) reportHlsText(url, text); else reportHlsResponse(url);
            }).catch(function() { reportHlsResponse(url); });
            return;
        }
        if (contentType.includes('dash+xml')) {
            reportDashResponse(url);
            return;
        }
        if (isSurelyMedia(contentType) || !response.body) return;
        const rawLength = response.headers.get('content-length');
        const length = rawLength ? parseInt(rawLength, 10) : NaN;

        if ((contentType.includes('json') || contentType.includes('xml') || contentType.includes('text/plain') || contentType.includes('vtt')) && (Number.isNaN(length) || length < MAX_INSPECT_BYTES)) {
            // Puede ser un playlist/MPD con Content-Type de texto/xml o un JSON con la URL del video
            readCappedText(response.clone(), MAX_INSPECT_BYTES).then(function(text) {
                if (startsWithM3u(text)) reportHlsText(url, text);
                else if (startsWithMpd(text)) reportDashResponse(url);
                else if (!reportVttResponse(url, text)) reportUrlsInText(text);
            }).catch(function() {});
            return;
        }
        // Cualquier otra cosa (octet-stream, image/png, text/css...): mirar solo los primeros bytes
        const reader = response.clone().body.getReader();
        reader.read().then(function(chunk) {
            if (chunk && chunk.value) {
                const slice = chunk.value.buffer.slice(
                    chunk.value.byteOffset, chunk.value.byteOffset + Math.min(chunk.value.byteLength, 4096)
                );
                if (bytesStartWithM3u(slice)) {
                    readRest(reader, chunk.value).then(function(text) { reportHlsText(url, text); }).catch(function() { reportHlsResponse(url); });
                    return;
                }
                if (bytesStartWithMpd(slice)) reportDashResponse(url);
                else reportVttResponse(url, new TextDecoder().decode(slice));
            }
            reader.cancel().catch(function() {});
        }).catch(function() {});
    }

    // ── 4. Interceptar XMLHttpRequest ────────────────────────────────────────
    const origXhrOpen = XMLHttpRequest.prototype.open;
    const xhrMeta = new WeakMap();
    function onXhrLoad() {
        try {
            const meta = xhrMeta.get(this);
            const contentType = (this.getResponseHeader('content-type') || '').toLowerCase();
            const finalUrl = this.responseURL || (meta && meta.requestUrl);
            if (isInMemory(finalUrl)) {
                if (this.responseType === '' || this.responseType === 'text') reportInlinePlaylist(this.responseText, finalUrl);
                else if (this.responseType === 'arraybuffer' && this.response && bytesStartWithM3u(this.response)) {
                    reportInlinePlaylist(new TextDecoder().decode(this.response), finalUrl);
                }
                return;
            }
            const body = this.responseType === '' || this.responseType === 'text' ? this.responseText
                : this.responseType === 'arraybuffer' && this.response && bytesStartWithM3u(this.response) ? new TextDecoder().decode(this.response)
                : null;
            if (startsWithM3u(body)) {
                reportHlsText(finalUrl, body);
            } else if (contentType.includes('mpegurl')) {
                reportHlsResponse(finalUrl);
            } else if (contentType.includes('dash+xml')) {
                reportDashResponse(finalUrl);
            } else if (this.responseType === '' || this.responseType === 'text') {
                const text = this.responseText;
                if (startsWithMpd(text)) reportDashResponse(finalUrl);
                else if (!reportVttResponse(finalUrl, text) && !isSurelyMedia(contentType)) reportUrlsInText(text);
            } else if (this.responseType === 'json' && this.response && !isSurelyMedia(contentType)) {
                reportUrlsInText(JSON.stringify(this.response));
            } else if (this.responseType === 'document' && this.responseXML && this.responseXML.documentElement) {
                if (/^mpd$/i.test(this.responseXML.documentElement.localName || this.responseXML.documentElement.nodeName)) {
                    reportDashResponse(finalUrl);
                }
            } else if (this.responseType === 'arraybuffer' && this.response && !isSurelyMedia(contentType)) {
                if (bytesStartWithMpd(this.response)) reportDashResponse(finalUrl);
                else if (this.response.byteLength < MAX_INSPECT_BYTES) reportVttResponse(finalUrl, new TextDecoder().decode(this.response));
            }
        } catch (e) {}
    }
    XMLHttpRequest.prototype.open = mask(function open(method, url) {
        reportUrl(url);
        const requestUrl = urlOf(url);
        const existing = xhrMeta.get(this);
        if (existing) {
            existing.requestUrl = requestUrl;
        } else {
            xhrMeta.set(this, { requestUrl: requestUrl });
            this.addEventListener('load', onXhrLoad);
        }
        return origXhrOpen.apply(this, arguments);
    }, origXhrOpen);

    // ── 6. WebSockets con video (players JSMpeg: MPEG-TS dibujado en un <canvas>) ─
    // Los players JSMpeg no tienen URL de video: el player abre un WebSocket con un token
    // y recibe MPEG-TS. Se avisa la URL para que el celular abra el suyo y, si el sitio no lo
    // acepta, le pase al celular lo que recibe el de la página ("relay").
    const nativeBtoa = window.btoa;
    const TS_PACKET = 188;
    const SNIFF_MESSAGES = 4;
    const UNSUPPORTED_AFTER_BYTES = 32 * 1024;

    function bridgeWs(method, a, b) {
        try {
            if (window.AndroidBridge && window.AndroidBridge[method]) {
                return window.AndroidBridge[method](a, b);
            }
        } catch (e) {}
        return undefined;
    }

    function startsWithTs(bytes) {
        return bytes.length >= TS_PACKET && bytes[0] === 0x47 && (bytes.length <= TS_PACKET || bytes[TS_PACKET] === 0x47);
    }

    /** JSMpeg viejo: cabecera "jsmp" y después video MPEG-1 crudo, sin TS. */
    function startsWithJsmp(bytes) {
        return bytes.length >= 4 && bytes[0] === 0x6A && bytes[1] === 0x73 && bytes[2] === 0x6D && bytes[3] === 0x70;
    }

    function toBase64(bytes) {
        let text = '';
        for (let i = 0; i < bytes.length; i += 0x8000) {
            text += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
        }
        return nativeBtoa.call(window, text);
    }

    function isGzip(bytes) {
        return bytes.length > 2 && bytes[0] === 0x1F && bytes[1] === 0x8B;
    }

    /**
     * Algunos players mandan cada mensaje comprimido con gzip,
     * y su socket de resultados manda JSON también comprimido: para saber qué es hay que descomprimirlo.
     */
    function withDecoded(bytes, use) {
        if (!isGzip(bytes)) return use(bytes);
        if (typeof DecompressionStream !== 'function') return;
        try {
            const stream = new Blob([bytes]).stream().pipeThrough(new DecompressionStream('gzip'));
            new Response(stream).arrayBuffer().then(function(buffer) { use(new Uint8Array(buffer)); }).catch(function() {});
        } catch (e) {}
    }

    /** JSON o texto (resultados en vivo, chat): nunca es el video. */
    function looksLikeText(bytes) {
        let i = 0;
        while (i < bytes.length && (bytes[i] === 0x20 || bytes[i] === 0x0A || bytes[i] === 0x0D || bytes[i] === 0x09)) i++;
        return i < bytes.length && (bytes[i] === 0x5B || bytes[i] === 0x7B || bytes[i] === 0x22);
    }

    function watchSocket(ws, rawUrl) {
        let url;
        try {
            url = new URL(String(rawUrl), document.baseURI || window.location.href).href;
        } catch (e) {
            return;
        }
        let seen = 0;
        let seenBytes = 0;
        let isTs = false;
        let relaying = false;
        let relayCheck = null;
        let pendingChain = null;
        let decided = false;

        function cleanup() {
            if (relayCheck) {
                clearInterval(relayCheck);
                relayCheck = null;
            }
            window.removeEventListener('pagehide', cleanup);
        }

        function handleBytes(raw) {
            if (isTs) {
                // Tal cual llega (comprimido o no): el celular lo descomprime
                if (relaying) bridgeWs('onWebSocketData', url, toBase64(raw));
                return;
            }
            if (decided) return;
            withDecoded(raw, function(bytes) {
                if (isTs || decided || looksLikeText(bytes)) return;
                seen++;
                seenBytes += bytes.length;
                if (startsWithTs(bytes)) {
                    isTs = true;
                    bridgeWs('onWebSocketStream', url, window.location.href);
                    if (!relayCheck) {
                        // El celular avisa si quiere los datos (no pudo abrir su propio socket)
                        relayCheck = setInterval(function() {
                            relaying = bridgeWs('isRelaying', url) === true;
                        }, 1000);
                    }
                } else if (startsWithJsmp(bytes) ||
                    (seen >= SNIFF_MESSAGES && seenBytes >= UNSUPPORTED_AFTER_BYTES)) {
                    decided = true;
                    bridgeWs('onUnsupportedPlayer', 'websocket', url);
                }
            });
        }

        ws.addEventListener('message', function(event) {
            const data = event.data;
            if (typeof data === 'string') return;
            let chunkPromise = null;
            if (data instanceof ArrayBuffer) {
                if (!pendingChain) {
                    handleBytes(new Uint8Array(data));
                    return;
                }
                chunkPromise = Promise.resolve(new Uint8Array(data));
            } else if (ArrayBuffer.isView(data)) {
                const view = new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
                if (!pendingChain) {
                    handleBytes(view);
                    return;
                }
                chunkPromise = Promise.resolve(view);
            } else if (typeof Blob !== 'undefined' && data instanceof Blob) {
                chunkPromise = data.arrayBuffer().then(function(buffer) { return new Uint8Array(buffer); });
            } else {
                return;
            }
            const chain = (pendingChain || Promise.resolve()).then(function() {
                return chunkPromise;
            }).then(handleBytes).catch(function() {});
            pendingChain = chain;
            chain.then(function() {
                if (pendingChain === chain) pendingChain = null;
            }, function() {
                if (pendingChain === chain) pendingChain = null;
            });
        });
        ws.addEventListener('close', cleanup);
        ws.addEventListener('error', cleanup);
        window.addEventListener('pagehide', cleanup);
    }

    const OrigWebSocket = window.WebSocket;
    if (typeof OrigWebSocket === 'function') {
        window.WebSocket = mask(new Proxy(OrigWebSocket, {
            construct(target, args, newTarget) {
                const ws = Reflect.construct(target, args, newTarget);
                try { watchSocket(ws, args[0]); } catch (e) {}
                return ws;
            }
        }), OrigWebSocket);
    }

    // ── 5. Observar <video>/<audio>/<source> añadidos al DOM o con src nuevo ─
    // El atributo también cubre a los players que asignan src con un setter que no pasa por
    // nuestros ganchos (p.ej. el de un iframe limpio) y al <audio src> escrito en el HTML.
    function reportElement(el) {
        if (el.nodeName === 'TRACK') return reportTrack(el);
        if (el.nodeName === 'SCRIPT') {
            // La configuración del player suele estar escrita en la página
            const code = el.src ? '' : el.textContent;
            if (code && code.length <= 200000) reportTracksInText(code.split('\\/').join('/'));
            return;
        }
        if (el.nodeName !== 'VIDEO' && el.nodeName !== 'AUDIO' && el.nodeName !== 'SOURCE') return;
        reportElementSource(el, el.getAttribute('src'));
    }

    // Subtítulos del player (<track kind="subtitles" srclang="es" label="Español">)
    function reportTrack(el) {
        const kind = (el.getAttribute('kind') || 'subtitles').toLowerCase();
        if (kind !== 'subtitles' && kind !== 'captions') return;
        const src = el.getAttribute('src');
        if (!src || src.indexOf('blob:') === 0 || src.indexOf('data:') === 0) return;
        reportSubtitle(src, el.getAttribute('srclang'), el.getAttribute('label'));
    }

    const observer = new MutationObserver(function(mutations) {
        mutations.forEach(function(mutation) {
            if (mutation.type === 'attributes') {
                reportElement(mutation.target);
                return;
            }
            mutation.addedNodes.forEach(function(node) {
                reportElement(node);
                // Buscar <video>/<audio> dentro del nodo añadido
                if (node.querySelectorAll) node.querySelectorAll('video, audio, source, track, script').forEach(reportElement);
            });
        });
    });

    // Inyectado al inicio del documento puede no existir todavía <html>
    function startObserving() {
        const root = document.documentElement;
        if (!root) return false;
        observer.observe(root, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] });
        root.querySelectorAll('video, audio, source, track, script').forEach(reportElement);
        return true;
    }
    if (!startObserving()) {
        document.addEventListener('readystatechange', function once() {
            if (startObserving()) document.removeEventListener('readystatechange', once);
        });
    }
})();
