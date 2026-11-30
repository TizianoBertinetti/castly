"""
Cliente de prueba para tools/virtual_tv.py: hace de "app de casting" desde la PC.
Descubre el TV por SSDP, revisa el descriptor y castea un video recorriendo todo el flujo.

    python tools/test_virtual_tv_client.py [URL_DEL_VIDEO] [--mime video/mpeg]
"""
from __future__ import annotations

import argparse
import re
import socket
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from html import escape

AVT = "urn:schemas-upnp-org:service:AVTransport:1"
CM = "urn:schemas-upnp-org:service:ConnectionManager:1"
DEFAULT_VIDEO = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"


def discover(timeout: float = 3.0) -> list[str]:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    sock.settimeout(timeout)
    msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\n"
           "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\nUSER-AGENT: CastlyTest/1.0\r\n\r\n")
    sock.sendto(msg.encode(), ("239.255.255.250", 1900))
    found: list[str] = []
    end = time.time() + timeout
    while time.time() < end:
        try:
            data, _ = sock.recvfrom(4096)
        except socket.timeout:
            break
        text = data.decode("utf-8", "ignore")
        loc = re.search(r"^LOCATION:\s*(\S+)", text, re.M | re.I)
        server = re.search(r"^SERVER:\s*(.+?)\s*$", text, re.M | re.I)
        if loc and loc.group(1) not in found:
            found.append(loc.group(1))
            print(f"  SSDP: {loc.group(1)}  SERVER={server.group(1) if server else '?'}")
    return found


def soap(control: str, ns: str, action: str, inner: str = "") -> tuple[int, str]:
    body = (f'<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
            f's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:{action} xmlns:u="{ns}">'
            f'<InstanceID>0</InstanceID>{inner}</u:{action}></s:Body></s:Envelope>').encode()
    req = urllib.request.Request(control, data=body, headers={
        "Content-Type": "text/xml; charset=utf-8", "SOAPAction": f'"{ns}#{action}"', "User-Agent": "CastlyTest/1.0"})
    try:
        with urllib.request.urlopen(req, timeout=8) as r:
            return r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()


def field(xml: str, name: str) -> str:
    m = re.search(rf"<{name}>(.*?)</{name}>", xml, re.S)
    return m.group(1) if m else ""


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("video", nargs="?", default=DEFAULT_VIDEO)
    ap.add_argument("--mime", default=None, help="MIME declarado en el DIDL (auto por extension)")
    ap.add_argument("--location", help="saltear SSDP y usar este descriptor")
    ap.add_argument("--watch", type=int, default=15, help="segundos de reproduccion a observar")
    args = ap.parse_args()
    mime = args.mime or ("application/vnd.apple.mpegurl" if ".m3u8" in args.video else "video/mp4")

    print("1) Descubrimiento SSDP")
    locations = [args.location] if args.location else discover()
    location = next((l for l in locations if ":9197/" in l), locations[0] if locations else None)
    if not location:
        sys.exit("  No se encontro ningun TV")

    print(f"2) Descriptor {location}")
    desc = urllib.request.urlopen(location, timeout=5).read().decode()
    print(f"  friendlyName={field(desc, 'friendlyName')} modelName={field(desc, 'modelName')}")
    controls = {}
    for block in re.findall(r"<service>(.*?)</service>", desc, re.S):
        controls[field(block, "serviceType")] = urllib.parse.urljoin(location, field(block, "controlURL"))
    avt, cm = controls[AVT], controls[CM]

    print("3) ConnectionManager")
    code, resp = soap(cm, CM, "GetProtocolInfo")
    print(f"  GetProtocolInfo -> {code}, {len(field(resp, 'Sink').split(','))} perfiles")
    code, resp = soap(cm, CM, "PrepareForConnection")
    print(f"  PrepareForConnection -> {code} {field(resp, 'errorCode')} {field(resp, 'errorDescription')}")

    print(f"4) SetAVTransportURI ({mime})")
    didl = (f'<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" '
            f'xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="0" parentID="-1" restricted="1">'
            f'<dc:title>Prueba Castly</dc:title><upnp:class>object.item.videoItem</upnp:class>'
            f'<res protocolInfo="http-get:*:{mime}:*">{escape(args.video)}</res></item></DIDL-Lite>')
    code, resp = soap(avt, AVT, "SetAVTransportURI",
                      f"<CurrentURI>{escape(args.video)}</CurrentURI><CurrentURIMetaData>{escape(didl)}</CurrentURIMetaData>")
    print(f"  -> {code} {field(resp, 'errorCode')} {field(resp, 'errorDescription')}")
    if code != 200:
        sys.exit(1)
    time.sleep(1)
    print(f"  estado: {field(soap(avt, AVT, 'GetTransportInfo')[1], 'CurrentTransportState')}")

    print("5) Play y observacion")
    print(f"  Play -> {soap(avt, AVT, 'Play', '<Speed>1</Speed>')[0]}")
    for _ in range(args.watch):
        time.sleep(1)
        state = field(soap(avt, AVT, "GetTransportInfo")[1], "CurrentTransportState")
        pos = soap(avt, AVT, "GetPositionInfo")[1]
        print(f"  {state:16} {field(pos, 'RelTime')} / {field(pos, 'TrackDuration')}")

    print("6) Pause / Seek / Play / Stop")
    print(f"  Pause -> {soap(avt, AVT, 'Pause')[0]}")
    time.sleep(2)
    print(f"  estado: {field(soap(avt, AVT, 'GetTransportInfo')[1], 'CurrentTransportState')}")
    print(f"  Seek 0:02:00 -> {soap(avt, AVT, 'Seek', '<Unit>REL_TIME</Unit><Target>0:02:00</Target>')[0]}")
    print(f"  Play -> {soap(avt, AVT, 'Play', '<Speed>1</Speed>')[0]}")
    time.sleep(4)
    pos = soap(avt, AVT, "GetPositionInfo")[1]
    print(f"  posicion tras seek: {field(pos, 'RelTime')}")
    code, resp = soap(avt, AVT, "X_GetStoppedReason")
    print(f"  X_GetStoppedReason -> {code}")
    print(f"  Stop -> {soap(avt, AVT, 'Stop')[0]}")
    print(f"  StoppedReason: {field(soap(avt, AVT, 'X_GetStoppedReason')[1], 'StoppedReason')}")


if __name__ == "__main__":
    main()
