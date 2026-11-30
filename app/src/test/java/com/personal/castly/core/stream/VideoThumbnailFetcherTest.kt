package com.personal.castly.core.stream

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoThumbnailFetcherTest {

    @Test
    fun pickPreviewVariant_emptyListReturnsNull() {
        assertNull(pickPreviewVariant(emptyList()))
    }

    @Test
    fun pickPreviewVariant_prefersMidResolutionLowestBitrateOver1080p() {
        val hd = HlsVariant("https://cdn.example/1080.m3u8", bandwidth = 5_000_000L, height = 1080, codecs = "avc1", audioGroup = null)
        val v480 = HlsVariant("https://cdn.example/480.m3u8", bandwidth = 1_200_000L, height = 480, codecs = "avc1", audioGroup = null)
        val v360 = HlsVariant("https://cdn.example/360.m3u8", bandwidth = 700_000L, height = 360, codecs = "avc1", audioGroup = null)
        val low144 = HlsVariant("https://cdn.example/144.m3u8", bandwidth = 200_000L, height = 144, codecs = "avc1", audioGroup = null)

        val picked = pickPreviewVariant(listOf(hd, v480, v360, low144))

        assertEquals(v360, picked)
    }

    @Test
    fun pickPreviewVariant_avoidsAudioOnlyVariantWhenVideoExists() {
        val audioOnly = HlsVariant("https://cdn.example/audio.m3u8", bandwidth = 128_000L, height = null, codecs = "mp4a.40.2", audioGroup = null)
        val video720 = HlsVariant("https://cdn.example/720.m3u8", bandwidth = 2_400_000L, height = 720, codecs = "avc1,mp4a.40.2", audioGroup = null)

        val picked = pickPreviewVariant(listOf(audioOnly, video720))

        assertEquals(video720, picked)
    }

    @Test
    fun pickPreviewVariant_fallsBackToLowestPositiveBandwidthOutsideMidRange() {
        val v1080 = HlsVariant("https://cdn.example/1080.m3u8", bandwidth = 4_800_000L, height = 1080, codecs = "avc1", audioGroup = null)
        val v720 = HlsVariant("https://cdn.example/720.m3u8", bandwidth = 2_100_000L, height = 720, codecs = "avc1", audioGroup = null)
        val unknownZero = HlsVariant("https://cdn.example/unk.m3u8", bandwidth = 0L, height = 1080, codecs = "avc1", audioGroup = null)

        val picked = pickPreviewVariant(listOf(v1080, unknownZero, v720))

        assertEquals(v720, picked)
    }

    @Test
    fun formatPreviewDuration_formatsNonPositiveSecondsMinutesAndHours() {
        assertEquals("", formatPreviewDuration(0L))
        assertEquals("", formatPreviewDuration(-1500L))
        assertEquals("0:45", formatPreviewDuration(45_000L))
        assertEquals("2:05", formatPreviewDuration(125_000L))
        assertEquals("1:01:05", formatPreviewDuration(3_665_000L))
    }

    @Test
    fun cleanupOrphanTempDir_borraArchivosHuerfanosYResisteDirectorioInexistente() {
        val missing = File(Files.createTempDirectory("castly-missing").toFile().apply { delete() }, "nope")
        assertEquals(0, VideoThumbnailFetcher.cleanupOrphanTempDir(missing))

        val dir = Files.createTempDirectory("castly-thumbs-tmp").toFile()
        try {
            val f1 = File(dir, "thumb_1.ts").apply { writeBytes(byteArrayOf(1, 2)) }
            val f2 = File(dir, "thumb_2.mp4").apply { writeBytes(byteArrayOf(3, 4)) }
            val subDir = File(dir, "nested").apply { mkdirs() }

            val removed = VideoThumbnailFetcher.cleanupOrphanTempDir(dir)

            assertEquals(2, removed)
            assertFalse(f1.exists())
            assertFalse(f2.exists())
            assertTrue(subDir.isDirectory)
        } finally {
            dir.deleteRecursively()
        }
    }
}
