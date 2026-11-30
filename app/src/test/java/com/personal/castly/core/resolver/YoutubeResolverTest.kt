package com.personal.castly.core.resolver

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

/** Castly no manda YouTube al TV: el link se rechaza con un mensaje claro y no hay extractor de YouTube en la app. */
class YoutubeResolverTest {
    @Test
    fun youtubeNoSeResuelveYLoDiceClaro() = runBlocking {
        val result = PageVideoResolver.resolve("https://www.youtube.com/watch?v=aqz-KE-bpKQ")
        assertTrue(result is PageVideoResolver.Resolution.Failed)
        assertTrue((result as PageVideoResolver.Resolution.Failed).message.contains("YouTube"))
    }

    @Test
    fun noHayExtractorDeYoutube() {
        assertTrue(runCatching { Class.forName("org.schabi.newpipe.extractor.NewPipe") }.isFailure)
    }
}
