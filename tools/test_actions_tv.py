import urllib.request
import urllib.error

def test_action(service_urn, action, args=""):
    body = f"""<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:{action} xmlns:u="{service_urn}">
      {args}
    </u:{action}>
  </s:Body>
</s:Envelope>"""

    headers = {
        "Content-Type": "text/xml; charset=utf-8",
        "SOAPAction": f'"{service_urn}#{action}"',
        "User-Agent": "DLNADOC/1.50 UPnP/1.0",
        "Connection": "close"
    }

    req = urllib.request.Request("http://192.168.0.21:2870/", data=body.encode("utf-8"), headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req) as resp:
            print(f"[200 OK] {action}:")
            print(resp.read().decode("utf-8", errors="replace"))
    except urllib.error.HTTPError as e:
        print(f"[{e.code}] {action}:")
        print(e.read().decode("utf-8", errors="replace"))

print("--- Testing ConnectionManager:1 GetProtocolInfo ---")
test_action("urn:schemas-upnp-org:service:ConnectionManager:1", "GetProtocolInfo")

print("--- Testing AVTransport:1 Actions ---")
test_action("urn:schemas-upnp-org:service:AVTransport:1", "GetDeviceCapabilities", "<InstanceID>0</InstanceID>")
test_action("urn:schemas-upnp-org:service:AVTransport:1", "GetMediaInfo", "<InstanceID>0</InstanceID>")
test_action("urn:schemas-upnp-org:service:AVTransport:1", "GetPositionInfo", "<InstanceID>0</InstanceID>")
test_action("urn:schemas-upnp-org:service:AVTransport:1", "Stop", "<InstanceID>0</InstanceID>")
test_action("urn:schemas-upnp-org:service:AVTransport:1", "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")

print("--- Testing RenderingControl:1 Actions ---")
test_action("urn:schemas-upnp-org:service:RenderingControl:1", "GetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel>")
test_action("urn:schemas-upnp-org:service:RenderingControl:1", "GetMute", "<InstanceID>0</InstanceID><Channel>Master</Channel>")
