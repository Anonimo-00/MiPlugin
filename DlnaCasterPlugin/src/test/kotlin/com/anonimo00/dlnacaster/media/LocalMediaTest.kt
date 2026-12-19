package com.anonimo00.dlnacaster.media

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalMediaTest {

    @Test
    fun `uses the real extension for known video formats`() {
        assertEquals("video/mp4", LocalMedia.mimeTypeOf("episode.mp4"))
        assertEquals("video/x-matroska", LocalMedia.mimeTypeOf("episode.mkv"))
        assertEquals("video/mp2t", LocalMedia.mimeTypeOf("episode.ts"))
    }

    @Test
    fun `does not guess MP4 for an unknown extension`() {
        assertEquals("application/octet-stream", LocalMedia.mimeTypeOf("episode.bin"))
        assertEquals("application/octet-stream", LocalMedia.mimeTypeOf("episode"))
    }

    @Test
    fun `does not guess MP4 for a URL without extension`() {
        assertEquals(
            "application/octet-stream",
            LocalMedia.mimeTypeOfUrl("https://example.test/video?id=123"),
        )
    }
}
