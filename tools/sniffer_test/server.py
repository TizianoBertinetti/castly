"""Página de prueba del sniffer JS: python tools/sniffer_test/server.py y abrir
http://127.0.0.1:8765/test.html. Los resultados quedan en window.__results."""
import http.server, json, os
HERE = os.path.dirname(os.path.abspath(__file__))
SNIFFER = os.path.join(HERE, "..", "..", "app", "src", "main", "assets", "js", "video_sniffer.js")
M3U = b"#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXTINF:2.0,\nseg0.ts\n"
ROUTES = {
    "/disfrazado.txt": ("text/plain", M3U),
    "/stream.png": ("image/png", M3U),
    "/api/playlist": ("application/octet-stream", b"\xef\xbb\xbf\n" + M3U),
    "/estilos.css": ("text/css", M3U),
    "/seg.ts": ("video/mp2t", b"\x47" + b"\x00" * 1000),
    "/data.json": ("application/json", json.dumps({"file": "https://cdn.example.com/live/canal.m3u8"}).replace("/", "\/").encode()),
    "/normal.m3u8": ("application/vnd.apple.mpegurl", M3U),
    "/texto/8841": ("application/octet-stream", "WEBVTT\n\n00:01.000 --> 00:02.000\nHola\n".encode()),
    "/texto/barra": ("text/plain", b"WEBVTT\n\n00:00.000 --> 00:05.000\ntira.jpg#xywh=0,0,160,90\n"),
    "/tracks.json": ("application/json", json.dumps({"tracks": [{"file": "https://cdn.example.com/lat.vtt", "label": "Español latino", "kind": "captions"}]}).replace("/", "\\/").encode()),
    "/libs/hls/hls.min.js": ("text/javascript", b"var x;"),
    "/peli/init.mp4": ("video/mp4", b"x"),
    "/peli/seg-3-v1.mp4": ("video/mp4", b"x"),
    "/cortado/m.m3u8": ("application/vnd.apple.mpegurl", b"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8\n"),
    "/cortado/v.m3u8": ("text/plain", b"#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MAP:URI=\"a-init.mp4\"\n#EXTINF:4,\na-s1.mp4\n#EXT-X-ENDLIST\n"),
    "/cortado/a-s1.mp4": ("video/mp4", b"x"),
    "/lista.m3u": ("audio/x-mpegurl", b"#EXTM3U\n#EXTINF:-1,Canal 1\n/canal1.m3u8\n"),
    "/canal1.m3u8": ("application/vnd.apple.mpegurl", M3U),
    "/pagina.html": ("text/html", b"<html>hola</html>"),
    # MP4 servido como .bin (el destino real de los /p.php?v=… de pelisserieshoy es MediaFire)
    "/pelicula.bin": ("video/mp4", b"\x00\x00\x00\x20ftypmp42" + b"\x00" * 1000),
}
# src de <video> sin extensión que redirige al archivo
REDIRECTS = {"/p.php?v=abc": "/pelicula.bin"}
class H(http.server.SimpleHTTPRequestHandler):
    def do_GET(self):
        if self.path == "/video_sniffer.js":
            ROUTES[self.path] = ("text/javascript", open(SNIFFER, "rb").read())
        if self.path in REDIRECTS:
            self.send_response(302); self.send_header("Location", REDIRECTS[self.path]); self.send_header("Content-Length", "0"); self.end_headers()
        elif self.path in ROUTES:
            ct, body = ROUTES[self.path]
            self.send_response(200); self.send_header("Content-Type", ct); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
        else:
            super().do_GET()
    def log_message(self, *a): pass
os.chdir(HERE)
http.server.ThreadingHTTPServer(("127.0.0.1", 8765), H).serve_forever()
