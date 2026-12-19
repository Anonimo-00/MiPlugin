package com.anonimo00.flixlatam

import com.anonimo00.shared.LinkFilter
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Regresion del orden usado por el descargador de CloudStream.
 *
 * El proveedor entrega primero el MP4, pero CloudStream vuelve a ordenar por
 * calidad y prioriza cada `source` por separado. El MP4 de Voe debe compartir
 * source y calidad con su HLS; de lo contrario, el descargador vuelve a elegir
 * el HLS fMP4 y produce un `.mp4` sin cabecera `ftyp`/`moov`.
 */
class DownloadLinkOrderTest {

    private data class Link(
        val name: String,
        val url: String,
        val source: String,
        val quality: Int,
    )

    private fun cloudStreamQualityOrder(links: List<Link>): List<Link> =
        links.sortedBy { -it.quality }

    @Test
    fun `la ordenacion final de CloudStream conserva el MP4 primero`() {
        val hls = Link(
            name = "Voe",
            url = "https://cdn.example/hls2/index-v1.m3u8",
            source = "Voe",
            quality = 1080,
        )
        val mp4 = Link(
            name = "Voe MP4",
            url = "https://cdn.example/download/video.mp4?t=token",
            source = "Voe MP4",
            quality = 400,
        )

        val highestQuality = maxOf(hls.quality, mp4.quality)
        val normalizedMp4 = mp4.copy(
            source = mp4.source.withoutMp4Suffix(),
            quality = normalizedDownloadQuality(mp4.quality, highestQuality),
        )
        val ordered = LinkFilter.prioritize(
            listOf(hls, normalizedMp4),
            nameOf = { it.name },
            urlOf = { it.url },
            preferMp4ForDownload = true,
        )

        assertEquals("El MP4 debe conservar el source del HLS", "Voe", normalizedMp4.source)
        assertEquals("El MP4 debe heredar la calidad equivalente", 1080, normalizedMp4.quality)

        // Esta es la misma ordenacion por calidad que usa CloudStream.
        // `sortedBy` es estable, asi que el MP4 sigue delante al empatar.
        val sortedByCloudStream = cloudStreamQualityOrder(ordered)
        assertEquals(
            "CloudStream no debe colocar el HLS delante del MP4",
            "Voe MP4",
            sortedByCloudStream.first().name,
        )
    }

    @Test
    fun `el MP4 conserva la primera posicion cuando la calidad es desconocida`() {
        val hls = Link(
            name = "Voe",
            url = "https://cdn.example/hls2/index-v1.m3u8",
            source = "Voe",
            quality = 400,
        )
        val mp4 = Link(
            name = "Voe MP4",
            url = "https://cdn.example/download/video.mp4?t=token",
            source = "Voe MP4",
            quality = 400,
        )

        val ordered = LinkFilter.prioritize(
            listOf(hls, mp4.copy(source = mp4.source.withoutMp4Suffix())),
            nameOf = { it.name },
            urlOf = { it.url },
            preferMp4ForDownload = true,
        )
        val sortedByCloudStream = cloudStreamQualityOrder(ordered)

        assertEquals("Voe MP4", sortedByCloudStream.first().name)
    }
}
