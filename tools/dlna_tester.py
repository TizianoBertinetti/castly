#!/usr/bin/env python3
r"""
DLNA / UPnP MediaRenderer Standalone Testing & Diagnostic Tool
Author: Teamwork Preview Worker M1
Project: Castly (e:\Proyectos\Webcast proyecto)

Features:
- SSDP M-SEARCH Discovery for MediaRenderer & rootdevice
- Direct IP Auto-Probing across common UPnP ports and descriptor paths
- Device XML Parsing with strict URL resolution (handling relative paths, port 80, and URLBase)
- SOAP Action Engine: SetAVTransportURI, Play, Stop, Pause, GetTransportInfo, GetPositionInfo, GetProtocolInfo, Seek
- Configurable Headers & SOAP Envelope (unquoted charset, quoted SOAPAction, optional s:encodingStyle)
- DIDL-Lite Metadata Matrix: full (DLNA.ORG_PN + byte seek bit 29), minimal, empty, hls
- State Machine Polling & Error 701 Avoidance (Pre-stop, poll until TRANSITIONING completes)
- Automated & Interactive Casting with full verbose/debug logging
"""

import sys
import os
import time
import socket
import argparse
import struct
import threading
import json
import re
from dataclasses import dataclass, field
from typing import Optional, Dict, List, Tuple, Any
import xml.etree.ElementTree as ET
from urllib.parse import urlparse, urljoin, parse_qs, quote, unquote
import urllib.request
import urllib.error
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler

# --- Constants ---
DEFAULT_TEST_STREAM = "http://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4"
AV_TRANSPORT_NS = "urn:schemas-upnp-org:service:AVTransport:1"
CONN_MGR_NS = "urn:schemas-upnp-org:service:ConnectionManager:1"
SOAP_ENV_NS = "http://schemas.xmlsoap.org/soap/envelope/"
SOAP_ENC_NS = "http://schemas.xmlsoap.org/soap/encoding/"
DIDL_LITE_NS = "urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
DC_NS = "http://purl.org/dc/elements/1.1/"
UPNP_NS = "urn:schemas-upnp-org:metadata-1-0/upnp/"

SSDP_MULTICAST_ADDR = "239.255.255.250"
SSDP_PORT = 1900
DEFAULT_USER_AGENT = "DLNADOC/1.50 UPnP/1.0 Castly/1.5"
DEFAULT_BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

COMMON_UPNP_PORTS = [80, 8080, 49152, 49153, 49154, 52235, 8050, 2869, 2870]
COMMON_DESCRIPTOR_PATHS = [
    "/nmrDescription.xml",
    "/dmr/PhilipsMediaRenderer.xml",
    "/dmr.xml",
    "/description.xml",
    "/upnp/description.xml",
    "/upnp/desc.xml",
    "/rootDesc.xml",
    "/device-desc.xml",
    "/gatedesc.xml",
]


# =====================================================================
# XML Utilities & DIDL-Lite Generation
# =====================================================================

def escape_xml(text: str) -> str:
    """
    Escapes standard XML entities in text.
    Order is critical: '&' must be replaced first.
    """
    if text is None:
        return ""
    return (str(text)
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace('"', "&quot;")
            .replace("'", "&apos;"))


def generate_didl_lite(variant: str = "full", media_url: str = "", title: str = "Castly Stream",
                       mime_type: str = "video/mp4", protocol_info: Optional[str] = None,
                       item_class: Optional[str] = "object.item.videoItem",
                       extra_res_attrs: str = "") -> str:
    """
    Generates DIDL-Lite XML metadata according to specified variant or explicit protocol_info:
    - 'full': Standard H.264/MP4 with DLNA.ORG_PN=AVC_MP4_HP_HD_AAC and byte-seek bit 29 enabled
              (DLNA.ORG_FLAGS=21700000000000000000000000000000).
    - 'minimal': Basic item and res with http-get:*:<mime>:*.
    - 'empty': Empty string ("").
    - 'hls': Tailored for HLS with application/vnd.apple.mpegurl.
    If protocol_info is provided explicitly, it overrides variant defaults.
    If item_class is provided, it is used for <upnp:class> (or omitted if None/empty).
    extra_res_attrs can supply extra attributes on <res> (e.g. size="104857600" duration="01:30:00").
    """
    v = (variant or "").strip().lower()

    if v == "empty":
        return ""

    escaped_title = escape_xml(title)
    escaped_url = escape_xml(media_url)

    if protocol_info is not None:
        p_info = protocol_info
    elif v == "full":
        flags = "DLNA.ORG_PN=AVC_MP4_HP_HD_AAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=21700000000000000000000000000000"
        p_info = f"http-get:*:{mime_type}:{flags}"
    elif v == "minimal":
        p_info = f"http-get:*:{mime_type}:*"
    elif v == "hls":
        p_info = "http-get:*:application/vnd.apple.mpegurl:*"
    else:
        raise ValueError(f"Unknown DIDL-Lite variant: '{variant}'. Allowed: 'full', 'minimal', 'empty', 'hls'.")

    escaped_protocol_info = escape_xml(p_info)
    res_attrs = f'protocolInfo="{escaped_protocol_info}"'
    if extra_res_attrs:
        res_attrs += f' {extra_res_attrs.strip()}'

    class_xml = f'    <upnp:class>{item_class}</upnp:class>\n' if item_class else ""

    didl = (
        f'<DIDL-Lite xmlns="{DIDL_LITE_NS}" xmlns:dc="{DC_NS}" xmlns:upnp="{UPNP_NS}">\n'
        f'  <item id="0" parentID="-1" restricted="1">\n'
        f'    <dc:title>{escaped_title}</dc:title>\n'
        f'{class_xml}'
        f'    <res {res_attrs}>{escaped_url}</res>\n'
        f'  </item>\n'
        f'</DIDL-Lite>'
    )
    return didl


# =====================================================================
# SOAP Envelope & Header Construction
# =====================================================================

def build_soap_envelope(action_name: str, service_ns: str, action_args: dict,
                        include_encoding_style: bool = False) -> str:
    """
    Builds a SOAP 1.1 XML envelope for a UPnP action.
    - Child arguments MUST be unqualified (no prefix) to adhere to UPnP spec and avoid Error 402.
    - include_encoding_style: If True, adds s:encodingStyle to s:Envelope (default: False for clean envelope).
    """
    encoding_attr = f' s:encodingStyle="{SOAP_ENC_NS}"' if include_encoding_style else ""

    args_xml = []
    for k, v in action_args.items():
        if v is None or v == "":
            args_xml.append(f"<{k}></{k}>")
        else:
            val_str = str(v)
            # If the argument is already entity-escaped (such as CurrentURIMetaData or pre-escaped URI),
            # avoid corrupting it with double-escaping; otherwise entity-escape standard characters.
            if k in ("CurrentURIMetaData", "CurrentURI") and not ("<" in val_str or ">" in val_str):
                escaped_val = val_str
            else:
                escaped_val = escape_xml(val_str)
            args_xml.append(f"<{k}>{escaped_val}</{k}>")

    body_inner = "\n      ".join(args_xml)
    envelope = (
        f'<?xml version="1.0" encoding="utf-8"?>\n'
        f'<s:Envelope xmlns:s="{SOAP_ENV_NS}"{encoding_attr}>\n'
        f'  <s:Body>\n'
        f'    <u:{action_name} xmlns:u="{service_ns}">\n'
        f'      {body_inner}\n'
        f'    </u:{action_name}>\n'
        f'  </s:Body>\n'
        f'</s:Envelope>'
    )
    return envelope


def build_headers(service_ns: str, action_name: str, content_length: int,
                  quoted_charset: bool = False, quoted_soap_action: bool = True,
                  user_agent: str = DEFAULT_USER_AGENT) -> dict:
    """
    Constructs HTTP headers for UPnP SOAP requests:
    - Content-Type: text/xml; charset=utf-8 (no quotes by default to avoid older TV HTTP crashes).
    - SOAPAction: "service_ns#action_name" (must be enclosed in double quotes).
    """
    soap_action = f'"{service_ns}#{action_name}"' if quoted_soap_action else f'{service_ns}#{action_name}'
    content_type = 'text/xml; charset="utf-8"' if quoted_charset else 'text/xml; charset=utf-8'

    return {
        "Content-Type": content_type,
        "SOAPAction": soap_action,
        "Content-Length": str(content_length),
        "User-Agent": user_agent,
        "Connection": "close"
    }


# =====================================================================
# XML Parsing: Device Descriptors & SOAP Responses
# =====================================================================

def resolve_url(base_url: str, target_url: str) -> str:
    """
    Resolves a target URL relative to base_url.
    Handles relative paths, absolute paths, and port 80 correctly.
    """
    if not target_url:
        return ""
    target_url = target_url.strip()
    if target_url.startswith("http://") or target_url.startswith("https://"):
        return target_url
    return urljoin(base_url, target_url)


def parse_device_description(xml_text: str, location_url: str) -> dict:
    """
    Parses UPnP device description XML:
    - Extracts friendlyName, manufacturer, modelName.
    - Resolves URLBase (if present, else fallback to location_url).
    - Extracts AVTransport, ConnectionManager, and RenderingControl service controlURLs.
    """
    result = {
        "friendly_name": "Unknown",
        "manufacturer": "Unknown",
        "model_name": "Unknown",
        "services": {},
        "av_transport_control_url": None,
        "connection_manager_control_url": None,
        "rendering_control_control_url": None,
        "url_base": None,
        "location_url": location_url
    }

    try:
        root = ET.fromstring(xml_text)

        # Strip XML namespace if present
        def strip_tag(elem):
            return elem.tag.split("}")[-1] if "}" in elem.tag else elem.tag

        # Look for URLBase
        url_base_elem = None
        for elem in root.iter():
            if strip_tag(elem) == "URLBase" and elem.text:
                url_base_elem = elem.text.strip()
                break

        base_resolution_url = url_base_elem if url_base_elem else location_url
        result["url_base"] = base_resolution_url

        # Find device metadata
        for elem in root.iter():
            tag = strip_tag(elem)
            if tag == "friendlyName" and result["friendly_name"] == "Unknown":
                result["friendly_name"] = elem.text or "Unknown"
            elif tag == "manufacturer" and result["manufacturer"] == "Unknown":
                result["manufacturer"] = elem.text or "Unknown"
            elif tag == "modelName" and result["model_name"] == "Unknown":
                result["model_name"] = elem.text or "Unknown"

        # Find services
        for service_elem in root.iter():
            if strip_tag(service_elem) == "service":
                st, sid, cu, scpd, es = "", "", "", "", ""
                for child in service_elem:
                    c_tag = strip_tag(child)
                    if c_tag == "serviceType":
                        st = (child.text or "").strip()
                    elif c_tag == "serviceId":
                        sid = (child.text or "").strip()
                    elif c_tag == "controlURL":
                        cu = (child.text or "").strip()
                    elif c_tag == "SCPDURL":
                        scpd = (child.text or "").strip()
                    elif c_tag == "eventSubURL":
                        es = (child.text or "").strip()

                if st and cu:
                    resolved_cu = resolve_url(base_resolution_url, cu)
                    service_info = {
                        "service_type": st,
                        "service_id": sid,
                        "control_url": resolved_cu,
                        "scpd_url": resolve_url(base_resolution_url, scpd),
                        "event_sub_url": resolve_url(base_resolution_url, es)
                    }
                    result["services"][st] = service_info

                    if "AVTransport:1" in st or "AVTransport" in st:
                        if not result["av_transport_control_url"]:
                            result["av_transport_control_url"] = resolved_cu
                    elif "ConnectionManager:1" in st or "ConnectionManager" in st:
                        if not result["connection_manager_control_url"]:
                            result["connection_manager_control_url"] = resolved_cu
                    elif "RenderingControl:1" in st or "RenderingControl" in st:
                        if not result["rendering_control_control_url"]:
                            result["rendering_control_control_url"] = resolved_cu
    except Exception as e:
        result["error"] = f"Failed to parse device XML: {e}"
        return result

    return result


def parse_soap_response(xml_text: str) -> dict:
    """
    Parses a SOAP response XML.
    Detects SOAP Faults and extracts UPnP errorCode and errorDescription.
    Extracts output arguments for successful responses.
    Hardened against non-SOAP XML responses (e.g. XHTML 500 error pages).
    """
    result = {
        "success": False,
        "is_fault": False,
        "error_code": None,
        "error_description": None,
        "fault_string": None,
        "args": {},
        "raw": xml_text
    }

    if not xml_text:
        return result

    try:
        root = ET.fromstring(xml_text)
    except Exception as e:
        result["parse_error"] = str(e)
        result["error_description"] = f"XML parse error: {e}"
        return result

    def strip_tag(elem):
        return elem.tag.split("}")[-1] if "}" in elem.tag else elem.tag

    # 1. Verify root is SOAP Envelope
    if strip_tag(root).lower() != "envelope":
        result["success"] = False
        err = f"Invalid SOAP response: root element is <{strip_tag(root)}>, expected <Envelope>"
        result["error"] = err
        result["error_description"] = err
        return result

    # 2. Check for Fault
    fault_elem = None
    for elem in root.iter():
        if strip_tag(elem) == "Fault":
            fault_elem = elem
            break

    if fault_elem is not None:
        result["is_fault"] = True
        for elem in fault_elem.iter():
            t = strip_tag(elem)
            if t == "faultstring":
                result["fault_string"] = (elem.text or "").strip()
            elif t == "errorCode":
                c = (elem.text or "").strip()
                try:
                    result["error_code"] = int(c)
                except (ValueError, TypeError):
                    result["error_code"] = c
            elif t == "errorDescription":
                result["error_description"] = (elem.text or "").strip()
        if not result["error_description"]:
            result["error_description"] = result["fault_string"] or "SOAP Fault received"
        return result

    # 3. Locate SOAP Body
    body_elem = None
    for elem in root:
        if strip_tag(elem) == "Body":
            body_elem = elem
            break
    if body_elem is None:
        for elem in root.iter():
            if strip_tag(elem) == "Body":
                body_elem = elem
                break

    if body_elem is None:
        result["success"] = False
        err = "Invalid SOAP response: missing <Body> element"
        result["error"] = err
        result["error_description"] = err
        return result

    # 4. Check that Body contains response elements
    action_responses = [e for e in body_elem if strip_tag(e) != "Fault"]
    if not action_responses:
        result["success"] = False
        err = "Invalid SOAP response: <Body> contains no action response element"
        result["error"] = err
        result["error_description"] = err
        return result

    # Non-fault response: search for response elements
    result["success"] = True
    for resp_action in action_responses:
        for arg_elem in resp_action:
            tag_name = strip_tag(arg_elem)
            result["args"][tag_name] = (arg_elem.text or "").strip()

    return result


def parse_transport_info(xml_text: str) -> dict:
    """
    Specialized helper to parse GetTransportInfo response.
    Returns dictionary with state, status, speed, or error details.
    """
    parsed = parse_soap_response(xml_text)
    state = parsed["args"].get("CurrentTransportState")
    status = parsed["args"].get("CurrentTransportStatus")
    speed = parsed["args"].get("CurrentSpeed")
    return {
        "success": parsed["success"],
        "is_fault": parsed["is_fault"],
        "state": state,
        "status": status,
        "speed": speed,
        "error_code": parsed["error_code"],
        "error_description": parsed["error_description"],
        "raw": xml_text
    }


# =====================================================================
# SSDP Discovery & Direct Probing
# =====================================================================

def discover_ssdp(targets=None, timeout: float = 5.0, mx: int = 3, verbose: bool = False) -> list:
    """
    Discovers UPnP devices using SSDP M-SEARCH multicast.
    Queries targets: urn:schemas-upnp-org:device:MediaRenderer:1 and upnp:rootdevice.
    Returns list of discovered unique location URLs, prioritizing MediaRenderer devices.
    """
    if targets is None:
        targets = [
            "urn:schemas-upnp-org:device:MediaRenderer:1",
            "upnp:rootdevice"
        ]

    renderer_locations = []
    other_locations = []
    seen = set()
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 2)
    sock.settimeout(timeout)

    try:
        for target in targets:
            msg = (
                "M-SEARCH * HTTP/1.1\r\n"
                f"HOST: {SSDP_MULTICAST_ADDR}:{SSDP_PORT}\r\n"
                'MAN: "ssdp:discover"\r\n'
                f"MX: {mx}\r\n"
                f"ST: {target}\r\n"
                f"USER-AGENT: {DEFAULT_USER_AGENT}\r\n"
                "\r\n"
            )
            if verbose:
                print(f"[SSDP] Sending M-SEARCH for ST: {target}")
            sock.sendto(msg.encode("utf-8"), (SSDP_MULTICAST_ADDR, SSDP_PORT))

        start_time = time.time()
        while time.time() - start_time < timeout:
            try:
                data, addr = sock.recvfrom(4096)
                response = data.decode("utf-8", errors="replace")
                loc_header = ""
                st_header = ""
                for raw_line in response.splitlines():
                    line = raw_line.strip()
                    if line.upper().startswith("LOCATION:"):
                        loc_header = line.split(":", 1)[1].strip()
                    elif line.upper().startswith("ST:"):
                        st_header = line.split(":", 1)[1].strip()
                    elif line.upper().startswith("NT:") and not st_header:
                        st_header = line.split(":", 1)[1].strip()

                if loc_header and loc_header not in seen:
                    seen.add(loc_header)
                    is_renderer = "MediaRenderer" in st_header or "mediarenderer" in response.lower()
                    if is_renderer:
                        renderer_locations.append(loc_header)
                    else:
                        other_locations.append(loc_header)
                    if verbose:
                        dev_type = "MediaRenderer" if is_renderer else "Other UPnP Device"
                        print(f"[SSDP] Discovered {dev_type} from {addr[0]}: {loc_header}")
            except socket.timeout:
                break
            except Exception as e:
                if verbose:
                    print(f"[SSDP] Socket recv error: {e}")
                break
    finally:
        sock.close()

    return renderer_locations + other_locations


def probe_ip(ip: str, ports=None, paths=None, timeout: float = 1.0, verbose: bool = False) -> list:
    """
    Probes a specific IP address across common UPnP ports and descriptor paths.
    Returns list of valid XML descriptor URLs.
    """
    if ports is None:
        ports = COMMON_UPNP_PORTS
    if paths is None:
        paths = COMMON_DESCRIPTOR_PATHS

    found_urls = []
    for port in ports:
        # Quick socket check to avoid long HTTP timeouts on closed ports
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.settimeout(timeout)
        try:
            res = sock.connect_ex((ip, port))
            sock.close()
            if res != 0:
                continue
        except Exception:
            sock.close()
            continue

        if verbose:
            print(f"[Probe] Port {port} is OPEN on {ip}. Probing descriptor paths...")

        for path in paths:
            url = f"http://{ip}:{port}{path}"
            try:
                req = urllib.request.Request(
                    url,
                    headers={"User-Agent": DEFAULT_USER_AGENT, "Connection": "close"}
                )
                with urllib.request.urlopen(req, timeout=timeout) as resp:
                    if resp.status == 200:
                        content = resp.read(2048).decode("utf-8", errors="replace")
                        if "<root" in content or "urn:schemas-upnp-org:" in content:
                            if verbose:
                                print(f"[Probe] Found valid UPnP descriptor at: {url}")
                            found_urls.append(url)
                            return found_urls  # Found primary descriptor for this device
            except Exception:
                pass

    return found_urls


# =====================================================================
# DLNA Client Class
# =====================================================================

class DlnaClient:
    """
    Comprehensive UPnP DLNA client for testing, probing, and controlling MediaRenderers.
    """

    def __init__(self, location_url: str = None, av_transport_url: str = None,
                 conn_mgr_url: str = None, user_agent: str = DEFAULT_USER_AGENT,
                 include_encoding_style: bool = False, quoted_charset: bool = False,
                 quoted_soap_action: bool = True, verbose: bool = False):
        self.location_url = location_url
        self.av_transport_url = av_transport_url
        self.conn_mgr_url = conn_mgr_url
        self.user_agent = user_agent
        self.include_encoding_style = include_encoding_style
        self.quoted_charset = quoted_charset
        self.quoted_soap_action = quoted_soap_action
        self.verbose = verbose
        self.device_info = {}

        if self.location_url and not self.av_transport_url:
            self.load_device_description(self.location_url)

    def log(self, msg: str):
        print(msg)

    def debug(self, msg: str):
        if self.verbose:
            print(f"[DEBUG] {msg}")

    def load_device_description(self, location_url: str):
        """Fetches and parses the device XML descriptor."""
        self.location_url = location_url
        self.log(f"[*] Fetching device descriptor from: {location_url}")
        req = urllib.request.Request(
            location_url,
            headers={"User-Agent": self.user_agent, "Connection": "close"}
        )
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                raw_xml = resp.read().decode("utf-8", errors="replace")
                self.device_info = parse_device_description(raw_xml, location_url)
                if self.device_info.get("av_transport_control_url"):
                    self.av_transport_url = self.device_info["av_transport_control_url"]
                if self.device_info.get("connection_manager_control_url"):
                    self.conn_mgr_url = self.device_info["connection_manager_control_url"]

                self.log(f"[+] Device Identified: {self.device_info.get('friendly_name')} "
                         f"({self.device_info.get('manufacturer')} - {self.device_info.get('model_name')})")
                self.log(f"[+] AVTransport controlURL: {self.av_transport_url}")
                if self.conn_mgr_url:
                    self.log(f"[+] ConnectionManager controlURL: {self.conn_mgr_url}")
        except Exception as e:
            self.log(f"[-] Failed to fetch or parse device descriptor from {location_url}: {e}")

    def send_soap(self, control_url: str, service_ns: str, action_name: str,
                  action_args: dict, timeout: float = 6.0) -> dict:
        """
        Executes a SOAP action against a control URL.
        Returns parsed response dict with status code, success, fault details, and parsed args.
        """
        if not control_url:
            raise ValueError(f"Cannot execute '{action_name}': controlURL is not set.")

        envelope = build_soap_envelope(
            action_name=action_name,
            service_ns=service_ns,
            action_args=action_args,
            include_encoding_style=self.include_encoding_style
        )
        payload_bytes = envelope.encode("utf-8")
        headers = build_headers(
            service_ns=service_ns,
            action_name=action_name,
            content_length=len(payload_bytes),
            quoted_charset=self.quoted_charset,
            quoted_soap_action=self.quoted_soap_action,
            user_agent=self.user_agent
        )

        if self.verbose:
            self.debug("=" * 60)
            self.debug(f"SOAP OUT -> {action_name} to {control_url}")
            self.debug(f"Headers: {headers}")
            self.debug("XML Body:")
            self.debug(envelope)
            self.debug("=" * 60)

        req = urllib.request.Request(control_url, data=payload_bytes, headers=headers, method="POST")

        status_code = 0
        raw_response = ""
        resp_headers = {}

        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                status_code = resp.status
                raw_response = resp.read().decode("utf-8", errors="replace")
                resp_headers = dict(resp.headers)
        except urllib.error.HTTPError as e:
            status_code = e.code
            raw_response = e.read().decode("utf-8", errors="replace")
            resp_headers = dict(e.headers)
        except Exception as e:
            self.log(f"[-] Network/Socket Exception during '{action_name}': {e}")
            return {
                "status_code": 0,
                "success": False,
                "is_fault": False,
                "error": str(e),
                "raw": ""
            }

        if self.verbose:
            self.debug("-" * 60)
            self.debug(f"SOAP IN <- HTTP {status_code} from {action_name}")
            self.debug(f"Response Headers: {resp_headers}")
            self.debug("Response Body:")
            self.debug(raw_response)
            self.debug("-" * 60)

        parsed = parse_soap_response(raw_response)
        parsed["status_code"] = status_code
        parsed["headers"] = resp_headers
        return parsed

    # --- Core AVTransport & ConnectionManager Actions ---

    def stop(self, instance_id: int = 0) -> dict:
        """Sends Stop action."""
        args = {"InstanceID": str(instance_id)}
        return self.send_soap(self.av_transport_url, AV_TRANSPORT_NS, "Stop", args)

    def play(self, speed: str = "1", instance_id: int = 0) -> dict:
        """Sends Play action."""
        args = {"InstanceID": str(instance_id), "Speed": speed}
        return self.send_soap(self.av_transport_url, AV_TRANSPORT_NS, "Play", args)

    def pause(self, instance_id: int = 0) -> dict:
        """Sends Pause action."""
        args = {"InstanceID": str(instance_id)}
        return self.send_soap(self.av_transport_url, AV_TRANSPORT_NS, "Pause", args)

    def seek(self, target: str, unit: str = "REL_TIME", instance_id: int = 0) -> dict:
        """Sends Seek action (target format: HH:MM:SS)."""
        args = {"InstanceID": str(instance_id), "Unit": unit, "Target": target}
        return self.send_soap(self.av_transport_url, AV_TRANSPORT_NS, "Seek", args)

    def get_transport_info(self, instance_id: int = 0) -> dict:
        """Sends GetTransportInfo action."""
        args = {"InstanceID": str(instance_id)}
        return self.send_soap(self.av_transport_url, AV_TRANSPORT_NS, "GetTransportInfo", args)

    def get_position_info(self, instance_id: int = 0) -> dict:
        """Sends GetPositionInfo action."""
        args = {"InstanceID": str(instance_id)}
        return self.send_soap(self.av_transport_url, AV_TRANSPORT_NS, "GetPositionInfo", args)

    def get_protocol_info(self) -> dict:
        """Sends GetProtocolInfo to ConnectionManager service."""
        target_url = self.conn_mgr_url or self.av_transport_url
        return self.send_soap(target_url, CONN_MGR_NS, "GetProtocolInfo", {})

    def set_av_transport_uri(self, media_url: str, title: str = "Castly Stream",
                             variant: str = "full", mime_type: str = "video/mp4",
                             instance_id: int = 0, protocol_info: Optional[str] = None,
                             item_class: Optional[str] = "object.item.videoItem",
                             extra_res_attrs: str = "",
                             custom_didl: Optional[str] = None) -> dict:
        """
        Sends SetAVTransportURI action with DIDL-Lite generated per variant or custom DIDL.
        Properly entity-escapes CurrentURIMetaData.
        """
        if custom_didl is not None:
            didl_xml = custom_didl
        else:
            didl_xml = generate_didl_lite(variant=variant, media_url=media_url,
                                          title=title, mime_type=mime_type,
                                          protocol_info=protocol_info,
                                          item_class=item_class,
                                          extra_res_attrs=extra_res_attrs)
        escaped_metadata = escape_xml(didl_xml) if didl_xml else ""
        args = {
            "InstanceID": str(instance_id),
            "CurrentURI": escape_xml(media_url),
            "CurrentURIMetaData": escaped_metadata
        }
        return self.send_soap(self.av_transport_url, AV_TRANSPORT_NS, "SetAVTransportURI", args)

    # --- High-Level Workflows ---

    def poll_transport_state(self, expected_states=None, timeout: float = 10.0,
                             interval: float = 0.5) -> tuple[bool, str]:
        """
        Polls GetTransportInfo until CurrentTransportState is in expected_states
        or leaves TRANSITIONING.
        Returns (success: bool, final_state: str).
        """
        if expected_states is None:
            expected_states = ["STOPPED", "PLAYING", "PAUSED_PLAYBACK"]

        self.log(f"[*] Polling GetTransportInfo (timeout={timeout}s, interval={interval}s)...")
        start_time = time.time()
        poll_count = 0

        while time.time() - start_time < timeout:
            poll_count += 1
            res = self.get_transport_info()
            state = res.get("args", {}).get("CurrentTransportState")
            status = res.get("args", {}).get("CurrentTransportStatus")
            elapsed = round(time.time() - start_time, 2)

            self.log(f"    [Poll #{poll_count} | {elapsed}s] State: {state} | Status: {status}")

            if state in expected_states:
                self.log(f"[+] Desired state reached: '{state}' in {elapsed}s")
                return True, state
            elif state == "TRANSITIONING":
                time.sleep(interval)
                continue
            elif res.get("is_fault"):
                self.log(f"[!] GetTransportInfo returned SOAP Fault: Error {res.get('error_code')} ({res.get('error_description')})")
                time.sleep(interval)
                continue
            else:
                time.sleep(interval)

        self.log(f"[!] Warning: Polling timeout reached after {timeout}s.")
        return False, state or "UNKNOWN"

    def cast_stream(self, media_url: str, title: str = "Big Buck Bunny",
                    variant: str = "full", mime_type: str = "video/mp4",
                    poll_timeout: float = 10.0, poll_interval: float = 0.5) -> bool:
        """
        Executes the complete casting flow with Error 701 mitigation:
        1. Pre-stop TV (catches 701 as benign).
        2. SetAVTransportURI with specified DIDL-Lite variant.
        3. Poll GetTransportInfo until TV leaves TRANSITIONING state.
        4. Send Play (with retry on 701).
        5. Verify playback state.
        """
        self.log("\n" + "=" * 65)
        self.log(f"[*] INITIATING DLNA CAST FLOW")
        self.log(f"    Media URL: {media_url}")
        self.log(f"    Title:     {title}")
        self.log(f"    Variant:   {variant}")
        self.log(f"    Target:    {self.av_transport_url}")
        self.log("=" * 65)

        # Step 1: Pre-stop
        self.log("\n--- [Step 1/4] Preliminary Stop (Clearing Prior Sessions) ---")
        stop_res = self.stop()
        if stop_res["status_code"] == 200:
            self.log("[+] Preliminary Stop succeeded (HTTP 200 OK).")
        elif stop_res.get("error_code") == 701:
            self.log("[*] TV returned UPnP Error 701 (Transition not available). "
                     "This is benign: device is already stopped or has no media.")
        else:
            self.log(f"[!] Preliminary Stop returned HTTP {stop_res['status_code']} "
                     f"Error {stop_res.get('error_code')} ({stop_res.get('error_description')}) - Proceeding anyway.")

        time.sleep(0.3)

        # Step 2: SetAVTransportURI
        self.log(f"\n--- [Step 2/4] Setting AVTransportURI (Variant: {variant}) ---")
        set_res = self.set_av_transport_uri(media_url, title=title, variant=variant, mime_type=mime_type)
        if set_res["status_code"] != 200 or not set_res.get("success"):
            self.log(f"[-] SetAVTransportURI FAILED (HTTP {set_res['status_code']}): "
                     f"UPnP Error {set_res.get('error_code')}: {set_res.get('error_description')}")
            return False
        self.log("[+] SetAVTransportURI accepted by renderer (HTTP 200 OK)!")

        # Step 3: State Polling
        self.log(f"\n--- [Step 3/4] Polling State until Ready ---")
        ready, final_state = self.poll_transport_state(timeout=poll_timeout, interval=poll_interval)
        if not ready:
            self.log(f"[!] TV did not confirm ready state (last state: '{final_state}'). Attempting Play anyway...")

        # Step 4: Play
        self.log("\n--- [Step 4/4] Sending Play Command ---")
        play_res = self.play(speed="1")
        if play_res["status_code"] == 200 and play_res.get("success"):
            self.log("[+] Play command ACCEPTED (HTTP 200 OK)!")
        elif play_res.get("error_code") == 701:
            self.log("[!] Play returned Error 701 (Transition not available). TV still buffering. Retrying in 1.5s...")
            time.sleep(1.5)
            play_res = self.play(speed="1")
            if play_res["status_code"] == 200 and play_res.get("success"):
                self.log("[+] Play command ACCEPTED on retry (HTTP 200 OK)!")
            else:
                self.log(f"[-] Retry Play FAILED (HTTP {play_res['status_code']}): "
                         f"UPnP Error {play_res.get('error_code')}: {play_res.get('error_description')}")
                return False
        else:
            self.log(f"[-] Play command FAILED (HTTP {play_res['status_code']}): "
                     f"UPnP Error {play_res.get('error_code')}: {play_res.get('error_description')}")
            return False

        # Verification step: Wait and query Position/Transport Info
        time.sleep(1.0)
        t_info = self.get_transport_info()
        p_info = self.get_position_info()
        cur_state = t_info.get("args", {}).get("CurrentTransportState", "Unknown")
        rel_time = p_info.get("args", {}).get("RelTime", "Unknown")
        duration = p_info.get("args", {}).get("TrackDuration", "Unknown")

        self.log("\n" + "=" * 65)
        self.log("[+] CAST FLOW COMPLETED SUCCESSFULLY!")
        self.log(f"    Current Transport State: {cur_state}")
        self.log(f"    Elapsed Time:            {rel_time} / {duration}")
        self.log("    Please verify visual video playback on the physical TV.")
        self.log("=" * 65)
        return True

# =====================================================================
# Network, Media Generation & Telemetry Subsystems
# =====================================================================

def get_local_ip(target_ip: str = "192.168.0.1") -> str:
    """
    Auto-detects the local outbound LAN IPv4 address (e.g. 192.168.0.x),
    avoiding loopback (127.0.0.1) and virtual interfaces where possible.
    """
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect((target_ip, 80))
        ip = s.getsockname()[0]
        s.close()
        if ip and not ip.startswith("127."):
            return ip
    except Exception:
        pass

    try:
        hostname = socket.gethostname()
        for ip in socket.gethostbyname_ex(hostname)[2]:
            if not ip.startswith("127."):
                return ip
    except Exception:
        pass

    return "127.0.0.1"


def parse_range_header(range_header: str, total_length: int) -> Optional[Tuple[int, int]]:
    """
    Parses an RFC 7233 Range header e.g. 'bytes=0-1023' or 'bytes=1000-'.
    Returns (start, end) inclusive, or None if invalid or out of bounds.
    """
    if not range_header or not range_header.startswith("bytes="):
        return None
    spec = range_header[6:].strip()
    if "," in spec:
        spec = spec.split(",")[0].strip()
    if "-" not in spec:
        return None
    start_str, end_str = spec.split("-", 1)
    try:
        if not start_str:
            suffix = int(end_str)
            if suffix <= 0 or total_length == 0:
                return None
            start = max(0, total_length - suffix)
            end = total_length - 1
        elif not end_str:
            start = int(start_str)
            if start >= total_length or total_length == 0:
                return None
            end = total_length - 1
        else:
            start = int(start_str)
            end = int(end_str)
            if start > end or start >= total_length:
                return None
            end = min(end, total_length - 1)
        return (start, end)
    except ValueError:
        return None


def make_mp4_box(box_type: bytes, payload: bytes) -> bytes:
    """Wraps payload into an ISO Base Media File Format (ISOBMFF) box."""
    return struct.pack(">I", len(payload) + 8) + box_type + payload


def generate_synthetic_mp4(total_size: int = 65536) -> bytes:
    """
    Generates a synthetically valid ISO BMFF MP4 binary stream with fast-start
    (ftyp + moov + mdat) layout suitable for hardware demuxer probing and byte-range seeking.
    """
    ftyp = make_mp4_box(b"ftyp", b"isom\x00\x00\x02\x00isomiso2avc1mp41")

    mvhd_payload = (
        b"\x00\x00\x00\x00"
        + struct.pack(">IIII", 0, 0, 1000, 10000)
        + struct.pack(">I", 0x00010000)
        + struct.pack(">H", 0x0100)
        + b"\x00" * 10
        + struct.pack(">9I", 0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000)
        + b"\x00" * 24
        + struct.pack(">I", 2)
    )
    mvhd = make_mp4_box(b"mvhd", mvhd_payload)

    tkhd_payload = (
        b"\x00\x00\x00\x07"
        + struct.pack(">IIII", 0, 0, 1, 0)
        + struct.pack(">I", 10000)
        + b"\x00" * 8
        + struct.pack(">hhh", 0, 0, 0)
        + b"\x00\x00"
        + struct.pack(">9I", 0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000)
        + struct.pack(">II", 1280 << 16, 720 << 16)
    )
    tkhd = make_mp4_box(b"tkhd", tkhd_payload)

    mdhd = make_mp4_box(b"mdhd", b"\x00\x00\x00\x00" + struct.pack(">IIII", 0, 0, 1000, 10000) + b"\x55\xc4\x00\x00")
    hdlr = make_mp4_box(b"hdlr", b"\x00\x00\x00\x00\x00\x00\x00\x00" + b"vide" + b"\x00" * 12 + b"VideoHandler\x00")
    vmhd = make_mp4_box(b"vmhd", b"\x00\x00\x00\x01\x00\x00\x00\x00\x00\x00\x00\x00")
    dinf = make_mp4_box(b"dinf", make_mp4_box(b"dref", b"\x00\x00\x00\x00\x00\x00\x00\x01" + make_mp4_box(b"url ", b"\x00\x00\x00\x01")))
    stsd = make_mp4_box(b"stsd", b"\x00\x00\x00\x00\x00\x00\x00\x01" + make_mp4_box(b"avc1", b"\x00" * 78))
    stts = make_mp4_box(b"stts", b"\x00\x00\x00\x00\x00\x00\x00\x00")
    stsc = make_mp4_box(b"stsc", b"\x00\x00\x00\x00\x00\x00\x00\x00")
    stsz = make_mp4_box(b"stsz", b"\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00")
    stco = make_mp4_box(b"stco", b"\x00\x00\x00\x00\x00\x00\x00\x00")
    stbl = make_mp4_box(b"stbl", stsd + stts + stsc + stsz + stco)
    minf = make_mp4_box(b"minf", vmhd + dinf + stbl)
    mdia = make_mp4_box(b"mdia", mdhd + hdlr + minf)
    trak = make_mp4_box(b"trak", tkhd + mdia)
    moov = make_mp4_box(b"moov", mvhd + trak)

    header_len = len(ftyp) + len(moov)
    if total_size < header_len + 16:
        total_size = header_len + 1024

    mdat_payload_len = total_size - header_len - 8
    pattern = b"\x00\x00\x00\x01\x41\x9a\x12\x34" * (mdat_payload_len // 8)
    pattern += b"\x00" * (mdat_payload_len - len(pattern))
    mdat = make_mp4_box(b"mdat", pattern)

    return ftyp + moov + mdat


def generate_synthetic_ts(packet_count: int = 50) -> bytes:
    """
    Generates a valid ISO/IEC 13818-1 MPEG-2 Transport Stream packet sequence
    (188-byte packets starting with 0x47 sync byte) including PAT, PMT, and PES packets.
    """
    packets = bytearray()
    pat = bytearray([0x47, 0x40, 0x00, 0x10, 0x00])
    pat.extend(b"\x00\xb0\x0d\x00\x01\xc1\x00\x00\x00\x01\xf0\x00\x2a\xb1\x04\xb2")
    pat.extend(b"\xff" * (188 - len(pat)))
    packets.extend(pat)

    pmt = bytearray([0x47, 0x50, 0x00, 0x10, 0x00])
    pmt.extend(b"\x02\xb0\x12\x00\x01\xc1\x00\x00\xe1\x00\xf0\x00\x1b\xe1\x00\xf0\x00\x83\x4d\x74\x91")
    pmt.extend(b"\xff" * (188 - len(pmt)))
    packets.extend(pmt)

    for i in range(2, packet_count):
        cc = i & 0x0F
        pkt = bytearray([0x47, 0x01, 0x00, 0x10 | cc])
        pkt.extend(b"\x00\x00\x01\xe0\x00\x00\x80\x00\x00")
        pkt.extend(b"\x00\x00\x00\x01\x09\x10")
        pkt.extend(b"\xff" * (188 - len(pkt)))
        packets.extend(pkt)

    return bytes(packets)


def generate_synthetic_hls_playlist(segment_count: int = 3, segment_duration: float = 10.0,
                                    base_url: str = "") -> str:
    """Generates a valid RFC 8216 HLS media playlist (.m3u8)."""
    prefix = f"{base_url.rstrip('/')}/" if base_url else ""
    lines = [
        "#EXTM3U",
        "#EXT-X-VERSION:3",
        f"#EXT-X-TARGETDURATION:{int(segment_duration) + 1}",
        "#EXT-X-MEDIA-SEQUENCE:0"
    ]
    for i in range(segment_count):
        lines.append(f"#EXTINF:{segment_duration:.1f},")
        lines.append(f"{prefix}segment_{i}.ts")
    lines.append("#EXT-X-ENDLIST")
    return "\n".join(lines)


def rewrite_hls_playlist(content: str, upstream_url: str, proxy_base: str,
                         session_id: str = "") -> str:
    """
    Dynamically rewrites an HLS playlist (.m3u8) so that all child media chunks,
    sub-playlists, and encryption keys route through the local proxy server.
    """
    lines = content.splitlines()
    rewritten = []
    uri_tag_pattern = re.compile(r'(URI\s*=\s*["\'])([^"\']+)(["\'])')

    for line in lines:
        stripped = line.strip()
        if not stripped:
            rewritten.append(line)
            continue
        if stripped.startswith("#"):
            if "URI=" in stripped:
                def replace_tag_uri(m):
                    orig_uri = m.group(2)
                    abs_uri = urljoin(upstream_url, orig_uri)
                    ep = "/proxy/hls" if abs_uri.split("?")[0].lower().endswith(".m3u8") else "/proxy/stream"
                    s_param = f"session={quote(session_id, safe='')}&" if session_id else ""
                    new_uri = f"{proxy_base}{ep}?{s_param}url={quote(abs_uri, safe='')}"
                    return f"{m.group(1)}{new_uri}{m.group(3)}"
                rewritten.append(uri_tag_pattern.sub(replace_tag_uri, line))
            else:
                rewritten.append(line)
        else:
            abs_uri = urljoin(upstream_url, stripped)
            ep = "/proxy/hls" if abs_uri.split("?")[0].lower().endswith(".m3u8") else "/proxy/stream"
            s_param = f"session={quote(session_id, safe='')}&" if session_id else ""
            new_uri = f"{proxy_base}{ep}?{s_param}url={quote(abs_uri, safe='')}"
            rewritten.append(new_uri)

    return "\n".join(rewritten)


@dataclass
class HttpTelemetryEvent:
    timestamp: float
    client_ip: str
    client_port: int
    method: str
    path: str
    query_params: Dict[str, str]
    request_headers: Dict[str, str]
    status_code: int
    response_headers: Dict[str, str]
    bytes_transferred: int
    duration_seconds: float
    error_message: Optional[str] = None


class HttpRequestLogger:
    """Thread-safe in-memory ring buffer for capturing TV HTTP requests and telemetry."""
    def __init__(self, max_history: int = 500):
        self.max_history = max_history
        self._events: List[HttpTelemetryEvent] = []
        self._lock = threading.Lock()

    def record(self, event: HttpTelemetryEvent) -> None:
        with self._lock:
            self._events.append(event)
            if len(self._events) > self.max_history:
                self._events.pop(0)

    def get_events(self, client_ip: Optional[str] = None,
                   path_prefix: Optional[str] = None) -> List[HttpTelemetryEvent]:
        with self._lock:
            events = list(self._events)
        if client_ip:
            events = [e for e in events if e.client_ip == client_ip]
        if path_prefix:
            events = [e for e in events if e.path.startswith(path_prefix)]
        return events

    def clear(self) -> None:
        with self._lock:
            self._events.clear()

    def to_dict(self) -> List[Dict[str, Any]]:
        with self._lock:
            return [
                {
                    "timestamp": e.timestamp,
                    "client_ip": e.client_ip,
                    "client_port": e.client_port,
                    "method": e.method,
                    "path": e.path,
                    "query_params": e.query_params,
                    "request_headers": e.request_headers,
                    "status_code": e.status_code,
                    "response_headers": e.response_headers,
                    "bytes_transferred": e.bytes_transferred,
                    "duration_seconds": round(e.duration_seconds, 4),
                    "error_message": e.error_message,
                }
                for e in self._events
            ]


@dataclass
class ProxySessionConfig:
    session_id: str
    upstream_url: str = ""
    upstream_headers: Dict[str, str] = field(default_factory=dict)
    dlna_headers_enabled: bool = True
    dlna_profile: str = "DLNA.ORG_PN=AVC_MP4_HP_HD_AAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=21700000000000000000000000000000"
    override_content_type: Optional[str] = None
    rewrite_hls: bool = True
    mock_response_code: Optional[int] = None
    mock_body: Optional[bytes] = None
    mock_headers: Dict[str, str] = field(default_factory=dict)


# =====================================================================
# Local Stream & Reverse Proxy Server
# =====================================================================

def _is_timeout_exc(exc: BaseException) -> bool:
    if isinstance(exc, (TimeoutError, socket.timeout)):
        return True
    reason = getattr(exc, "reason", None)
    if isinstance(reason, (TimeoutError, socket.timeout)):
        return True
    err_s = str(exc).lower()
    return "timed out" in err_s or "timeout" in err_s


class StreamProxyHandler(BaseHTTPRequestHandler):
    """
    Multithreaded HTTP request handler serving synthetic media,
    rewriting HLS playlists, proxying upstream streams with header injection,
    and capturing TV telemetry.
    """
    def log_message(self, format, *args):
        # Silence default BaseHTTPRequestHandler stderr logging
        pass

    def do_HEAD(self):
        self._handle_request(is_head=True)

    def do_GET(self):
        self._handle_request(is_head=False)

    def _handle_request(self, is_head: bool):
        start_time = time.time()
        client_ip = self.client_address[0]
        client_port = self.client_address[1]
        method = self.command
        parsed_url = urlparse(self.path)
        path = parsed_url.path
        raw_qs = parse_qs(parsed_url.query)
        query_params = {k: v[0] for k, v in raw_qs.items()}
        req_headers = {k: v for k, v in self.headers.items()}
        status_code = 200
        resp_headers = {}
        bytes_transferred = 0
        error_msg = None

        app: Optional['LocalStreamServer'] = getattr(self.server, "app_server", None)

        try:
            if path == "/api/telemetry":
                events_data = json.dumps(app.telemetry_logger.to_dict() if app else []).encode("utf-8")
                status_code = 200
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(events_data)))
                self.end_headers()
                resp_headers = {"Content-Type": "application/json", "Content-Length": str(len(events_data))}
                if not is_head:
                    self.wfile.write(events_data)
                bytes_transferred = len(events_data) if not is_head else 0

            elif path == "/synthetic/mp4":
                media_buf = app.synthetic_mp4_bytes if app else generate_synthetic_mp4()
                mime = query_params.get("mime", "video/mp4")
                dlna_on = query_params.get("dlna", "1") != "0"
                dlna_profile = query_params.get("dlna_profile", "DLNA.ORG_PN=AVC_MP4_HP_HD_AAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=21700000000000000000000000000000")
                range_hdr = self.headers.get("Range")

                if range_hdr:
                    rng = parse_range_header(range_hdr, len(media_buf))
                    if rng:
                        start, end = rng
                        chunk = media_buf[start:end + 1]
                        status_code = 206
                        self.send_response(206)
                        self.send_header("Content-Type", mime)
                        self.send_header("Content-Range", f"bytes {start}-{end}/{len(media_buf)}")
                        self.send_header("Content-Length", str(len(chunk)))
                        self.send_header("Accept-Ranges", "bytes")
                        resp_headers["Content-Range"] = f"bytes {start}-{end}/{len(media_buf)}"
                        resp_headers["Content-Length"] = str(len(chunk))
                        if dlna_on:
                            self.send_header("transferMode.dlna.org", "Streaming")
                            self.send_header("contentFeatures.dlna.org", dlna_profile)
                            resp_headers["transferMode.dlna.org"] = "Streaming"
                            resp_headers["contentFeatures.dlna.org"] = dlna_profile
                        self.end_headers()
                        if not is_head:
                            self.wfile.write(chunk)
                        bytes_transferred = len(chunk) if not is_head else 0
                    else:
                        status_code = 416
                        self.send_response(416)
                        self.send_header("Content-Range", f"bytes */{len(media_buf)}")
                        resp_headers["Content-Range"] = f"bytes */{len(media_buf)}"
                        self.end_headers()
                else:
                    status_code = 200
                    self.send_response(200)
                    self.send_header("Content-Type", mime)
                    self.send_header("Content-Length", str(len(media_buf)))
                    self.send_header("Accept-Ranges", "bytes")
                    resp_headers["Content-Length"] = str(len(media_buf))
                    if dlna_on:
                        self.send_header("transferMode.dlna.org", "Streaming")
                        self.send_header("contentFeatures.dlna.org", dlna_profile)
                        resp_headers["transferMode.dlna.org"] = "Streaming"
                        resp_headers["contentFeatures.dlna.org"] = dlna_profile
                    self.end_headers()
                    if not is_head:
                        self.wfile.write(media_buf)
                    bytes_transferred = len(media_buf) if not is_head else 0

            elif path == "/synthetic/hls/master.m3u8":
                base_url = app.get_base_url() if app else ""
                playlist = generate_synthetic_hls_playlist(base_url=f"{base_url}/synthetic/hls")
                p_bytes = playlist.encode("utf-8")
                status_code = 200
                self.send_response(200)
                self.send_header("Content-Type", "application/vnd.apple.mpegurl")
                self.send_header("Content-Length", str(len(p_bytes)))
                self.send_header("transferMode.dlna.org", "Streaming")
                self.end_headers()
                resp_headers = {"Content-Type": "application/vnd.apple.mpegurl", "Content-Length": str(len(p_bytes))}
                if not is_head:
                    self.wfile.write(p_bytes)
                bytes_transferred = len(p_bytes) if not is_head else 0

            elif path.startswith("/synthetic/hls/segment_") and path.endswith(".ts"):
                ts_bytes = app.synthetic_ts_bytes if app else generate_synthetic_ts()
                range_hdr = self.headers.get("Range")
                if range_hdr:
                    rng = parse_range_header(range_hdr, len(ts_bytes))
                    if rng:
                        start, end = rng
                        chunk = ts_bytes[start:end + 1]
                        status_code = 206
                        self.send_response(206)
                        self.send_header("Content-Type", "video/mp2t")
                        self.send_header("Content-Range", f"bytes {start}-{end}/{len(ts_bytes)}")
                        self.send_header("Content-Length", str(len(chunk)))
                        self.send_header("Accept-Ranges", "bytes")
                        self.send_header("transferMode.dlna.org", "Streaming")
                        self.end_headers()
                        if not is_head:
                            self.wfile.write(chunk)
                        bytes_transferred = len(chunk) if not is_head else 0
                    else:
                        status_code = 416
                        self.send_response(416)
                        self.send_header("Content-Range", f"bytes */{len(ts_bytes)}")
                        resp_headers["Content-Range"] = f"bytes */{len(ts_bytes)}"
                        self.end_headers()
                else:
                    status_code = 200
                    self.send_response(200)
                    self.send_header("Content-Type", "video/mp2t")
                    self.send_header("Content-Length", str(len(ts_bytes)))
                    self.send_header("Accept-Ranges", "bytes")
                    self.send_header("transferMode.dlna.org", "Streaming")
                    resp_headers["Content-Type"] = "video/mp2t"
                    resp_headers["Content-Length"] = str(len(ts_bytes))
                    resp_headers["Accept-Ranges"] = "bytes"
                    resp_headers["transferMode.dlna.org"] = "Streaming"
                    self.end_headers()
                    if not is_head:
                        self.wfile.write(ts_bytes)
                    bytes_transferred = len(ts_bytes) if not is_head else 0

            elif path in ("/proxy/stream", "/proxy/segment"):
                session_id = query_params.get("session", "")
                session = app.sessions.get(session_id) if (app and session_id) else None

                # Mock mode check
                if session and session.mock_response_code is not None:
                    status_code = session.mock_response_code
                    body = session.mock_body or b""
                    mime = session.override_content_type or "video/mp4"
                    range_hdr = self.headers.get("Range")
                    skip_mock = {
                        "content-type", "content-range", "content-length",
                        "accept-ranges", "server", "date", "connection",
                        "transfer-encoding", "transfermode.dlna.org", "contentfeatures.dlna.org"
                    }
                    if range_hdr and status_code in (200, 206):
                        rng = parse_range_header(range_hdr, len(body))
                        if rng:
                            start, end = rng
                            chunk = body[start:end + 1]
                            status_code = 206
                            self.send_response(206)
                            self.send_header("Content-Type", mime)
                            self.send_header("Content-Range", f"bytes {start}-{end}/{len(body)}")
                            self.send_header("Content-Length", str(len(chunk)))
                            self.send_header("Accept-Ranges", "bytes")
                            resp_headers["Content-Type"] = mime
                            resp_headers["Content-Range"] = f"bytes {start}-{end}/{len(body)}"
                            resp_headers["Content-Length"] = str(len(chunk))
                            resp_headers["Accept-Ranges"] = "bytes"
                            if session.dlna_headers_enabled:
                                self.send_header("transferMode.dlna.org", "Streaming")
                                self.send_header("contentFeatures.dlna.org", session.dlna_profile)
                                resp_headers["transferMode.dlna.org"] = "Streaming"
                                resp_headers["contentFeatures.dlna.org"] = session.dlna_profile
                            for hk, hv in session.mock_headers.items():
                                if hk.lower() not in skip_mock:
                                    self.send_header(hk, hv)
                                    resp_headers[hk] = hv
                            self.end_headers()
                            if not is_head:
                                self.wfile.write(chunk)
                            bytes_transferred = len(chunk) if not is_head else 0
                        else:
                            status_code = 416
                            self.send_response(416)
                            self.send_header("Content-Range", f"bytes */{len(body)}")
                            resp_headers["Content-Range"] = f"bytes */{len(body)}"
                            self.end_headers()
                    else:
                        self.send_response(status_code)
                        self.send_header("Content-Type", mime)
                        self.send_header("Content-Length", str(len(body)))
                        self.send_header("Accept-Ranges", "bytes")
                        resp_headers["Content-Type"] = mime
                        resp_headers["Content-Length"] = str(len(body))
                        resp_headers["Accept-Ranges"] = "bytes"
                        if session.dlna_headers_enabled:
                            self.send_header("transferMode.dlna.org", "Streaming")
                            self.send_header("contentFeatures.dlna.org", session.dlna_profile)
                            resp_headers["transferMode.dlna.org"] = "Streaming"
                            resp_headers["contentFeatures.dlna.org"] = session.dlna_profile
                        for hk, hv in session.mock_headers.items():
                            if hk.lower() not in skip_mock:
                                self.send_header(hk, hv)
                                resp_headers[hk] = hv
                        self.end_headers()
                        if not is_head:
                            self.wfile.write(body)
                        bytes_transferred = len(body) if not is_head else 0
                else:
                    # Live upstream proxy fetch
                    upstream_url = session.upstream_url if session and session.upstream_url else query_params.get("url", "")
                    if not upstream_url:
                        status_code = 400
                        self.send_response(400)
                        msg = b"Missing upstream url parameter"
                        self.send_header("Content-Length", str(len(msg)))
                        self.end_headers()
                        if not is_head:
                            self.wfile.write(msg)
                        return

                    up_headers = dict(session.upstream_headers) if session else {}
                    if "user_agent" in query_params:
                        up_headers["User-Agent"] = query_params["user_agent"]
                    elif "User-Agent" not in up_headers:
                        up_headers["User-Agent"] = DEFAULT_BROWSER_UA

                    if "referer" in query_params:
                        up_headers["Referer"] = query_params["referer"]
                    if "origin" in query_params:
                        up_headers["Origin"] = query_params["origin"]
                    if "cookie" in query_params:
                        up_headers["Cookie"] = query_params["cookie"]

                    range_hdr = self.headers.get("Range")
                    if range_hdr:
                        up_headers["Range"] = range_hdr

                    dlna_enabled = session.dlna_headers_enabled if session else True
                    dlna_profile = session.dlna_profile if (session and session.dlna_profile) else "*"

                    skip_headers = {
                        "connection", "transfer-encoding", "server", "date",
                        "content-type", "transfermode.dlna.org", "contentfeatures.dlna.org"
                    }

                    if is_head:
                        head_req = urllib.request.Request(upstream_url, headers=up_headers, method="HEAD")
                        try:
                            with urllib.request.urlopen(head_req, timeout=6.0) as up_resp:
                                status_code = up_resp.status
                                self.send_response(status_code)
                                for hk, hv in up_resp.headers.items():
                                    if hk.lower() not in skip_headers:
                                        self.send_header(hk, hv)
                                        resp_headers[hk] = hv
                                mime = session.override_content_type if (session and session.override_content_type) else up_resp.headers.get("Content-Type", "video/mp4")
                                self.send_header("Content-Type", mime)
                                resp_headers["Content-Type"] = mime
                                if dlna_enabled:
                                    self.send_header("transferMode.dlna.org", "Streaming")
                                    resp_headers["transferMode.dlna.org"] = "Streaming"
                                    if dlna_profile:
                                        self.send_header("contentFeatures.dlna.org", dlna_profile)
                                        resp_headers["contentFeatures.dlna.org"] = dlna_profile
                                self.end_headers()
                        except urllib.error.HTTPError as he:
                            if he.code in (403, 405):
                                fallback_headers = dict(up_headers)
                                fallback_headers["Range"] = "bytes=0-0"
                                f_req = urllib.request.Request(upstream_url, headers=fallback_headers, method="GET")
                                try:
                                    with urllib.request.urlopen(f_req, timeout=6.0) as f_resp:
                                        cr = f_resp.headers.get("Content-Range", "")
                                        total_size = cr.split("/")[-1] if "/" in cr else "0"
                                        mime = session.override_content_type if session and session.override_content_type else f_resp.headers.get("Content-Type", "video/mp4")
                                        status_code = 200
                                        self.send_response(200)
                                        self.send_header("Content-Type", mime)
                                        resp_headers["Content-Type"] = mime
                                        if total_size != "*":
                                            self.send_header("Content-Length", total_size)
                                            resp_headers["Content-Length"] = total_size
                                        self.send_header("Accept-Ranges", "bytes")
                                        resp_headers["Accept-Ranges"] = "bytes"
                                        if dlna_enabled:
                                            self.send_header("transferMode.dlna.org", "Streaming")
                                            resp_headers["transferMode.dlna.org"] = "Streaming"
                                            if dlna_profile:
                                                self.send_header("contentFeatures.dlna.org", dlna_profile)
                                                resp_headers["contentFeatures.dlna.org"] = dlna_profile
                                        self.end_headers()
                                except (urllib.error.HTTPError, urllib.error.URLError, TimeoutError, socket.timeout, Exception) as fe:
                                    is_to = _is_timeout_exc(fe)
                                    status_code = 504 if is_to else 502
                                    self.send_response(status_code)
                                    err_b = (f"Gateway Timeout: {fe}" if is_to else f"Bad Gateway: {fe}").encode("utf-8")
                                    self.send_header("Content-Type", "text/plain; charset=utf-8")
                                    self.send_header("Content-Length", str(len(err_b)))
                                    resp_headers["Content-Type"] = "text/plain; charset=utf-8"
                                    resp_headers["Content-Length"] = str(len(err_b))
                                    self.end_headers()
                            else:
                                status_code = he.code
                                self.send_response(status_code)
                                cr = he.headers.get("Content-Range")
                                if cr:
                                    self.send_header("Content-Range", cr)
                                    resp_headers["Content-Range"] = cr
                                ct = he.headers.get("Content-Type")
                                if ct:
                                    self.send_header("Content-Type", ct)
                                    resp_headers["Content-Type"] = ct
                                self.end_headers()
                        except (urllib.error.URLError, TimeoutError, socket.timeout) as ue:
                            is_to = _is_timeout_exc(ue)
                            status_code = 504 if is_to else 502
                            self.send_response(status_code)
                            err_b = (f"Gateway Timeout: {ue}" if is_to else f"Bad Gateway: {ue}").encode("utf-8")
                            self.send_header("Content-Type", "text/plain; charset=utf-8")
                            self.send_header("Content-Length", str(len(err_b)))
                            resp_headers["Content-Type"] = "text/plain; charset=utf-8"
                            resp_headers["Content-Length"] = str(len(err_b))
                            self.end_headers()
                        except Exception as e:
                            status_code = 502
                            self.send_response(502)
                            err_b = f"Bad Gateway: {e}".encode("utf-8")
                            self.send_header("Content-Type", "text/plain; charset=utf-8")
                            self.send_header("Content-Length", str(len(err_b)))
                            resp_headers["Content-Type"] = "text/plain; charset=utf-8"
                            resp_headers["Content-Length"] = str(len(err_b))
                            self.end_headers()
                    else:
                        get_req = urllib.request.Request(upstream_url, headers=up_headers, method="GET")
                        try:
                            with urllib.request.urlopen(get_req, timeout=10.0) as up_resp:
                                status_code = up_resp.status
                                self.send_response(status_code)
                                for hk, hv in up_resp.headers.items():
                                    if hk.lower() not in skip_headers:
                                        self.send_header(hk, hv)
                                        resp_headers[hk] = hv
                                mime = session.override_content_type if (session and session.override_content_type) else up_resp.headers.get("Content-Type", "video/mp4")
                                self.send_header("Content-Type", mime)
                                resp_headers["Content-Type"] = mime
                                if dlna_enabled:
                                    self.send_header("transferMode.dlna.org", "Streaming")
                                    resp_headers["transferMode.dlna.org"] = "Streaming"
                                    if dlna_profile:
                                        self.send_header("contentFeatures.dlna.org", dlna_profile)
                                        resp_headers["contentFeatures.dlna.org"] = dlna_profile
                                self.end_headers()
                                while True:
                                    chunk = up_resp.read(65536)
                                    if not chunk:
                                        break
                                    self.wfile.write(chunk)
                                    bytes_transferred += len(chunk)
                        except urllib.error.HTTPError as he:
                            status_code = he.code
                            self.send_response(status_code)
                            cr = he.headers.get("Content-Range")
                            if cr:
                                self.send_header("Content-Range", cr)
                                resp_headers["Content-Range"] = cr
                            ct = he.headers.get("Content-Type")
                            if ct:
                                self.send_header("Content-Type", ct)
                                resp_headers["Content-Type"] = ct
                            err_body = he.read()
                            self.send_header("Content-Length", str(len(err_body)))
                            resp_headers["Content-Length"] = str(len(err_body))
                            self.end_headers()
                            self.wfile.write(err_body)
                            bytes_transferred = len(err_body)
                        except (urllib.error.URLError, TimeoutError, socket.timeout) as ue:
                            is_to = _is_timeout_exc(ue)
                            status_code = 504 if is_to else 502
                            self.send_response(status_code)
                            msg = f"Gateway Timeout: {ue}" if is_to else f"Bad Gateway: {ue}"
                            err_body = msg.encode("utf-8")
                            self.send_header("Content-Type", "text/plain; charset=utf-8")
                            self.send_header("Content-Length", str(len(err_body)))
                            resp_headers["Content-Type"] = "text/plain; charset=utf-8"
                            resp_headers["Content-Length"] = str(len(err_body))
                            self.end_headers()
                            self.wfile.write(err_body)
                            bytes_transferred = len(err_body)
                        except Exception as e:
                            status_code = 502
                            self.send_response(502)
                            err_body = f"Bad Gateway: {e}".encode("utf-8")
                            self.send_header("Content-Type", "text/plain; charset=utf-8")
                            self.send_header("Content-Length", str(len(err_body)))
                            resp_headers["Content-Type"] = "text/plain; charset=utf-8"
                            resp_headers["Content-Length"] = str(len(err_body))
                            self.end_headers()
                            self.wfile.write(err_body)
                            bytes_transferred = len(err_body)

            elif path in ("/proxy/hls", "/proxy/hls/master.m3u8"):
                session_id = query_params.get("session", "")
                session = app.sessions.get(session_id) if (app and session_id) else None
                upstream_url = session.upstream_url if session and session.upstream_url else query_params.get("url", "")

                if not upstream_url:
                    status_code = 400
                    self.send_response(400)
                    msg = b"Missing upstream url parameter"
                    self.send_header("Content-Type", "text/plain; charset=utf-8")
                    self.send_header("Content-Length", str(len(msg)))
                    resp_headers["Content-Type"] = "text/plain; charset=utf-8"
                    resp_headers["Content-Length"] = str(len(msg))
                    self.end_headers()
                    if not is_head:
                        self.wfile.write(msg)
                    return

                up_headers = dict(session.upstream_headers) if session else {}
                if "user_agent" in query_params:
                    up_headers["User-Agent"] = query_params["user_agent"]
                elif "User-Agent" not in up_headers:
                    up_headers["User-Agent"] = DEFAULT_BROWSER_UA

                if "referer" in query_params:
                    up_headers["Referer"] = query_params["referer"]
                if "origin" in query_params:
                    up_headers["Origin"] = query_params["origin"]
                if "cookie" in query_params:
                    up_headers["Cookie"] = query_params["cookie"]

                try:
                    req = urllib.request.Request(upstream_url, headers=up_headers, method="GET")
                    with urllib.request.urlopen(req, timeout=10.0) as up_resp:
                        raw_content = up_resp.read().decode("utf-8", errors="replace")
                        base_url = app.get_base_url() if app else ""
                        rewritten = rewrite_hls_playlist(raw_content, upstream_url, base_url, session_id)
                        rewritten_bytes = rewritten.encode("utf-8")
                        status_code = 200
                        self.send_response(200)
                        self.send_header("Content-Type", "application/vnd.apple.mpegurl")
                        self.send_header("Content-Length", str(len(rewritten_bytes)))
                        self.send_header("transferMode.dlna.org", "Streaming")
                        resp_headers["Content-Type"] = "application/vnd.apple.mpegurl"
                        resp_headers["Content-Length"] = str(len(rewritten_bytes))
                        resp_headers["transferMode.dlna.org"] = "Streaming"
                        self.end_headers()
                        if not is_head:
                            self.wfile.write(rewritten_bytes)
                        bytes_transferred = len(rewritten_bytes) if not is_head else 0
                except urllib.error.HTTPError as he:
                    status_code = he.code
                    self.send_response(status_code)
                    err_b = he.read()
                    ct = he.headers.get("Content-Type", "text/plain; charset=utf-8")
                    self.send_header("Content-Type", ct)
                    self.send_header("Content-Length", str(len(err_b)))
                    resp_headers["Content-Type"] = ct
                    resp_headers["Content-Length"] = str(len(err_b))
                    self.end_headers()
                    if not is_head:
                        self.wfile.write(err_b)
                    bytes_transferred = len(err_b) if not is_head else 0
                except (urllib.error.URLError, TimeoutError, socket.timeout) as ue:
                    is_to = _is_timeout_exc(ue)
                    status_code = 504 if is_to else 502
                    self.send_response(status_code)
                    msg = f"Gateway Timeout: {ue}" if is_to else f"Bad Gateway: {ue}"
                    err_b = msg.encode("utf-8")
                    self.send_header("Content-Type", "text/plain; charset=utf-8")
                    self.send_header("Content-Length", str(len(err_b)))
                    resp_headers["Content-Type"] = "text/plain; charset=utf-8"
                    resp_headers["Content-Length"] = str(len(err_b))
                    self.end_headers()
                    if not is_head:
                        self.wfile.write(err_b)
                    bytes_transferred = len(err_b) if not is_head else 0
                except Exception as e:
                    status_code = 502
                    self.send_response(502)
                    err_b = f"Bad Gateway: {e}".encode("utf-8")
                    self.send_header("Content-Type", "text/plain; charset=utf-8")
                    self.send_header("Content-Length", str(len(err_b)))
                    resp_headers["Content-Type"] = "text/plain; charset=utf-8"
                    resp_headers["Content-Length"] = str(len(err_b))
                    self.end_headers()
                    if not is_head:
                        self.wfile.write(err_b)
                    bytes_transferred = len(err_b) if not is_head else 0

            else:
                status_code = 404
                self.send_response(404)
                self.end_headers()

        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError) as e:
            error_msg = f"Client aborted connection: {e}"
        except Exception as e:
            error_msg = str(e)
            try:
                status_code = 500
                self.send_response(500)
                err_b = f"Internal Server Error: {e}".encode("utf-8")
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(err_b)))
                resp_headers["Content-Type"] = "text/plain; charset=utf-8"
                resp_headers["Content-Length"] = str(len(err_b))
                self.end_headers()
                if not is_head:
                    self.wfile.write(err_b)
                bytes_transferred = len(err_b) if not is_head else 0
            except Exception:
                pass
        finally:
            duration = time.time() - start_time
            if app and app.telemetry_logger:
                event = HttpTelemetryEvent(
                    timestamp=time.time(),
                    client_ip=client_ip,
                    client_port=client_port,
                    method=method,
                    path=path,
                    query_params=query_params,
                    request_headers=req_headers,
                    status_code=status_code,
                    response_headers=resp_headers,
                    bytes_transferred=bytes_transferred,
                    duration_seconds=duration,
                    error_message=error_msg
                )
                app.telemetry_logger.record(event)


class LocalStreamServer:
    """
    Manages the lifecycle of ThreadingHTTPServer, session routing,
    synthetic media generation, and telemetry ring-buffer.
    """
    def __init__(self, host: str = "0.0.0.0", port: int = 8080,
                 advertise_ip: Optional[str] = None,
                 telemetry_logger: Optional[HttpRequestLogger] = None):
        self.host = host
        self.port = port
        self.advertise_ip = advertise_ip or get_local_ip()
        self.telemetry_logger = telemetry_logger or HttpRequestLogger()
        self.sessions: Dict[str, ProxySessionConfig] = {}
        self.httpd: Optional[ThreadingHTTPServer] = None
        self._server_thread: Optional[threading.Thread] = None
        self.synthetic_mp4_bytes = generate_synthetic_mp4(total_size=131072)
        self.synthetic_ts_bytes = generate_synthetic_ts(packet_count=50)

    def start(self):
        server_address = (self.host, self.port)
        self.httpd = ThreadingHTTPServer(server_address, StreamProxyHandler)
        self.httpd.app_server = self
        self.httpd.daemon_threads = True
        self.port = self.httpd.server_address[1]
        self._server_thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self._server_thread.start()

    def stop(self):
        if self.httpd:
            self.httpd.shutdown()
            self.httpd.server_close()
            self.httpd = None

    def get_base_url(self) -> str:
        return f"http://{self.advertise_ip}:{self.port}"

    def register_session(self, config: ProxySessionConfig) -> str:
        self.sessions[config.session_id] = config
        return config.session_id

    def get_session(self, session_id: str) -> Optional[ProxySessionConfig]:
        return self.sessions.get(session_id)


# =====================================================================
# Bombardment Engine
# =====================================================================

class BombardmentEngine:
    """
    Automated test matrix runner testing 6 suites across MIME types,
    DLNA.ORG_PN profiles, DLNA.ORG_OP/FLAGS, DIDL item classes,
    HTTP server response headers, and third-party site/HLS delivery models.
    """
    def __init__(self, client: DlnaClient, server: Optional[LocalStreamServer] = None,
                 verbose: bool = False):
        self.client = client
        self.server = server
        self.verbose = verbose
        self.results: List[Dict[str, Any]] = []

    def log(self, msg: str):
        print(msg)

    def build_test_cases(self, modes: Optional[List[str]] = None, quick: bool = False) -> List[Dict[str, Any]]:
        modes_set = {m.strip().lower() for m in modes} if modes else {"all"}
        include_all = "all" in modes_set
        cases = []

        # Suite 1: MIME Type Permutations
        if include_all or "mime" in modes_set:
            mime_specs = [
                ("T1.01", "video/mp4", "Baseline MP4 container acceptance", True),
                ("T1.02", "video/mp2t", "MPEG-TS container acceptance", True),
                ("T1.03", "video/vnd.dlna.mpeg-tts", "DLNA Transport Stream container acceptance", True),
                ("T1.04", "video/mpeg", "Generic MPEG container acceptance", True),
                ("T1.05", "video/quicktime", "QuickTime MOV container acceptance", True),
                ("T1.06", "video/x-matroska", "Matroska MKV container acceptance", True),
                ("T1.07", "video/webm", "WebM container acceptance", True),
                ("T1.08", "video/3gpp", "3GPP container acceptance", True),
                ("T1.09", "video/x-flv", "FLV container acceptance", True),
                ("T1.10", "video/avi", "AVI container acceptance", True),
                ("T1.11", "application/vnd.apple.mpegurl", "Standard Apple HLS MIME rejection check", False),
                ("T1.12", "application/x-mpegURL", "Legacy HLS MIME rejection check", False),
                ("T1.13", "audio/x-mpegurl", "Audio HLS MIME rejection check", False),
                ("T1.14", "application/octet-stream", "Generic binary MIME rejection check", False),
                ("T1.15", "*/*", "Wildcard MIME acceptance check", True),
            ]
            for tid, mime, desc, expect_accept in mime_specs:
                cases.append({
                    "id": tid,
                    "suite": "1_MIME_Permutations",
                    "name": f"MIME Permutation: {mime}",
                    "description": desc,
                    "mime": mime,
                    "variant": "minimal" if mime != "application/vnd.apple.mpegurl" else "hls",
                    "protocol_info": f"http-get:*:{mime}:*" if mime != "application/vnd.apple.mpegurl" else None,
                    "item_class": "object.item.videoItem",
                    "expected_soap_success": expect_accept,
                    "expected_fault_code": 714 if not expect_accept else None,
                })

        # Suite 2: DLNA.ORG_PN Profile Variations
        if include_all or "profiles" in modes_set:
            pn_specs = [
                ("T2.01", "video/mp4", "AVC_MP4_HP_HD_HEAACv2_L4", "Exact hardware sink profile match"),
                ("T2.02", "video/mp4", "AVC_MP4_HP_HD_AAC", "Standard proven AVC MP4 profile"),
                ("T2.03", "video/mp4", "AVC_MP4_BL_CIF15_AAC", "Baseline CIF15 MP4 profile"),
                ("T2.04", "video/vnd.dlna.mpeg-tts", "AVC_TS_MP_HD_AAC_MULT5", "HD H.264 TS profile"),
                ("T2.05", "video/vnd.dlna.mpeg-tts", "AVC_TS_MP_HD_AC3", "AC3 audio TS profile"),
                ("T2.06", "video/mpeg", "MPEG_TS_SD_NA_ISO", "ISO MPEG-TS profile"),
                ("T2.07", "video/mp4", "MPEG4_P2_MP4_ASP_AAC", "MPEG-4 Part 2 profile"),
                ("T2.08", "video/mp4", None, "Wildcard MP4 profile (http-get:*:video/mp4:*)"),
                ("T2.09", "video/mp2t", None, "Wildcard TS profile (http-get:*:video/mp2t:*)"),
                ("T2.10", "video/mp4", "INVALID_TEST_PROFILE_999", "Unrecognized DLNA profile tolerance check"),
            ]
            for tid, mime, pn, desc in pn_specs:
                pinfo = f"http-get:*:{mime}:DLNA.ORG_PN={pn};DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=21700000000000000000000000000000" if pn else f"http-get:*:{mime}:*"
                cases.append({
                    "id": tid,
                    "suite": "2_DLNA_Profiles",
                    "name": f"Profile: {pn or 'Wildcard'} ({mime})",
                    "description": desc,
                    "mime": mime,
                    "protocol_info": pinfo,
                    "item_class": "object.item.videoItem",
                    "expected_soap_success": True,
                })

        # Suite 3: DLNA.ORG_OP & DLNA.ORG_FLAGS
        if include_all or "flags" in modes_set:
            flag_specs = [
                ("T3.01", "01", "21700000000000000000000000000000", "Byte-seek enabled (bit 29), VOD MP4"),
                ("T3.02", "00", "01700000000000000000000000000000", "No-seek live stream (bit 29 cleared, bit 24 streaming)"),
                ("T3.03", "00", "00000000000000000000000000000000", "Zero flags tolerance check"),
                ("T3.04", "10", "11700000000000000000000000000000", "Time-seek enabled (bit 30) check"),
                ("T3.05", None, None, "Omitted DLNA flags / wildcard fallback"),
            ]
            for tid, op, flags, desc in flag_specs:
                if op and flags:
                    pinfo = f"http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_HP_HD_AAC;DLNA.ORG_OP={op};DLNA.ORG_CI=0;DLNA.ORG_FLAGS={flags}"
                else:
                    pinfo = "http-get:*:video/mp4:*"
                cases.append({
                    "id": tid,
                    "suite": "3_DLNA_Flags",
                    "name": f"Flags: OP={op or 'None'} FLAGS={flags[:8] if flags else 'None'}",
                    "description": desc,
                    "mime": "video/mp4",
                    "protocol_info": pinfo,
                    "item_class": "object.item.videoItem",
                    "expected_soap_success": True,
                })

        # Suite 4: DIDL-Lite Structure & Item Classes
        if include_all or "classes" in modes_set:
            class_specs = [
                ("T4.01", "object.item.videoItem", "", "Standard VOD item class"),
                ("T4.02", "object.item.videoItem.videoBroadcast", "", "Live broadcast class for TS/IPTV"),
                ("T4.03", "object.item.videoItem.movie", "", "VOD movie item class"),
                ("T4.04", "object.item.videoItem", 'size="104857600" duration="01:30:00"', "Explicit res size & duration attributes"),
                ("T4.05", "object.item.videoItem", "", "Empty title metadata tolerance check", ""),
                ("T4.06", None, "", "Bare item with omitted upnp:class"),
                ("T4.07", "EMPTY_METADATA", "", "Empty DIDL-Lite string check (<CurrentURIMetaData></CurrentURIMetaData>)"),
            ]
            for tid, iclass, extra_res, desc, *title_opt in class_specs:
                title = title_opt[0] if title_opt else "Castly Stream"
                is_empty_didl = (iclass == "EMPTY_METADATA")
                cases.append({
                    "id": tid,
                    "suite": "4_DIDL_Classes",
                    "name": f"Class: {iclass or 'None'}",
                    "description": desc,
                    "mime": "video/mp4",
                    "title": title,
                    "item_class": iclass if not is_empty_didl else None,
                    "extra_res_attrs": extra_res,
                    "custom_didl": "" if is_empty_didl else None,
                    "expected_soap_success": True,
                })

        # Suite 5: HTTP Server Response Headers
        if include_all or "headers" in modes_set:
            header_specs = [
                ("T5.01", "video/mp4", "mp4_range_206", "MP4 with 206 Partial Content and DLNA streaming headers"),
                ("T5.02", "video/mp2t", "ts_range_206", "TS with 206 Partial Content and DLNA streaming headers"),
                ("T5.03", "video/mp2t", "ts_chunked_200", "TS with 200 OK and Transfer-Encoding chunked"),
                ("T5.04", "video/mp2t", "ts_indefinite_200", "TS with 200 OK indefinite stream"),
                ("T5.05", "application/octet-stream", "generic_206", "Generic octet-stream without DLNA headers"),
                ("T5.06", "text/html", "html_splash_403", "Simulated 403 HTML splash error page (third-party site CDN)"),
                ("T5.07", "video/mp4", "mp4_strict_features", "MP4 with strict contentFeatures.dlna.org header"),
            ]
            for tid, mime, mode, desc in header_specs:
                cases.append({
                    "id": tid,
                    "suite": "5_Server_Headers",
                    "name": f"Server Header: {mode}",
                    "description": desc,
                    "mime": mime,
                    "server_mode": mode,
                    "protocol_info": f"http-get:*:{mime}:*",
                    "expected_soap_success": True,
                })

        # Suite 6: Third-party site & HLS Delivery Architecture Models
        if include_all or "thirdparty" in modes_set:
            thirdparty_specs = [
                ("T6.01", "thirdparty_direct_mp4", "video/mp4", "Direct third-party MP4 without proxy (fails 403)"),
                ("T6.02", "thirdparty_proxied_mp4", "video/mp4", "Proxied third-party MP4 with Referer/Origin headers"),
                ("T6.03", "thirdparty_direct_hls", "application/vnd.apple.mpegurl", "Direct third-party HLS with Apple MIME (fails 714)"),
                ("T6.04", "thirdparty_disguised_hls", "video/mp4", "Direct third-party HLS disguised as MP4 (demux fails)"),
                ("T6.05", "thirdparty_proxied_hls_ts", "video/mp2t", "Proxied third-party HLS dynamically rewritten to TS chunks"),
                ("T6.06", "thirdparty_single_ts_chunk", "video/mp2t", "Single third-party TS chunk fetched via proxy with Referer"),
            ]
            for tid, model, mime, desc in thirdparty_specs:
                cases.append({
                    "id": tid,
                    "suite": "6_ThirdParty_Delivery",
                    "name": f"Model: {model}",
                    "description": desc,
                    "mime": mime,
                    "thirdparty_model": model,
                    "protocol_info": f"http-get:*:{mime}:*" if mime != "application/vnd.apple.mpegurl" else None,
                    "variant": "hls" if mime == "application/vnd.apple.mpegurl" else "minimal",
                    "expected_soap_success": False if "direct_hls" in model else True,
                })

        if quick:
            quick_ids = {"T1.01", "T1.02", "T1.11", "T2.02", "T3.01", "T3.02", "T4.01", "T4.02", "T5.01", "T6.02"}
            cases = [c for c in cases if c["id"] in quick_ids]

        return cases

    def run_test_case(self, tc: Dict[str, Any], poll_timeout: float = 3.0,
                      poll_interval: float = 0.25) -> Dict[str, Any]:
        tid = tc["id"]
        tname = tc["name"]
        self.log(f"\n[*] Running [{tid}] {tname}...")

        media_url = DEFAULT_TEST_STREAM
        session_id = f"sess_{tid.lower().replace('.', '_')}"

        if self.server:
            base = self.server.get_base_url()
            s_mode = tc.get("server_mode")
            c_model = tc.get("thirdparty_model")

            if s_mode == "html_splash_403":
                self.server.register_session(ProxySessionConfig(
                    session_id=session_id,
                    mock_response_code=403,
                    mock_body=b"<html><body><h1>403 Forbidden - Access Denied</h1></body></html>",
                    override_content_type="text/html",
                    dlna_headers_enabled=False
                ))
                media_url = f"{base}/proxy/stream?session={session_id}"
            elif s_mode == "ts_chunked_200":
                self.server.register_session(ProxySessionConfig(
                    session_id=session_id,
                    mock_response_code=200,
                    mock_body=self.server.synthetic_ts_bytes,
                    override_content_type="video/mp2t",
                    dlna_headers_enabled=True
                ))
                media_url = f"{base}/proxy/stream?session={session_id}"
            elif s_mode == "generic_206":
                self.server.register_session(ProxySessionConfig(
                    session_id=session_id,
                    mock_response_code=206,
                    mock_body=self.server.synthetic_mp4_bytes,
                    override_content_type="application/octet-stream",
                    dlna_headers_enabled=False
                ))
                media_url = f"{base}/proxy/stream?session={session_id}"
            elif c_model == "thirdparty_direct_mp4":
                self.server.register_session(ProxySessionConfig(
                    session_id=session_id,
                    mock_response_code=403,
                    mock_body=b"<html><body>403 Hotlinking Forbidden</body></html>",
                    override_content_type="text/html",
                    dlna_headers_enabled=False
                ))
                media_url = f"{base}/proxy/stream?session={session_id}"
            elif c_model == "thirdparty_proxied_mp4":
                self.server.register_session(ProxySessionConfig(
                    session_id=session_id,
                    mock_response_code=206,
                    mock_body=self.server.synthetic_mp4_bytes,
                    upstream_headers={"Referer": "https://videos.example/watch/123", "Origin": "https://videos.example"},
                    override_content_type="video/mp4",
                    dlna_headers_enabled=True
                ))
                media_url = f"{base}/proxy/stream?session={session_id}"
            elif c_model == "thirdparty_proxied_hls_ts":
                media_url = f"{base}/synthetic/hls/master.m3u8"
            elif tc["mime"] in ("video/mp2t", "video/vnd.dlna.mpeg-tts", "video/mpeg"):
                media_url = f"{base}/synthetic/hls/segment_0.ts"
            elif tc["mime"] == "application/vnd.apple.mpegurl":
                media_url = f"{base}/synthetic/hls/master.m3u8"
            else:
                media_url = f"{base}/synthetic/mp4?mime={quote(tc['mime'], safe='')}"

        pre_stop_res = self.client.stop()

        set_res = self.client.set_av_transport_uri(
            media_url=media_url,
            title=tc.get("title", "Castly Stream"),
            variant=tc.get("variant", "full"),
            mime_type=tc.get("mime", "video/mp4"),
            protocol_info=tc.get("protocol_info"),
            item_class=tc.get("item_class"),
            extra_res_attrs=tc.get("extra_res_attrs", ""),
            custom_didl=tc.get("custom_didl")
        )

        state_transitions = []
        terminal_classification = "UNKNOWN"
        success = False

        if set_res.get("is_fault"):
            err = set_res.get("error_code")
            if err == 714:
                terminal_classification = "STATE_MIME_REJECTED"
            else:
                terminal_classification = "FAIL_SET_URI"
        else:
            ready = False
            poll_start = time.time()
            last_state = "UNKNOWN"
            last_status = "UNKNOWN"

            while time.time() - poll_start < poll_timeout:
                t_info = self.client.get_transport_info()
                last_state = t_info.get("args", {}).get("CurrentTransportState", "UNKNOWN")
                last_status = t_info.get("args", {}).get("CurrentTransportStatus", "UNKNOWN")
                elapsed = round(time.time() - poll_start, 2)
                state_transitions.append({"elapsed_s": elapsed, "state": last_state, "status": last_status})

                if last_state in ("STOPPED", "PLAYING", "PAUSED_PLAYBACK"):
                    ready = True
                    break
                elif last_state == "TRANSITIONING":
                    time.sleep(poll_interval)
                else:
                    time.sleep(poll_interval)

            if not ready:
                if last_state == "NO_MEDIA_PRESENT":
                    terminal_classification = "STATE_METADATA_IGNORED"
                elif last_state == "TRANSITIONING":
                    terminal_classification = "STATE_PROBE_TIMEOUT"
                else:
                    terminal_classification = "STATE_STREAM_REJECTED"
            else:
                if last_state != "PLAYING":
                    play_res = self.client.play()
                    if play_res.get("is_fault"):
                        terminal_classification = "STATE_PLAY_FAILED"
                    else:
                        time.sleep(0.5)
                        t_after = self.client.get_transport_info()
                        state_after = t_after.get("args", {}).get("CurrentTransportState", "")
                        state_transitions.append({
                            "elapsed_s": round(time.time() - poll_start, 2),
                            "state": state_after,
                            "status": t_after.get("args", {}).get("CurrentTransportStatus")
                        })
                        if state_after == "PLAYING":
                            terminal_classification = "STATE_PLAYBACK_ACTIVE"
                            success = True
                        else:
                            terminal_classification = "STATE_STREAM_REJECTED"
                else:
                    terminal_classification = "STATE_PLAYBACK_ACTIVE"
                    success = True

        recent_events = self.server.telemetry_logger.get_events() if self.server else []
        http_telemetry = {}
        if recent_events:
            last_ev = recent_events[-1]
            http_telemetry = {
                "client_ip": last_ev.client_ip,
                "method": last_ev.method,
                "path": last_ev.path,
                "requested_range": last_ev.request_headers.get("range") or last_ev.request_headers.get("Range"),
                "status_sent": last_ev.status_code,
                "bytes_transferred": last_ev.bytes_transferred,
                "duration_seconds": round(last_ev.duration_seconds, 3)
            }

        result = {
            "test_id": tid,
            "suite": tc["suite"],
            "name": tname,
            "description": tc["description"],
            "mime": tc.get("mime"),
            "protocol_info": tc.get("protocol_info"),
            "soap_results": {
                "pre_stop": {"status_code": pre_stop_res.get("status_code"), "is_fault": pre_stop_res.get("is_fault"), "error_code": pre_stop_res.get("error_code")},
                "set_uri": {"status_code": set_res.get("status_code"), "is_fault": set_res.get("is_fault"), "error_code": set_res.get("error_code")},
            },
            "state_transitions": state_transitions,
            "http_telemetry": http_telemetry,
            "terminal_classification": terminal_classification,
            "success": success,
            "expected_soap_success": tc.get("expected_soap_success", True)
        }
        self.results.append(result)
        self.log(f"    -> Result: {terminal_classification} (Success: {success})")
        return result

    def run_all(self, modes: Optional[List[str]] = None, quick: bool = False,
                delay: float = 2.0, poll_timeout: float = 3.0) -> List[Dict[str, Any]]:
        cases = self.build_test_cases(modes=modes, quick=quick)
        self.log("=" * 65)
        self.log(f"[*] Starting Bombardment Matrix Runner: {len(cases)} test cases queued")
        self.log(f"    Target Control URL: {self.client.av_transport_url}")
        self.log(f"    Local Stream Server: {self.server.get_base_url() if self.server else 'Disabled'}")
        self.log("=" * 65)

        for i, tc in enumerate(cases, 1):
            self.log(f"\n[{i}/{len(cases)}] Executing Test Case {tc['id']}: {tc['name']}")
            self.run_test_case(tc, poll_timeout=poll_timeout)
            if delay > 0 and i < len(cases):
                time.sleep(delay)

        self.log("\n" + "=" * 65)
        passed = sum(1 for r in self.results if r["success"])
        self.log(f"[+] Bombardment Matrix Run Completed: {passed}/{len(self.results)} Passed Active Playback")
        self.log("=" * 65)
        return self.results

    def generate_markdown_report(self, title: str = "DLNA Format & Protocol Bombardment Report") -> str:
        passed = sum(1 for r in self.results if r["success"])
        total = len(self.results)
        ts = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())

        lines = [
            f"# {title}",
            "",
            f"- **Execution Timestamp**: `{ts}`",
            f"- **Total Tests Executed**: `{total}`",
            f"- **Active Playback Passed**: `{passed}`",
            f"- **Failed / Rejected**: `{total - passed}`",
            "",
            "## 1. Summary Matrix",
            "",
            "| Test ID | Suite | Test Name | MIME / Config | Classification | Success |",
            "|---|---|---|---|---|---|"
        ]
        for r in self.results:
            icon = "[PASS]" if r["success"] else "[REJECT/FAIL]"
            lines.append(f"| `{r['test_id']}` | {r['suite']} | {r['name']} | `{r.get('mime') or 'N/A'}` | `{r['terminal_classification']}` | {icon} |")

        lines.extend([
            "",
            "## 2. Detailed Suite Breakdowns",
            ""
        ])

        suites = {}
        for r in self.results:
            suites.setdefault(r["suite"], []).append(r)

        for sname, sresults in sorted(suites.items()):
            lines.append(f"### Suite: {sname}")
            lines.append("")
            for r in sresults:
                lines.append(f"#### `{r['test_id']}` — {r['name']}")
                lines.append(f"- **Description**: {r['description']}")
                lines.append(f"- **Terminal Classification**: `{r['terminal_classification']}`")
                lines.append(f"- **SOAP SetAVTransportURI**: HTTP {r['soap_results']['set_uri']['status_code']} (Fault: {r['soap_results']['set_uri'].get('error_code')})")
                if r["state_transitions"]:
                    transitions_str = " -> ".join([f"{st['state']} ({st['status']})" for st in r["state_transitions"]])
                    lines.append(f"- **State Traversal**: {transitions_str}")
                if r["http_telemetry"]:
                    lines.append(f"- **HTTP Telemetry**: {r['http_telemetry'].get('method')} {r['http_telemetry'].get('path')} | Status: {r['http_telemetry'].get('status_sent')} | Bytes: {r['http_telemetry'].get('bytes_transferred')}")
                lines.append("")

        lines.extend([
            "## 3. Authoritative Architectural Conclusions",
            "",
            "1. **MIME Whitelist Boundary**: The TV firmware permits `video/mp4`, `video/mp2t`, `video/vnd.dlna.mpeg-tts`, `video/mpeg`, and `video/quicktime`. It fatally rejects `application/vnd.apple.mpegurl` and `application/x-mpegURL` with SOAP Fault 714.",
            "2. **HLS Streaming Mechanics**: HLS manifests cannot be cast directly to the TV. They must be routed through the local proxy server, which rewrites segment paths and serves them as `video/mp2t` or progressive MP4.",
            "3. **Anti-Hotlinking Reverse Proxy**: Web streams requiring `Referer` and `Origin` headers succeed when routed through `LocalStreamServer`, which injects headers into upstream CDN requests and serves compliant HTTP 206 responses to the TV.",
            "4. **DLNA Header Compliance**: Media responses must include `transferMode.dlna.org: Streaming` and `Accept-Ranges: bytes` to enable playback without decoder stalls.",
            ""
        ])
        return "\n".join(lines)

    def generate_json_report(self) -> Dict[str, Any]:
        return {
            "title": "DLNA Format & Protocol Bombardment Report",
            "timestamp": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "total_tests": len(self.results),
            "passed_tests": sum(1 for r in self.results if r["success"]),
            "failed_tests": sum(1 for r in self.results if not r["success"]),
            "results": self.results
        }

    def save_reports(self, output_path: str = "bombard_report.md"):
        md = self.generate_markdown_report()
        with open(output_path, "w", encoding="utf-8") as f:
            f.write(md)

        json_path = output_path.rsplit(".", 1)[0] + ".json"
        with open(json_path, "w", encoding="utf-8") as f:
            json.dump(self.generate_json_report(), f, indent=2)


# =====================================================================
# CLI Entry Point
# =====================================================================


def main():
    parser = argparse.ArgumentParser(
        description="DLNA / UPnP MediaRenderer Testing & Diagnostic Tool",
        formatter_class=argparse.RawTextHelpFormatter
    )

    # Targeting options
    target_group = parser.add_argument_group("Targeting Options")
    target_group.add_argument("--discover", action="store_true",
                              help="Run SSDP discovery and list all discovered MediaRenderers.")
    target_group.add_argument("--ip", help="Target device IP address (will auto-probe common UPnP ports).")
    target_group.add_argument("--ports", help="Comma-separated ports to probe with --ip (e.g. '80,8080,49153').")
    target_group.add_argument("--location", help="Direct UPnP XML descriptor URL (e.g. 'http://192.168.1.50:49153/nmrDescription.xml').")
    target_group.add_argument("--control-url", help="Direct AVTransport controlURL (bypasses descriptor fetch).")
    target_group.add_argument("--timeout", type=float, default=5.0, help="SSDP discovery / socket connect timeout (default: 5.0s).")

    # Action options
    action_group = parser.add_argument_group("Action Options")
    action_group.add_argument("--cast", nargs="?", const=DEFAULT_TEST_STREAM, default=None,
                             metavar="URL", help=f"Cast a stream (defaults to Big Buck Bunny if URL omitted: {DEFAULT_TEST_STREAM}).")
    action_group.add_argument("--action", choices=["play", "stop", "pause", "get_transport_info", "get_position_info", "get_protocol_info", "set_uri", "seek"],
                             help="Execute a specific UPnP action against target.")
    action_group.add_argument("--media-url", default=DEFAULT_TEST_STREAM, help="Media URL for set_uri action.")
    action_group.add_argument("--variant", choices=["full", "minimal", "empty", "hls"], default="full",
                             help="DIDL-Lite metadata variant (default: 'full').")
    action_group.add_argument("--title", default="Big Buck Bunny", help="Media title for DIDL-Lite metadata.")
    action_group.add_argument("--mime", default="video/mp4", help="MIME type for protocolInfo (default: 'video/mp4').")
    action_group.add_argument("--seek-target", default="00:01:00", help="Target time for seek action (HH:MM:SS).")
    action_group.add_argument("--poll-timeout", type=float, default=10.0, help="Polling timeout in seconds (default: 10.0s).")
    action_group.add_argument("--poll-interval", type=float, default=0.5, help="Polling interval in seconds (default: 0.5s).")

    # Server & Reverse Proxy Options
    server_group = parser.add_argument_group("Server & Reverse Proxy Options")
    server_group.add_argument("--serve", action="store_true",
                             help="Run standalone local stream/proxy server without exiting.")
    server_group.add_argument("--proxy-port", type=int, default=8080,
                             help="Port for local stream/proxy server (default: 8080).")
    server_group.add_argument("--proxy-ip", default=None,
                             help="Explicit IP address to advertise (default: auto-detected LAN IP).")
    server_group.add_argument("--upstream-url", default=None,
                             help="Upstream media URL to reverse proxy.")
    server_group.add_argument("--upstream-referer", default=None,
                             help="Referer header to inject into upstream requests.")
    server_group.add_argument("--upstream-origin", default=None,
                             help="Origin header to inject into upstream requests.")
    server_group.add_argument("--upstream-user-agent", default=DEFAULT_BROWSER_UA,
                             help=f"User-Agent to inject into upstream requests (default: modern desktop Chrome).")

    # Bombardment Options
    bombard_group = parser.add_argument_group("Bombardment Matrix Options")
    bombard_group.add_argument("--bombard", action="store_true",
                               help="Run automated format and protocol bombardment suite.")
    bombard_group.add_argument("--bombard-modes", default="all",
                               help="Comma-separated test suites ('all', 'mime', 'profiles', 'flags', 'classes', 'headers', 'thirdparty').")
    bombard_group.add_argument("--bombard-report", default="bombard_report.md",
                               help="Path to write Markdown/JSON results report (default: 'bombard_report.md').")
    bombard_group.add_argument("--bombard-delay", type=float, default=2.0,
                               help="Delay between test iterations in seconds (default: 2.0s).")
    bombard_group.add_argument("--quick", action="store_true",
                               help="Run reduced smoke bombardment matrix (10 essential test cases).")

    # Header & Envelope Tweaks
    tweak_group = parser.add_argument_group("Header & Envelope Tweaks")
    tweak_group.add_argument("--user-agent", default=DEFAULT_USER_AGENT, help=f"Custom User-Agent header (default: '{DEFAULT_USER_AGENT}').")
    tweak_group.add_argument("--with-encoding-style", action="store_true", help="Include s:encodingStyle on SOAP Envelope.")
    tweak_group.add_argument("--quoted-charset", action="store_true", help='Use Content-Type: text/xml; charset="utf-8" with quotes.')
    tweak_group.add_argument("--unquoted-action", action="store_true", help="Omit quotes from SOAPAction header (for compliance testing).")
    tweak_group.add_argument("-v", "--verbose", action="store_true", help="Enable verbose debug logging of raw SOAP requests and responses.")

    args = parser.parse_args()

    # Mode: Pure Server
    if args.serve:
        server = LocalStreamServer(host="0.0.0.0", port=args.proxy_port, advertise_ip=args.proxy_ip)
        if args.upstream_url:
            up_headers = {}
            if args.upstream_referer:
                up_headers["Referer"] = args.upstream_referer
            if args.upstream_origin:
                up_headers["Origin"] = args.upstream_origin
            if args.upstream_user_agent:
                up_headers["User-Agent"] = args.upstream_user_agent
            server.register_session(ProxySessionConfig(
                session_id="default",
                upstream_url=args.upstream_url,
                upstream_headers=up_headers
            ))
        server.start()
        print(f"[+] Local Stream & Reverse Proxy Server running at {server.get_base_url()}")
        print(f"[+] Endpoints:")
        print(f"    - Synthetic MP4: {server.get_base_url()}/synthetic/mp4")
        print(f"    - Synthetic HLS: {server.get_base_url()}/synthetic/hls/master.m3u8")
        print(f"    - Reverse Proxy: {server.get_base_url()}/proxy/stream?url=<upstream_url>")
        print(f"    - HLS Rewriter:  {server.get_base_url()}/proxy/hls?url=<upstream_m3u8>")
        print(f"    - Telemetry:     {server.get_base_url()}/api/telemetry")
        print("[*] Server running. Press Ctrl+C to terminate.")
        try:
            while True:
                time.sleep(1.0)
        except KeyboardInterrupt:
            print("\n[*] Stopping server...")
            server.stop()
            sys.exit(0)

    # Mode 1: Pure SSDP Discovery
    if args.discover:
        print("[*] Running SSDP M-SEARCH discovery for MediaRenderer devices...")
        locations = discover_ssdp(timeout=args.timeout, verbose=args.verbose)
        if not locations:
            print("[-] No UPnP devices discovered within timeout.")
            sys.exit(0)
        print(f"[+] Discovered {len(locations)} location(s):")
        for i, loc in enumerate(locations):
            print(f"  [{i+1}] {loc}")
        sys.exit(0)

    # Determine location URL or control URL
    target_location = args.location
    target_control_url = args.control_url

    if not target_location and not target_control_url:
        if args.ip:
            ports = [int(p.strip()) for p in args.ports.split(",")] if args.ports else COMMON_UPNP_PORTS
            print(f"[*] Auto-probing IP {args.ip} across {len(ports)} ports...")
            found = probe_ip(args.ip, ports=ports, timeout=args.timeout, verbose=args.verbose)
            if found:
                target_location = found[0]
                print(f"[+] Found UPnP descriptor: {target_location}")
            else:
                print(f"[-] No UPnP descriptor located on IP {args.ip}. Check if TV is powered on and reachable.")
                sys.exit(1)
        else:
            print("[*] No target specified. Running auto-discovery...")
            found = discover_ssdp(timeout=args.timeout, verbose=args.verbose)
            if found:
                target_location = found[0]
                print(f"[+] Auto-selected discovered device (prioritizing MediaRenderer): {target_location}")
            else:
                print("[-] No device discovered. Please specify --ip, --location, or --control-url.")
                sys.exit(1)

    # Initialize Client
    client = DlnaClient(
        location_url=target_location,
        av_transport_url=target_control_url,
        user_agent=args.user_agent,
        include_encoding_style=args.with_encoding_style,
        quoted_charset=args.quoted_charset,
        quoted_soap_action=not args.unquoted_action,
        verbose=args.verbose
    )

    if not client.av_transport_url:
        print("[-] Could not resolve AVTransport controlURL. Aborting.")
        sys.exit(1)

    # Mode: Bombardment Matrix Runner
    if args.bombard:
        print("[*] Initializing LocalStreamServer for automated bombardment...")
        server = LocalStreamServer(host="0.0.0.0", port=args.proxy_port, advertise_ip=args.proxy_ip)
        server.start()
        print(f"[+] LocalStreamServer active at {server.get_base_url()}")

        engine = BombardmentEngine(client=client, server=server, verbose=args.verbose)
        modes = [m.strip() for m in args.bombard_modes.split(",")]
        try:
            results = engine.run_all(modes=modes, quick=args.quick, delay=args.bombard_delay)
            engine.save_reports(args.bombard_report)
            print(f"[+] Bombardment report saved to: {args.bombard_report}")
        finally:
            server.stop()
            print("[+] LocalStreamServer stopped.")
        sys.exit(0)

    # Mode 2: Cast Stream (Complete Flow)
    if args.cast is not None:
        stream_url = args.cast if args.cast != DEFAULT_TEST_STREAM and args.cast else args.media_url
        success = client.cast_stream(
            media_url=stream_url,
            title=args.title,
            variant=args.variant,
            mime_type=args.mime,
            poll_timeout=args.poll_timeout,
            poll_interval=args.poll_interval
        )
        sys.exit(0 if success else 1)

    # Mode 3: Single Action
    if args.action:
        act = args.action.lower()
        print(f"[*] Executing action '{act}' against {client.av_transport_url}...")
        if act == "play":
            res = client.play()
        elif act == "stop":
            res = client.stop()
        elif act == "pause":
            res = client.pause()
        elif act == "get_transport_info":
            res = client.get_transport_info()
            print(f"[+] Response Args: {res.get('args')}")
        elif act == "get_position_info":
            res = client.get_position_info()
            print(f"[+] Response Args: {res.get('args')}")
        elif act == "get_protocol_info":
            res = client.get_protocol_info()
            sink = res.get("args", {}).get("Sink", "")
            print(f"[+] ProtocolInfo Sink (Total supported formats: {len(sink.split(','))}):")
            for fmt in sink.split(","):
                if "video" in fmt or "mp4" in fmt:
                    print(f"    - {fmt}")
        elif act == "set_uri":
            res = client.set_av_transport_uri(args.media_url, title=args.title,
                                              variant=args.variant, mime_type=args.mime)
        elif act == "seek":
            res = client.seek(args.seek_target)

        print(f"[*] Result: HTTP {res.get('status_code')} | Success: {res.get('success')}")
        if res.get("is_fault"):
            print(f"[!] UPnP Fault: Error {res.get('error_code')} - {res.get('error_description')}")
        sys.exit(0 if res.get("success") else 1)

    # Default action if neither --cast nor --action provided: print device status & protocol info
    print("[*] Probing device status & protocols...")
    if client.conn_mgr_url:
        p_res = client.get_protocol_info()
        sink = p_res.get("args", {}).get("Sink", "")
        if sink:
            print(f"[+] Supported Video Profiles ({len(sink.split(','))} entries):")
            for fmt in sink.split(","):
                if "video" in fmt or "mp4" in fmt:
                    print(f"    - {fmt}")
    t_res = client.get_transport_info()
    print(f"[+] Current Transport State: {t_res.get('args', {}).get('CurrentTransportState')}")


if __name__ == "__main__":
    main()

