import urllib.request
import urllib.error

body = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:GetTransportInfo xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <InstanceID>0</InstanceID>
    </u:GetTransportInfo>
  </s:Body>
</s:Envelope>"""

headers = {
    "Content-Type": "text/xml; charset=utf-8",
    "SOAPAction": '"urn:schemas-upnp-org:service:AVTransport:1#GetTransportInfo"',
    "User-Agent": "DLNADOC/1.50 UPnP/1.0",
    "Connection": "close"
}

ports = [33971, 40335]
paths = [
    "/", "/upnp/control/AVTransport1", "/AVTransport/control",
    "/upnp/control", "/control", "/upnp/control/AVTransport",
    "/dmr/control_2", "/dmr/control_0", "/dmr/control_1",
    "/upnp/control/RenderingControl1", "/upnp/control/ConnectionManager1",
    "/Action", "/soap", "/AVTransport/control.xml",
    "/upnp/services/AVTransport", "/upnp/service/AVTransport",
    "/AVTransport", "/ConnectionManager", "/RenderingControl"
]

print("[*] Testing SOAP POST across high ports and paths...")
for p in ports:
    for path in paths:
        url = f"http://192.168.0.21:{p}{path}"
        req = urllib.request.Request(url, data=body.encode("utf-8"), headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=1.0) as resp:
                print(f"[SUCCESS] POST {url} -> HTTP {resp.status}")
                print(resp.read().decode("utf-8", errors="replace")[:300])
        except urllib.error.HTTPError as e:
            if e.code != 404:
                print(f"[!] POST {url} -> HTTP {e.code}")
                print(e.read().decode("utf-8", errors="replace")[:200])
        except Exception:
            pass

print("[*] Test complete.")
