import socket
import urllib.request
import urllib.error

def unicast_ssdp():
    print("[*] Sending unicast SSDP to 192.168.0.21:1900...")
    msg = (
        "M-SEARCH * HTTP/1.1\r\n"
        "HOST: 239.255.255.250:1900\r\n"
        'MAN: "ssdp:discover"\r\n'
        "MX: 2\r\n"
        "ST: ssdp:all\r\n"
        "\r\n"
    )
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.settimeout(2.0)
    s.sendto(msg.encode("utf-8"), ("192.168.0.21", 1900))
    try:
        while True:
            data, addr = s.recvfrom(4096)
            print(f"[SSDP] Response from {addr}:\n{data.decode('utf-8', errors='replace')}")
    except socket.timeout:
        print("[*] Unicast SSDP timeout.")
    finally:
        s.close()

def search_descriptor_paths():
    paths = [
        "/nmrDescription.xml", "/description.xml", "/upnp/description.xml",
        "/dmr/PhilipsMediaRenderer.xml", "/dmr/desc.xml", "/desc.xml",
        "/device-desc.xml", "/rootDesc.xml", "/gatedesc.xml",
        "/upnp/desc.xml", "/upnp/rootdesc.xml", "/upnp/nmrDescription.xml",
        "/MediaRenderer/desc.xml", "/DMR/desc.xml", "/DMR/PhilipsMediaRenderer.xml",
        "/upnp/control/AVTransport1", "/AVTransport/control",
        "/render/desc.xml", "/renderer.xml", "/dial/dd.xml", "/ssdp/desc.xml"
    ]
    ports = [2870, 1925, 33971, 40335]
    print("[*] Fuzzing descriptor paths on 192.168.0.21...")
    for p in ports:
        for path in paths:
            url = f"http://192.168.0.21:{p}{path}"
            req = urllib.request.Request(url, headers={"User-Agent": "DLNADOC/1.50 UPnP/1.0"})
            try:
                with urllib.request.urlopen(req, timeout=0.5) as resp:
                    print(f"[FOUND] {url} -> HTTP {resp.status}")
                    content = resp.read(2048).decode("utf-8", errors="replace")
                    print(f"Content: {content[:200]}")
                    return url
            except urllib.error.HTTPError as e:
                if e.code != 404:
                    print(f"[!] {url} -> HTTP {e.code}")
            except Exception:
                pass
    print("[-] No common descriptor path found.")
    return None

if __name__ == "__main__":
    unicast_ssdp()
    search_descriptor_paths()
