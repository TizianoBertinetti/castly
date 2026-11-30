package com.personal.castly.core.sniffer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestLogTest {

    @After
    fun reset() {
        RequestLog.clear()
        RequestLog.enabled = false
    }

    private fun entry(url: String, i: Long = 0, detected: Boolean = false, blocked: Boolean = false) =
        RequestLog.Entry(i, url, RequestLog.Source.PAGE, blocked = blocked, detected = detected)

    @Test
    fun nothingIsRecordedWhileDisabled() {
        RequestLog.add(entry("https://example.com/a.js"))
        assertTrue(RequestLog.snapshot().isEmpty())
    }

    @Test
    fun keepsOnlyTheLatest400() {
        RequestLog.enabled = true
        repeat(450) { RequestLog.add(entry("https://example.com/$it", it.toLong())) }

        val snapshot = RequestLog.snapshot()
        assertEquals(400, snapshot.size)
        assertEquals("https://example.com/50", snapshot.first().url)
        assertEquals("https://example.com/449", snapshot.last().url)
    }

    @Test
    fun mediaHintsFlagPossibleStreams() {
        assertTrue(entry("https://cdn.example.com/hls/index.M3U8").looksLikeMedia)
        assertTrue(entry("https://cdn.example.com/seg-001.ts").looksLikeMedia)
        assertTrue(entry("https://example.com/x", detected = true).looksLikeMedia)
        assertFalse(entry("https://example.com/style.css").looksLikeMedia)
    }

    @Test
    fun exportListsNewestFirstWithFlags() {
        val text = RequestLog.export(
            listOf(entry("https://a.example/1"), entry("https://a.example/2.m3u8", detected = true, blocked = true)),
            "https://a.example"
        )
        val lines = text.trim().lines()
        assertEquals("Castly · diagnóstico de https://a.example", lines[0])
        assertTrue(lines[1], lines[1].endsWith("[página] VIDEO BLOQUEADO https://a.example/2.m3u8"))
        assertTrue(lines[2], lines[2].endsWith("[página] https://a.example/1"))
    }
}
