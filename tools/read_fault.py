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

req = urllib.request.Request("http://192.168.0.21:2870/", data=body.encode("utf-8"), headers=headers, method="POST")
try:
    with urllib.request.urlopen(req) as resp:
        print("Resp:", resp.read().decode())
except urllib.error.HTTPError as e:
    content = e.read().decode("utf-8")
    print(f"HTTP Code: {e.code}")
    print("Headers:", dict(e.headers))
    print("Raw content:\n", content)
