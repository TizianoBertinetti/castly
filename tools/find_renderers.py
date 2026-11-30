"""
find_renderers.py — busca en la red los dispositivos DLNA que reciben video (MediaRenderer con
AVTransport), como hace la app, y muestra la URL de descripción de cada uno.

Uso:
    python tools/find_renderers.py            # lista los renderers
    python tools/find_renderers.py --all      # también lo que no recibe video (routers, la parte "control remoto" de los TVs...)

La URL que muestra es la que se le pasa a RendererLabTest:
    CASTLY_RENDERER=<url> ./gradlew :app:testDebugUnitTest --tests "*RendererLabTest*"
"""
from __future__ import annotations

import argparse
import re
import socket
import time
import urllib.request

SSDP_GROUP = ("239.255.255.250", 1900)
TARGETS = ["urn:schemas-upnp-org:device:MediaRenderer:1", "ssdp:all"]


def local_ip() -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    finally:
        s.close()


def _tag(xml: str, name: str) -> str:
    m = re.search(rf"<{name}>(.*?)</{name}>", xml, re.S)
    return m.group(1).strip() if m else ""


def find_renderers(timeout: float = 3.5, include_all: bool = False) -> list[dict]:
    ip = local_ip()
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 2)
    sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(ip))
    sock.bind((ip, 0))
    for _ in range(2):
        for st in TARGETS:
            msg = (f"M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\n"
                   f"ST: {st}\r\nUSER-AGENT: Castly-PC/1.0 UPnP/1.0\r\n\r\n")
            sock.sendto(msg.encode(), SSDP_GROUP)
        time.sleep(0.3)
    sock.settimeout(0.3)
    locations: set[str] = set()
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            data, _ = sock.recvfrom(8192)
        except socket.timeout:
            continue
        loc = re.search(r"^LOCATION:\s*(.+?)\s*$", data.decode("utf-8", "replace"), re.M | re.I)
        if loc:
            locations.add(loc.group(1))
    sock.close()

    devices = []
    for loc in sorted(locations):
        try:
            xml = urllib.request.urlopen(loc, timeout=3).read().decode("utf-8", "replace")
        except OSError as e:
            if include_all:
                devices.append({"location": loc, "name": f"(sin descripción: {e})", "renderer": False})
            continue
        renderer = ":service:AVTransport:" in xml
        if renderer or include_all:
            devices.append({"location": loc, "name": _tag(xml, "friendlyName"), "manufacturer": _tag(xml, "manufacturer"),
                            "model": _tag(xml, "modelName"), "type": _tag(xml, "deviceType"), "renderer": renderer})
    return devices


def main() -> None:
    ap = argparse.ArgumentParser(description="Busca renderers DLNA en la red")
    ap.add_argument("--all", action="store_true", help="mostrar también lo que no recibe video")
    args = ap.parse_args()
    devices = find_renderers(include_all=args.all)
    if not devices:
        print("No se encontró ningún renderer. ¿Está prendido y con UPnP/DLNA activado?")
        return
    for d in devices:
        mark = "RECIBE VIDEO" if d["renderer"] else "no recibe video"
        print(f"{d['name']}  [{mark}]  {d.get('manufacturer', '')} {d.get('model', '')}".rstrip())
        print(f"    {d['location']}")


if __name__ == "__main__":
    main()
