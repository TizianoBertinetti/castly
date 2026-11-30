import socket
import time
import subprocess
import threading

def capture():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_RAW, socket.IPPROTO_IP)
        s.bind(('192.168.0.64', 0))
        s.ioctl(socket.SIO_RCVALL, socket.RCVALL_ON)
        s.settimeout(5.0)
        start = time.time()
        captured = []
        while time.time() - start < 4.0:
            try:
                pkt, addr = s.recvfrom(65535)
                # Check if it contains HTTP or 192.168.0.21
                if b'192.168.0.21' in pkt or b'2870' in pkt or b'SOAP' in pkt or b'POST' in pkt or b'HTTP/1.' in pkt:
                    captured.append(pkt)
            except socket.timeout:
                break
        s.ioctl(socket.SIO_RCVALL, socket.RCVALL_OFF)
        s.close()
        
        for c in captured:
            # Look for HTTP payload
            idx = c.find(b'POST ')
            if idx != -1:
                print("\n=== CAPTURED HTTP POST REQUEST ===")
                print(c[idx:idx+1500].decode('utf-8', errors='replace'))
            idx_resp = c.find(b'HTTP/1.1 200 OK')
            if idx_resp != -1 and b'Envelope' in c:
                print("\n=== CAPTURED HTTP RESPONSE ===")
                print(c[idx_resp:idx_resp+1500].decode('utf-8', errors='replace'))
    except Exception as e:
        print("Capture error:", e)

# Run capture thread
t = threading.Thread(target=capture)
t.start()
time.sleep(0.5)

# Trigger InvokeAction via powershell
print("[*] Triggering InvokeAction via PowerShell...")
ps_cmd = """
$finder = New-Object -ComObject 'UPnP.UPnPDeviceFinder'
$devices = $finder.FindByType('urn:schemas-upnp-org:device:MediaRenderer:1', 0)
$tv = $devices | Select-Object -First 1
$avt = $tv.Services | Where-Object { $_.Id -like '*AVTransport*' }
$outArgs = $null
$avt.InvokeAction('GetTransportInfo', @([uint32]0), [ref]$outArgs)
Write-Host 'Invoke finished.'
"""
subprocess.run(["powershell", "-Command", ps_cmd])

t.join()
print("[*] Done.")
