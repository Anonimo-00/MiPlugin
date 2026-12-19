package com.tuusuario.timefix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class DownloadRegistryTest {

    @Test
    fun `extracts valid ids from both CloudStream key formats`() {
        val keys = listOf(
            "download_info/123",
            "download_episode_cache/parent/456",
            "download_info/not-a-number",
            "download_info/-7",
            "download_info/0",
            "download_info/123",
        )

        assertEquals(setOf(123, 456), DownloadRegistry.extractIds(keys))
    }

    @Test
    fun `never treats paused pending or active downloads as complete`() {
        assertEquals(
            DownloadState.IN_PROGRESS,
            DownloadRegistry.classify(
                statusName = "IsPaused",
                active = false,
                fileLength = 500,
                expectedLength = 500,
                resumable = false,
                queued = false,
            ),
        )
        assertEquals(
            DownloadState.IN_PROGRESS,
            DownloadRegistry.classify(
                statusName = "IsPending",
                active = false,
                fileLength = 500,
                expectedLength = 500,
                resumable = false,
                queued = false,
            ),
        )
        assertEquals(
            DownloadState.IN_PROGRESS,
            DownloadRegistry.classify(
                statusName = null,
                active = true,
                fileLength = 500,
                expectedLength = 500,
                resumable = false,
                queued = false,
            ),
        )
    }

    @Test
    fun `never treats resumable queued or short downloads as complete`() {
        assertEquals(
            DownloadState.INCOMPLETE,
            DownloadRegistry.classify(
                statusName = null,
                active = false,
                fileLength = 500,
                expectedLength = 500,
                resumable = true,
                queued = false,
            ),
        )
        assertEquals(
            DownloadState.INCOMPLETE,
            DownloadRegistry.classify(
                statusName = null,
                active = false,
                fileLength = 500,
                expectedLength = 500,
                resumable = false,
                queued = true,
            ),
        )
        assertEquals(
            DownloadState.INCOMPLETE,
            DownloadRegistry.classify(
                statusName = null,
                active = false,
                fileLength = 500,
                expectedLength = 1_000,
                resumable = false,
                queued = false,
            ),
        )
    }

    @Test
    fun `accepts an explicitly completed download`() {
        assertEquals(
            DownloadState.COMPLETE,
            DownloadRegistry.classify(
                statusName = "IsDone",
                active = false,
                fileLength = 1_000,
                expectedLength = 1_000,
                resumable = false,
                queued = false,
            ),
        )
    }

    @Test
    fun `buffer pool never lends the same buffer twice`() {
        ByteBufferPool.clear()
        try {
            val first = ByteBufferPool.acquire(1024)
            val second = ByteBufferPool.acquire(1024)
            assertNotSame(first, second)

            ByteBufferPool.release(first)
            val reused = ByteBufferPool.acquire(1024)
            assertSame(first, reused)
            assertNotSame(second, reused)
        } finally {
            ByteBufferPool.clear()
        }
    }
}
