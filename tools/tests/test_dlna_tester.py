#!/usr/bin/env python3
r"""
Unit Tests for DLNA / UPnP MediaRenderer Testing & Diagnostic Tool
Author: Teamwork Preview Worker M1
Project: Castly (e:\Proyectos\Webcast proyecto)
"""

import sys
import os
import time
import unittest
import xml.etree.ElementTree as ET
from unittest.mock import patch, MagicMock
import io
import json
import threading
import urllib.request
import urllib.error
from urllib.parse import quote, urlparse
import socket
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler

# Add parent directory of tests (tools/) to sys.path so we can import dlna_tester
TOOLS_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if TOOLS_DIR not in sys.path:
    sys.path.insert(0, TOOLS_DIR)

import dlna_tester


class TestXmlEscaping(unittest.TestCase):
    """Verifies XML entity escaping and double-escaping rules."""

    def test_escape_xml_entities(self):
        raw = 'Tom & Jerry <The "Movie"> \'2026\''
        escaped = dlna_tester.escape_xml(raw)
        self.assertEqual(escaped, 'Tom &amp; Jerry &lt;The &quot;Movie&quot;&gt; &apos;2026&apos;')

    def test_escape_xml_with_url_parameters(self):
        url = "http://192.168.1.10:8080/proxy?url=http%3A%2F%2Fcdn.com%2Fv.mp4&token=abc&user=123"
        escaped = dlna_tester.escape_xml(url)
        self.assertIn("&amp;token=abc", escaped)
        self.assertIn("&amp;user=123", escaped)
        self.assertNotIn("&token=abc", escaped)

    def test_escape_xml_empty_and_none(self):
        self.assertEqual(dlna_tester.escape_xml(""), "")
        self.assertEqual(dlna_tester.escape_xml(None), "")


class TestDidlLiteGeneration(unittest.TestCase):
    """Verifies DIDL-Lite XML generation across all variants."""

    def test_variant_full(self):
        media_url = "http://192.168.1.10:8080/video.mp4"
        title = "Test Video"
        didl = dlna_tester.generate_didl_lite("full", media_url, title=title)

        # Namespaces
        self.assertIn(f'xmlns="{dlna_tester.DIDL_LITE_NS}"', didl)
        self.assertIn(f'xmlns:dc="{dlna_tester.DC_NS}"', didl)
        self.assertIn(f'xmlns:upnp="{dlna_tester.UPNP_NS}"', didl)

        # Structure
        self.assertIn('<item id="0" parentID="-1" restricted="1">', didl)
        self.assertIn('<dc:title>Test Video</dc:title>', didl)
        self.assertIn('<upnp:class>object.item.videoItem</upnp:class>', didl)

        # DLNA Flags with bit 29 enabled (2170...) and AVC_MP4_HP_HD_AAC profile
        expected_protocol_info = "http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_HP_HD_AAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=21700000000000000000000000000000"
        self.assertIn(f'protocolInfo="{expected_protocol_info}"', didl)
        self.assertIn(f'>{media_url}</res>', didl)

        # Parse with XML parser to confirm well-formed XML
        root = ET.fromstring(didl)
        self.assertEqual(root.tag.split("}")[-1], "DIDL-Lite")

    def test_variant_minimal(self):
        media_url = "http://192.168.1.10:8080/video.mp4"
        title = "Minimal Video"
        didl = dlna_tester.generate_didl_lite("minimal", media_url, title=title)

        self.assertIn('<dc:title>Minimal Video</dc:title>', didl)
        self.assertIn('protocolInfo="http-get:*:video/mp4:*"', didl)
        root = ET.fromstring(didl)
        self.assertEqual(root.tag.split("}")[-1], "DIDL-Lite")

    def test_variant_empty(self):
        didl = dlna_tester.generate_didl_lite("empty", "http://example.com/stream.mp4")
        self.assertEqual(didl, "")

    def test_variant_hls(self):
        media_url = "http://192.168.1.10:8080/live/master.m3u8"
        title = "HLS Live Stream"
        didl = dlna_tester.generate_didl_lite("hls", media_url, title=title)

        self.assertIn('<dc:title>HLS Live Stream</dc:title>', didl)
        self.assertIn('protocolInfo="http-get:*:application/vnd.apple.mpegurl:*"', didl)
        root = ET.fromstring(didl)
        self.assertEqual(root.tag.split("}")[-1], "DIDL-Lite")

    def test_variant_invalid(self):
        with self.assertRaises(ValueError):
            dlna_tester.generate_didl_lite("nonexistent_variant", "http://example.com")

    def test_double_escaping_flow(self):
        """
        Simulates embedding DIDL-Lite into CurrentURIMetaData within a SOAP envelope.
        Verifies that outer XML parser extracts the DIDL-Lite string intact,
        and inner XML parser extracts the original title and URL.
        """
        raw_title = "Action & Adventure: <Season 1>"
        raw_url = "http://192.168.1.10:8080/stream?id=123&quality=high"

        didl = dlna_tester.generate_didl_lite("full", raw_url, title=raw_title)
        escaped_metadata = dlna_tester.escape_xml(didl)

        # Build SOAP envelope
        envelope = dlna_tester.build_soap_envelope(
            action_name="SetAVTransportURI",
            service_ns=dlna_tester.AV_TRANSPORT_NS,
            action_args={
                "InstanceID": "0",
                "CurrentURI": dlna_tester.escape_xml(raw_url),
                "CurrentURIMetaData": escaped_metadata
            }
        )

        # Step 1: Parse outer SOAP Envelope
        outer_root = ET.fromstring(envelope)
        extracted_metadata = None
        for elem in outer_root.iter():
            if elem.tag.split("}")[-1] == "CurrentURIMetaData":
                extracted_metadata = elem.text
                break

        self.assertIsNotNone(extracted_metadata)
        self.assertEqual(extracted_metadata, didl)

        # Step 2: Parse inner DIDL-Lite XML
        inner_root = ET.fromstring(extracted_metadata)
        title_elem = inner_root.find(".//{http://purl.org/dc/elements/1.1/}title")
        res_elem = inner_root.find(".//{urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/}res")

        self.assertIsNotNone(title_elem)
        self.assertIsNotNone(res_elem)
        self.assertEqual(title_elem.text, raw_title)
        self.assertEqual(res_elem.text, raw_url)


class TestSoapEnvelopeBuilding(unittest.TestCase):
    """Verifies SOAP 1.1 envelope formatting, namespaces, and arguments."""

    def test_default_envelope_clean_no_encoding_style(self):
        envelope = dlna_tester.build_soap_envelope(
            action_name="Play",
            service_ns=dlna_tester.AV_TRANSPORT_NS,
            action_args={"InstanceID": "0", "Speed": "1"},
            include_encoding_style=False
        )

        self.assertNotIn("s:encodingStyle", envelope)
        self.assertIn(f'xmlns:s="{dlna_tester.SOAP_ENV_NS}"', envelope)
        self.assertIn(f'<u:Play xmlns:u="{dlna_tester.AV_TRANSPORT_NS}">', envelope)
        self.assertIn("<InstanceID>0</InstanceID>", envelope)
        self.assertIn("<Speed>1</Speed>", envelope)
        # Verify arguments are NOT qualified with u: (avoids Error 402)
        self.assertNotIn("<u:InstanceID>", envelope)
        self.assertNotIn("<u:Speed>", envelope)

        # Must parse cleanly
        root = ET.fromstring(envelope)
        self.assertEqual(root.tag, f"{{{dlna_tester.SOAP_ENV_NS}}}Envelope")

    def test_envelope_with_encoding_style(self):
        envelope = dlna_tester.build_soap_envelope(
            action_name="Stop",
            service_ns=dlna_tester.AV_TRANSPORT_NS,
            action_args={"InstanceID": "0"},
            include_encoding_style=True
        )
        self.assertIn(f's:encodingStyle="{dlna_tester.SOAP_ENC_NS}"', envelope)
        root = ET.fromstring(envelope)
        self.assertEqual(root.tag, f"{{{dlna_tester.SOAP_ENV_NS}}}Envelope")


class TestHeaderConstruction(unittest.TestCase):
    """Verifies HTTP headers for UPnP compliance and older TV compatibility."""

    def test_default_headers(self):
        headers = dlna_tester.build_headers(
            service_ns=dlna_tester.AV_TRANSPORT_NS,
            action_name="SetAVTransportURI",
            content_length=1234
        )

        # Unquoted charset by default (avoids RomPager/NetTV crashes)
        self.assertEqual(headers["Content-Type"], "text/xml; charset=utf-8")
        # Quoted SOAPAction by default (mandatory for UPnP 1.0)
        self.assertEqual(headers["SOAPAction"], f'"{dlna_tester.AV_TRANSPORT_NS}#SetAVTransportURI"')
        self.assertEqual(headers["Content-Length"], "1234")
        self.assertEqual(headers["User-Agent"], dlna_tester.DEFAULT_USER_AGENT)
        self.assertEqual(headers["Connection"], "close")

    def test_quoted_charset_header(self):
        headers = dlna_tester.build_headers(
            service_ns=dlna_tester.AV_TRANSPORT_NS,
            action_name="Play",
            content_length=500,
            quoted_charset=True
        )
        self.assertEqual(headers["Content-Type"], 'text/xml; charset="utf-8"')

    def test_unquoted_soap_action(self):
        headers = dlna_tester.build_headers(
            service_ns=dlna_tester.AV_TRANSPORT_NS,
            action_name="Play",
            content_length=500,
            quoted_soap_action=False
        )
        self.assertEqual(headers["SOAPAction"], f'{dlna_tester.AV_TRANSPORT_NS}#Play')

    def test_custom_user_agent(self):
        headers = dlna_tester.build_headers(
            service_ns=dlna_tester.AV_TRANSPORT_NS,
            action_name="Stop",
            content_length=200,
            user_agent="VLC/3.0.0 LibVLC/3.0.0"
        )
        self.assertEqual(headers["User-Agent"], "VLC/3.0.0 LibVLC/3.0.0")


class TestDeviceXmlParsingAndUrlResolution(unittest.TestCase):
    """Verifies parsing of UPnP descriptor XML and URL resolution."""

    def test_resolve_url_relative_and_absolute(self):
        base = "http://192.168.1.50:49153/nmrDescription.xml"
        self.assertEqual(
            dlna_tester.resolve_url(base, "/upnp/control/AVTransport1"),
            "http://192.168.1.50:49153/upnp/control/AVTransport1"
        )
        self.assertEqual(
            dlna_tester.resolve_url(base, "http://otherhost:8080/control"),
            "http://otherhost:8080/control"
        )

    def test_resolve_url_relative_without_leading_slash(self):
        base = "http://192.168.1.50:52235/dmr/desc.xml"
        self.assertEqual(
            dlna_tester.resolve_url(base, "control/AVTransport"),
            "http://192.168.1.50:52235/dmr/control/AVTransport"
        )

    def test_resolve_url_port_80(self):
        # Implicit port 80 (omitted from URL)
        base1 = "http://192.168.1.50/description.xml"
        self.assertEqual(
            dlna_tester.resolve_url(base1, "/AVTransport/control"),
            "http://192.168.1.50/AVTransport/control"
        )
        # Explicit port 80
        base2 = "http://192.168.1.50:80/description.xml"
        self.assertEqual(
            dlna_tester.resolve_url(base2, "/AVTransport/control"),
            "http://192.168.1.50:80/AVTransport/control"
        )

    def test_parse_device_description_with_url_base(self):
        xml_data = """<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <URLBase>http://192.168.1.50:49153/</URLBase>
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
    <friendlyName>Philips Living Room TV</friendlyName>
    <manufacturer>Philips</manufacturer>
    <modelName>42PFL7606H</modelName>
    <serviceList>
      <service>
        <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
        <controlURL>upnp/control/AVTransport1</controlURL>
        <eventSubURL>upnp/event/AVTransport1</eventSubURL>
        <SCPDURL>upnp/scpd/AVTransport.xml</SCPDURL>
      </service>
      <service>
        <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
        <controlURL>/upnp/control/ConnectionManager1</controlURL>
        <eventSubURL>/upnp/event/ConnectionManager1</eventSubURL>
        <SCPDURL>/upnp/scpd/ConnectionManager.xml</SCPDURL>
      </service>
    </serviceList>
  </device>
</root>"""
        parsed = dlna_tester.parse_device_description(xml_data, "http://192.168.1.50:49153/nmrDescription.xml")

        self.assertEqual(parsed["friendly_name"], "Philips Living Room TV")
        self.assertEqual(parsed["manufacturer"], "Philips")
        self.assertEqual(parsed["model_name"], "42PFL7606H")
        self.assertEqual(parsed["av_transport_control_url"], "http://192.168.1.50:49153/upnp/control/AVTransport1")
        self.assertEqual(parsed["connection_manager_control_url"], "http://192.168.1.50:49153/upnp/control/ConnectionManager1")

    def test_parse_device_description_without_url_base(self):
        xml_data = """<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <device>
    <friendlyName>Saphi Smart TV</friendlyName>
    <manufacturer>Philips TP Vision</manufacturer>
    <modelName>50PUS6703</modelName>
    <serviceList>
      <service>
        <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
        <controlURL>/AVTransport/control</controlURL>
      </service>
    </serviceList>
  </device>
</root>"""
        location = "http://192.168.1.100:8080/desc.xml"
        parsed = dlna_tester.parse_device_description(xml_data, location)

        self.assertEqual(parsed["friendly_name"], "Saphi Smart TV")
        self.assertEqual(parsed["manufacturer"], "Philips TP Vision")
        self.assertEqual(parsed["model_name"], "50PUS6703")
        self.assertEqual(parsed["av_transport_control_url"], "http://192.168.1.100:8080/AVTransport/control")


class TestSoapResponseParsing(unittest.TestCase):
    """Verifies parsing of successful responses and UPnP SOAP Faults."""

    def test_parse_transport_info_stopped(self):
        xml_data = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <CurrentTransportState>STOPPED</CurrentTransportState>
      <CurrentTransportStatus>OK</CurrentTransportStatus>
      <CurrentSpeed>1</CurrentSpeed>
    </u:GetTransportInfoResponse>
  </s:Body>
</s:Envelope>"""
        res = dlna_tester.parse_transport_info(xml_data)
        self.assertTrue(res["success"])
        self.assertFalse(res["is_fault"])
        self.assertEqual(res["state"], "STOPPED")
        self.assertEqual(res["status"], "OK")
        self.assertEqual(res["speed"], "1")

    def test_parse_transport_info_transitioning(self):
        xml_data = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <CurrentTransportState>TRANSITIONING</CurrentTransportState>
      <CurrentTransportStatus>OK</CurrentTransportStatus>
      <CurrentSpeed>1</CurrentSpeed>
    </u:GetTransportInfoResponse>
  </s:Body>
</s:Envelope>"""
        res = dlna_tester.parse_transport_info(xml_data)
        self.assertEqual(res["state"], "TRANSITIONING")

    def test_parse_transport_info_playing(self):
        xml_data = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <CurrentTransportState>PLAYING</CurrentTransportState>
      <CurrentTransportStatus>OK</CurrentTransportStatus>
      <CurrentSpeed>1</CurrentSpeed>
    </u:GetTransportInfoResponse>
  </s:Body>
</s:Envelope>"""
        res = dlna_tester.parse_transport_info(xml_data)
        self.assertEqual(res["state"], "PLAYING")

    def test_parse_soap_fault_error_701(self):
        xml_fault = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>UPnPError</faultstring>
      <detail>
        <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
          <errorCode>701</errorCode>
          <errorDescription>Transition not available</errorDescription>
        </UPnPError>
      </detail>
    </s:Fault>
  </s:Body>
</s:Envelope>"""
        parsed = dlna_tester.parse_soap_response(xml_fault)
        self.assertFalse(parsed["success"])
        self.assertTrue(parsed["is_fault"])
        self.assertEqual(parsed["error_code"], 701)
        self.assertEqual(parsed["error_description"], "Transition not available")

    def test_parse_soap_fault_error_705(self):
        xml_fault = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>UPnPError</faultstring>
      <detail>
        <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
          <errorCode>705</errorCode>
          <errorDescription>Transport is locked</errorDescription>
        </UPnPError>
      </detail>
    </s:Fault>
  </s:Body>
</s:Envelope>"""
        parsed = dlna_tester.parse_soap_response(xml_fault)
        self.assertEqual(parsed["error_code"], 705)
        self.assertEqual(parsed["error_description"], "Transport is locked")

    def test_parse_position_info(self):
        xml_data = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:GetPositionInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <Track>1</Track>
      <TrackDuration>01:30:15</TrackDuration>
      <TrackURI>http://192.168.1.10/video.mp4</TrackURI>
      <RelTime>00:05:42</RelTime>
    </u:GetPositionInfoResponse>
  </s:Body>
</s:Envelope>"""
        parsed = dlna_tester.parse_soap_response(xml_data)
        self.assertTrue(parsed["success"])
        self.assertEqual(parsed["args"]["TrackDuration"], "01:30:15")
        self.assertEqual(parsed["args"]["RelTime"], "00:05:42")

    def test_parse_protocol_info(self):
        xml_data = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:GetProtocolInfoResponse xmlns:u="urn:schemas-upnp-org:service:ConnectionManager:1">
      <Source>http-get:*:video/mp4:*</Source>
      <Sink>http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_HP_HD_AAC,http-get:*:audio/mpeg:*</Sink>
    </u:GetProtocolInfoResponse>
  </s:Body>
</s:Envelope>"""
        parsed = dlna_tester.parse_soap_response(xml_data)
        self.assertTrue(parsed["success"])
        self.assertIn("DLNA.ORG_PN=AVC_MP4_HP_HD_AAC", parsed["args"]["Sink"])


def _mock_http_response(status=200, body=b"", headers=None):
    resp = MagicMock()
    resp.status = status
    resp.headers = headers or {}
    resp.read.return_value = body
    resp.__enter__.return_value = resp
    resp.__exit__.return_value = None
    return resp


class TestDlnaClientWorkflows(unittest.TestCase):
    """Verifies high-level casting workflows and error handling logic."""

    @patch("urllib.request.urlopen")
    def test_cast_stream_success_flow(self, mock_urlopen):
        # Sequence of HTTP responses:
        # 1. Stop -> 200 OK
        # 2. SetAVTransportURI -> 200 OK
        # 3. GetTransportInfo -> TRANSITIONING
        # 4. GetTransportInfo -> STOPPED (ready)
        # 5. Play -> 200 OK
        # 6. GetTransportInfo (verification) -> PLAYING
        # 7. GetPositionInfo (verification) -> 200 OK

        stop_resp = _mock_http_response(
            status=200,
            body=b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:StopResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"/></s:Body></s:Envelope>'
        )
        set_uri_resp = _mock_http_response(
            status=200,
            body=b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:SetAVTransportURIResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"/></s:Body></s:Envelope>'
        )
        poll_1_resp = _mock_http_response(
            status=200,
            body=b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><CurrentTransportState>TRANSITIONING</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus></u:GetTransportInfoResponse></s:Body></s:Envelope>'
        )
        poll_2_resp = _mock_http_response(
            status=200,
            body=b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><CurrentTransportState>STOPPED</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus></u:GetTransportInfoResponse></s:Body></s:Envelope>'
        )
        play_resp = _mock_http_response(
            status=200,
            body=b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:PlayResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"/></s:Body></s:Envelope>'
        )
        verify_t_resp = _mock_http_response(
            status=200,
            body=b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><CurrentTransportState>PLAYING</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus></u:GetTransportInfoResponse></s:Body></s:Envelope>'
        )
        verify_p_resp = _mock_http_response(
            status=200,
            body=b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:GetPositionInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><RelTime>00:00:05</RelTime><TrackDuration>01:00:00</TrackDuration></u:GetPositionInfoResponse></s:Body></s:Envelope>'
        )

        mock_urlopen.side_effect = [
            stop_resp,
            set_uri_resp,
            poll_1_resp,
            poll_2_resp,
            play_resp,
            verify_t_resp,
            verify_p_resp
        ]

        client = dlna_tester.DlnaClient(av_transport_url="http://192.168.1.50:49153/control")
        success = client.cast_stream(
            media_url="http://example.com/video.mp4",
            poll_timeout=5.0,
            poll_interval=0.01
        )
        self.assertTrue(success)

        requests = [c.args[0] for c in mock_urlopen.call_args_list]
        actions = [r.get_header("Soapaction").strip('"').split("#")[1] for r in requests]
        self.assertEqual(actions, ["Stop", "SetAVTransportURI", "GetTransportInfo", "GetTransportInfo",
                                   "Play", "GetTransportInfo", "GetPositionInfo"])
        self.assertIn(b"http://example.com/video.mp4", requests[1].data)

    @patch("time.sleep")
    @patch("urllib.request.urlopen")
    def test_pre_stop_error_701_handled_benignly(self, mock_urlopen, _sleep):
        # If TV returns HTTP 500 with Error 701 on Stop, it is considered benign and continues
        error_701_xml = b"""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body><s:Fault><detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>701</errorCode><errorDescription>Transition not available</errorDescription></UPnPError></detail></s:Fault></s:Body>
</s:Envelope>"""
        http_err = dlna_tester.urllib.error.HTTPError(
            url="http://tv/control", code=500, msg="Internal Server Error",
            hdrs={}, fp=io.BytesIO(error_701_xml)
        )

        def ok(body):
            return _mock_http_response(body=(
                '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>'
                f'{body}</s:Body></s:Envelope>').encode())

        stopped = "<r><CurrentTransportState>STOPPED</CurrentTransportState></r>"
        # Stop (701), SetAVTransportURI, sondeo, Play, verificación (estado y posición)
        mock_urlopen.side_effect = [http_err, ok("<r/>"), ok(stopped), ok("<r/>"), ok(stopped), ok("<r/>")]

        client = dlna_tester.DlnaClient(av_transport_url="http://tv/control")
        self.assertTrue(client.cast_stream("http://test.com/stream.mp4"))
        second = mock_urlopen.call_args_list[1].args[0]
        self.assertIn("SetAVTransportURI", second.get_header("Soapaction"))

    @patch("time.sleep")
    @patch("urllib.request.urlopen")
    def test_play_retry_on_error_701(self, mock_urlopen, mock_sleep):
        # 1. Stop -> 200 OK
        # 2. SetAVTransportURI -> 200 OK
        # 3. GetTransportInfo -> STOPPED
        # 4. Play -> Error 701 (TV still transitioning internally)
        # 5. Play Retry -> 200 OK
        # 6. Verification GetTransportInfo -> PLAYING
        # 7. Verification GetPositionInfo -> 200 OK

        stop_resp = _mock_http_response(
            status=200,
            body=b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:StopResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"/></s:Body></s:Envelope>'
        )
        set_uri_resp = _mock_http_response(
            status=200,
            body=b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:SetAVTransportURIResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"/></s:Body></s:Envelope>'
        )
        poll_resp = _mock_http_response(
            status=200,
            body=b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><CurrentTransportState>STOPPED</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus></u:GetTransportInfoResponse></s:Body></s:Envelope>'
        )

        error_701_xml = b"""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body><s:Fault><detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>701</errorCode><errorDescription>Transition not available</errorDescription></UPnPError></detail></s:Fault></s:Body>
</s:Envelope>"""
        play_err = dlna_tester.urllib.error.HTTPError(
            url="http://tv/control", code=500, msg="Internal Server Error",
            hdrs={}, fp=io.BytesIO(error_701_xml)
        )

        play_retry_resp = _mock_http_response(
            status=200,
            body=b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:PlayResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"/></s:Body></s:Envelope>'
        )
        verify_t_resp = _mock_http_response(
            status=200,
            body=b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><CurrentTransportState>PLAYING</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus></u:GetTransportInfoResponse></s:Body></s:Envelope>'
        )
        verify_p_resp = _mock_http_response(
            status=200,
            body=b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:GetPositionInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><RelTime>00:00:01</RelTime><TrackDuration>01:00:00</TrackDuration></u:GetPositionInfoResponse></s:Body></s:Envelope>'
        )

        mock_urlopen.side_effect = [
            stop_resp,
            set_uri_resp,
            poll_resp,
            play_err,
            play_retry_resp,
            verify_t_resp,
            verify_p_resp
        ]

        client = dlna_tester.DlnaClient(av_transport_url="http://tv/control")
        success = client.cast_stream("http://test.com/stream.mp4", poll_timeout=5.0, poll_interval=0.01)
        self.assertTrue(success)
        mock_sleep.assert_called()

    def test_seek_action_envelope(self):
        envelope = dlna_tester.build_soap_envelope(
            action_name="Seek",
            service_ns=dlna_tester.AV_TRANSPORT_NS,
            action_args={"InstanceID": "0", "Unit": "REL_TIME", "Target": "00:15:30"}
        )
        self.assertIn("<InstanceID>0</InstanceID>", envelope)
        self.assertIn("<Unit>REL_TIME</Unit>", envelope)
        self.assertIn("<Target>00:15:30</Target>", envelope)
        root = ET.fromstring(envelope)
        self.assertEqual(root.tag, f"{{{dlna_tester.SOAP_ENV_NS}}}Envelope")

    @patch("socket.socket")
    def test_discover_ssdp_parsing(self, mock_socket_class):
        mock_sock = MagicMock()
        mock_socket_class.return_value = mock_sock

        ssdp_packet = (
            b"HTTP/1.1 200 OK\r\n"
            b"CACHE-CONTROL: max-age=1800\r\n"
            b"LOCATION: http://192.168.1.50:49153/nmrDescription.xml\r\n"
            b"SERVER: Linux2.6/0.0 UPnP/1.0 PhilipsIntelSDK/1.4 DLNADOC/1.50\r\n"
            b"ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n"
            b"USN: uuid:1234::urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n"
        )

        mock_sock.recvfrom.side_effect = [
            (ssdp_packet, ("192.168.1.50", 1900)),
            dlna_tester.socket.timeout()
        ]

        locations = dlna_tester.discover_ssdp(timeout=0.1)
        self.assertIn("http://192.168.1.50:49153/nmrDescription.xml", locations)

    @patch("socket.socket")
    @patch("urllib.request.urlopen")
    def test_probe_ip_finds_descriptor(self, mock_urlopen, mock_socket_class):
        mock_sock = MagicMock()
        mock_sock.connect_ex.return_value = 0  # port open
        mock_socket_class.return_value = mock_sock

        desc_xml = b"""<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <device><friendlyName>Philips TV</friendlyName></device>
</root>"""
        mock_resp = _mock_http_response(status=200, body=desc_xml)
        mock_urlopen.return_value = mock_resp

        results = dlna_tester.probe_ip("192.168.1.50", ports=[49153], paths=["/nmrDescription.xml"], timeout=0.1)
        self.assertEqual(results, ["http://192.168.1.50:49153/nmrDescription.xml"])


# =====================================================================
# Integrated Stress & Resilience Test Suite (Milestone 1 Remediation)
# =====================================================================

class TestAdversarialInputsStress(unittest.TestCase):
    """Stress tests extreme, malicious, and boundary inputs."""

    def test_complex_query_strings_and_urls(self):
        """URLs with multiple ampersands, encoded entities, brackets, and quotes."""
        complex_urls = [
            "http://192.168.1.10:8080/stream?id=123&token=abc%3D%3D&user=john.doe@test.com&lang=es-AR#t=10,20",
            "http://example.com/stream?a=1&b=2&c=3&d=4&empty=&space=+&quote=%22test%22",
            "http://cdn.net/hls/master.m3u8?token=xyz123&sig=a&b&c&d&e&f&g",
            "http://127.0.0.1:8080/proxy?url=http%3A%2F%2Fother.com%2Fvideo.mp4%3Ftoken%3D123%26sig%3D456",
            "http://example.com/video?search=Tom%20&%20Jerry%20<%20The%20Movie%20>&category=kids",
            "http://example.com/path;matrix=1;param=2/stream.mp4?a=1&b=2",
        ]
        for url in complex_urls:
            didl = dlna_tester.generate_didl_lite("full", url, title="Test Complex URL")
            root = ET.fromstring(didl)
            res_elem = root.find(".//{urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/}res")
            self.assertIsNotNone(res_elem, f"Failed for url: {url}")
            self.assertEqual(res_elem.text, url, f"URL mismatch after parse: {url}")

    def test_utf8_symbols_and_multilingual(self):
        """Multilingual strings: emojis, non-Latin scripts, combining accents, math symbols."""
        titles = [
            "🎬 Stream 2026: Fast & Furious 🍿 (4K HDR)",
            "Película en Español: Años, Canción & Sueños (ñ, á, é, í, ó, ú, ü)",
            "Русский фильм: Приключения и фантастика 1980",
            "中文测试：卧虎藏龙 4K 超高清",
            "日本語タイトル：千と千尋の神隠し & アニメ 1080p",
            "סרט ישראלי: שלום עליכם & לילה טוב",
            "فيلم عربي: حكاية حب وسلام 2026",
            "Math & Logic: ∀x ∈ S: P(x) ∧ ¬Q(x) ⇒ x > 0 & y < 100",
            "Combining diacritics: Z̵̡͔a̴̢͕ļ̸͓g̸̨͔o̷̧͕ & T̷̡͜ȩ̷͜s̷̡͜ţ̵͜",
        ]
        for title in titles:
            url = f"http://192.168.1.50:8080/{title}.mp4"
            didl = dlna_tester.generate_didl_lite("full", url, title=title)
            root = ET.fromstring(didl)
            title_elem = root.find(".//{http://purl.org/dc/elements/1.1/}title")
            res_elem = root.find(".//{urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/}res")
            self.assertEqual(title_elem.text, title)
            self.assertEqual(res_elem.text, url)

    def test_empty_and_whitespace_title(self):
        """Empty title, whitespace title, None title (accounting for XML EOL normalization)."""
        empty_titles = ["", "   ", "\t\n  ", None]
        for t in empty_titles:
            didl = dlna_tester.generate_didl_lite("full", "http://test.com/v.mp4", title=t)
            root = ET.fromstring(didl)
            title_elem = root.find(".//{http://purl.org/dc/elements/1.1/}title")
            self.assertIsNotNone(title_elem)
            expected = "" if t is None else t
            actual = title_elem.text or ""
            self.assertEqual(actual, expected)

    def test_enormous_payload(self):
        """100,000 character title and 50,000 character URL."""
        giant_title = "A" * 100000
        giant_url = "http://example.com/" + ("x" * 50000) + ".mp4"
        didl = dlna_tester.generate_didl_lite("full", giant_url, title=giant_title)
        root = ET.fromstring(didl)
        title_elem = root.find(".//{http://purl.org/dc/elements/1.1/}title")
        res_elem = root.find(".//{urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/}res")
        self.assertEqual(len(title_elem.text), 100000)
        self.assertEqual(len(res_elem.text), len(giant_url))

    def test_mime_type_with_quotes_remediation(self):
        """
        Remediation test for Fix 1:
        MIME types with quotes (e.g. codecs="avc1.4d401f") are escaped in protocolInfo
        and parse cleanly as well-formed XML.
        """
        mime_with_quotes = 'video/mp4; codecs="avc1.4d401f"'
        didl = dlna_tester.generate_didl_lite("minimal", "http://example.com/v", mime_type=mime_with_quotes)
        root = ET.fromstring(didl)
        res_elem = root.find(".//{urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/}res")
        self.assertIsNotNone(res_elem)
        self.assertEqual(res_elem.attrib.get("protocolInfo"), f"http-get:*:{mime_with_quotes}:*")


class TestSetUriEnvelope(unittest.TestCase):
    """Lo que set_av_transport_uri manda de verdad."""

    @patch("urllib.request.urlopen")
    def test_url_y_titulo_llegan_escapados(self, mock_urlopen):
        mock_urlopen.return_value = _mock_http_response()
        url, title = "http://tv/v.mp4?a=1&b=2", "Uno <dos> & tres"

        dlna_tester.DlnaClient(av_transport_url="http://tv/control").set_av_transport_uri(url, title=title)

        root = ET.fromstring(mock_urlopen.call_args.args[0].data)
        self.assertEqual(root.find(".//CurrentURI").text, url)
        didl = ET.fromstring(root.find(".//CurrentURIMetaData").text)
        self.assertEqual(didl.find(".//{http://purl.org/dc/elements/1.1/}title").text, title)

    def test_poll_sin_tiempo_no_explota(self):
        client = dlna_tester.DlnaClient(av_transport_url="http://tv/control")
        self.assertEqual(client.poll_transport_state(timeout=0), (False, "UNKNOWN"))


class TestXmlParserResilienceStress(unittest.TestCase):
    """Stress tests parser against corrupt, malformed, and adversarial device XML."""

    def test_corrupt_device_descriptors(self):
        """Malformed XML strings should be caught gracefully without unhandled exceptions."""
        malformed_inputs = [
            "",
            "   ",
            "not xml at all",
            "<?xml version='1.0'?>",
            "<root><unclosed>",
            "<root><device><friendlyName>Foo</device></root>",
            b"\x00\x01\x02\x03\xff\xfe".decode("latin-1"),
            "<?xml version='1.0'?><root><device>" + ("<service>" * 5000),
        ]
        for malformed in malformed_inputs:
            res = dlna_tester.parse_device_description(malformed, "http://192.168.1.50:49153/desc.xml")
            self.assertIn("error", res, f"Expected error for malformed input: {malformed[:50]}")
            self.assertIsNone(res["av_transport_control_url"])

    def test_html_404_page_as_descriptor(self):
        """When web server returns valid XHTML 404 page, handles gracefully without error."""
        html_page = "<html><body><h1>404 Not Found</h1></body></html>"
        res = dlna_tester.parse_device_description(html_page, "http://192.168.1.50:49153/desc.xml")
        self.assertIsNone(res["av_transport_control_url"])
        self.assertEqual(res["friendly_name"], "Unknown")
        self.assertEqual(res["services"], {})

    def test_missing_and_empty_service_list(self):
        """XML valid but missing <serviceList>, empty <serviceList>, or malformed services."""
        xml_no_services = """<?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <friendlyName>Test TV</friendlyName>
          </device>
        </root>"""
        res = dlna_tester.parse_device_description(xml_no_services, "http://192.168.1.50:49153/desc.xml")
        self.assertEqual(res["friendly_name"], "Test TV")
        self.assertEqual(res["services"], {})
        self.assertIsNone(res["av_transport_control_url"])

        xml_empty_services = """<?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <serviceList></serviceList>
          </device>
        </root>"""
        res = dlna_tester.parse_device_description(xml_empty_services, "http://192.168.1.50:49153/desc.xml")
        self.assertEqual(res["services"], {})

        xml_malformed_services = """<?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <serviceList>
              <service>
                <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL></controlURL>
              </service>
            </serviceList>
          </device>
        </root>"""
        res = dlna_tester.parse_device_description(xml_malformed_services, "http://192.168.1.50:49153/desc.xml")
        self.assertIsNone(res["av_transport_control_url"])

    def test_url_base_variations_and_circularity(self):
        """Tests empty, whitespace, circular, and custom port URLBase."""
        # Case 1: Empty URLBase tag
        xml_empty_urlbase = """<?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <URLBase></URLBase>
          <device>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL>/control/AVTransport</controlURL>
              </service>
            </serviceList>
          </device>
        </root>"""
        res = dlna_tester.parse_device_description(xml_empty_urlbase, "http://192.168.1.50:49153/desc.xml")
        self.assertEqual(res["av_transport_control_url"], "http://192.168.1.50:49153/control/AVTransport")

        # Case 2: Whitespace URLBase tag
        xml_ws_urlbase = """<?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <URLBase>   \n\t  </URLBase>
          <device>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL>/control/AVTransport</controlURL>
              </service>
            </serviceList>
          </device>
        </root>"""
        res = dlna_tester.parse_device_description(xml_ws_urlbase, "http://192.168.1.50:49153/desc.xml")
        self.assertEqual(res["av_transport_control_url"], "http://192.168.1.50:49153/control/AVTransport")

        # Case 3: Circular URLBase (URLBase equals location_url itself)
        xml_circular_urlbase = """<?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <URLBase>http://192.168.1.50:49153/desc.xml</URLBase>
          <device>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL>upnp/control</controlURL>
              </service>
            </serviceList>
          </device>
        </root>"""
        res = dlna_tester.parse_device_description(xml_circular_urlbase, "http://192.168.1.50:49153/desc.xml")
        self.assertEqual(res["av_transport_control_url"], "http://192.168.1.50:49153/upnp/control")

        # Case 4: URLBase with custom port and trailing slash
        xml_port_urlbase = """<?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <URLBase>http://192.168.1.50:8080/base/</URLBase>
          <device>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL>control/AVTransport</controlURL>
              </service>
            </serviceList>
          </device>
        </root>"""
        res = dlna_tester.parse_device_description(xml_port_urlbase, "http://192.168.1.50:49153/desc.xml")
        self.assertEqual(res["av_transport_control_url"], "http://192.168.1.50:8080/base/control/AVTransport")

    def test_xml_encoding_declarations(self):
        """Verifies parsing when XML string contains explicit encoding declarations."""
        xml_utf8 = '<?xml version="1.0" encoding="utf-8"?><root><device><friendlyName>TV 1</friendlyName></device></root>'
        res = dlna_tester.parse_device_description(xml_utf8, "http://tv/desc.xml")
        self.assertEqual(res["friendly_name"], "TV 1")

    def test_enormous_device_description_performance(self):
        """Stress tests parser with 2,000 dummy services to ensure linear O(N) performance."""
        services = []
        for i in range(2000):
            services.append(f"""<service>
              <serviceType>urn:schemas-upnp-org:service:DummyService:{i}</serviceType>
              <serviceId>urn:upnp-org:serviceId:Dummy{i}</serviceId>
              <controlURL>/control/dummy{i}</controlURL>
            </service>""")
        services.append("""<service>
          <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
          <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
          <controlURL>/control/AVTransport</controlURL>
        </service>""")
        xml_big = f"""<?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <friendlyName>Heavy TV</friendlyName>
            <serviceList>{"".join(services)}</serviceList>
          </device>
        </root>"""

        t0 = time.time()
        res = dlna_tester.parse_device_description(xml_big, "http://192.168.1.50:49153/desc.xml")
        elapsed = time.time() - t0
        self.assertLess(elapsed, 2.0, f"Parsing 2,000 services took too long: {elapsed:.2f}s")
        self.assertEqual(res["friendly_name"], "Heavy TV")
        self.assertEqual(res["av_transport_control_url"], "http://192.168.1.50:49153/control/AVTransport")
        self.assertEqual(len(res["services"]), 2001)


class TestSoapResponseResilienceStress(unittest.TestCase):
    """Stress tests SOAP response parsing under adverse conditions."""

    def test_corrupt_and_non_xml_soap_responses(self):
        """Handles non-XML responses, empty strings, and truncated XML."""
        cases = [
            "",
            "Internal Server Error",
            "<s:Envelope><s:Body><incomplete",
            "<?xml version='1.0'?><s:Envelope>",
        ]
        for c in cases:
            res = dlna_tester.parse_soap_response(c)
            self.assertFalse(res["success"])
            self.assertFalse(res["is_fault"])

    def test_html_error_page_causes_failure(self):
        """
        Remediation test for Fix 2:
        HTML error page (e.g. 500 Server Error) that parses as XML but is NOT SOAP
        is correctly rejected with success=False.
        """
        html_error = "<html><body><h1>500 Internal Server Error</h1></body></html>"
        res = dlna_tester.parse_soap_response(html_error)
        self.assertFalse(res["success"])
        self.assertFalse(res["is_fault"])
        self.assertIn("error_description", res)
        self.assertIn("Invalid SOAP response", res["error_description"])

    def test_missing_and_empty_body_rejected(self):
        """Valid SOAP Envelope but missing <Body> or empty <Body> returns success=False."""
        no_body = '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Header/></s:Envelope>'
        res1 = dlna_tester.parse_soap_response(no_body)
        self.assertFalse(res1["success"])
        self.assertIn("missing <Body>", res1.get("error_description", ""))

        empty_body = '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body/></s:Envelope>'
        res2 = dlna_tester.parse_soap_response(empty_body)
        self.assertFalse(res2["success"])
        self.assertIn("no action response", res2.get("error_description", ""))

    def test_unusual_soap_faults(self):
        """Handles SOAP faults with unusual error codes and formats."""
        # Non-numeric error code
        f1 = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
          <s:Body><s:Fault><detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
            <errorCode>ERR_TRANSPORT_FAILED</errorCode>
            <errorDescription>Unknown failure</errorDescription>
          </UPnPError></detail></s:Fault></s:Body>
        </s:Envelope>"""
        res1 = dlna_tester.parse_soap_response(f1)
        self.assertTrue(res1["is_fault"])
        self.assertEqual(res1["error_code"], "ERR_TRANSPORT_FAILED")

        # Negative error code
        f2 = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
          <s:Body><s:Fault><detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
            <errorCode>-1</errorCode>
            <errorDescription>General error</errorDescription>
          </UPnPError></detail></s:Fault></s:Body>
        </s:Envelope>"""
        res2 = dlna_tester.parse_soap_response(f2)
        self.assertTrue(res2["is_fault"])
        self.assertEqual(res2["error_code"], -1)

        # Empty error code
        f3 = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
          <s:Body><s:Fault><faultstring>GeneralFault</faultstring><detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
            <errorCode></errorCode>
          </UPnPError></detail></s:Fault></s:Body>
        </s:Envelope>"""
        res3 = dlna_tester.parse_soap_response(f3)
        self.assertTrue(res3["is_fault"])
        self.assertEqual(res3["error_code"], "")
        self.assertEqual(res3["fault_string"], "GeneralFault")

    def test_unexpected_payload_in_transport_info(self):
        """Handles missing or strange fields in GetTransportInfo."""
        xml_missing_state = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
          <s:Body><u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
            <!-- No CurrentTransportState -->
            <CurrentTransportStatus>ERROR</CurrentTransportStatus>
          </u:GetTransportInfoResponse></s:Body>
        </s:Envelope>"""
        info = dlna_tester.parse_transport_info(xml_missing_state)
        self.assertTrue(info["success"])
        self.assertIsNone(info["state"])
        self.assertEqual(info["status"], "ERROR")


class TestActionParameterInjectionStress(unittest.TestCase):
    """Stress tests action parameters (seek target, play speed) against XML injection."""

    def test_seek_parameter_xml_escaping(self):
        """
        Remediation test for Fix 3:
        build_soap_envelope escapes XML entities in Seek 'Target' and 'Unit'.
        Envelope is well-formed XML and parses cleanly.
        """
        malicious_target = "00:01:00<injection>"
        envelope = dlna_tester.build_soap_envelope(
            action_name="Seek",
            service_ns=dlna_tester.AV_TRANSPORT_NS,
            action_args={"InstanceID": "0", "Unit": "REL_TIME", "Target": malicious_target}
        )
        root = ET.fromstring(envelope)
        target_elem = root.find(".//Target")
        self.assertIsNotNone(target_elem)
        self.assertEqual(target_elem.text, malicious_target)

    def test_play_parameter_xml_escaping(self):
        """
        Remediation test for Fix 3:
        build_soap_envelope escapes XML entities in Play 'Speed'.
        Envelope is well-formed XML and parses cleanly.
        """
        malicious_speed = "1<evil>"
        envelope = dlna_tester.build_soap_envelope(
            action_name="Play",
            service_ns=dlna_tester.AV_TRANSPORT_NS,
            action_args={"InstanceID": "0", "Speed": malicious_speed}
        )
        root = ET.fromstring(envelope)
        speed_elem = root.find(".//Speed")
        self.assertIsNotNone(speed_elem)
        self.assertEqual(speed_elem.text, malicious_speed)


class TestEntityEscapingRoundTripStress(unittest.TestCase):
    """Stress tests XML entity escaping and round-trip fidelity."""

    def test_full_round_trip_comprehensive(self):
        """
        Tests the exact data pipeline:
        Raw Title & Raw URL -> generate_didl_lite -> escape_xml(didl) -> build_soap_envelope ->
        ET.fromstring(envelope) -> CurrentURIMetaData.text -> ET.fromstring(metadata) ->
        Verify exact match of title and URL.
        """
        test_vectors = [
            ("Tom & Jerry: The \"Great\" <Escape> '2026'", "http://tv/stream?a=1&b=2&c=<val>\"test\"'key'"),
            ("A && B & C &&& D", "http://tv/stream?a=&&b=&&&"),
            ("Quotes \"\"\" & Apostrophes '''", "http://tv/video?q=\"hello\"&name='world'"),
            ("<xml><tag attr=\"val\">inner & text</tag></xml>", "http://tv/stream?xml=<foo>&bar=1"),
            ("Emoji 🚀 & Symbols § ± ¶ ® © ™", "http://tv/stream?emoji=🚀&sym=§"),
            ("   Spaces & Tabs \t in Title   ", "http://tv/stream?path=/a/b/c.mp4"),
            ("Title with &amp; &lt; &gt; &quot; &apos; literal entities", "http://tv/stream?entity=&amp;val=1"),
        ]

        for original_title, original_url in test_vectors:
            didl = dlna_tester.generate_didl_lite("full", original_url, title=original_title)
            escaped_metadata = dlna_tester.escape_xml(didl)
            escaped_url = dlna_tester.escape_xml(original_url)

            envelope = dlna_tester.build_soap_envelope(
                action_name="SetAVTransportURI",
                service_ns=dlna_tester.AV_TRANSPORT_NS,
                action_args={
                    "InstanceID": "0",
                    "CurrentURI": escaped_url,
                    "CurrentURIMetaData": escaped_metadata
                }
            )

            # Step 1: Parse SOAP envelope
            outer_root = ET.fromstring(envelope)

            # Extract CurrentURI and verify round-trip
            current_uri_elem = outer_root.find(".//CurrentURI")
            self.assertIsNotNone(current_uri_elem)
            self.assertEqual(current_uri_elem.text, original_url)

            # Extract CurrentURIMetaData
            metadata_elem = outer_root.find(".//CurrentURIMetaData")
            self.assertIsNotNone(metadata_elem)
            extracted_didl = metadata_elem.text
            self.assertEqual(extracted_didl, didl)

            # Step 2: Parse DIDL-Lite XML
            inner_root = ET.fromstring(extracted_didl)
            title_elem = inner_root.find(".//{http://purl.org/dc/elements/1.1/}title")
            res_elem = inner_root.find(".//{urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/}res")

            self.assertIsNotNone(title_elem)
            self.assertIsNotNone(res_elem)
            self.assertEqual(title_elem.text, original_title,
                             f"Title failed round-trip! Expected: {original_title!r}, Got: {title_elem.text!r}")
            self.assertEqual(res_elem.text, original_url,
                             f"URL failed round-trip! Expected: {original_url!r}, Got: {res_elem.text!r}")

    def test_no_double_escaping_corruption(self):
        """Verifies that an ampersand is NOT converted into &amp;amp; inside the parsed text."""
        raw_url = "http://example.com/stream?foo=1&bar=2"
        didl = dlna_tester.generate_didl_lite("minimal", raw_url, title="Foo & Bar")
        self.assertIn("foo=1&amp;bar=2", didl)
        self.assertNotIn("foo=1&amp;amp;bar=2", didl)
        self.assertNotIn("foo=1&bar=2", didl)

        root = ET.fromstring(didl)
        res = root.find(".//{urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/}res")
        self.assertEqual(res.text, raw_url)
        self.assertNotIn("&amp;", res.text)


class TestStateMachineAndNetworkResilienceStress(unittest.TestCase):
    """Stress tests polling, timeouts, and network exceptions."""

    @patch("time.sleep")
    @patch("urllib.request.urlopen")
    def test_poll_timeout_handling(self, mock_urlopen, mock_sleep):
        """TV stays in TRANSITIONING; client should time out gracefully without infinite loop."""
        transitioning_xml = b"""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
          <s:Body><u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
            <CurrentTransportState>TRANSITIONING</CurrentTransportState>
            <CurrentTransportStatus>OK</CurrentTransportStatus>
          </u:GetTransportInfoResponse></s:Body>
        </s:Envelope>"""
        mock_resp = MagicMock()
        mock_resp.status = 200
        mock_resp.headers = {}
        mock_resp.read.return_value = transitioning_xml
        mock_resp.__enter__.return_value = mock_resp
        mock_resp.__exit__.return_value = None

        mock_urlopen.return_value = mock_resp

        client = dlna_tester.DlnaClient(av_transport_url="http://tv/control")
        client.log = MagicMock()
        with patch("time.time", side_effect=[1000.0, 1000.0, 1000.01, 1000.06]):
            success, final_state = client.poll_transport_state(timeout=0.05, interval=0.01)
        self.assertFalse(success)
        self.assertEqual(final_state, "TRANSITIONING")

    @patch("time.sleep")
    @patch("urllib.request.urlopen")
    def test_poll_network_exception_recovery(self, mock_urlopen, mock_sleep):
        """Network exception during poll, then recovers to PLAYING."""
        net_err = urllib.error.URLError("Connection reset by peer")

        playing_xml = b"""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
          <s:Body><u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
            <CurrentTransportState>PLAYING</CurrentTransportState>
            <CurrentTransportStatus>OK</CurrentTransportStatus>
          </u:GetTransportInfoResponse></s:Body>
        </s:Envelope>"""
        ok_resp = MagicMock()
        ok_resp.status = 200
        ok_resp.headers = {}
        ok_resp.read.return_value = playing_xml
        ok_resp.__enter__.return_value = ok_resp
        ok_resp.__exit__.return_value = None

        mock_urlopen.side_effect = [net_err, ok_resp]

        client = dlna_tester.DlnaClient(av_transport_url="http://tv/control")
        success, final_state = client.poll_transport_state(timeout=2.0, interval=0.01)
        self.assertTrue(success)
        self.assertEqual(final_state, "PLAYING")

    @patch("time.sleep")
    @patch("urllib.request.urlopen")
    def test_play_retry_fails_gracefully(self, mock_urlopen, mock_sleep):
        """Stop succeeds, SetURI succeeds, Poll succeeds, but Play returns 701 twice -> cast_stream returns False."""
        ok_xml = b'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:Response xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"/></s:Body></s:Envelope>'
        stopped_xml = b"""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
          <s:Body><u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
            <CurrentTransportState>STOPPED</CurrentTransportState>
          </u:GetTransportInfoResponse></s:Body>
        </s:Envelope>"""

        error_701_xml = b"""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
          <s:Body><s:Fault><detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
            <errorCode>701</errorCode>
            <errorDescription>Transition not available</errorDescription>
          </UPnPError></detail></s:Fault></s:Body>
        </s:Envelope>"""

        def make_resp(body, status=200):
            m = MagicMock()
            m.status = status
            m.headers = {}
            m.read.return_value = body
            m.__enter__.return_value = m
            m.__exit__.return_value = None
            return m

        play_err1 = urllib.error.HTTPError("http://tv", 500, "Error", {}, io.BytesIO(error_701_xml))
        play_err2 = urllib.error.HTTPError("http://tv", 500, "Error", {}, io.BytesIO(error_701_xml))

        mock_urlopen.side_effect = [
            make_resp(ok_xml),      # Stop
            make_resp(ok_xml),      # SetURI
            make_resp(stopped_xml), # Poll GetTransportInfo
            play_err1,              # Play attempt 1 -> 701
            play_err2,              # Play attempt 2 -> 701
        ]

        client = dlna_tester.DlnaClient(av_transport_url="http://tv/control")
        success = client.cast_stream("http://example.com/v.mp4", poll_timeout=1.0, poll_interval=0.01)
        self.assertFalse(success)


class TestSsdpDiscoveryRobustness(unittest.TestCase):
    """Verifies SSDP whitespace trimming and device prioritization (Fix 5)."""

    @patch("socket.socket")
    def test_discover_ssdp_strips_leading_whitespace(self, mock_socket_class):
        mock_sock = MagicMock()
        mock_socket_class.return_value = mock_sock

        ssdp_packet = (
            b"HTTP/1.1 200 OK\r\n"
            b"  LOCATION:   http://192.168.1.150:8080/desc.xml  \r\n"
            b"  ST:   urn:schemas-upnp-org:device:MediaRenderer:1  \r\n\r\n"
        )
        mock_sock.recvfrom.side_effect = [
            (ssdp_packet, ("192.168.1.150", 1900)),
            dlna_tester.socket.timeout()
        ]

        locations = dlna_tester.discover_ssdp(timeout=0.1)
        self.assertEqual(locations, ["http://192.168.1.150:8080/desc.xml"])

    @patch("socket.socket")
    def test_discover_ssdp_prioritizes_media_renderer(self, mock_socket_class):
        mock_sock = MagicMock()
        mock_socket_class.return_value = mock_sock

        # Packet 1 from Router (IGD) arrives first
        router_packet = (
            b"HTTP/1.1 200 OK\r\n"
            b"LOCATION: http://192.168.1.1:49152/wps_device.xml\r\n"
            b"ST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n\r\n"
        )
        # Packet 2 from TV (MediaRenderer) arrives second
        tv_packet = (
            b"HTTP/1.1 200 OK\r\n"
            b"LOCATION: http://192.168.1.50:49153/nmrDescription.xml\r\n"
            b"ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n"
        )

        mock_sock.recvfrom.side_effect = [
            (router_packet, ("192.168.1.1", 1900)),
            (tv_packet, ("192.168.1.50", 1900)),
            dlna_tester.socket.timeout()
        ]

        locations = dlna_tester.discover_ssdp(timeout=0.1)
        # TV MediaRenderer MUST be prioritized at index 0 ahead of Router
        self.assertEqual(len(locations), 2)
        self.assertEqual(locations[0], "http://192.168.1.50:49153/nmrDescription.xml")
        self.assertEqual(locations[1], "http://192.168.1.1:49152/wps_device.xml")


# =====================================================================
# Milestone 1 Survey 2 Test Suite: Server, Telemetry, and Bombardment
# =====================================================================

class TestPortAndDescriptorListExtensions(unittest.TestCase):
    """Verifies that port 2870 and /dmr.xml are present in default discovery lists."""

    def test_port_2870_in_common_upnp_ports(self):
        self.assertIn(2870, dlna_tester.COMMON_UPNP_PORTS)

    def test_dmr_xml_in_common_descriptor_paths(self):
        self.assertIn("/dmr.xml", dlna_tester.COMMON_DESCRIPTOR_PATHS)


class TestLocalIpDetection(unittest.TestCase):
    """Verifies local outbound LAN IP auto-detection."""

    def test_get_local_ip_returns_valid_ipv4(self):
        ip = dlna_tester.get_local_ip()
        self.assertIsInstance(ip, str)
        self.assertTrue(len(ip) >= 7)
        parts = ip.split(".")
        self.assertEqual(len(parts), 4)
        for p in parts:
            self.assertTrue(0 <= int(p) <= 255)

    @patch("socket.socket")
    def test_get_local_ip_fallback_on_socket_error(self, mock_socket_class):
        mock_sock = MagicMock()
        mock_sock.connect.side_effect = OSError("Network unreachable")
        mock_socket_class.return_value = mock_sock

        ip = dlna_tester.get_local_ip()
        self.assertIsInstance(ip, str)
        self.assertTrue(len(ip.split(".")) == 4)


class TestSyntheticMediaGenerators(unittest.TestCase):
    """Verifies generation of ISO BMFF MP4, MPEG-2 TS packets, and HLS playlists."""

    def test_generate_synthetic_mp4_boxes(self):
        mp4 = dlna_tester.generate_synthetic_mp4(total_size=65536)
        self.assertEqual(len(mp4), 65536)
        self.assertEqual(mp4[4:8], b"ftyp")
        self.assertIn(b"moov", mp4)
        self.assertIn(b"mvhd", mp4)
        self.assertIn(b"trak", mp4)
        self.assertIn(b"mdat", mp4)

    def test_generate_synthetic_ts_packets(self):
        packet_count = 30
        ts = dlna_tester.generate_synthetic_ts(packet_count=packet_count)
        self.assertEqual(len(ts), packet_count * 188)
        for i in range(packet_count):
            self.assertEqual(ts[i * 188], 0x47, f"Packet {i} does not start with 0x47")
        self.assertEqual(ts[1] & 0x1F, 0)
        self.assertEqual(ts[2], 0)

    def test_generate_synthetic_hls_playlist(self):
        pl = dlna_tester.generate_synthetic_hls_playlist(segment_count=4, segment_duration=8.0,
                                                        base_url="http://192.168.0.64:8080/hls")
        self.assertTrue(pl.startswith("#EXTM3U"))
        self.assertIn("#EXT-X-VERSION:3", pl)
        self.assertIn("#EXT-X-TARGETDURATION:9", pl)
        self.assertIn("#EXTINF:8.0,", pl)
        self.assertIn("http://192.168.0.64:8080/hls/segment_0.ts", pl)
        self.assertIn("http://192.168.0.64:8080/hls/segment_3.ts", pl)
        self.assertTrue(pl.strip().endswith("#EXT-X-ENDLIST"))


class TestRangeHeaderParsing(unittest.TestCase):
    """Verifies RFC 7233 byte-range header parsing."""

    def test_parse_range_header_standard_ranges(self):
        rng = dlna_tester.parse_range_header("bytes=0-499", 1000)
        self.assertEqual(rng, (0, 499))

        rng = dlna_tester.parse_range_header("bytes=500-999", 1000)
        self.assertEqual(rng, (500, 999))

        rng = dlna_tester.parse_range_header("bytes=500-2000", 1000)
        self.assertEqual(rng, (500, 999))

    def test_parse_range_header_open_ended(self):
        rng = dlna_tester.parse_range_header("bytes=500-", 1000)
        self.assertEqual(rng, (500, 999))

        rng = dlna_tester.parse_range_header("bytes=0-", 5000)
        self.assertEqual(rng, (0, 4999))

    def test_parse_range_header_suffix(self):
        rng = dlna_tester.parse_range_header("bytes=-200", 1000)
        self.assertEqual(rng, (800, 999))

    def test_parse_range_header_invalid_and_out_of_bounds(self):
        self.assertIsNone(dlna_tester.parse_range_header("bytes=1000-", 1000))
        self.assertIsNone(dlna_tester.parse_range_header("bytes=500-200", 1000))
        self.assertIsNone(dlna_tester.parse_range_header("items=0-10", 1000))
        self.assertIsNone(dlna_tester.parse_range_header("", 1000))
        self.assertIsNone(dlna_tester.parse_range_header("bytes=abc-def", 1000))


class TestHlsManifestRewriting(unittest.TestCase):
    """Verifies dynamic rewriting of HLS manifests for proxy routing."""

    def test_rewrite_hls_playlist_segments(self):
        raw = (
            "#EXTM3U\n"
            "#EXT-X-VERSION:3\n"
            "#EXTINF:10.0,\n"
            "segment_0.ts\n"
            "#EXTINF:10.0,\n"
            "https://cdn.example.com/stream/segment_1.ts\n"
            "#EXT-X-ENDLIST\n"
        )
        upstream_base = "https://cdn.example.com/stream/playlist.m3u8"
        proxy_base = "http://192.168.0.64:8080"
        session_id = "test_sess_1"

        rewritten = dlna_tester.rewrite_hls_playlist(raw, upstream_base, proxy_base, session_id)
        self.assertTrue(rewritten.startswith("#EXTM3U"))

        expected_seg0 = f"{proxy_base}/proxy/stream?session={session_id}&url=https%3A%2F%2Fcdn.example.com%2Fstream%2Fsegment_0.ts"
        expected_seg1 = f"{proxy_base}/proxy/stream?session={session_id}&url=https%3A%2F%2Fcdn.example.com%2Fstream%2Fsegment_1.ts"
        self.assertIn(expected_seg0, rewritten)
        self.assertIn(expected_seg1, rewritten)

    def test_rewrite_hls_playlist_keys_and_subvariants(self):
        raw = (
            "#EXTM3U\n"
            '#EXT-X-KEY:METHOD=AES-128,URI="keys/video.key"\n'
            "#EXT-X-STREAM-INF:BANDWIDTH=1280000\n"
            "sub_720p.m3u8\n"
        )
        upstream = "https://host.com/live/master.m3u8"
        proxy = "http://127.0.0.1:8080"

        rewritten = dlna_tester.rewrite_hls_playlist(raw, upstream, proxy, "s123")
        self.assertIn('URI="http://127.0.0.1:8080/proxy/stream?session=s123&url=https%3A%2F%2Fhost.com%2Flive%2Fkeys%2Fvideo.key"', rewritten)
        self.assertIn("http://127.0.0.1:8080/proxy/hls?session=s123&url=https%3A%2F%2Fhost.com%2Flive%2Fsub_720p.m3u8", rewritten)


class TestHttpRequestLogger(unittest.TestCase):
    """Verifies thread-safe HTTP request logging and telemetry ring buffer."""

    def test_logger_record_and_filter(self):
        logger = dlna_tester.HttpRequestLogger(max_history=5)
        ev1 = dlna_tester.HttpTelemetryEvent(
            timestamp=1000.0,
            client_ip="192.168.0.21",
            client_port=54321,
            method="GET",
            path="/synthetic/mp4",
            query_params={},
            request_headers={"Range": "bytes=0-100"},
            status_code=206,
            response_headers={"Content-Range": "bytes 0-100/1000"},
            bytes_transferred=101,
            duration_seconds=0.012
        )
        ev2 = dlna_tester.HttpTelemetryEvent(
            timestamp=1001.0,
            client_ip="192.168.0.99",
            client_port=54322,
            method="HEAD",
            path="/proxy/stream",
            query_params={"url": "http://upstream/v.mp4"},
            request_headers={},
            status_code=200,
            response_headers={},
            bytes_transferred=0,
            duration_seconds=0.005
        )
        logger.record(ev1)
        logger.record(ev2)

        events = logger.get_events()
        self.assertEqual(len(events), 2)

        tv_events = logger.get_events(client_ip="192.168.0.21")
        self.assertEqual(len(tv_events), 1)
        self.assertEqual(tv_events[0].path, "/synthetic/mp4")

        proxy_events = logger.get_events(path_prefix="/proxy")
        self.assertEqual(len(proxy_events), 1)
        self.assertEqual(proxy_events[0].method, "HEAD")

    def test_logger_ring_buffer_eviction(self):
        logger = dlna_tester.HttpRequestLogger(max_history=3)
        for i in range(5):
            ev = dlna_tester.HttpTelemetryEvent(
                timestamp=float(i), client_ip="127.0.0.1", client_port=1000 + i,
                method="GET", path=f"/test/{i}", query_params={}, request_headers={},
                status_code=200, response_headers={}, bytes_transferred=10, duration_seconds=0.01
            )
            logger.record(ev)

        events = logger.get_events()
        self.assertEqual(len(events), 3)
        self.assertEqual(events[0].path, "/test/2")
        self.assertEqual(events[2].path, "/test/4")

    def test_logger_to_dict(self):
        logger = dlna_tester.HttpRequestLogger()
        logger.record(dlna_tester.HttpTelemetryEvent(
            timestamp=10.0, client_ip="127.0.0.1", client_port=80, method="GET",
            path="/api", query_params={}, request_headers={}, status_code=200,
            response_headers={}, bytes_transferred=5, duration_seconds=0.001
        ))
        data = logger.to_dict()
        self.assertEqual(len(data), 1)
        self.assertEqual(data[0]["path"], "/api")
        dumped = json.dumps(data)
        self.assertIn('"path": "/api"', dumped)


class TestLocalStreamServerEndpoints(unittest.TestCase):
    """Integration test verifying LocalStreamServer endpoints and HTTP responses."""

    def setUp(self):
        self.server = dlna_tester.LocalStreamServer(host="127.0.0.1", port=0, advertise_ip="127.0.0.1")
        self.server.start()
        self.base_url = self.server.get_base_url()

    def tearDown(self):
        self.server.stop()

    def test_synthetic_mp4_full_and_head(self):
        url = f"{self.base_url}/synthetic/mp4"
        req = urllib.request.Request(url, method="GET")
        with urllib.request.urlopen(req, timeout=5) as resp:
            self.assertEqual(resp.status, 200)
            self.assertEqual(resp.headers.get("Content-Type"), "video/mp4")
            self.assertEqual(resp.headers.get("Accept-Ranges"), "bytes")
            self.assertEqual(resp.headers.get("transferMode.dlna.org"), "Streaming")
            self.assertIn("DLNA.ORG_PN=AVC_MP4_HP_HD_AAC", resp.headers.get("contentFeatures.dlna.org", ""))
            body = resp.read()
            self.assertEqual(len(body), len(self.server.synthetic_mp4_bytes))
            self.assertEqual(body[4:8], b"ftyp")

        head_req = urllib.request.Request(url, method="HEAD")
        with urllib.request.urlopen(head_req, timeout=5) as resp:
            self.assertEqual(resp.status, 200)
            self.assertEqual(resp.headers.get("Content-Length"), str(len(self.server.synthetic_mp4_bytes)))
            body = resp.read()
            self.assertEqual(len(body), 0)

    def test_synthetic_mp4_range_206(self):
        url = f"{self.base_url}/synthetic/mp4"
        req = urllib.request.Request(url, headers={"Range": "bytes=100-199"}, method="GET")
        with urllib.request.urlopen(req, timeout=5) as resp:
            self.assertEqual(resp.status, 206)
            self.assertEqual(resp.headers.get("Content-Range"), f"bytes 100-199/{len(self.server.synthetic_mp4_bytes)}")
            self.assertEqual(resp.headers.get("Content-Length"), "100")
            self.assertEqual(resp.headers.get("transferMode.dlna.org"), "Streaming")
            body = resp.read()
            self.assertEqual(len(body), 100)
            self.assertEqual(body, self.server.synthetic_mp4_bytes[100:200])

    def test_synthetic_hls_endpoints(self):
        url = f"{self.base_url}/synthetic/hls/master.m3u8"
        with urllib.request.urlopen(url, timeout=5) as resp:
            self.assertEqual(resp.status, 200)
            self.assertEqual(resp.headers.get("Content-Type"), "application/vnd.apple.mpegurl")
            self.assertEqual(resp.headers.get("transferMode.dlna.org"), "Streaming")
            content = resp.read().decode("utf-8")
            self.assertTrue(content.startswith("#EXTM3U"))
            self.assertIn("segment_0.ts", content)

        ts_url = f"{self.base_url}/synthetic/hls/segment_0.ts"
        with urllib.request.urlopen(ts_url, timeout=5) as resp:
            self.assertEqual(resp.status, 200)
            self.assertEqual(resp.headers.get("Content-Type"), "video/mp2t")
            self.assertEqual(resp.headers.get("transferMode.dlna.org"), "Streaming")
            ts_body = resp.read()
            self.assertEqual(ts_body[0], 0x47)

    def test_api_telemetry_endpoint(self):
        _ = urllib.request.urlopen(f"{self.base_url}/synthetic/mp4", timeout=5).read()

        # El servidor registra el evento después de responder
        deadline = time.time() + 2
        while not self.server.telemetry_logger.get_events() and time.time() < deadline:
            time.sleep(0.01)

        tel_url = f"{self.base_url}/api/telemetry"
        with urllib.request.urlopen(tel_url, timeout=5) as resp:
            self.assertEqual(resp.status, 200)
            data = json.loads(resp.read().decode("utf-8"))
            self.assertTrue(isinstance(data, list))
            self.assertTrue(len(data) >= 1)
            self.assertEqual(data[-1]["path"], "/synthetic/mp4")


class TestReverseProxyWithHeaderInjection(unittest.TestCase):
    """Verifies reverse proxy header injection, mock sessions, Range 206, and HEAD fallback."""

    def setUp(self):
        self.server = dlna_tester.LocalStreamServer(host="127.0.0.1", port=0, advertise_ip="127.0.0.1")
        self.server.start()
        self.base_url = self.server.get_base_url()

    def tearDown(self):
        self.server.stop()

    def test_proxy_mock_session_range_206(self):
        mock_payload = b"X" * 5000
        config = dlna_tester.ProxySessionConfig(
            session_id="mock_session_1",
            mock_response_code=206,
            mock_body=mock_payload,
            override_content_type="video/mp4",
            dlna_headers_enabled=True,
            mock_headers={"X-Custom-Test": "Passed"}
        )
        self.server.register_session(config)

        url = f"{self.base_url}/proxy/stream?session=mock_session_1"
        req = urllib.request.Request(url, headers={"Range": "bytes=500-999"}, method="GET")
        with urllib.request.urlopen(req, timeout=5) as resp:
            self.assertEqual(resp.status, 206)
            self.assertEqual(resp.headers.get("Content-Range"), "bytes 500-999/5000")
            self.assertEqual(resp.headers.get("Content-Length"), "500")
            self.assertEqual(resp.headers.get("Content-Type"), "video/mp4")
            self.assertEqual(resp.headers.get("transferMode.dlna.org"), "Streaming")
            self.assertEqual(resp.headers.get("X-Custom-Test"), "Passed")
            body = resp.read()
            self.assertEqual(len(body), 500)
            self.assertEqual(body, b"X" * 500)

    def test_proxy_rechaza_esquemas_que_no_son_http(self):
        for path in ("/proxy/stream", "/proxy/hls"):
            for method in ("GET", "HEAD"):
                req = urllib.request.Request(f"{self.base_url}{path}?url=file:///no/existe", method=method)
                with self.assertRaises(urllib.error.HTTPError) as ctx:
                    urllib.request.urlopen(req, timeout=5)
                self.assertEqual(ctx.exception.code, 400, (path, method))

    def test_url_de_la_consulta_gana_a_la_de_la_sesion(self):
        self.server.register_session(dlna_tester.ProxySessionConfig(
            session_id="s55", upstream_url="file:///la-de-la-sesion"))
        for path in ("/proxy/stream", "/proxy/hls"):
            url = f"{self.base_url}{path}?session=s55&url={self.base_url.replace(':', '%3A')}%2Fsynthetic%2Fhls%2Fmaster.m3u8"
            with urllib.request.urlopen(url, timeout=5) as resp:
                self.assertIn(b"segment_0.ts", resp.read(), path)

    def test_corte_del_origen_no_escribe_otra_respuesta(self):
        upstream = _mock_http_response(headers={"Content-Type": "video/mp4"})
        upstream.read.side_effect = [b"abc", TimeoutError("timed out")]
        real_urlopen = urllib.request.urlopen

        def fake(req, *args, **kwargs):
            if "origen.invalid" in req.full_url and self.base_url not in req.full_url:
                return upstream
            return real_urlopen(req, *args, **kwargs)

        with patch("urllib.request.urlopen", side_effect=fake):
            url = f"{self.base_url}/proxy/stream?url=http%3A%2F%2Forigen.invalid%2Fv.mp4"
            with urllib.request.urlopen(urllib.request.Request(url), timeout=5) as resp:
                self.assertEqual(resp.read(), b"abc")
        deadline = time.time() + 2
        while not self.server.telemetry_logger.get_events() and time.time() < deadline:
            time.sleep(0.01)
        event = self.server.telemetry_logger.get_events()[-1]
        self.assertEqual(event.status_code, 200)
        self.assertIn("timed out", event.error_message)

    def test_proxy_stream_synthetic_head_fallback(self):
        class MockUpstreamHandler(BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                pass
            def do_HEAD(self):
                self.send_response(405)
                self.end_headers()
            def do_GET(self):
                range_hdr = self.headers.get("Range")
                if range_hdr == "bytes=0-0":
                    self.send_response(206)
                    self.send_header("Content-Type", "video/mp4")
                    self.send_header("Content-Range", "bytes 0-0/987654")
                    self.send_header("Content-Length", "1")
                    self.send_header("Accept-Ranges", "bytes")
                    self.end_headers()
                    self.wfile.write(b"0")
                else:
                    self.send_response(200)
                    self.end_headers()

        upstream = ThreadingHTTPServer(("127.0.0.1", 0), MockUpstreamHandler)
        up_port = upstream.server_address[1]
        up_thread = threading.Thread(target=upstream.serve_forever, daemon=True)
        up_thread.start()

        try:
            upstream_url = f"http://127.0.0.1:{up_port}/video.mp4"
            proxy_url = f"{self.base_url}/proxy/stream?url={urllib.parse.quote(upstream_url, safe='')}"

            req = urllib.request.Request(proxy_url, method="HEAD")
            with urllib.request.urlopen(req, timeout=5) as resp:
                self.assertEqual(resp.status, 200)
                self.assertEqual(resp.headers.get("Content-Length"), "987654")
                self.assertEqual(resp.headers.get("Content-Type"), "video/mp4")
                self.assertEqual(resp.headers.get("transferMode.dlna.org"), "Streaming")
                body = resp.read()
                self.assertEqual(len(body), 0)
        finally:
            upstream.shutdown()
            upstream.server_close()


class TestBombardmentEngineSuites(unittest.TestCase):
    """Verifies matrix generation, automated test execution, and report generation."""

    def test_build_test_cases_all(self):
        client = dlna_tester.DlnaClient(av_transport_url="http://tv/control")
        engine = dlna_tester.BombardmentEngine(client=client)
        cases = engine.build_test_cases(modes=["all"])
        self.assertEqual(len(cases), 47)
        suites = {c["suite"] for c in cases}
        self.assertEqual(len(suites), 6)
        self.assertIn("1_MIME_Permutations", suites)
        self.assertIn("2_DLNA_Profiles", suites)
        self.assertIn("3_DLNA_Flags", suites)
        self.assertIn("4_DIDL_Classes", suites)
        self.assertIn("5_Server_Headers", suites)
        self.assertIn("6_ThirdParty_Delivery", suites)

    def test_build_test_cases_quick(self):
        client = dlna_tester.DlnaClient(av_transport_url="http://tv/control")
        engine = dlna_tester.BombardmentEngine(client=client)
        cases = engine.build_test_cases(quick=True)
        self.assertEqual(len(cases), 9)
        tids = [c["id"] for c in cases]
        self.assertIn("T1.01", tids)
        self.assertIn("T1.11", tids)

    def test_run_test_case_mime_rejection(self):
        client = dlna_tester.DlnaClient(av_transport_url="http://tv/control")
        engine = dlna_tester.BombardmentEngine(client=client)

        tc = {
            "id": "T1.11",
            "suite": "1_MIME_Permutations",
            "name": "MIME: application/vnd.apple.mpegurl",
            "description": "Standard HLS rejection",
            "mime": "application/vnd.apple.mpegurl",
            "variant": "hls",
            "protocol_info": None,
            "expected_soap_success": False
        }

        with patch.object(client, "stop", return_value={"status_code": 200, "success": True}), \
             patch.object(client, "set_av_transport_uri", return_value={"status_code": 500, "is_fault": True, "error_code": 714}):
            res = engine.run_test_case(tc)
            self.assertEqual(res["terminal_classification"], "STATE_MIME_REJECTED")
            self.assertFalse(res["success"])

    def test_run_test_case_playback_active(self):
        client = dlna_tester.DlnaClient(av_transport_url="http://tv/control")
        engine = dlna_tester.BombardmentEngine(client=client)

        tc = {
            "id": "T1.01",
            "suite": "1_MIME_Permutations",
            "name": "MIME: video/mp4",
            "description": "Baseline MP4",
            "mime": "video/mp4",
            "variant": "full",
            "protocol_info": None,
            "expected_soap_success": True
        }

        with patch.object(client, "stop", return_value={"status_code": 200, "success": True}), \
             patch.object(client, "set_av_transport_uri", return_value={"status_code": 200, "is_fault": False}), \
             patch.object(client, "get_transport_info", side_effect=[
                 {"args": {"CurrentTransportState": "STOPPED", "CurrentTransportStatus": "OK"}},
                 {"args": {"CurrentTransportState": "PLAYING", "CurrentTransportStatus": "OK"}}
             ]), \
             patch.object(client, "play", return_value={"status_code": 200, "is_fault": False}):
            res = engine.run_test_case(tc, poll_timeout=0.5, poll_interval=0.01)
            self.assertEqual(res["terminal_classification"], "STATE_PLAYBACK_ACTIVE")
            self.assertTrue(res["success"])

    def test_bombardment_report_generation(self):
        client = dlna_tester.DlnaClient(av_transport_url="http://tv/control")
        engine = dlna_tester.BombardmentEngine(client=client)
        engine.results = [
            {
                "test_id": "T1.01",
                "suite": "1_MIME_Permutations",
                "name": "Baseline MP4",
                "description": "Tests MP4",
                "mime": "video/mp4",
                "soap_results": {"set_uri": {"status_code": 200, "error_code": None}},
                "state_transitions": [{"elapsed_s": 0.1, "state": "STOPPED", "status": "OK"}, {"elapsed_s": 0.5, "state": "PLAYING", "status": "OK"}],
                "http_telemetry": {"method": "GET", "path": "/synthetic/mp4", "status_sent": 206, "bytes_transferred": 1000},
                "terminal_classification": "STATE_PLAYBACK_ACTIVE",
                "success": True
            },
            {
                "test_id": "T1.11",
                "suite": "1_MIME_Permutations",
                "name": "HLS Apple MIME",
                "description": "Tests HLS 714",
                "mime": "application/vnd.apple.mpegurl",
                "soap_results": {"set_uri": {"status_code": 500, "error_code": 714}},
                "state_transitions": [],
                "http_telemetry": {},
                "terminal_classification": "STATE_MIME_REJECTED",
                "success": False
            }
        ]

        md = engine.generate_markdown_report()
        self.assertIn("# DLNA Format & Protocol Bombardment Report", md)
        self.assertIn("STATE_PLAYBACK_ACTIVE", md)
        self.assertIn("STATE_MIME_REJECTED", md)

        j_data = engine.generate_json_report()
        self.assertEqual(j_data["total_tests"], 2)
        self.assertEqual(j_data["passed_tests"], 1)
        self.assertEqual(j_data["failed_tests"], 1)

        import tempfile
        with tempfile.TemporaryDirectory() as tmpdir:
            out_md = os.path.join(tmpdir, "test_report.md")
            engine.save_reports(out_md)
            self.assertTrue(os.path.exists(out_md))
            out_json = os.path.join(tmpdir, "test_report.json")
            self.assertTrue(os.path.exists(out_json))


# =====================================================================
# Challenger 1 Defect Remediation Test Suite
# =====================================================================

class MockUpstreamHttpServer:
    """Mock upstream server for reverse proxy testing."""
    def __init__(self):
        self.received_requests = []
        self._lock = threading.Lock()
        self.response_behavior = {}
        self.httpd = None
        self.thread = None
        self.port = 0

    def start(self):
        server = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                pass

            def do_HEAD(self):
                server._handle(self, is_head=True)

            def do_GET(self):
                server._handle(self, is_head=False)

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.httpd.daemon_threads = True
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def stop(self):
        if self.httpd:
            self.httpd.shutdown()
            self.httpd.server_close()
            self.httpd = None

    def set_behavior(self, path: str, status: int = 200, headers: dict = None,
                     body: bytes = b"", head_status: int = None):
        with self._lock:
            self.response_behavior[path] = {
                "status": status,
                "head_status": head_status if head_status is not None else status,
                "headers": headers or {},
                "body": body,
            }

    def _handle(self, handler, is_head: bool):
        with self._lock:
            self.received_requests.append({
                "method": handler.command,
                "path": handler.path,
                "headers": {k: v for k, v in handler.headers.items()}
            })
            parsed = urlparse(handler.path)
            behavior = self.response_behavior.get(parsed.path, {
                "status": 200,
                "head_status": 200,
                "headers": {"Content-Type": "video/mp4", "Content-Length": "100"},
                "body": b"X" * 100
            })

        status = behavior["head_status"] if is_head else behavior["status"]
        body = behavior["body"]
        headers = dict(behavior["headers"])

        handler.send_response(status)
        for k, v in headers.items():
            handler.send_header(k, v)
        handler.end_headers()
        if not is_head and body:
            handler.wfile.write(body)


class TestChallengerRemediations(unittest.TestCase):
    """Verifies all 5 defect remediations identified by Challenger 1."""

    @classmethod
    def setUpClass(cls):
        cls.mock_upstream = MockUpstreamHttpServer()
        cls.mock_upstream.start()
        cls.server = dlna_tester.LocalStreamServer(host="127.0.0.1", port=0, advertise_ip="127.0.0.1")
        cls.server.start()
        cls.base_url = cls.server.get_base_url()

    @classmethod
    def tearDownClass(cls):
        cls.server.stop()
        cls.mock_upstream.stop()

    def setUp(self):
        self.mock_upstream.received_requests.clear()
        self.mock_upstream.response_behavior.clear()

    def _wait_for_telemetry_event(self, min_timestamp: float = 0.0, timeout: float = 1.0):
        start = time.time()
        while time.time() - start < timeout:
            with self.server.telemetry_logger._lock:
                if self.server.telemetry_logger._events:
                    latest = self.server.telemetry_logger._events[-1]
                    if latest.timestamp >= min_timestamp:
                        return latest
            time.sleep(0.02)
        with self.server.telemetry_logger._lock:
            return self.server.telemetry_logger._events[-1] if self.server.telemetry_logger._events else None

    # --- Defect 1: URLError / Timeout -> 502/504 Bad Gateway ---

    def test_defect1_upstream_connection_refused_returns_502_bad_gateway(self):
        """Unreachable upstream port must return HTTP 502 Bad Gateway instead of dropping TCP connection."""
        t0 = time.time()
        unreachable_url = "http://127.0.0.1:1/nonexistent.mp4"
        proxy_url = f"{self.base_url}/proxy/stream?url={quote(unreachable_url, safe='')}"

        try:
            urllib.request.urlopen(proxy_url, timeout=5.0)
            self.fail("Expected HTTPError 502 Bad Gateway")
        except urllib.error.HTTPError as he:
            self.assertEqual(he.code, 502)
            body = he.read().decode("utf-8")
            self.assertIn("Bad Gateway", body)
            self.assertIn("text/plain", he.headers.get("Content-Type", ""))
            # Verify telemetry logged status_code 502
            last_event = self._wait_for_telemetry_event(min_timestamp=t0)
            self.assertIsNotNone(last_event)
            self.assertEqual(last_event.status_code, 502)

    def test_defect1_upstream_head_connection_refused_returns_502(self):
        """HEAD request to unreachable upstream returns HTTP 502."""
        t0 = time.time()
        unreachable_url = "http://127.0.0.1:1/nonexistent.mp4"
        proxy_url = f"{self.base_url}/proxy/stream?url={quote(unreachable_url, safe='')}"

        req = urllib.request.Request(proxy_url, method="HEAD")
        try:
            urllib.request.urlopen(req, timeout=5.0)
            self.fail("Expected HTTPError 502 Bad Gateway")
        except urllib.error.HTTPError as he:
            self.assertEqual(he.code, 502)
            last_event = self._wait_for_telemetry_event(min_timestamp=t0)
            self.assertIsNotNone(last_event)
            self.assertEqual(last_event.status_code, 502)

    def test_defect1_upstream_timeout_returns_504_gateway_timeout(self):
        """Upstream timeout must return HTTP 504 Gateway Timeout."""
        orig_urlopen = urllib.request.urlopen

        def mock_urlopen_selective(req, *args, **kwargs):
            url = req.full_url if hasattr(req, "full_url") else str(req)
            if url.startswith("http://simulate_timeout"):
                raise socket.timeout("Connection timed out")
            return orig_urlopen(req, *args, **kwargs)

        t0 = time.time()
        with patch("urllib.request.urlopen", side_effect=mock_urlopen_selective):
            proxy_url = f"{self.base_url}/proxy/stream?url={quote('http://simulate_timeout/video.mp4', safe='')}"
            try:
                urllib.request.urlopen(proxy_url, timeout=5.0)
                self.fail("Expected HTTPError 504 Gateway Timeout")
            except urllib.error.HTTPError as he:
                self.assertEqual(he.code, 504)
                body = he.read().decode("utf-8")
                self.assertIn("Gateway Timeout", body)
                last_event = self._wait_for_telemetry_event(min_timestamp=t0)
                self.assertIsNotNone(last_event)
                self.assertEqual(last_event.status_code, 504)

    def test_defect1_proxy_hls_unreachable_returns_502(self):
        """Proxy HLS returns 502 on unreachable upstream."""
        t0 = time.time()
        unreachable_url = "http://127.0.0.1:1/live.m3u8"
        proxy_url = f"{self.base_url}/proxy/hls?url={quote(unreachable_url, safe='')}"
        try:
            urllib.request.urlopen(proxy_url, timeout=5.0)
            self.fail("Expected HTTPError 502")
        except urllib.error.HTTPError as he:
            self.assertEqual(he.code, 502)
            last_event = self._wait_for_telemetry_event(min_timestamp=t0)
            self.assertIsNotNone(last_event)
            self.assertEqual(last_event.status_code, 502)

    def test_defect1_proxy_hls_timeout_returns_504(self):
        """Proxy HLS returns 504 on upstream timeout."""
        orig_urlopen = urllib.request.urlopen

        def mock_urlopen_selective(req, *args, **kwargs):
            url = req.full_url if hasattr(req, "full_url") else str(req)
            if url.startswith("http://simulate_timeout"):
                raise TimeoutError("Request timed out")
            return orig_urlopen(req, *args, **kwargs)

        t0 = time.time()
        with patch("urllib.request.urlopen", side_effect=mock_urlopen_selective):
            timeout_hls_url = f"{self.base_url}/proxy/hls?url={quote('http://simulate_timeout/live.m3u8', safe='')}"
            try:
                urllib.request.urlopen(timeout_hls_url, timeout=5.0)
                self.fail("Expected HTTPError 504")
            except urllib.error.HTTPError as he:
                self.assertEqual(he.code, 504)
                last_event = self._wait_for_telemetry_event(min_timestamp=t0)
                self.assertIsNotNone(last_event)
                self.assertEqual(last_event.status_code, 504)

    # --- Defect 2: Prevent duplicate/conflicting Content-Type, Server, Date headers ---

    def test_defect2_no_duplicate_content_type_server_date_headers(self):
        """Proxy must not emit duplicate Content-Type, Server, or Date headers."""
        self.mock_upstream.set_behavior(
            "/dup_test.mp4",
            status=200,
            headers={
                "Content-Type": "video/mp4",
                "Server": "UpstreamServer/1.0",
                "Date": "Sun, 01 Jan 2026 00:00:00 GMT",
                "Content-Length": "20",
                "transferMode.dlna.org": "Streaming"
            },
            body=b"01234567890123456789"
        )
        up_url = f"http://127.0.0.1:{self.mock_upstream.port}/dup_test.mp4"
        proxy_url = f"{self.base_url}/proxy/stream?url={quote(up_url, safe='')}"

        req = urllib.request.Request(proxy_url)
        with urllib.request.urlopen(req, timeout=5.0) as resp:
            ct_headers = resp.headers.get_all("Content-Type")
            self.assertEqual(len(ct_headers), 1, f"Expected 1 Content-Type header, got {len(ct_headers)}: {ct_headers}")
            self.assertEqual(ct_headers[0], "video/mp4")

            srv_headers = resp.headers.get_all("Server")
            self.assertEqual(len(srv_headers), 1, f"Expected 1 Server header, got {len(srv_headers)}: {srv_headers}")

            date_headers = resp.headers.get_all("Date")
            self.assertEqual(len(date_headers), 1, f"Expected 1 Date header, got {len(date_headers)}: {date_headers}")

            tm_headers = resp.headers.get_all("transferMode.dlna.org")
            self.assertEqual(len(tm_headers), 1, f"Expected 1 transferMode.dlna.org header, got {len(tm_headers)}")

    def test_defect2_override_content_type_replaces_upstream_cleanly(self):
        """Session override_content_type must cleanly replace upstream Content-Type without emitting two headers."""
        self.mock_upstream.set_behavior(
            "/override_test.mp4",
            status=200,
            headers={"Content-Type": "video/mp4", "Content-Length": "10"},
            body=b"1234567890"
        )
        up_url = f"http://127.0.0.1:{self.mock_upstream.port}/override_test.mp4"
        sess_cfg = dlna_tester.ProxySessionConfig(
            session_id="override_test_sess",
            upstream_url=up_url,
            override_content_type="video/vnd.dlna.mpeg-tts"
        )
        self.server.register_session(sess_cfg)
        proxy_url = f"{self.base_url}/proxy/stream?session=override_test_sess"

        with urllib.request.urlopen(proxy_url, timeout=5.0) as resp:
            ct_headers = resp.headers.get_all("Content-Type")
            self.assertEqual(len(ct_headers), 1, f"Expected exactly 1 Content-Type header, got: {ct_headers}")
            self.assertEqual(ct_headers[0], "video/vnd.dlna.mpeg-tts")
            self.assertNotIn("video/mp4", ct_headers)

    def test_defect2_head_request_no_duplicate_headers(self):
        """HEAD requests through proxy must also emit single Content-Type, Server, and Date headers."""
        self.mock_upstream.set_behavior(
            "/head_dup.mp4",
            status=200,
            headers={"Content-Type": "video/mp4", "Server": "Upstream/2.0", "Date": "Mon, 02 Jan 2026 00:00:00 GMT"},
            body=b"HEAD_DATA"
        )
        up_url = f"http://127.0.0.1:{self.mock_upstream.port}/head_dup.mp4"
        proxy_url = f"{self.base_url}/proxy/stream?url={quote(up_url, safe='')}"

        req = urllib.request.Request(proxy_url, method="HEAD")
        with urllib.request.urlopen(req, timeout=5.0) as resp:
            self.assertEqual(len(resp.headers.get_all("Content-Type")), 1)
            self.assertEqual(len(resp.headers.get_all("Server")), 1)
            self.assertEqual(len(resp.headers.get_all("Date")), 1)

    # --- Defect 3: Case-insensitive HLS extension matching (.lower().endswith('.m3u8')) ---

    def test_defect3_case_insensitive_hls_m3u8_extension_rewriting(self):
        """HLS rewriter must match .m3u8 extensions case-insensitively (.M3U8, .M3u8)."""
        playlist = (
            "#EXTM3U\n"
            "#EXT-X-VERSION:3\n"
            "#EXT-X-STREAM-INF:BANDWIDTH=1200000\n"
            "variant_1080p.M3U8\n"
            "#EXT-X-STREAM-INF:BANDWIDTH=800000\n"
            "variant_720p.M3u8?token=xyz\n"
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",URI=\"audio_en.M3U8\"\n"
            "#EXT-X-KEY:METHOD=AES-128,URI=\"enc.KEY\"\n"
            "segment_0.TS\n"
        )
        rewritten = dlna_tester.rewrite_hls_playlist(
            playlist,
            upstream_url="http://origin.example.com/live/master.m3u8",
            proxy_base="http://127.0.0.1:8080",
            session_id="s_hls_case"
        )
        lines = rewritten.splitlines()

        # Both uppercase variants must route to /proxy/hls
        self.assertTrue(any("/proxy/hls?session=s_hls_case&url=" in l and "variant_1080p.M3U8" in l for l in lines),
                        "Uppercase .M3U8 line must route to /proxy/hls")
        self.assertTrue(any("/proxy/hls?session=s_hls_case&url=" in l and "variant_720p.M3u8" in l for l in lines),
                        "Mixed-case .M3u8 line must route to /proxy/hls")
        # EXT-X-MEDIA tag with .M3U8 must route to /proxy/hls
        self.assertTrue(any("/proxy/hls?session=s_hls_case&url=" in l and "audio_en.M3U8" in l for l in lines),
                        "EXT-X-MEDIA .M3U8 must route to /proxy/hls")
        # Key and segment must route to /proxy/stream
        self.assertTrue(any("/proxy/stream?session=s_hls_case&url=" in l and "enc.KEY" in l for l in lines),
                        "Key file must route to /proxy/stream")
        self.assertTrue(any("/proxy/stream?session=s_hls_case&url=" in l and "segment_0.TS" in l for l in lines),
                        "TS segment must route to /proxy/stream")

    # --- Defect 4: Query parameter anti-hotlinking headers ingestion in /proxy/hls ---

    def test_defect4_proxy_hls_ingests_anti_hotlinking_query_parameters(self):
        """Direct queries to /proxy/hls must forward referer, origin, cookie, user_agent to upstream."""
        m3u8_content = "#EXTM3U\n#EXTINF:10.0,\nchunk_0.ts\n"
        self.mock_upstream.set_behavior(
            "/live/manifest.m3u8",
            status=200,
            headers={"Content-Type": "application/vnd.apple.mpegurl", "Content-Length": str(len(m3u8_content))},
            body=m3u8_content.encode("utf-8")
        )
        up_url = f"http://127.0.0.1:{self.mock_upstream.port}/live/manifest.m3u8"
        proxy_url = (
            f"{self.base_url}/proxy/hls"
            f"?url={quote(up_url, safe='')}"
            f"&referer={quote('http://videos.example/watch/123', safe='')}"
            f"&origin={quote('http://videos.example', safe='')}"
            f"&cookie={quote('session_token=abc987xyz', safe='')}"
            f"&user_agent={quote('SmartPlayer/3.1', safe='')}"
        )

        req = urllib.request.Request(proxy_url)
        with urllib.request.urlopen(req, timeout=5.0) as resp:
            self.assertEqual(resp.status, 200)
            data = resp.read().decode("utf-8")
            self.assertIn("#EXTM3U", data)

        # Verify headers reached upstream
        self.assertGreaterEqual(len(self.mock_upstream.received_requests), 1)
        up_req = self.mock_upstream.received_requests[-1]
        headers_recv = up_req["headers"]
        self.assertEqual(headers_recv.get("Referer"), "http://videos.example/watch/123")
        self.assertEqual(headers_recv.get("Origin"), "http://videos.example")
        self.assertEqual(headers_recv.get("Cookie"), "session_token=abc987xyz")
        self.assertEqual(headers_recv.get("User-Agent"), "SmartPlayer/3.1")

    # --- Defect 5: Content-Range header emission on HTTP 416 responses ---

    def test_defect5_synthetic_mp4_out_of_bounds_range_emits_content_range_416(self):
        """Synthetic MP4 must emit Content-Range: bytes */<len> when returning 416."""
        url = f"{self.base_url}/synthetic/mp4"
        req = urllib.request.Request(url, headers={"Range": "bytes=999999-999999"})
        try:
            urllib.request.urlopen(req, timeout=5.0)
            self.fail("Expected HTTPError 416")
        except urllib.error.HTTPError as he:
            self.assertEqual(he.code, 416)
            expected_cr = f"bytes */{len(self.server.synthetic_mp4_bytes)}"
            self.assertEqual(he.headers.get("Content-Range"), expected_cr)

    def test_defect5_synthetic_ts_out_of_bounds_range_emits_content_range_416(self):
        """Synthetic TS segment must emit Content-Range: bytes */<len> when returning 416."""
        url = f"{self.base_url}/synthetic/hls/segment_0.ts"
        req = urllib.request.Request(url, headers={"Range": "bytes=999999-999999"})
        try:
            urllib.request.urlopen(req, timeout=5.0)
            self.fail("Expected HTTPError 416")
        except urllib.error.HTTPError as he:
            self.assertEqual(he.code, 416)
            expected_cr = f"bytes */{len(self.server.synthetic_ts_bytes)}"
            self.assertEqual(he.headers.get("Content-Range"), expected_cr)

    def test_defect5_mock_stream_out_of_bounds_range_emits_content_range_416(self):
        """Proxy stream mock mode must emit Content-Range: bytes */<len> on 416."""
        body = b"0123456789" * 10  # 100 bytes
        sess_cfg = dlna_tester.ProxySessionConfig(
            session_id="mock_range_416_sess",
            mock_response_code=200,
            mock_body=body
        )
        self.server.register_session(sess_cfg)
        url = f"{self.base_url}/proxy/stream?session=mock_range_416_sess"
        req = urllib.request.Request(url, headers={"Range": "bytes=5000-6000"})
        try:
            urllib.request.urlopen(req, timeout=5.0)
            self.fail("Expected HTTPError 416")
        except urllib.error.HTTPError as he:
            self.assertEqual(he.code, 416)
            self.assertEqual(he.headers.get("Content-Range"), f"bytes */{len(body)}")

    def test_defect5_upstream_proxy_416_forwards_content_range(self):
        """Proxy must forward Content-Range from upstream on HTTP 416 for both GET and HEAD."""
        self.mock_upstream.set_behavior(
            "/out_of_bounds.mp4",
            status=416,
            head_status=416,
            headers={"Content-Range": "bytes */12345", "Content-Type": "text/html"},
            body=b"Range Not Satisfiable"
        )
        up_url = f"http://127.0.0.1:{self.mock_upstream.port}/out_of_bounds.mp4"
        proxy_url = f"{self.base_url}/proxy/stream?url={quote(up_url, safe='')}"

        # GET request
        try:
            urllib.request.urlopen(proxy_url, timeout=5.0)
            self.fail("Expected HTTPError 416 on GET")
        except urllib.error.HTTPError as he:
            self.assertEqual(he.code, 416)
            self.assertEqual(he.headers.get("Content-Range"), "bytes */12345")

        # HEAD request
        head_req = urllib.request.Request(proxy_url, method="HEAD")
        try:
            urllib.request.urlopen(head_req, timeout=5.0)
            self.fail("Expected HTTPError 416 on HEAD")
        except urllib.error.HTTPError as he:
            self.assertEqual(he.code, 416)
            self.assertEqual(he.headers.get("Content-Range"), "bytes */12345")


if __name__ == "__main__":
    unittest.main()


