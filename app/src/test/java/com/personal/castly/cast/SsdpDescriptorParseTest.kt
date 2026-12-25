package com.personal.castly.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Descriptor real de una Samsung 6 Series (tools/tv_profiles/samsung6/dmr.xml), donde
 * RenderingControl aparece ANTES que AVTransport. Con la regex vieja, los comandos de
 * AVTransport terminaban en el controlURL de RenderingControl.
 */
class SsdpDescriptorParseTest {

    private val samsungDescriptor = """
        <?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:sec="http://www.sec.co.kr/dlna">
          <device>
            <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
            <friendlyName>[TV] Samsung 6 Series (55)</friendlyName>
            <manufacturer>Samsung Electronics</manufacturer>
            <modelName>UE55MU6170U</modelName>
            <UDN>uuid:241f5305-7e7d-4ee3-a74a-5095ac5e942a</UDN>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
                <controlURL>/upnp/control/RenderingControl1</controlURL>
                <eventSubURL>/upnp/event/RenderingControl1</eventSubURL>
                <SCPDURL>/RenderingControl_1.xml</SCPDURL>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
                <controlURL>/upnp/control/ConnectionManager1</controlURL>
                <eventSubURL>/upnp/event/ConnectionManager1</eventSubURL>
                <SCPDURL>/ConnectionManager_1.xml</SCPDURL>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
                <controlURL>/upnp/control/AVTransport1</controlURL>
                <eventSubURL>/upnp/event/AVTransport1</eventSubURL>
                <SCPDURL>/AVTransport_1.xml</SCPDURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    @Test
    fun `una descripcion gigante se corta en vez de llenar la memoria`() {
        assertEquals("<root/>", SsdpDiscovery.readDescription("<root/>".byteInputStream()))
        val endless = object : java.io.InputStream() {
            override fun read(): Int = 'a'.code
        }
        assertTrue(runCatching { SsdpDiscovery.readDescription(endless) }.exceptionOrNull() is java.io.IOException)
    }

    @Test
    fun `cada servicio usa su propio controlURL aunque RenderingControl este primero`() {
        val device = SsdpDiscovery.parseDeviceDescription(samsungDescriptor, "http://192.168.0.64:9197/dmr", "192.168.0.64")
        assertNotNull(device)
        assertEquals("http://192.168.0.64:9197/upnp/control/AVTransport1", device!!.avTransportControlUrl)
        assertEquals("http://192.168.0.64:9197/upnp/control/RenderingControl1", device.renderingControlUrl)
        assertEquals("[TV] Samsung 6 Series (55)", device.friendlyName)
    }

    @Test
    fun `controlURL relativo de Philips se resuelve contra la ubicacion`() {
        val philips = samsungDescriptor
            .replace("/upnp/control/AVTransport1", "control/AVTransport")
        val device = SsdpDiscovery.parseDeviceDescription(philips, "http://192.168.0.21:2870/dmr.xml", "192.168.0.21")
        assertEquals("http://192.168.0.21:2870/control/AVTransport", device!!.avTransportControlUrl)
    }

    @Test
    fun `se lee el ConnectionManager para preguntar los formatos`() {
        val device = SsdpDiscovery.parseDeviceDescription(samsungDescriptor, "http://192.168.0.64:9197/dmr", "192.168.0.64")
        assertEquals("http://192.168.0.64:9197/upnp/control/ConnectionManager1", device!!.connectionManagerControlUrl)
    }

    /**
     * Una Samsung anuncia, con el mismo nombre, otros dispositivos UPnP sin AVTransport. Antes
     * aparecían en la lista con un controlURL inventado y castear a ellos fallaba.
     */
    @Test
    fun `las otras caras del TV sin AVTransport no se listan`() {
        val remoteControlReceiver = """
            <?xml version="1.0"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:sec="http://www.sec.co.kr/dlna">
              <device>
                <deviceType>urn:samsung.com:device:RemoteControlReceiver:1</deviceType>
                <friendlyName>[TV] Samsung 6 Series (55)</friendlyName>
                <manufacturer>Samsung Electronics</manufacturer>
                <UDN>uuid:2007e9e6-2ec1-f097-f2df-944770ea00a3</UDN>
                <serviceList>
                  <service>
                    <serviceType>urn:samsung.com:service:MultiScreenService:1</serviceType>
                    <serviceId>urn:samsung.com:serviceId:MultiScreenService</serviceId>
                    <controlURL>/smp_4_</controlURL>
                    <eventSubURL>/smp_5_</eventSubURL>
                    <SCPDURL>/smp_3_</SCPDURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()
        val dial = """
            <root xmlns="urn:schemas-upnp-org:device-1-0"><device>
              <deviceType>urn:dial-multiscreen-org:device:dialreceiver:1</deviceType>
              <friendlyName>[TV] Samsung 6 Series (55)</friendlyName>
              <UDN>uuid:068e7781-006e-1000-bbbf-944770ea00a3</UDN>
              <serviceList><service>
                <serviceType>urn:dial-multiscreen-org:service:dial:1</serviceType>
                <controlURL>/RemoteControlReceiver/Control/dial</controlURL>
              </service></serviceList>
            </device></root>
        """.trimIndent()
        val router = """<root><device><deviceType>urn:schemas-upnp-org:device:InternetGatewayDevice:1</deviceType>
            <friendlyName>Router</friendlyName><UDN>uuid:router</UDN></device></root>"""
        for (xml in listOf(remoteControlReceiver, dial, router)) {
            assertNull(SsdpDiscovery.parseDeviceDescription(xml, "http://192.168.0.64:7676/rcr/", "192.168.0.64"))
        }
    }

    @Test
    fun `los nombres con entidades XML se muestran bien`() {
        val xml = samsungDescriptor.replace("[TV] Samsung 6 Series (55)", "Living &amp; Comedor &#8212; TV")
        val device = SsdpDiscovery.parseDeviceDescription(xml, "http://192.168.0.64:9197/dmr", "192.168.0.64")
        assertEquals("Living & Comedor — TV", device!!.friendlyName)
    }

    @Test
    fun `anuncios SSDP`() {
        val crlf = String(charArrayOf(13.toChar(), 10.toChar()))
        fun msg(vararg lines: String) = lines.joinToString(crlf) + crlf + crlf
        val location = "http://192.168.0.64:9197/dmr"
        assertEquals(location, SsdpDiscovery.parseAnnouncement(msg(
            "HTTP/1.1 200 OK", "CACHE-CONTROL: max-age=1800", "LOCATION: $location", "ST: urn:schemas-upnp-org:device:MediaRenderer:1"
        )))
        assertEquals("respuesta sin 'OK' en la primera línea", location, SsdpDiscovery.parseAnnouncement(msg(
            "HTTP/1.1 200 ", "Location:$location"
        )))
        assertEquals(location, SsdpDiscovery.parseAnnouncement(msg(
            "NOTIFY * HTTP/1.1", "HOST: 239.255.255.250:1900", "NT: upnp:rootdevice", "NTS: ssdp:alive", "LOCATION: $location"
        )))
        assertNull("un TV que se apaga no se agrega", SsdpDiscovery.parseAnnouncement(msg(
            "NOTIFY * HTTP/1.1", "NTS: ssdp:byebye", "LOCATION: $location"
        )))
        assertNull("el M-SEARCH de otro celular no es un TV", SsdpDiscovery.parseAnnouncement(msg(
            "M-SEARCH * HTTP/1.1", "MAN: \"ssdp:discover\"", "ST: ssdp:all"
        )))
    }

    @Test
    fun `un controlURL que apunta a otro equipo no se usa`() {
        val evil = samsungDescriptor.replace(
            "<controlURL>/upnp/control/AVTransport1</controlURL>",
            "<controlURL>http://192.168.0.1/cgi-bin/reboot</controlURL>"
        )
        assertNull(SsdpDiscovery.parseDeviceDescription(evil, "http://192.168.0.64:9197/dmr", "192.168.0.64"))
        val otherBase = samsungDescriptor.replace("<device>", "<URLBase>http://10.0.0.9/</URLBase><device>")
        assertNull(SsdpDiscovery.parseDeviceDescription(otherBase, "http://192.168.0.64:9197/dmr", "192.168.0.64"))
    }

    @Test
    fun `acepta prefijos de namespace, atributos y evita colisiones por prefijo y tags autocerrados`() {
        val namespaced = """
            <?xml version="1.0"?>
            <d:root xmlns:d="urn:schemas-upnp-org:device-1-0">
              <d:device>
                <d:friendlyName xml:lang="es">Living NS</d:friendlyName>
                <d:manufacturer/>
                <d:manufacturer xml:lang="en">Marca Real</d:manufacturer>
                <d:modelNameFull>Nombre Largo Incorrecto</d:modelNameFull>
                <d:modelName>Modelo Exacto</d:modelName>
                <d:UDN>uuid:ns-tv</d:UDN>
                <d:serviceList>
                  <d:service id="avt">
                    <d:serviceType>urn:schemas-upnp-org:service:AVTransport:1</d:serviceType>
                    <d:controlURL>/avt_ns</d:controlURL>
                  </d:service>
                </d:serviceList>
              </d:device>
            </d:root>
        """.trimIndent()
        val device = SsdpDiscovery.parseDeviceDescription(namespaced, "http://192.168.0.50:8080/dmr", "192.168.0.50")
        assertNotNull(device)
        assertEquals("Living NS", device!!.friendlyName)
        assertEquals("Marca Real", device.manufacturer)
        assertEquals("Modelo Exacto", device.modelName)
        assertEquals("http://192.168.0.50:8080/avt_ns", device.avTransportControlUrl)
    }
}
