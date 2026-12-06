package com.ohmymeme.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailNamesTest {

    private fun meme(id: Long, hash: String) = Meme(
        id = id,
        filename = "meme.png",
        fileHash = hash,
        originalName = "meme",
        width = 100,
        height = 100,
        fileSize = 1000,
        mimeType = "image/png",
        sortOrder = 0,
        stegoOfHash = null,
        fromStego = 0,
        createdAt = "",
        updatedAt = ""
    )

    @Test
    fun usesContentHashForThumbName() {
        val hash = "a".repeat(64)
        val m = meme(7, hash)
        assertEquals(hash, Thumbnailer.thumbKey(m))
        assertEquals("$hash.webp", Thumbnailer.thumbFileName(m))
    }

    @Test
    fun fallsBackToStableIdWhenHashMissingOrInvalid() {
        assertEquals("id_7", Thumbnailer.thumbKey(meme(7, "")))
        assertEquals("id_8", Thumbnailer.thumbKey(meme(8, "not-a-sha")))
        assertEquals("id_9", Thumbnailer.thumbKey(meme(9, "A".repeat(64))))
    }

    @Test
    fun qualityIsClampedToSupportedRange() {
        assertEquals(40, Thumbnailer.clampQuality(0))
        assertEquals(40, Thumbnailer.clampQuality(39))
        assertEquals(85, Thumbnailer.clampQuality(85))
        assertEquals(100, Thumbnailer.clampQuality(100))
        assertEquals(100, Thumbnailer.clampQuality(101))
    }

    @Test
    fun legacyPngNamesAreRecognized() {
        assertTrue(Thumbnailer.isLegacyThumbName("12_150.png"))
        assertTrue(Thumbnailer.isLegacyThumbName("12_300.png"))
        assertFalse(Thumbnailer.isLegacyThumbName("12_150.webp"))
        assertFalse(Thumbnailer.isLegacyThumbName("not_a_thumb.png"))
        assertFalse(Thumbnailer.isLegacyThumbName("${"a".repeat(64)}.webp"))
    }
}
