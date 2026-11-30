import socket
import struct
import threading
from flask import Flask, request, Response

app = Flask(__name__)

# Let's get our IP to embed in SSDP response
try:
    # A dummy connection to figure out the default route IP
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.connect(("8.8.8.8", 80))
    IP_ADDRESS = s.getsockname()[0]
    s.close()
except:
    IP_ADDRESS = '127.0.0.1'

HTTP_PORT = 5000
LOCATION_URL = f"http://{IP_ADDRESS}:{HTTP_PORT}/description.xml"
UUID = "uuid:11111111-2222-3333-4444-555555555555"

# --- SSDP Multicast Server ---
def run_ssdp_server():
    MCAST_GRP = '239.255.255.250'
    MCAST_PORT = 1900

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    
    sock.bind(('', MCAST_PORT))
    
    mreq = struct.pack("4sl", socket.inet_aton(MCAST_GRP), socket.INADDR_ANY)
    sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)

    print(f"[*] SSDP Server listening on {MCAST_GRP}:{MCAST_PORT}")

    while True:
        try:
            data, addr = sock.recvfrom(1024)
            msg = data.decode('utf-8', errors='ignore')
            
            if msg.startswith('M-SEARCH'):
                print(f"[SSDP] M-SEARCH received from {addr}")
                
                response = (
                    "HTTP/1.1 200 OK\r\n"
                    "CACHE-CONTROL: max-age=1800\r\n"
                    "DATE: Tue, 01 Jan 2024 00:00:00 GMT\r\n"
                    "EXT:\r\n"
                    f"LOCATION: {LOCATION_URL}\r\n"
                    "SERVER: OS/1.0 UPnP/1.0 DLNADOC/1.50\r\n"
                    "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n"
                    f"USN: {UUID}::urn:schemas-upnp-org:device:MediaRenderer:1\r\n"
                    "\r\n"
                )
                
                send_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                send_sock.sendto(response.encode('utf-8'), addr)
                send_sock.close()
                
        except Exception as e:
            print(f"SSDP Error: {e}")

# --- HTTP Flask Server ---

@app.route('/description.xml')
def description():
    xml = f"""<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion>
    <major>1</major>
    <minor>0</minor>
  </specVersion>
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
    <friendlyName>TV Simulador Python ({IP_ADDRESS})</friendlyName>
    <manufacturer>Simulador Inc</manufacturer>
    <modelName>Sim TV 2026</modelName>
    <UDN>{UUID}</UDN>
    <serviceList>
      <service>
        <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
        <SCPDURL>/AVTransport/scpd.xml</SCPDURL>
        <controlURL>/AVTransport/control</controlURL>
        <eventSubURL>/AVTransport/event</eventSubURL>
      </service>
      <service>
        <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
        <SCPDURL>/RenderingControl/scpd.xml</SCPDURL>
        <controlURL>/RenderingControl/control</controlURL>
        <eventSubURL>/RenderingControl/event</eventSubURL>
      </service>
    </serviceList>
  </device>
</root>
"""
    return Response(xml, mimetype='text/xml')

@app.route('/AVTransport/control', methods=['POST'])
def av_transport_control():
    soap_action = request.headers.get('SOAPAction', '')
    print(f"\n[SOAP] Action requested: {soap_action}")
    
    body = request.get_data(as_text=True)
    print(f"[SOAP] Body:\n{body}\n")
    
    if 'GetTransportInfo' in soap_action:
        response_xml = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <CurrentTransportState>STOPPED</CurrentTransportState>
      <CurrentTransportStatus>OK</CurrentTransportStatus>
      <CurrentSpeed>1</CurrentSpeed>
    </u:GetTransportInfoResponse>
  </s:Body>
</s:Envelope>"""
    elif 'SetAVTransportURI' in soap_action:
        response_xml = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:SetAVTransportURIResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"/>
  </s:Body>
</s:Envelope>"""
    elif 'Play' in soap_action:
        response_xml = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:PlayResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"/>
  </s:Body>
</s:Envelope>"""
    elif 'Stop' in soap_action:
        response_xml = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:StopResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"/>
  </s:Body>
</s:Envelope>"""
    elif 'Pause' in soap_action:
        print("[*] TV Simulador: Poniendo en PAUSA")
        response_xml = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:PauseResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"/>
  </s:Body>
</s:Envelope>"""
    elif 'Seek' in soap_action:
        print("[*] TV Simulador: Adelantando (SEEK)")
        response_xml = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:SeekResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"/>
  </s:Body>
</s:Envelope>"""
    else:
        # Default success for unknown
        response_xml = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>UPnPError</faultstring>
      <detail>
        <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
          <errorCode>401</errorCode>
          <errorDescription>Invalid Action</errorDescription>
        </UPnPError>
      </detail>
    </s:Fault>
  </s:Body>
</s:Envelope>"""
        return Response(response_xml, status=500, mimetype='text/xml')

    return Response(response_xml, mimetype='text/xml')

if __name__ == '__main__':
    print(f"[*] Simulating DLNA TV at {IP_ADDRESS}")
    ssdp_thread = threading.Thread(target=run_ssdp_server, daemon=True)
    ssdp_thread.start()
    
    print(f"[*] Starting HTTP Server on {IP_ADDRESS}:{HTTP_PORT}")
    app.run(host='0.0.0.0', port=HTTP_PORT)
