"""
virtual_tv.py — TV virtual DLNA (MediaRenderer) para probar apps de casting sin un TV real.

- Imita un TV concreto a partir de un perfil (por defecto Samsung 6 Series 55", con
  descriptor y SCPD reales de una Samsung, ver tools/tv_profiles/samsung6/profile.json)
  o clonando un TV real de la red (--clone).
- Reproduce de verdad lo que le castean en VLC (controlado por su interfaz HTTP), asi la
  app ve estados/posicion reales y vos ves el video en la PC.
- Registra todo para ingenieria inversa: SOAP, DIDL-Lite, SUBSCRIBE, headers HTTP del
  servidor de la app y una muestra del stream (deteccion de contenedor y codecs TS).

Uso:
    python tools/virtual_tv.py                         # Samsung 6 Series + VLC
    python tools/virtual_tv.py --hls reject            # Samsung estricta: sin HLS directo
    python tools/virtual_tv.py --single-device         # sin los otros dispositivos UPnP que anuncia una Samsung
    python tools/virtual_tv.py --no-vlc                # solo registra y simula el tiempo
    python tools/virtual_tv.py --clone http://192.168.0.21:2870/dmr.xml

Salida: tools/virtual_tv_captures/<timestamp>/ (report.md, soap_log.jsonl, http_probe.json,
stream_sample.bin)
"""
from __future__ import annotations

import argparse
import base64
import http.client
import json
import re
import secrets
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass, field
from datetime import datetime
from html import escape as html_escape
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from xml.sax.saxutils import unescape as _xml_unescape

TOOLS_DIR = Path(__file__).parent
SSDP_GROUP = "239.255.255.250"
SSDP_PORT = 1900
AVT_NS = "urn:schemas-upnp-org:service:AVTransport:1"
CM_NS = "urn:schemas-upnp-org:service:ConnectionManager:1"
RC_NS = "urn:schemas-upnp-org:service:RenderingControl:1"
VLC_CANDIDATES = [r"C:\Program Files\VideoLAN\VLC\vlc.exe", r"C:\Program Files (x86)\VideoLAN\VLC\vlc.exe"]

TS_STREAM_TYPES = {
    0x01: "MPEG-1 Video", 0x02: "MPEG-2 Video", 0x03: "MPEG-1 Audio", 0x04: "MPEG-2 Audio",
    0x0F: "AAC (ADTS)", 0x11: "AAC (LATM)", 0x15: "ID3 metadata", 0x1B: "H.264/AVC",
    0x24: "H.265/HEVC", 0x81: "AC-3", 0x87: "E-AC-3",
}


def xml_unescape(text: str) -> str:
    return _xml_unescape(text, {"&quot;": '"', "&apos;": "'"})


def fmt_time(seconds: float) -> str:
    s = max(int(seconds), 0)
    return f"{s // 3600}:{(s % 3600) // 60:02d}:{s % 60:02d}"


def parse_time(target: str) -> float:
    parts = target.strip().split(":")
    try:
        nums = [float(p) for p in parts]
    except ValueError:
        return 0.0
    while len(nums) < 3:
        nums.insert(0, 0.0)
    return nums[0] * 3600 + nums[1] * 60 + nums[2]


# ── Perfil del TV ────────────────────────────────────────────────────────────

@dataclass
class TvProfile:
    name: str
    description_xml: str
    description_path: str
    port: int
    scpds: dict[str, str]
    sink: list[str]
    ssdp_server: str
    http_server: str
    media_user_agent: str
    quirks: dict
    udn: str
    services: dict[str, str] = field(default_factory=dict)  # control path -> serviceType
    event_paths: set[str] = field(default_factory=set)
    # Otros dispositivos UPnP que el TV anuncia con el mismo nombre (sin AVTransport)
    extra_devices: list[dict] = field(default_factory=list)

    def index_services(self) -> None:
        base = f"http://x{self.description_path}"
        for block in re.findall(r"<service>(.*?)</service>", self.description_xml, re.S):
            st = re.search(r"<serviceType>(.*?)</serviceType>", block, re.S)
            ctl = re.search(r"<controlURL>(.*?)</controlURL>", block, re.S)
            ev = re.search(r"<eventSubURL>(.*?)</eventSubURL>", block, re.S)
            if st and ctl:
                self.services[urllib.parse.urlsplit(urllib.parse.urljoin(base, ctl.group(1).strip())).path] = st.group(1).strip()
            if ev:
                self.event_paths.add(urllib.parse.urlsplit(urllib.parse.urljoin(base, ev.group(1).strip())).path)

    def sink_mimes(self) -> set[str]:
        return {entry.split(":")[2].lower() for entry in self.sink if entry.count(":") >= 3}


def load_profile(directory: Path, args: argparse.Namespace, udn: str) -> TvProfile:
    cfg = json.loads((directory / "profile.json").read_text(encoding="utf-8"))
    friendly = args.name or cfg["friendly_name"]
    desc = (directory / "dmr.xml").read_text(encoding="utf-8")
    for key, value in {"friendly_name": friendly, "model_name": cfg["model_name"], "udn": udn,
                       "serial": cfg["serial"], "product_cap": cfg["product_cap"]}.items():
        desc = desc.replace("{" + key + "}", html_escape(value, quote=False))
    scpds = {path: (directory / file).read_text(encoding="utf-8") for path, file in cfg["scpd"].items()}
    # Servicios declarados sin SCPD en el perfil (ej. StreamSplicing): SCPD vacio valido
    for path in re.findall(r"<SCPDURL>(.*?)</SCPDURL>", desc):
        scpds.setdefault(path, '<?xml version="1.0"?><scpd xmlns="urn:schemas-upnp-org:service-1-0">'
                               '<specVersion><major>1</major><minor>0</minor></specVersion>'
                               '<actionList/><serviceStateTable/></scpd>')
    quirks = dict(cfg.get("quirks", {}))
    if args.hls:
        quirks["accept_hls"] = args.hls == "accept"
    if args.require_metadata:
        quirks["require_metadata"] = True
    sink = [s for s in cfg["sink"] if quirks.get("accept_hls", True) or "mpegurl" not in s.lower()]
    ua = cfg["media_user_agent"].replace(cfg["friendly_name"], friendly)
    extras = []
    if not args.single_device:
        for extra in cfg.get("extra_devices", []):
            extra_udn = f"uuid:{uuid.uuid5(uuid.NAMESPACE_URL, udn + extra['path'])}"
            extras.append({**extra, "udn": extra_udn, "xml": extra_description(friendly, cfg["model_name"], extra_udn, extra)})
    profile = TvProfile(friendly, desc, cfg["description_path"], args.port or cfg["port"], scpds, sink,
                        cfg["ssdp_server"], cfg["http_server"], ua, quirks, udn, extra_devices=extras)
    profile.index_services()
    return profile


def extra_description(friendly: str, model: str, udn: str, extra: dict) -> str:
    """Descriptor de un dispositivo UPnP del TV que no es el MediaRenderer (no tiene AVTransport)."""
    service_id = extra["service_type"].replace(":service:", ":serviceId:").rsplit(":", 1)[0]
    return ('<?xml version="1.0"?>\n<root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:sec="http://www.sec.co.kr/dlna">'
            '<specVersion><major>1</major><minor>0</minor></specVersion><device>'
            f'<deviceType>{extra["device_type"]}</deviceType>'
            f'<friendlyName>{html_escape(friendly, quote=False)}</friendlyName>'
            f'<manufacturer>Samsung Electronics</manufacturer><modelName>{html_escape(model, quote=False)}</modelName>'
            f'<UDN>{udn}</UDN><serviceList><service>'
            f'<serviceType>{extra["service_type"]}</serviceType><serviceId>{service_id}</serviceId>'
            f'<controlURL>{extra["control_url"]}</controlURL><eventSubURL>{extra["control_url"]}event</eventSubURL>'
            f'<SCPDURL>{extra["control_url"]}scpd</SCPDURL>'
            '</service></serviceList></device></root>')


def clone_profile(location: str, args: argparse.Namespace, udn: str) -> TvProfile:
    """Copia descriptor, SCPDs y GetProtocolInfo de un TV real de la red."""
    print(f"[clone] Descargando {location}")
    raw = urllib.request.urlopen(location, timeout=5).read().decode("utf-8", "replace")
    name = args.name or "TV clonado (VIRTUAL)"
    desc = re.sub(r"<friendlyName>.*?</friendlyName>", f"<friendlyName>{html_escape(name)}</friendlyName>", raw, flags=re.S)
    desc = re.sub(r"<UDN>.*?</UDN>", f"<UDN>{udn}</UDN>", desc, flags=re.S)
    desc = re.sub(r"<URLBase>.*?</URLBase>", "", desc, flags=re.S)
    scpds: dict[str, str] = {}
    for scpd in re.findall(r"<SCPDURL>(.*?)</SCPDURL>", raw):
        path = urllib.parse.urlsplit(urllib.parse.urljoin(location, scpd)).path
        try:
            scpds[path] = urllib.request.urlopen(urllib.parse.urljoin(location, scpd), timeout=5).read().decode("utf-8", "replace")
        except OSError as e:
            print(f"[clone] SCPD {path} fallo: {e}")
    sink: list[str] = []
    cm = re.search(r"<serviceType>" + re.escape(CM_NS) + r"</serviceType>.*?<controlURL>(.*?)</controlURL>", raw, re.S)
    if cm:
        body = soap_envelope(f'<u:GetProtocolInfo xmlns:u="{CM_NS}"></u:GetProtocolInfo>')
        req = urllib.request.Request(urllib.parse.urljoin(location, cm.group(1)), data=body, headers={
            "Content-Type": "text/xml; charset=utf-8", "SOAPAction": f'"{CM_NS}#GetProtocolInfo"'})
        try:
            resp = urllib.request.urlopen(req, timeout=5).read().decode("utf-8", "replace")
            m = re.search(r"<Sink>(.*?)</Sink>", resp, re.S)
            sink = [s.strip() for s in xml_unescape(m.group(1)).split(",") if s.strip()] if m else []
            print(f"[clone] Sink: {len(sink)} perfiles")
        except OSError as e:
            print(f"[clone] GetProtocolInfo fallo: {e}")
    parsed = urllib.parse.urlsplit(location)
    profile = TvProfile(name, desc, parsed.path, args.port or parsed.port or 8200, scpds, sink,
                        "Linux UPnP/1.0 DLNADOC/1.50", "Linux UPnP/1.0 DLNADOC/1.50",
                        "DLNADOC/1.50 UPnP/1.0", {"accept_hls": args.hls != "reject"}, udn)
    profile.index_services()
    return profile


# ── Registro de la sesion ────────────────────────────────────────────────────

class CaptureLog:
    def __init__(self, root: Path, profile_name: str):
        self.dir = root / datetime.now().strftime("%Y%m%d_%H%M%S")
        self.dir.mkdir(parents=True, exist_ok=True)
        self.profile_name = profile_name
        self._lock = threading.Lock()
        self.events: list[dict] = []
        self.probes: list[dict] = []

    def log(self, kind: str, **data) -> None:
        entry = {"t": datetime.now().isoformat(timespec="milliseconds"), "kind": kind, **data}
        with self._lock:
            self.events.append(entry)
            with open(self.dir / "soap_log.jsonl", "a", encoding="utf-8") as f:
                f.write(json.dumps(entry, ensure_ascii=False) + "\n")

    def add_probe(self, probe: dict) -> None:
        with self._lock:
            self.probes.append(probe)
            (self.dir / "http_probe.json").write_text(json.dumps(self.probes, indent=2, ensure_ascii=False), encoding="utf-8")
        self.write_report()

    def write_report(self) -> None:
        with self._lock:
            events, probes = list(self.events), list(self.probes)
        lines = [f"# TV virtual: {self.profile_name}", "", f"Carpeta: `{self.dir}`", ""]
        soap = [e for e in events if e["kind"] == "soap"]
        lines += ["## Secuencia SOAP", "", "| Hora | Accion | Resultado | controlURL | SOAPAction | User-Agent |",
                  "|---|---|---|---|---|---|"]
        for e in soap:
            h = e["headers"]
            ua = next((v for k, v in h.items() if k.lower() == "user-agent"), "")
            sa = next((v for k, v in h.items() if k.lower() == "soapaction"), "")
            lines.append(f"| {e['t'][11:]} | {e['action']} | {e.get('result', '200')} | `{e['path']}` | `{sa}` | `{ua}` |")
        set_uri = [e for e in soap if e["action"] == "SetAVTransportURI"]
        if set_uri:
            last = set_uri[-1]
            lines += ["", "## Ultimo SetAVTransportURI", "", "Headers HTTP:", "```",
                      *[f"{k}: {v}" for k, v in last["headers"].items()], "```", "",
                      f"CurrentURI: `{last.get('uri', '')}`", "", "DIDL-Lite (desescapado):", "```xml",
                      last.get("metadata", ""), "```", "", "Envelope SOAP crudo:", "```xml", last.get("body", ""), "```"]
        player = [e for e in events if e["kind"] == "player"]
        if player:
            lines += ["", "## Reproduccion (VLC)", ""]
            lines += [f"- {e['t'][11:]} {e['msg']}" for e in player]
        subs = [e for e in events if e["kind"] in ("subscribe", "unsubscribe")]
        if subs:
            lines += ["", "## Suscripciones GENA", ""]
            lines += [f"- {e['t'][11:]} {e['kind']} {e['path']} callback={e.get('callback')}" for e in subs]
        for i, p in enumerate(probes, 1):
            lines += ["", f"## Probe HTTP #{i}: {p['method']} {p.get('request_headers', {}).get('Range', '')}", "",
                      f"URL: `{p['url']}`", "", f"Estado: **{p.get('status')}** {p.get('reason', '')}  ",
                      f"HTTP version: {p.get('http_version')}  ", f"Error: {p.get('error')}", "",
                      "Headers de respuesta (orden original):", "```",
                      *[f"{k}: {v}" for k, v in p.get("response_headers", [])], "```"]
            if "bytes_read" in p:
                lines += [f"- Bytes leidos: {p['bytes_read']:,} en {p.get('seconds', 0):.1f}s ({p.get('kbps', 0):.0f} kbit/s)",
                          f"- Tiempo hasta primer byte: {p.get('ttfb_ms')} ms",
                          f"- Formato detectado: **{p.get('format')}**"]
                if p.get("ts"):
                    ts = p["ts"]
                    lines += [f"- TS: paquetes={ts['packets']} sync_ok={ts['sync_ok']} pat={ts['has_pat']} "
                              f"pmt_pid={ts.get('pmt_pid')} pcr_pid={ts.get('pcr_pid')}", f"- Streams: {ts.get('streams')}"]
                if p.get("head_hex"):
                    lines += [f"- Primeros bytes: `{p['head_hex']}`"]
        (self.dir / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


# ── Analisis del stream ──────────────────────────────────────────────────────

def analyze_ts(data: bytes) -> dict:
    start = data.find(b"\x47")
    while start != -1 and start + 188 * 3 < len(data):
        if data[start + 188] == 0x47 and data[start + 376] == 0x47:
            break
        start = data.find(b"\x47", start + 1)
    if start == -1 or start + 188 * 3 >= len(data):
        return {"packets": 0, "sync_ok": False, "has_pat": False}
    info: dict = {"offset": start, "packets": 0, "sync_ok": True, "has_pat": False, "streams": {}}
    pmt_pid = None
    for off in range(start, len(data) - 187, 188):
        pkt = data[off:off + 188]
        if pkt[0] != 0x47:
            info["sync_ok"] = False
            break
        info["packets"] += 1
        pusi = bool(pkt[1] & 0x40)
        pid = ((pkt[1] & 0x1F) << 8) | pkt[2]
        afc = (pkt[3] >> 4) & 0x3
        payload = 4 + (1 + pkt[4] if afc in (2, 3) else 0)
        if afc == 2 or payload >= 188 or not pusi:
            continue
        sec = pkt[payload + 1 + pkt[payload]:]
        if pid == 0 and sec and sec[0] == 0x00:
            info["has_pat"] = True
            sec_len = ((sec[1] & 0x0F) << 8) | sec[2]
            for i in range(8, 3 + sec_len - 4, 4):
                if i + 4 > len(sec):
                    break
                if (sec[i] << 8) | sec[i + 1]:
                    pmt_pid = ((sec[i + 2] & 0x1F) << 8) | sec[i + 3]
                    info["pmt_pid"] = pmt_pid
        elif pmt_pid is not None and pid == pmt_pid and sec and sec[0] == 0x02 and not info["streams"]:
            sec_len = ((sec[1] & 0x0F) << 8) | sec[2]
            info["pcr_pid"] = ((sec[8] & 0x1F) << 8) | sec[9]
            i = 12 + (((sec[10] & 0x0F) << 8) | sec[11])
            end = min(3 + sec_len - 4, len(sec))
            while i + 5 <= end:
                epid = ((sec[i + 1] & 0x1F) << 8) | sec[i + 2]
                info["streams"][str(epid)] = TS_STREAM_TYPES.get(sec[i], f"0x{sec[i]:02x}")
                i += 5 + (((sec[i + 3] & 0x0F) << 8) | sec[i + 4])
    return info


def detect_format(head: bytes) -> str:
    if head.startswith(b"#EXTM3U"):
        return "HLS playlist (m3u8)"
    if len(head) > 8 and head[4:8] == b"ftyp":
        return "MP4 (ftyp)"
    if head[:1] == b"\x47" or b"\x47" in head[:200]:
        return "MPEG-TS"
    if head.startswith(b"\x1a\x45\xdf\xa3"):
        return "Matroska/WebM"
    if head.lstrip()[:1] == b"<":
        return "HTML/XML (probable error)"
    return "desconocido"


def probe_media(url: str, cap: CaptureLog, user_agent: str, capture_bytes: int, stop_evt: threading.Event) -> None:
    """Pide la URL como un TV (HEAD y GET Range: bytes=0-) y guarda headers + muestra."""
    parsed = urllib.parse.urlsplit(url)
    path = parsed.path + ("?" + parsed.query if parsed.query else "")
    for method in ("HEAD", "GET"):
        if stop_evt.is_set():
            return
        req_headers = {"User-Agent": user_agent, "Accept": "*/*", "getcontentFeatures.dlna.org": "1",
                       "transferMode.dlna.org": "Streaming", "Connection": "close"}
        if method == "GET":
            req_headers["Range"] = "bytes=0-"
        probe: dict = {"method": method, "url": url, "request_headers": req_headers}
        t0 = time.time()
        try:
            conn_cls = http.client.HTTPSConnection if parsed.scheme == "https" else http.client.HTTPConnection
            conn = conn_cls(parsed.hostname, parsed.port, timeout=15)
            conn.request(method, path, headers=req_headers)
            resp = conn.getresponse()
            probe.update(status=resp.status, reason=resp.reason, http_version=f"HTTP/{resp.version / 10:.1f}",
                         response_headers=resp.getheaders(), ttfb_ms=int((time.time() - t0) * 1000))
            print(f"[probe] {method} -> {resp.status} {resp.reason}")
            for k, v in resp.getheaders():
                print(f"          {k}: {v}")
            if method == "GET":
                sample_path = cap.dir / "stream_sample.bin"
                read, head = 0, b""
                with open(sample_path, "wb") as out:
                    while read < capture_bytes and not stop_evt.is_set():
                        chunk = resp.read1(65536)
                        if not chunk:
                            break
                        if len(head) < 4 * 1024 * 1024:
                            head += chunk
                        out.write(chunk)
                        read += len(chunk)
                secs = max(time.time() - t0, 0.001)
                probe.update(bytes_read=read, seconds=secs, kbps=read * 8 / 1000 / secs, format=detect_format(head[:4096]),
                             head_hex=head[:32].hex(" "), sample_file=str(sample_path))
                if probe["format"] == "MPEG-TS":
                    probe["ts"] = analyze_ts(head)
                print(f"[probe] {read:,} bytes en {secs:.1f}s formato={probe['format']} {probe.get('ts', {}).get('streams', '')}")
            conn.close()
        except Exception as e:  # noqa: BLE001 — cualquier fallo de red es un dato para el reporte
            probe["error"] = f"{type(e).__name__}: {e}"
            print(f"[probe] {method} error: {probe['error']}")
        cap.add_probe(probe)


# ── Reproductores ────────────────────────────────────────────────────────────

class NullPlayer:
    """Sin video: simula el avance del tiempo."""
    name = "simulado"

    def __init__(self):
        self.started: float | None = None
        self.offset = 0.0
        self.state = "stopped"

    def play(self, uri: str, title: str) -> None:
        self.offset, self.started, self.state = 0.0, time.time(), "playing"

    def resume(self) -> None:
        if self.state == "paused":
            self.started, self.state = time.time(), "playing"

    def pause(self) -> None:
        if self.state == "playing":
            self.offset += time.time() - (self.started or time.time())
            self.state = "paused"

    def stop(self) -> None:
        self.state, self.offset, self.started = "stopped", 0.0, None

    def seek(self, seconds: float) -> None:
        self.offset, self.started = seconds, time.time()

    def set_volume(self, percent: int) -> None:
        pass

    def status(self) -> dict:
        pos = self.offset + (time.time() - self.started if self.state == "playing" and self.started else 0)
        return {"state": self.state, "time": pos, "length": 0}

    def close(self) -> None:
        pass


class VlcPlayer:
    """Controla VLC por su interfaz HTTP (lua): /requests/status.json?command=..."""
    name = "VLC"

    def __init__(self, vlc_path: str, port: int, user_agent: str, fullscreen: bool):
        self.port = port
        self.user_agent = user_agent
        password = secrets.token_hex(8)
        self.auth = "Basic " + base64.b64encode(f":{password}".encode()).decode()
        args = [vlc_path, "--extraintf=http", "--http-host=127.0.0.1", f"--http-port={port}",
                f"--http-password={password}", "--no-qt-privacy-ask", "--no-qt-updates-notif",
                "--network-caching=3000", "--no-video-title-show", "--no-playlist-autostart"]
        if fullscreen:
            args.append("--fullscreen")
        self.proc = subprocess.Popen(args, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        deadline = time.time() + 20
        while time.time() < deadline:
            try:
                self._request({})
                return
            except OSError:
                time.sleep(0.5)
        raise RuntimeError("VLC no respondio en su interfaz HTTP")

    def _request(self, params: dict) -> dict:
        # quote (no quote_plus): VLC no traduce '+' a espacio en los titulos
        query = urllib.parse.urlencode(params, doseq=True, quote_via=urllib.parse.quote)
        req = urllib.request.Request(f"http://127.0.0.1:{self.port}/requests/status.json?{query}",
                                     headers={"Authorization": self.auth})
        with urllib.request.urlopen(req, timeout=5) as resp:
            return json.loads(resp.read().decode("utf-8", "replace"))

    def play(self, uri: str, title: str) -> None:
        self._request({"command": "pl_empty"})
        self._request({"command": "in_play", "input": uri, "name": title,
                       "option": [f":http-user-agent={self.user_agent}"]})

    def resume(self) -> None:
        self._request({"command": "pl_forceresume"})

    def pause(self) -> None:
        self._request({"command": "pl_forcepause"})

    def stop(self) -> None:
        self._request({"command": "pl_stop"})

    def seek(self, seconds: float) -> None:
        self._request({"command": "seek", "val": str(int(seconds))})

    def set_volume(self, percent: int) -> None:
        self._request({"command": "volume", "val": str(int(percent * 2.56))})

    def status(self) -> dict:
        s = self._request({})
        return {"state": s.get("state", "stopped"), "time": float(s.get("time", 0) or 0), "length": float(s.get("length", 0) or 0)}

    def close(self) -> None:
        self.proc.terminate()


# ── SOAP ─────────────────────────────────────────────────────────────────────

def soap_envelope(inner: str) -> bytes:
    return ('<?xml version="1.0" encoding="utf-8"?>\n<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
            f's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>{inner}</s:Body></s:Envelope>').encode("utf-8")


def soap_response(ns: str, action: str, out: dict[str, str] | None = None) -> bytes:
    args = "".join(f"<{k}>{html_escape(v, quote=False)}</{k}>" for k, v in (out or {}).items())
    return soap_envelope(f'<u:{action}Response xmlns:u="{ns}">{args}</u:{action}Response>')


UPNP_ERRORS = {401: "Invalid Action", 402: "Invalid Args", 701: "Transition not available",
               704: "Local restrictions", 710: "Seek mode not supported", 714: "Illegal MIME-type",
               716: "Resource not found"}


def soap_fault(code: int) -> bytes:
    return soap_envelope('<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>'
                         f'<UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>{code}</errorCode>'
                         f'<errorDescription>{UPNP_ERRORS.get(code, "Error")}</errorDescription></UPnPError>'
                         '</detail></s:Fault>')


def soap_arg(body: str, name: str) -> str:
    m = re.search(rf"<(?:\w+:)?{name}(?:\s[^>]*)?>(.*?)</(?:\w+:)?{name}>", body, re.S)
    return xml_unescape(m.group(1)) if m else ""


class UpnpError(Exception):
    def __init__(self, code: int):
        super().__init__(code)
        self.code = code


# ── El TV ────────────────────────────────────────────────────────────────────

class VirtualTv:
    def __init__(self, args: argparse.Namespace, profile: TvProfile, cap: CaptureLog, player):
        self.args = args
        self.profile = profile
        self.cap = cap
        self.player = player
        self.lock = threading.RLock()
        self.transport_state = "NO_MEDIA_PRESENT"
        self.transport_status = "OK"
        self.stopped_reason = ""
        self.uri = ""
        self.metadata = ""
        self.title = ""
        self.volume = 15
        self.mute = False
        self.reached_playing = False
        self.play_requested_at = 0.0
        self.subscribers: dict[str, list[str]] = {}
        self.event_seq: dict[str, int] = {}
        self.probe_stop = threading.Event()
        threading.Thread(target=self._watch_player, daemon=True).start()

    # Estado y eventos ---------------------------------------------------------
    def set_state(self, new: str, status: str = "OK") -> None:
        if new == self.transport_state and status == self.transport_status:
            return
        self.transport_state, self.transport_status = new, status
        print(f"[tv] estado -> {new}" + (f" ({status})" if status != "OK" else ""))
        self.cap.log("player", msg=f"TransportState={new} TransportStatus={status}")
        self._notify()

    def _notify(self) -> None:
        last_change = (f'<Event xmlns="urn:schemas-upnp-org:metadata-1-0/AVT/"><InstanceID val="0">'
                       f'<TransportState val="{self.transport_state}"/><TransportStatus val="{self.transport_status}"/>'
                       f'<AVTransportURI val="{html_escape(self.uri)}"/><CurrentTrackURI val="{html_escape(self.uri)}"/>'
                       f'</InstanceID></Event>')
        body = ('<?xml version="1.0" encoding="utf-8"?><e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0">'
                f'<e:property><LastChange>{html_escape(last_change, quote=False)}</LastChange></e:property>'
                '</e:propertyset>').encode("utf-8")
        for sid, callbacks in list(self.subscribers.items()):
            seq = self.event_seq.get(sid, 0)
            self.event_seq[sid] = seq + 1
            for cb in callbacks:
                threading.Thread(target=self._send_notify, args=(cb, sid, seq, body), daemon=True).start()

    @staticmethod
    def _send_notify(callback: str, sid: str, seq: int, body: bytes) -> None:
        try:
            p = urllib.parse.urlsplit(callback)
            conn = http.client.HTTPConnection(p.hostname, p.port or 80, timeout=3)
            conn.request("NOTIFY", p.path or "/", body=body, headers={
                "Content-Type": 'text/xml; charset="utf-8"', "NT": "upnp:event", "NTS": "upnp:propchange",
                "SID": sid, "SEQ": str(seq)})
            conn.getresponse().read()
            conn.close()
        except OSError:
            pass

    def _watch_player(self) -> None:
        """Sincroniza el TransportState con lo que realmente hace el reproductor."""
        while True:
            time.sleep(1)
            with self.lock:
                if self.transport_state not in ("PLAYING", "TRANSITIONING", "PAUSED_PLAYBACK"):
                    continue
                # Entre SetAVTransportURI y Play no hay nada que vigilar: el reproductor todavía
                # muestra el video anterior (o nada), y sin Play no hay plazo de apertura que medir.
                if not self.play_requested_at:
                    continue
                try:
                    st = self.player.status()
                except OSError as e:
                    print(f"[tv] reproductor no responde: {e}")
                    continue
                if st["state"] == "playing":
                    if not self.reached_playing:
                        self.cap.log("player", msg=f"{self.player.name} empezo a reproducir")
                    self.reached_playing = True
                    self.set_state("PLAYING")
                elif st["state"] == "paused":
                    self.set_state("PAUSED_PLAYBACK")
                elif st["state"] == "stopped" and time.time() - self.play_requested_at > 3:
                    if self.reached_playing:
                        self.stopped_reason = "END_OF_MEDIA"
                        self.set_state("STOPPED")
                    elif time.time() - self.play_requested_at > self.args.open_timeout:
                        self.stopped_reason = "ERROR"
                        self.cap.log("player", msg=f"{self.player.name} no pudo abrir el video")
                        self.set_state("STOPPED", "ERROR_OCCURRED")

    # Acciones -----------------------------------------------------------------
    def handle(self, service: str, action: str, body: str) -> dict[str, str]:
        q = self.profile.quirks
        with self.lock:
            if action == "SetAVTransportURI":
                uri = soap_arg(body, "CurrentURI").strip()
                metadata = soap_arg(body, "CurrentURIMetaData")
                if not uri:
                    raise UpnpError(402)
                if q.get("require_metadata") and not metadata.strip():
                    raise UpnpError(402)
                mime = self._mime_from_didl(metadata)
                if mime and mime.lower() not in self.profile.sink_mimes():
                    print(f"[tv] MIME {mime} no esta en el Sink -> 714")
                    raise UpnpError(714)
                if self.transport_state in ("PLAYING", "PAUSED_PLAYBACK", "TRANSITIONING"):
                    self.player.stop()
                self.uri, self.metadata = uri, metadata
                title = re.search(r"<dc:title>(.*?)</dc:title>", metadata, re.S)
                self.title = xml_unescape(title.group(1)) if title else "Video"
                self.stopped_reason, self.reached_playing, self.play_requested_at = "", False, 0.0
                self.probe_stop.set()
                self.probe_stop = threading.Event()
                self.set_state("TRANSITIONING")
                if not self.args.no_probe:
                    threading.Thread(target=probe_media, daemon=True, args=(
                        uri, self.cap, self.profile.media_user_agent, self.args.probe_mb * 1024 * 1024, self.probe_stop)).start()
                threading.Timer(0.5, self._loaded, args=(uri,)).start()
                return {}
            if action == "Play":
                if not self.uri:
                    raise UpnpError(701)
                if self.transport_state == "PAUSED_PLAYBACK":
                    self.player.resume()
                elif self.transport_state != "PLAYING":
                    self.play_requested_at = time.time()
                    self.reached_playing = False
                    self.player.play(self.uri, self.title)
                    self.cap.log("player", msg=f"{self.player.name} abre {self.uri}")
                    self.set_state("TRANSITIONING")
                return {}
            if action == "Pause":
                if self.transport_state not in ("PLAYING", "TRANSITIONING"):
                    raise UpnpError(701)
                self.player.pause()
                self.set_state("PAUSED_PLAYBACK")
                return {}
            if action == "Stop":
                if self.transport_state == "NO_MEDIA_PRESENT":
                    raise UpnpError(701)
                self.player.stop()
                self.probe_stop.set()
                self.stopped_reason = "USER_STOP"
                self.set_state("STOPPED")
                return {}
            if action == "Seek":
                unit, target = soap_arg(body, "Unit"), soap_arg(body, "Target")
                if unit not in ("REL_TIME", "ABS_TIME"):
                    raise UpnpError(710)
                self.player.seek(parse_time(target))
                self.cap.log("player", msg=f"Seek {unit} {target}")
                return {}
            if action == "GetTransportInfo":
                return {"CurrentTransportState": self.transport_state, "CurrentTransportStatus": self.transport_status,
                        "CurrentSpeed": "1"}
            if action == "GetPositionInfo":
                st = self._safe_status()
                return {"Track": "1" if self.uri else "0", "TrackDuration": fmt_time(st["length"]),
                        "TrackMetaData": self.metadata, "TrackURI": self.uri, "RelTime": fmt_time(st["time"]),
                        "AbsTime": fmt_time(st["time"]), "RelCount": "2147483647", "AbsCount": "2147483647"}
            if action == "GetMediaInfo":
                st = self._safe_status()
                return {"NrTracks": "1" if self.uri else "0", "MediaDuration": fmt_time(st["length"]),
                        "CurrentURI": self.uri, "CurrentURIMetaData": self.metadata, "NextURI": "",
                        "NextURIMetaData": "", "PlayMedium": "NETWORK" if self.uri else "NONE",
                        "RecordMedium": "NOT_IMPLEMENTED", "WriteStatus": "NOT_IMPLEMENTED"}
            if action == "GetCurrentTransportActions":
                actions = {"PLAYING": "Pause,Stop,Seek", "PAUSED_PLAYBACK": "Play,Stop,Seek",
                           "STOPPED": "Play", "TRANSITIONING": "Stop"}.get(self.transport_state, "")
                return {"Actions": actions}
            if action == "GetDeviceCapabilities":
                return {"PlayMedia": "NETWORK", "RecMedia": "NOT_IMPLEMENTED", "RecQualityModes": "NOT_IMPLEMENTED"}
            if action == "GetTransportSettings":
                return {"PlayMode": "NORMAL", "RecQualityMode": "NOT_IMPLEMENTED"}
            if action == "SetPlayMode":
                return {}
            # Extensiones Samsung (presentes en el SCPD real)
            if action == "X_GetStoppedReason":
                return {"StoppedReason": self.stopped_reason, "StoppedReasonData": ""}
            if action == "X_DLNA_GetBytePositionInfo":
                return {"TrackSize": "", "RelByte": "", "AbsByte": ""}
            if action in ("X_PrefetchURI", "X_PlayerAppHint", "SetNextAVTransportURI"):
                return {}
            # ConnectionManager
            if action == "GetProtocolInfo":
                return {"Source": "", "Sink": ",".join(self.profile.sink)}
            if action == "PrepareForConnection":
                code = q.get("prepare_for_connection_error")
                if code:
                    raise UpnpError(int(code))
                return {"ConnectionID": "0", "AVTransportID": "0", "RcsID": "0"}
            if action == "ConnectionComplete":
                return {}
            if action == "GetCurrentConnectionIDs":
                return {"ConnectionIDs": "0"}
            if action == "GetCurrentConnectionInfo":
                return {"RcsID": "0", "AVTransportID": "0", "ProtocolInfo": "", "PeerConnectionManager": "",
                        "PeerConnectionID": "-1", "Direction": "Input", "Status": "OK"}
            # RenderingControl
            if action == "GetVolume":
                return {"CurrentVolume": str(self.volume)}
            if action == "SetVolume":
                self.volume = max(0, min(100, int(soap_arg(body, "DesiredVolume") or self.volume)))
                self.player.set_volume(self.volume)
                return {}
            if action == "GetMute":
                return {"CurrentMute": "1" if self.mute else "0"}
            if action == "SetMute":
                self.mute = soap_arg(body, "DesiredMute").lower() in ("1", "true", "yes")
                self.player.set_volume(0 if self.mute else self.volume)
                return {}
            if action == "ListPresets":
                return {"CurrentPresetNameList": "FactoryDefaults"}
            if action == "SelectPreset":
                return {}
        raise UpnpError(401)

    def _loaded(self, uri: str) -> None:
        """Como el TV real: tras cargar la URI queda en STOPPED esperando Play."""
        with self.lock:
            if self.uri == uri and self.transport_state == "TRANSITIONING" and not self.play_requested_at:
                self.set_state("STOPPED")

    def _safe_status(self) -> dict:
        try:
            return self.player.status()
        except OSError:
            return {"state": "stopped", "time": 0, "length": 0}

    @staticmethod
    def _mime_from_didl(metadata: str) -> str | None:
        m = re.search(r'protocolInfo="([^"]*)"', metadata)
        if not m:
            return None
        parts = xml_unescape(m.group(1)).split(":")
        return parts[2] if len(parts) >= 3 else None


def make_handler(tv: VirtualTv):
    profile = tv.profile

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        server_version = profile.http_server
        sys_version = ""

        def log_message(self, fmt, *a):
            pass

        def _send(self, code: int, body: bytes, ctype: str = 'text/xml; charset="utf-8"', extra=None):
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.send_header("EXT", "")
            for k, v in (extra or {}).items():
                self.send_header(k, v)
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)
            self.close_connection = True

        def do_GET(self):
            path = urllib.parse.urlsplit(self.path).path
            tv.cap.log("http_get", path=path, headers=dict(self.headers.items()), client=self.client_address[0])
            extra = next((e for e in profile.extra_devices if e["path"] == path), None)
            if path in (profile.description_path, "/"):
                self._send(200, profile.description_xml.encode("utf-8"))
            elif path in profile.scpds:
                self._send(200, profile.scpds[path].encode("utf-8"))
            elif extra is not None:
                self._send(200, extra["xml"].encode("utf-8"))
            else:
                self._send(404, b"", "text/plain")

        do_HEAD = do_GET

        def do_POST(self):
            path = urllib.parse.urlsplit(self.path).path
            body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode("utf-8", "replace")
            soap_action = next((v for k, v in self.headers.items() if k.lower() == "soapaction"), "").strip().strip('"')
            ns, _, action = soap_action.partition("#")
            service = profile.services.get(path)
            entry = {"path": path, "service": service, "action": action, "headers": dict(self.headers.items()), "body": body}
            if action == "SetAVTransportURI":
                entry.update(uri=soap_arg(body, "CurrentURI"), metadata=soap_arg(body, "CurrentURIMetaData"))
            if service is None:
                tv.cap.log("soap", **entry, result="404")
                print(f"[soap] {action} a {path}: no es un controlURL del TV -> 404")
                self._send(404, b"", "text/plain")
                return
            try:
                # Como un TV real: cada controlURL solo atiende las acciones de su servicio
                if ns != service:
                    print(f"[soap] {action} ({ns}) mandado al controlURL de {service} -> 401")
                    raise UpnpError(401)
                out = tv.handle(service, action, body)
                tv.cap.log("soap", **entry, result="200")
                if action not in ("GetPositionInfo", "GetTransportInfo"):
                    print(f"[soap] {action} -> 200" + (f"  {entry.get('uri')}" if action == "SetAVTransportURI" else ""))
                self._send(200, soap_response(service, action, out))
            except UpnpError as e:
                tv.cap.log("soap", **entry, result=f"500/{e.code}")
                print(f"[soap] {action} -> error UPnP {e.code} {UPNP_ERRORS.get(e.code, '')}")
                self._send(500, soap_fault(e.code))
            tv.cap.write_report()

        def do_SUBSCRIBE(self):
            sid = self.headers.get("SID") or f"uuid:{uuid.uuid4()}"
            callbacks = re.findall(r"<([^>]+)>", self.headers.get("CALLBACK", ""))
            if callbacks:
                tv.subscribers[sid] = callbacks
            tv.cap.log("subscribe", path=self.path, headers=dict(self.headers.items()), callback=callbacks, sid=sid)
            self._send(200, b"", "text/plain", {"SID": sid, "TIMEOUT": "Second-300"})
            if callbacks:
                threading.Timer(0.2, tv._notify).start()  # evento inicial obligatorio en GENA

        def do_UNSUBSCRIBE(self):
            sid = self.headers.get("SID", "")
            tv.subscribers.pop(sid, None)
            tv.cap.log("unsubscribe", path=self.path, sid=sid)
            self._send(200, b"", "text/plain")

    return Handler


# ── SSDP ─────────────────────────────────────────────────────────────────────

def ssdp_announcements(profile: TvProfile, base_url: str) -> list[tuple[str, str, str]]:
    """(ST/NT, USN, LOCATION) de cada cosa que anuncia el TV: el MediaRenderer y los dispositivos extra."""
    device_type = re.search(r"<deviceType>(.*?)</deviceType>", profile.description_xml, re.S)
    main = ["upnp:rootdevice", profile.udn,
            device_type.group(1).strip() if device_type else "urn:schemas-upnp-org:device:MediaRenderer:1",
            *profile.services.values()]
    out = [(st, usn_for(profile.udn, st), base_url + profile.description_path) for st in main]
    for extra in profile.extra_devices:
        for st in ("upnp:rootdevice", extra["udn"], extra["device_type"], extra["service_type"]):
            out.append((st, usn_for(extra["udn"], st), base_url + extra["path"]))
    return out


def usn_for(udn: str, st: str) -> str:
    return udn if st == udn else f"{udn}::{st}"


def run_ssdp(ip: str, base_url: str, profile: TvProfile, cap: CaptureLog) -> None:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("", SSDP_PORT))
    sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, struct.pack("4s4s", socket.inet_aton(SSDP_GROUP), socket.inet_aton(ip)))
    sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(ip))
    sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 2)
    announcements = ssdp_announcements(profile, base_url)

    def alive_loop():
        while True:
            for st, usn, location in announcements:
                msg = (f"NOTIFY * HTTP/1.1\r\nHOST: {SSDP_GROUP}:{SSDP_PORT}\r\nCACHE-CONTROL: max-age=1800\r\n"
                       f"LOCATION: {location}\r\nNT: {st}\r\nNTS: ssdp:alive\r\nSERVER: {profile.ssdp_server}\r\n"
                       f"USN: {usn}\r\n\r\n")
                sock.sendto(msg.encode(), (SSDP_GROUP, SSDP_PORT))
            time.sleep(30)

    threading.Thread(target=alive_loop, daemon=True).start()
    while True:
        try:
            data, addr = sock.recvfrom(4096)
        except OSError:
            continue
        msg = data.decode("utf-8", "ignore")
        if not msg.startswith("M-SEARCH"):
            continue
        st_m = re.search(r"^ST:\s*(.+?)\s*$", msg, re.M | re.I)
        st_req = st_m.group(1) if st_m else ""
        answer = announcements if st_req == "ssdp:all" else [a for a in announcements if a[0] == st_req]
        if not answer:
            continue
        ua = re.search(r"^USER-AGENT:\s*(.+?)\s*$", msg, re.M | re.I)
        cap.log("msearch", client=addr[0], st=st_req, user_agent=ua.group(1) if ua else "")
        print(f"[ssdp] M-SEARCH de {addr[0]} ST={st_req}")
        for st, usn, location in answer:
            date = time.strftime("%a, %d %b %Y %H:%M:%S GMT", time.gmtime())
            resp = (f"HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nDATE: {date}\r\nEXT:\r\nLOCATION: {location}\r\n"
                    f"SERVER: {profile.ssdp_server}\r\nST: {st}\r\nUSN: {usn}\r\nContent-Length: 0\r\n\r\n")
            sock.sendto(resp.encode(), addr)


def local_ip() -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    finally:
        s.close()


def find_vlc(explicit: str | None) -> str | None:
    if explicit:
        return explicit
    return shutil.which("vlc") or next((p for p in VLC_CANDIDATES if Path(p).exists()), None)


def main() -> None:
    ap = argparse.ArgumentParser(description="TV virtual DLNA para probar apps de casting")
    ap.add_argument("--profile", default="samsung6", help="carpeta en tools/tv_profiles (default: samsung6)")
    ap.add_argument("--clone", help="URL del descriptor de un TV real a imitar")
    ap.add_argument("--name", help="friendlyName a anunciar (default: el del perfil)")
    ap.add_argument("--ip", help="IP local a anunciar (auto si se omite)")
    ap.add_argument("--port", type=int, help="puerto HTTP (default: el del perfil)")
    ap.add_argument("--hls", choices=["accept", "reject"], help="aceptar HLS directo o responder 714")
    ap.add_argument("--require-metadata", action="store_true", help="rechazar SetAVTransportURI sin DIDL (402)")
    ap.add_argument("--single-device", action="store_true",
                    help="anunciar solo el MediaRenderer (sin RemoteControlReceiver/MainTVServer2/DIAL)")
    ap.add_argument("--no-vlc", action="store_true", help="no abrir VLC: solo simular el tiempo")
    ap.add_argument("--vlc", help="ruta a vlc.exe")
    ap.add_argument("--vlc-port", type=int, default=9099, help="puerto de control HTTP de VLC (otro si hay dos TVs virtuales)")
    ap.add_argument("--fullscreen", action="store_true", help="VLC en pantalla completa")
    ap.add_argument("--no-probe", action="store_true", help="no descargar muestra del stream")
    ap.add_argument("--probe-mb", type=int, default=2, help="MB de muestra a guardar del stream")
    ap.add_argument("--open-timeout", type=int, default=25, help="segundos para que VLC abra el video")
    args = ap.parse_args()
    sys.stdout.reconfigure(line_buffering=True)

    ip = args.ip or local_ip()
    udn = f"uuid:{uuid.uuid5(uuid.NAMESPACE_DNS, 'castly-virtual-tv-' + (args.clone or args.profile))}"
    if args.clone:
        profile = clone_profile(args.clone, args, udn)
    else:
        profile = load_profile(TOOLS_DIR / "tv_profiles" / args.profile, args, udn)

    player = NullPlayer()
    if not args.no_vlc:
        vlc_path = find_vlc(args.vlc)
        if vlc_path:
            print(f"[*] Abriendo VLC ({vlc_path})...")
            player = VlcPlayer(vlc_path, args.vlc_port, profile.media_user_agent, args.fullscreen)
        else:
            print("[!] VLC no encontrado: se simula la reproduccion (usar --vlc <ruta>)")

    cap = CaptureLog(TOOLS_DIR / "virtual_tv_captures", profile.name)
    (cap.dir / "device_description.xml").write_text(profile.description_xml, encoding="utf-8")
    location = f"http://{ip}:{profile.port}{profile.description_path}"
    tv = VirtualTv(args, profile, cap, player)
    # En Windows SO_REUSEADDR deja que dos instancias compartan el puerto y responda la vieja
    ThreadingHTTPServer.allow_reuse_address = sys.platform != "win32"
    try:
        httpd = ThreadingHTTPServer(("0.0.0.0", profile.port), make_handler(tv))
    except OSError as e:
        player.close()
        sys.exit(f"[!] El puerto {profile.port} esta ocupado (¿otro virtual_tv abierto?): {e}")
    threading.Thread(target=run_ssdp, args=(ip, f"http://{ip}:{profile.port}", profile, cap), daemon=True).start()

    print(f"[*] TV virtual '{profile.name}' en {location}")
    print(f"[*] Reproductor: {player.name} | HLS directo: {'si' if profile.quirks.get('accept_hls', True) else 'no (714)'}")
    print(f"[*] Capturas en {cap.dir}")
    print("[*] Desde el celular, elegi este TV y casteá un video. Ctrl+C para apagar.")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        player.close()
        cap.write_report()
        print(f"\n[*] Reporte: {cap.dir / 'report.md'}")


if __name__ == "__main__":
    main()
