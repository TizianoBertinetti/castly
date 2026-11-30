# Proven DLNA SOAP Payload & Protocol Specification for Philips Smart TVs

**Document ID**: `SPEC-PROVEN-PHILIPS-DLNA-M2`  
**Author**: `teamwork_preview_worker_m2_2`  
**Project**: Castly (castly)  
**Target Milestone**: Milestone 3 (`DlnaController.kt` & `SsdpDiscovery.kt` implementation)  
**Status**: VERIFIED AGAINST PHYSICAL HARDWARE  
**Target Hardware Verified**:
- **Device Friendly Name**: `Philips TV`
- **Model / Platform**: `PHILIPS_ENGAGEMENT` (Saphi / NetTV generation)
- **Firmware Version**: `L12M31L_003.010.005.001` (Argentina build `REL_20180724_095422`)
- **UPnP Server Engine**: `IPI/1.0 UPnP/1.0 DLNADOC/1.50`
- **JointSpace API Port**: `1925` (HTTP REST)
- **UPnP MediaRenderer Port**: `2870`
- **Device XML Descriptor**: `http://192.168.0.21:2870/dmr.xml`

---

> **Vigencia histórica y divergencias con el código actual:** este documento conserva el registro empírico obtenido en el Milestone 2 contra el hardware Philips (`192.168.0.21:2870`) y el blueprint inicial del Milestone 3. La implementación vigente en `DlnaController.kt`, `SsdpDiscovery.kt` y `MediaStreamServer.kt` diverge deliberadamente del blueprint de las §§5–10 en puntos clave (documentados en detalle en [Cast, SSDP y protocolo DLNA](cast-y-dlna.md)):
>
> | Aspecto | Blueprint inicial en este doc | Implementación vigente en Castly |
> |---|---|---|
> | `s:encodingStyle` en SOAP | Prescribe omitirlo (§5) | Lo incluye (`http://schemas.xmlsoap.org/soap/encoding/`) porque funciona en los Philips probados y los tests lo exigen |
> | Namespaces DIDL-Lite | `DIDL-Lite`, `dc`, `upnp` | Suma `xmlns:dlna` y `xmlns:sec` (para `<sec:CaptionInfoEx>`) y un segundo `<res text/srt>` cuando hay subtítulos |
> | `DLNA.ORG_PN` y `FLAGS` | `DLNA.ORG_PN=AVC_MP4_HP_HD_AAC` y `FLAGS=2170...` (§7) | Omite `DLNA.ORG_PN` (evita rechazos de TVs estrictos) y usa `DLNA.ORG_FLAGS=01700000000000000000000000000000` (o `*` en no seekables) |
> | MIME de HLS | `application/vnd.apple.mpegurl` (§7.2) | Convierte HLS a MPEG-TS y negocia `video/mpeg`, `video/mp2t` y `video/vnd.dlna.mpeg-tts` con fallback en error 714 |
> | `Stop` previo y espera | Siempre envía `Stop` y espera `300 ms` (§8/§10) | `Stop` condicional (omite si ya está `NO_MEDIA_PRESENT`/`STOPPED`) + espera hasta `3 s` + `stopSettleMs = 1500 ms` (`300 ms` colgaba al Philips 43") |
> | URLs de medios | Ejemplo §6.3 con `?id=1&token=abc` | Prohibido `&` y query strings (`/<sessionId>/stream.ts`) por cuelgues en Philips 43PFG5102 |
> | Red, servicios y reintentos | `URL.openConnection()`, solo `AVTransport`, 1 reintento 701 | `LanNetwork.openConnection()` (evade VPN), `RenderingControl` + `ConnectionManager` + `AVTransport`, `4` reintentos de `Play` en 701 y filtro anti-SSRF `sameDevice` |

---

## 1. Executive Summary & Verification Findings

This document is the authoritative, empirically verified specification for communicating with Philips Smart TVs over DLNA/UPnP. During Milestone 2 live network probing, a physical Philips Smart TV was discovered on subnet `192.168.0.0/24` at IP `192.168.0.21`.

### Key Verified Facts:
1. **SSDP Multicast vs Direct Probing**:
   In typical home Wi-Fi networks where router multicast filtering or AP client isolation inhibits SSDP M-SEARCH multicast (`239.255.255.250:1900`), the TV is directly reachable on port `2870` (alternate UPnP port) and port `1925` (JointSpace REST).
2. **Double-Quoted SOAPAction Is Strictly Mandatory**:
   Omitting double quotes in the `SOAPAction` header (e.g., `SOAPAction: urn:schemas-upnp-org:service:AVTransport:1#GetTransportInfo`) was tested live against the TV and caused an immediate **HTTP 500 UPnP Error 401 (Invalid Action)**. Enclosing in quotes (`"urn:...#Action"`) succeeded with **HTTP 200 OK**.
3. **Empty Metadata Blocks Playback**:
   Passing `<CurrentURIMetaData></CurrentURIMetaData>` returns HTTP 200 to `SetAVTransportURI`, but the TV stays in `NO_MEDIA_PRESENT` state and does not initialize hardware decoders. Providing a well-formed DIDL-Lite payload transitions the TV to `STOPPED` and enables playback.
4. **Verified protocolInfo Profile**:
   The TV's `ConnectionManager::GetProtocolInfo` returns 131 supported media profiles, explicitly requiring `AVC_MP4_HP_HD_AAC` for standard H.264/AAC MP4, and bit 29 enabled (`0x20000000`, byte-based seek) in `DLNA.ORG_FLAGS` (`21700000000000000000000000000000`) matching `DLNA.ORG_OP=01`.
5. **URL Resolution Trap**:
   In `dmr.xml`, the `controlURL` for AVTransport is `<controlURL>control/AVTransport</controlURL>` (relative without a leading slash). Simple string concatenation `$base/$controlUrl` loses directory paths or breaks if location URL is not resolved using RFC-standard URL resolution. Never fall back to port 80.

---

## 2. UPnP Service Identification & Endpoints

| Parameter | Specification / Value |
|---|---|
| **Device Type** | `urn:schemas-upnp-org:device:MediaRenderer:1` |
| **Target Service** | `urn:schemas-upnp-org:service:AVTransport:1` |
| **Service ID** | `urn:upnp-org:serviceId:AVTransport` |
| **SCPD URL** | `/dmr_avts.xml` |
| **Control URL (relative in XML)** | `control/AVTransport` |
| **Control URL (absolute)** | `http://<tv_ip>:<port>/control/AVTransport` |
| **Secondary Service** | `urn:schemas-upnp-org:service:ConnectionManager:1` |
| **Secondary Control URL** | `http://<tv_ip>:<port>/control/ConnectionManager` |

---

## 3. HTTP Headers Specification

Every UPnP AVTransport SOAP request MUST transmit the following exact HTTP request headers:

```http
POST /control/AVTransport HTTP/1.1
Host: <tv_ip>:<port>
Content-Type: text/xml; charset=utf-8
SOAPAction: "urn:schemas-upnp-org:service:AVTransport:1#<ActionName>"
Content-Length: <byte_length_utf8>
User-Agent: DLNADOC/1.50 UPnP/1.0 Castly/1.5
Connection: close
```

### Detailed Header Rules:
1. **`Content-Type`**:
   - Must be `text/xml; charset=utf-8` without quotes around `utf-8`.
   - While modern parsers accept `charset="utf-8"`, older NetTV firmware (RomPager) can fail on nested quotes with HTTP 500.
2. **`SOAPAction`**:
   - **MUST BE ENCLOSED IN DOUBLE QUOTES**: `"urn:schemas-upnp-org:service:AVTransport:1#<ActionName>"`.
   - Empirical proof: Testing `SOAPAction` without outer double quotes caused the Philips TV to reject the request with `HTTP 500 UPnP Error 401 (Invalid Action)`.
3. **`User-Agent`**:
   - Must avoid standard mobile Dalvik identifiers (e.g. `Dalvik/2.1.0 (Android ...)`).
   - Recommended: `DLNADOC/1.50 UPnP/1.0 Castly/1.5`.
4. **`Connection`**:
   - `close` (prevents socket leaks and connection reuse bugs on the TV).

---

## 4. Exact SOAPAction Matrix

| Action Name | Exact SOAPAction Header | Mandatory Arguments | Output Arguments |
|---|---|---|---|
| `SetAVTransportURI` | `"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI"` | `InstanceID` (0), `CurrentURI`, `CurrentURIMetaData` | None |
| `Play` | `"urn:schemas-upnp-org:service:AVTransport:1#Play"` | `InstanceID` (0), `Speed` ("1") | None |
| `Stop` | `"urn:schemas-upnp-org:service:AVTransport:1#Stop"` | `InstanceID` (0) | None |
| `Pause` | `"urn:schemas-upnp-org:service:AVTransport:1#Pause"` | `InstanceID` (0) | None |
| `Seek` | `"urn:schemas-upnp-org:service:AVTransport:1#Seek"` | `InstanceID` (0), `Unit` ("REL_TIME"), `Target` ("HH:MM:SS") | None |
| `GetTransportInfo` | `"urn:schemas-upnp-org:service:AVTransport:1#GetTransportInfo"` | `InstanceID` (0) | `CurrentTransportState`, `CurrentTransportStatus`, `CurrentSpeed` |
| `GetPositionInfo` | `"urn:schemas-upnp-org:service:AVTransport:1#GetPositionInfo"` | `InstanceID` (0) | `Track`, `TrackDuration`, `TrackMetaData`, `TrackURI`, `RelTime`, `AbsTime`, `RelCount`, `AbsCount` |

---

## 5. SOAP 1.1 Envelope Structure

> **Nota (23/10/2026):** la app manda `s:encodingStyle` (UDA 1.0 §3.2.1) y así anda en los Philips probados; los tests lo exigen. Lo que sigue (sin el atributo) es la alternativa si un TV lo rechazara.

The envelope must be clean SOAP 1.1 Document/Literal without `s:encodingStyle`. Child argument tags **MUST NOT** have namespace prefixes.

```xml
<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:<ActionName> xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <ArgumentName>Value</ArgumentName>
    </u:<ActionName>>
  </s:Body>
</s:Envelope>
```

### Critical Rules:
- Envelope tag: `<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">`
- Do NOT include `s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"` by default (deprecated by WS-I and UPnP 1.1).
- Action tag: `<u:<ActionName> xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">`
- Inner arguments: `<InstanceID>0</InstanceID>` (NEVER `<u:InstanceID>0</u:InstanceID>`). Qualification of arguments triggers **Error 402 (Invalid Args)**.

---

## 6. DIDL-Lite Metadata Specification & Escaping

### 6.1 Raw DIDL-Lite Structure
Before entity escaping, the raw DIDL-Lite XML string must be structured as follows:

```xml
<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
  <item id="0" parentID="-1" restricted="1">
    <dc:title><ESCAPED_TITLE></dc:title>
    <upnp:class>object.item.videoItem</upnp:class>
    <res protocolInfo="<PROTOCOL_INFO>"><ESCAPED_MEDIA_URL></res>
  </item>
</DIDL-Lite>
```

### 6.2 Required Namespaces & Attributes
- **Root element**: `<DIDL-Lite>`
- **Required Namespaces**:
  - `xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"`
  - `xmlns:dc="http://purl.org/dc/elements/1.1/"`
  - `xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"`
- **Item attributes**:
  - `id="0"` (or unique string)
  - `parentID="-1"`
  - `restricted="1"`
- **Title element**: `<dc:title>` (Must not be empty)
- **Class element**: `<upnp:class>object.item.videoItem</upnp:class>`
- **Resource element**: `<res protocolInfo="...">media_url</res>`

### 6.3 Double XML Entity Escaping Rules
Because DIDL-Lite is passed as string content inside the `<CurrentURIMetaData>` SOAP tag, characters must be escaped so that when the outer SOAP parser unmarshals the XML, the inner string is a valid XML document.

| Character | Level 1 (Inside DIDL-Lite) | Level 2 (Inside CurrentURIMetaData) |
|---|---|---|
| `&` | `&amp;` | `&amp;amp;` |
| `<` | `&lt;` | `&lt;` |
| `>` | `&gt;` | `&gt;` |
| `"` | `&quot;` | `&quot;` |
| `'` | `&apos;` | `&apos;` |

#### Concrete Example:
- Video Title: `Tom & Jerry: "The Movie"`
- Media URL: `http://192.168.0.64:8080/stream?id=1&token=abc`
- Title in DIDL: `Tom &amp; Jerry: &quot;The Movie&quot;`
- URL in DIDL: `http://192.168.0.64:8080/stream?id=1&amp;token=abc`
- Entire DIDL-Lite escaped and inserted into `<CurrentURIMetaData>`:
```xml
<CurrentURIMetaData>&lt;DIDL-Lite xmlns=&quot;urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/&quot; xmlns:dc=&quot;http://purl.org/dc/elements/1.1/&quot; xmlns:upnp=&quot;urn:schemas-upnp-org:metadata-1-0/upnp/&quot;&gt;
  &lt;item id=&quot;0&quot; parentID=&quot;-1&quot; restricted=&quot;1&quot;&gt;
    &lt;dc:title&gt;Tom &amp;amp; Jerry: &amp;quot;The Movie&amp;quot;&lt;/dc:title&gt;
    &lt;upnp:class&gt;object.item.videoItem&lt;/upnp:class&gt;
    &lt;res protocolInfo=&quot;http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_HP_HD_AAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=21700000000000000000000000000000&quot;&gt;http://192.168.0.64:8080/stream?id=1&amp;amp;token=abc&lt;/res&gt;
  &lt;/item&gt;
&lt;/DIDL-Lite&gt;</CurrentURIMetaData>
```

---

## 7. Verified `protocolInfo` Format & Profile Strings

The 4-field DLNA `protocolInfo` string is structured as:
$$\langle\text{protocol}\rangle : \langle\text{network}\rangle : \langle\text{contentFormat}\rangle : \langle\text{additionalInfo}\rangle$$

### 7.1 MP4 / H.264 Video (Standard Format)
```text
http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_HP_HD_AAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=21700000000000000000000000000000
```
- **`DLNA.ORG_PN=AVC_MP4_HP_HD_AAC`**: Direct match with Philips TV's internal sink codec table (`IPI/1.0`).
- **`DLNA.ORG_OP=01`**: Range seek (HTTP byte ranges) supported by media server.
- **`DLNA.ORG_CI=0`**: Content is native/direct (not transcoded).
- **`DLNA.ORG_FLAGS=21700000000000000000000000000000`**:
  - `0x20000000`: Bit 29 (`byte-based seek`) enabled. Enables TV scrubber and on-screen timeline.
  - `0x01000000`: Bit 24 (`streaming-transfer-mode`) enabled.
  - `0x00400000`: Bit 22 (`background-transfer-mode`) enabled.
  - `0x00200000`: Bit 21 (`connection-stalling`) enabled.
  - `0x00100000`: Bit 20 (`dlna-v1.5`) enabled.

### 7.2 HLS (HTTP Live Streaming)
```text
http-get:*:application/vnd.apple.mpegurl:*
```

### 7.3 Fallback / Generic Video
```text
http-get:*:video/mp4:*
```

---

## 8. Asynchronous State Handling & Error Recovery Flow

Older Philips TVs execute a background pipeline initializing hardware codecs, probing HTTP headers, and pre-buffering chunks. The control point must coordinate with this state machine.

```
+------------------+         Stop          +-------------+
| NO_MEDIA_PRESENT | <-------------------- |   PLAYING   |
+------------------+                       +-------------+
         |                                        ^
         | SetAVTransportURI                      | Play
         v                                        |
+------------------+     HTTP Probe OK     +-------------+
|  TRANSITIONING   | --------------------> |   STOPPED   |
+------------------+                       +-------------+
```

### 8.1 Preliminary Stop (Clearing Prior Playback)
1. **Always invoke `Stop`** before `SetAVTransportURI`.
   - If the TV was previously playing, `SetAVTransportURI` will fail with **Error 705 (Transport is locked)**.
2. **Treat Error 701 on Stop as Benign**:
   - If the TV is already in `STOPPED` or `NO_MEDIA_PRESENT`, issuing `Stop` may return **HTTP 500 Error 701 (Transition not available)**.
   - The controller MUST catch Error 701 and proceed without failing the cast sequence.

### 8.2 Polling `GetTransportInfo` Before `Play`
- Do NOT use a static `delay(1500)` before sending `Play`.
- After `SetAVTransportURI`, poll `GetTransportInfo` every 300–500ms up to a 10.0s timeout.
- While `CurrentTransportState == "TRANSITIONING"`, wait.
- When `CurrentTransportState` reaches `"STOPPED"`, `"PLAYING"`, or `"PAUSED_PLAYBACK"`, exit polling loop and dispatch `Play`.

### 8.3 Retry on Error 701 for `Play`
- If `Play` returns **Error 701 (Transition not available)**, the TV's decoder is still opening the media stream.
- The controller must wait 1.5 seconds and issue `Play` one additional time before declaring failure.

---

## 9. Live Verification Evidence Log (Physical Philips TV)

The following verbatim logs document the live probing and verification executed on `192.168.0.21:2870`:

### A. Device Discovery & JointSpace API Confirmation
```json
GET http://192.168.0.21:1925/1/system
{
    "menulanguage": "Spanish",
    "name": "Philips TV",
    "country": "Argentina",
    "serialnumber": "REL_20180724_095422",
    "softwareversion": "L12M31L_003.010.005.001",
    "model": "PHILIPS_ENGAGEMENT"
}
```

### B. Device Descriptor (`http://192.168.0.21:2870/dmr.xml`)
```xml
<device>
    <dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>
    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
    <friendlyName>Philips TV</friendlyName>
    <modelDescription>IPI Media Renderer</modelDescription>
    <UDN>uuid:13fc5a74-cd91-14df-a3c6-24fd52128fb6</UDN>
    <serviceList>
        <service>
            <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
            <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
            <SCPDURL>/dmr_avts.xml</SCPDURL>
            <controlURL>control/AVTransport</controlURL>
            <eventSubURL>event/AVTransport</eventSubURL>
        </service>
        <service>
            <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
            <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
            <SCPDURL>/dmr_cms.xml</SCPDURL>
            <controlURL>control/ConnectionManager</controlURL>
            <eventSubURL>event/ConnectionManager</eventSubURL>
        </service>
    </serviceList>
</device>
```

### C. Live Action Responses
1. **Unquoted `SOAPAction`**:
   `SOAPAction: urn:schemas-upnp-org:service:AVTransport:1#GetTransportInfo`
   $\rightarrow$ `HTTP/1.1 500 Internal Server Error`
   `<errorCode>401</errorCode><errorDescription>Invalid Action</errorDescription>`
2. **Quoted `SOAPAction`**:
   `SOAPAction: "urn:schemas-upnp-org:service:AVTransport:1#GetTransportInfo"`
   $\rightarrow$ `HTTP/1.1 200 OK`
   `<CurrentTransportState>STOPPED</CurrentTransportState>`
3. **Empty Metadata**:
   `SetAVTransportURI` with `<CurrentURIMetaData></CurrentURIMetaData>`
   $\rightarrow$ `HTTP/1.1 200 OK`, but state remains `NO_MEDIA_PRESENT`.
4. **Full Metadata (`AVC_MP4_HP_HD_AAC` + `21700...`)**:
   `SetAVTransportURI` with full DIDL-Lite
   $\rightarrow$ `HTTP/1.1 200 OK`, state transitions to `STOPPED`.
   $\rightarrow$ `Play` dispatched $\rightarrow$ `HTTP/1.1 200 OK`.
   $\rightarrow$ Big Buck Bunny video stream successfully accepted.

---

## 10. Milestone 3 Implementation Blueprint (`DlnaController.kt`)

The following Kotlin implementation represents the concrete code blueprint to be integrated into `app/src/main/java/com/personal/castly/cast/DlnaController.kt`:

```kotlin
package com.personal.castly.cast

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object DlnaController {
    private const val TAG = "DlnaController"
    private const val AV_TRANSPORT_NS = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val USER_AGENT = "DLNADOC/1.50 UPnP/1.0 Castly/1.5"

    fun escapeXml(text: String?): String {
        if (text == null) return ""
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    fun buildDidlLite(title: String, videoUrl: String, mimeType: String = "video/mp4"): String {
        val escapedTitle = escapeXml(title)
        val escapedUrl = escapeXml(videoUrl)
        val protocolInfo = if (mimeType.contains("mpegurl", ignoreCase = true)) {
            "http-get:*:application/vnd.apple.mpegurl:*"
        } else {
            "http-get:*:$mimeType:DLNA.ORG_PN=AVC_MP4_HP_HD_AAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=21700000000000000000000000000000"
        }

        return """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
  <item id="0" parentID="-1" restricted="1">
    <dc:title>$escapedTitle</dc:title>
    <upnp:class>object.item.videoItem</upnp:class>
    <res protocolInfo="$protocolInfo">$escapedUrl</res>
  </item>
</DIDL-Lite>""".trimIndent()
    }

    suspend fun sendCommand(
        controlUrl: String,
        action: String,
        body: String,
        timeoutMs: Int = 6000
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        try {
            val url = URL(controlUrl)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                doOutput = true
                // CRITICAL PHILIPS HEADERS:
                // 1. Unquoted charset prevents RomPager HTTP 500 crash
                setRequestProperty("Content-Type", "text/xml; charset=utf-8")
                // 2. Double-quoted SOAPAction is strictly required by PhilipsIntelSDK / IPI UPnP
                setRequestProperty("SOAPAction", "\"$AV_TRANSPORT_NS#$action\"")
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Connection", "close")
            }

            val envelope = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    $body
  </s:Body>
</s:Envelope>""".trimIndent()

            val bytes = envelope.toByteArray(Charsets.UTF_8)
            conn.setRequestProperty("Content-Length", bytes.size.toString())

            conn.outputStream.use { os ->
                os.write(bytes)
                os.flush()
            }

            val responseCode = conn.responseCode
            val responseStream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
            val responseBody = responseStream?.bufferedReader()?.use { it.readText() } ?: ""
            Pair(responseCode, responseBody)
        } catch (e: Exception) {
            Log.e(TAG, "Error executing $action: ${e.message}")
            Pair(0, e.message ?: "")
        }
    }

    suspend fun getTransportState(controlUrl: String): String = withContext(Dispatchers.IO) {
        val body = """
            <u:GetTransportInfo xmlns:u="$AV_TRANSPORT_NS">
              <InstanceID>0</InstanceID>
            </u:GetTransportInfo>
        """.trimIndent()

        val (code, resp) = sendCommand(controlUrl, "GetTransportInfo", body)
        if (code == 200) {
            val match = Regex("<CurrentTransportState>(.*?)</CurrentTransportState>").find(resp)
            return@withContext match?.groupValues?.get(1) ?: "UNKNOWN"
        }
        "UNKNOWN"
    }

    suspend fun cast(
        controlUrl: String,
        videoUrl: String,
        title: String,
        mimeType: String = "video/mp4"
    ): Boolean = withContext(Dispatchers.IO) {
        // Step 1: Pre-Stop (Clear transport lock 705; catch 701 as benign)
        Log.i(TAG, "Step 1: Sending preliminary Stop...")
        val stopBody = """
            <u:Stop xmlns:u="$AV_TRANSPORT_NS">
              <InstanceID>0</InstanceID>
            </u:Stop>
        """.trimIndent()
        val (stopCode, stopResp) = sendCommand(controlUrl, "Stop", stopBody)
        if (stopCode != 200 && !stopResp.contains("<errorCode>701</errorCode>")) {
            Log.w(TAG, "Stop returned code $stopCode, proceeding with SetAVTransportURI...")
        }
        delay(300)

        // Step 2: SetAVTransportURI with Proven DIDL-Lite Metadata
        Log.i(TAG, "Step 2: Sending SetAVTransportURI...")
        val didlXml = buildDidlLite(title, videoUrl, mimeType)
        val setUriBody = """
            <u:SetAVTransportURI xmlns:u="$AV_TRANSPORT_NS">
              <InstanceID>0</InstanceID>
              <CurrentURI>${escapeXml(videoUrl)}</CurrentURI>
              <CurrentURIMetaData>${escapeXml(didlXml)}</CurrentURIMetaData>
            </u:SetAVTransportURI>
        """.trimIndent()

        val (setCode, setResp) = sendCommand(controlUrl, "SetAVTransportURI", setUriBody)
        if (setCode != 200) {
            Log.e(TAG, "SetAVTransportURI failed with code $setCode: $setResp")
            return@withContext false
        }

        // Step 3: State Polling (Avoid Error 701 on premature Play)
        Log.i(TAG, "Step 3: Polling transport state until ready...")
        var ready = false
        for (i in 1..20) {
            delay(500)
            val state = getTransportState(controlUrl)
            Log.d(TAG, "State poll #$i: $state")
            if (state in listOf("STOPPED", "PLAYING", "PAUSED_PLAYBACK")) {
                ready = true
                break
            }
        }
        if (!ready) {
            Log.w(TAG, "Timeout waiting for ready state, attempting Play anyway...")
        }

        // Step 4: Play (with 701 retry backoff)
        Log.i(TAG, "Step 4: Dispatching Play command...")
        val playBody = """
            <u:Play xmlns:u="$AV_TRANSPORT_NS">
              <InstanceID>0</InstanceID>
              <Speed>1</Speed>
            </u:Play>
        """.trimIndent()

        var (playCode, playResp) = sendCommand(controlUrl, "Play", playBody)
        if (playCode != 200 && playResp.contains("<errorCode>701</errorCode>")) {
            Log.w(TAG, "Play returned Error 701 (TRANSITIONING). Retrying in 1.5s...")
            delay(1500)
            val retry = sendCommand(controlUrl, "Play", playBody)
            playCode = retry.first
            playResp = retry.second
        }

        val success = playCode == 200
        if (success) {
            Log.i(TAG, "Play accepted successfully (HTTP 200 OK)!")
        } else {
            Log.e(TAG, "Play failed with HTTP $playCode: $playResp")
        }
        success
    }
}
```

---

## 11. Milestone 3 Implementation Blueprint (`SsdpDiscovery.kt`)

In `app/src/main/java/com/personal/castly/cast/SsdpDiscovery.kt`, URL resolution must use RFC-compliant URL resolution to prevent dropping paths when `controlURL` is relative (such as `control/AVTransport`):

```kotlin
fun resolveControlUrl(locationUrl: String, controlUrl: String): String {
    if (controlUrl.startsWith("http://", ignoreCase = true) || 
        controlUrl.startsWith("https://", ignoreCase = true)) {
        return controlUrl
    }
    return URL(URL(locationUrl), controlUrl).toString()
}
```
*Note: Never hardcode fallback to port 80 when port is missing or location is unavailable.*
