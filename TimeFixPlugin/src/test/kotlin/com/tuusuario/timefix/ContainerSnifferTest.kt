package com.tuusuario.timefix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ContainerSnifferTest {

    @Test
    fun `recognizes an MP4 with a movie box`() {
        val bytes = box("ftyp", 8) + box("moov", 4)

        val container = ContainerSniffer.sniff(bytes, bytes.size.toLong())

        assertEquals(ContainerSniffer.Kind.MPEG_4, container.kind)
        assertTrue(container.hasMovieBox)
        assertEquals(0L, container.payloadOffset)
        assertEquals(bytes.size.toLong(), container.payloadLength)
    }

    @Test
    fun `does not classify a progressive MP4 as fragmented`() {
        val bytes = box("ftyp", 8) + box("mdat", 4) + box("moov", 4)

        val container = ContainerSniffer.sniff(bytes, bytes.size.toLong())

        assertEquals(ContainerSniffer.Kind.MPEG_4, container.kind)
        assertTrue(container.hasMovieBox)
    }

    @Test
    fun `an ftyp without moov in the header is still a progressive MP4`() {
        val bytes = box("ftyp", 8)

        val container = ContainerSniffer.sniff(bytes, bytes.size.toLong())

        assertEquals(ContainerSniffer.Kind.MPEG_4, container.kind)
        assertFalse(container.hasMovieBox)
    }

    @Test
    fun `recognizes fragmented MP4 without initialization`() {
        val bytes = box("styp", 8) + box("moof", 4)

        val container = ContainerSniffer.sniff(bytes, bytes.size.toLong())

        assertEquals(ContainerSniffer.Kind.FRAGMENTED_MPEG_4, container.kind)
        assertFalse(container.hasMovieBox)
    }

    @Test
    fun `recognizes MPEG TS and its exact payload`() {
        val bytes = transportStream()

        val container = ContainerSniffer.sniff(bytes, bytes.size.toLong())

        assertEquals(ContainerSniffer.Kind.MPEG_TS, container.kind)
        assertEquals(0L, container.payloadOffset)
        assertEquals(bytes.size.toLong(), container.payloadLength)
    }

    @Test
    fun `recognizes PNG followed by MPEG TS`() {
        val png = pngImage()
        val bytes = png + transportStream()

        val container = ContainerSniffer.sniff(bytes, bytes.size.toLong())

        assertEquals(ContainerSniffer.Kind.PNG_MPEG_TS, container.kind)
        assertEquals(png.size.toLong(), container.payloadOffset)
        assertEquals(transportStream().size.toLong(), container.payloadLength)
    }

    @Test
    fun `recognizes a TS after an arbitrary prefix`() {
        val prefix = byteArrayOf(1, 2, 3, 4, 5)
        val bytes = prefix + transportStream()

        val container = ContainerSniffer.sniff(bytes, bytes.size.toLong())

        assertEquals(ContainerSniffer.Kind.MPEG_TS, container.kind)
        assertEquals(prefix.size.toLong(), container.payloadOffset)
    }

    @Test
    fun `recognizes Matroska by its EBML signature`() {
        val bytes = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 1, 2, 3)

        val container = ContainerSniffer.sniff(bytes, bytes.size.toLong())

        assertEquals(ContainerSniffer.Kind.MATROSKA, container.kind)
        assertEquals(0L, container.payloadOffset)
    }

    @Test
    fun `does not recognize an incomplete TS sequence`() {
        val bytes = ByteArray(ContainerSniffer.MPEG_TS_PACKET_SIZE * 3)
        for (index in bytes.indices step ContainerSniffer.MPEG_TS_PACKET_SIZE) {
            bytes[index] = 0x47
        }

        val container = ContainerSniffer.sniff(bytes, bytes.size.toLong())

        assertEquals(ContainerSniffer.Kind.UNKNOWN, container.kind)
    }

    @Test
    fun `unknown data has a safe empty payload length`() {
        val container = ContainerSniffer.sniff(byteArrayOf(9, 8, 7, 6), -1L)

        assertEquals(ContainerSniffer.Kind.UNKNOWN, container.kind)
        assertEquals(0L, container.payloadLength)
    }

    private fun box(type: String, payloadSize: Int): ByteArray {
        val result = ByteArray(8 + payloadSize)
        ByteBuffer.wrap(result).putInt(result.size)
        result[4] = type[0].code.toByte()
        result[5] = type[1].code.toByte()
        result[6] = type[2].code.toByte()
        result[7] = type[3].code.toByte()
        return result
    }

    private fun transportStream(): ByteArray {
        val result = ByteArray(ContainerSniffer.MPEG_TS_PACKET_SIZE * 8)
        for (index in result.indices step ContainerSniffer.MPEG_TS_PACKET_SIZE) {
            result[index] = 0x47
        }
        return result
    }

    private fun pngImage(): ByteArray {
        val signature = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        )
        val ihdr = pngChunk("IHDR", ByteArray(13))
        val iend = pngChunk("IEND", ByteArray(0))
        return signature + ihdr + iend
    }

    private fun pngChunk(type: String, payload: ByteArray): ByteArray {
        val result = ByteArray(12 + payload.size)
        ByteBuffer.wrap(result).putInt(payload.size)
        result[4] = type[0].code.toByte()
        result[5] = type[1].code.toByte()
        result[6] = type[2].code.toByte()
        result[7] = type[3].code.toByte()
        payload.copyInto(result, 8)
        return result
    }
}
