import socket
import struct
import time

MCAST_GRP = '239.255.255.250'
MCAST_PORT = 1900

sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)

try:
    sock.bind(('', MCAST_PORT))
except Exception as e:
    print("Could not bind to port 1900 (already in use by Windows SSDP service?):", e)
    # Bind to arbitrary port and listen
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    sock.bind(('192.168.0.64', 0))

mreq = struct.pack("4sl", socket.inet_aton(MCAST_GRP), socket.INADDR_ANY)
try:
    sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
except Exception as e:
    print("Could not add membership:", e)

sock.settimeout(5.0)
print("[*] Listening for SSDP multicasts for 5 seconds...")
start = time.time()
while time.time() - start < 5.0:
    try:
        data, addr = sock.recvfrom(4096)
        print(f"Packet from {addr}:\n{data.decode('utf-8', errors='replace')}")
    except socket.timeout:
        break
    except Exception as e:
        print("Error:", e)
        break

sock.close()
print("[*] Listener finished.")
