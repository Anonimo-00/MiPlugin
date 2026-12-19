package com.anonimo00.flixlatam

import com.anonimo00.shared.LinkFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas del orden de los enlaces.
 *
 * El orden importa para las descargas: un HLS con segmentos fMP4 se descarga
 * concatenando los `.m4s` **sin** el segmento de inicializacion, asi que el
 * archivo resultante no tiene cabecera `ftyp`/`moov` y ExoPlayer no lo
 * reproduce ("Source error", ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED). El
 * MP4 de verdad se descarga tal cual y si se reproduce.
 */
class LinkFilterTest {

    /** Enlace de prueba: nombre y url. */
    private data class Link(val name: String, val url: String)

    private fun order(
        links: List<Link>,
        preferMp4ForDownload: Boolean = true,
    ): List<String> = LinkFilter.prioritize(
        links,
        nameOf = { it.name },
        urlOf = { it.url },
        preferMp4ForDownload = preferMp4ForDownload,
    ).map { it.name }

    @Test
    fun `el MP4 va antes que el HLS`() {
        val ordered = order(
            listOf(
                Link("Voe", "https://cdn.example/hls2/index-v1.m3u8?t=abc"),
                Link("Voe", "https://cdn.example/hls2/master.m3u8"),
                Link("Voe MP4", "https://cdn.example/download/video_n.mp4?t=abc&s=1"),
            ),
        )
        assertEquals(
            "El MP4 tiene que ser el primer enlace: $ordered",
            listOf("Voe MP4", "Voe", "Voe"),
            ordered,
        )
    }

    @Test
    fun `el MP4 se reconoce aunque tenga parametros`() {
        val ordered = order(
            listOf(
                Link("Voe", "https://cdn.example/hls2/index-v1.m3u8"),
                Link("Voe MP4", "https://cdn.example/download/video.mp4?t=1&s=2&e=3"),
            ),
        )
        assertEquals("El MP4 con parametros tambien es MP4: $ordered", "Voe MP4", ordered.first())
    }

    @Test
    fun `sin prioridad de MP4 se respeta el orden de calidad`() {
        val ordered = order(
            listOf(
                Link("1080p", "https://cdn.example/a.m3u8"),
                Link("720p", "https://cdn.example/b.mp4"),
            ),
            preferMp4ForDownload = false,
        )
        assertEquals(
            "Sin pedir MP4 manda la calidad: $ordered",
            listOf("1080p", "720p"),
            ordered,
        )
    }

    @Test
    fun `el idioma latino va antes que el castellano`() {
        val ordered = order(
            listOf(
                Link("ES 1080p", "https://cdn.example/es.m3u8"),
                Link("LAT 720p", "https://cdn.example/lat.m3u8"),
            ),
        )
        assertEquals("El Latino va primero: $ordered", "LAT 720p", ordered.first())
    }

    @Test
    fun `la calidad manda cuando el idioma es el mismo`() {
        val ordered = order(
            listOf(
                Link("720p", "https://cdn.example/a.m3u8"),
                Link("1080p", "https://cdn.example/b.m3u8"),
            ),
        )
        assertEquals("La calidad mas alta va primero: $ordered", "1080p", ordered.first())
    }

    @Test
    fun `el MP4 gana aunque el HLS anuncie mas calidad`() {
        val ordered = order(
            listOf(
                Link("Voe 1080p", "https://cdn.example/hls2/index-v1.m3u8"),
                Link("Voe MP4", "https://cdn.example/download/video.mp4?t=1"),
            ),
        )
        assertEquals("El MP4 debe ganar para una descarga valida: $ordered", "Voe MP4", ordered.first())
    }

    @Test
    fun `no tira ningun enlace`() {
        val links = listOf(
            Link("Voe", "https://cdn.example/a.m3u8"),
            Link("Voe MP4", "https://cdn.example/b.mp4"),
            Link("Streamwish", "https://cdn.example/c.m3u8"),
        )
        assertEquals(links.size, order(links).size)
        assertTrue("No se puede perder ningun enlace", order(links).containsAll(links.map { it.name }))
    }
}
