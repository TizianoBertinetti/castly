package com.personal.castly.cast

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Contra tools/virtual_tv.py corriendo en la PC (opcional: se saltea si no se indica dónde está).
 *
 *     python tools/virtual_tv.py --no-vlc --no-probe
 *     CASTLY_VIRTUAL_TV=http://192.168.0.64:9197 ./gradlew :app:testDebugUnitTest --tests "*VirtualTvIntegrationTest*"
 */
class VirtualTvIntegrationTest {

    private val base: String? = System.getenv("CASTLY_VIRTUAL_TV")?.trimEnd('/')

    @Test
    fun onlyTheMediaRendererIsListedAndCastingWorks() = runBlocking {
        assumeTrue("CASTLY_VIRTUAL_TV no está definido", base != null)
        val host = base!!.substringAfter("://").substringBefore(':')

        // Las cuatro caras de la Samsung: solo el MediaRenderer tiene AVTransport
        for (path in listOf("/rcr/RemoteControlReceiver.xml", "/smp_2_", "/dial/dd.xml")) {
            assertNull(path, SsdpDiscovery.describe(base + path, host))
        }
        val tv = SsdpDiscovery.describe("$base/dmr", host)
        assertNotNull(tv)

        val mimeTypes = DlnaController.mimeTypesFor(tv!!, DlnaController.TS_MIME_TYPES)
        assertEquals("video/mpeg", mimeTypes.first())
        val result = DlnaController.cast(tv, "http://$host:46000/stream.ts?id=prueba&t=1", "Prueba", mimeTypes, seekable = false)
        assertEquals(DlnaController.CastResult.Ok, result)

        var state: String? = null
        for (i in 1..10) {
            state = DlnaController.getTransportInfo(tv)?.state
            if (state == "PLAYING") break
            delay(500)
        }
        assertEquals("PLAYING", state)
        assertEquals(true, DlnaController.stop(tv))
    }
}
