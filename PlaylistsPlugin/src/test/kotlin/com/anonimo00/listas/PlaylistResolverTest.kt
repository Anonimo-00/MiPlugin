package com.anonimo00.listas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistResolverTest {

    private fun item(
        title: String = "Episodio",
        site: String? = null,
        siteUrl: String? = null,
        directUrl: String? = null,
        downloadId: Int? = null,
        downloadUri: String? = null,
    ) = PlaylistItem(
        id = "item-1",
        title = title,
        site = site,
        siteUrl = siteUrl,
        directUrl = directUrl,
        downloadId = downloadId,
        downloadUri = downloadUri,
    )

    private fun download(id: Int, name: String, uri: String = "content://media/$id") =
        DownloadFinder.Download(id = id, name = name, uri = uri)

    @Test
    fun `a known download is tried first`() {
        val candidates = PlaylistResolver.candidates(
            item(
                title = "Algo",
                site = "Cinecalidad",
                siteUrl = "https://example.test/episodio/algo/",
                directUrl = "https://example.test/video.mp4",
                downloadId = 7,
            ),
            listOf(download(7, "Algo.mp4"), download(8, "Otro.mp4")),
        )
        // La cascada se prueba en orden hasta que una entrega enlaces: la
        // descarga va primero, despues el site y al final la url directa.
        assertEquals(
            listOf(
                Resolution.Download(7, "content://media/7", "Algo.mp4"),
                Resolution.ProviderResolve("Cinecalidad", "https://example.test/episodio/algo/"),
                Resolution.DirectUrl("https://example.test/video.mp4"),
            ),
            candidates,
        )
    }

    @Test
    fun `download matches by title when the id is unknown`() {
        val candidates = PlaylistResolver.candidates(
            item(title = "Sword Art Online Ep 5", site = "Gnula"),
            listOf(download(3, "sword-art-online-ep-5.mp4")),
        )
        assertEquals(1, candidates.size)
        assertEquals(Resolution.Download(3, "content://media/3", "sword-art-online-ep-5.mp4"), candidates[0])
    }

    @Test
    fun `site resolution comes before the direct url`() {
        val candidates = PlaylistResolver.candidates(
            item(
                site = "Cinecalidad",
                siteUrl = "https://example.test/episodio/algo/",
                directUrl = "https://cdn.example.test/video.mp4",
            ),
            emptyList(),
        )
        assertEquals(
            listOf(
                Resolution.ProviderResolve("Cinecalidad", "https://example.test/episodio/algo/"),
                Resolution.DirectUrl("https://cdn.example.test/video.mp4"),
            ),
            candidates,
        )
    }

    @Test
    fun `an item with nothing to resolve has no candidates`() {
        assertTrue(PlaylistResolver.candidates(item(title = "Nada"), emptyList()).isEmpty())
    }

    @Test
    fun `a partial site reference does not resolve`() {
        val candidates = PlaylistResolver.candidates(
            item(site = "Cinecalidad", siteUrl = null),
            emptyList(),
        )
        assertTrue(candidates.isEmpty())
    }

    @Test
    fun `findDownload prefers the exact id`() {
        val downloads = listOf(
            download(1, "Otro contenido.mp4"),
            download(2, "El correcto.mp4"),
        )
        val found = PlaylistResolver.findDownload(
            item(title = "cualquiera", downloadId = 2),
            downloads,
        )
        assertEquals(2, found?.id)
    }

    @Test
    fun `findDownload returns null when nothing matches`() {
        assertNull(
            PlaylistResolver.findDownload(
                item(title = "Sin relacion", downloadId = 99),
                listOf(download(1, "Otro.mp4")),
            ),
        )
    }

    @Test
    fun `titles match tolerating case and punctuation`() {
        assertTrue(PlaylistResolver.titlesMatch("Sword Art Online", "sword art online.mp4"))
        assertFalse(PlaylistResolver.titlesMatch("Ep 1", "Algo distinto"))
    }

    @Test
    fun `short titles do not match by containment`() {
        // "Ep 1" (corto) dentro de cualquier cosa no debe contar como
        // coincidencia: evita que se senale una descarga equivocada.
        assertFalse(PlaylistResolver.titlesMatch("Ep 1", "Episodio 1 de cualquier serie"))
    }

    @Test
    fun `long titles match when one contains the other`() {
        assertTrue(
            PlaylistResolver.titlesMatch(
                "Aria de una Noche sin Estrellas",
                "Sword Art Online Progressive Aria de una Noche sin Estrellas",
            ),
        )
    }

    @Test
    fun `playlist urls round trip`() {
        val playlistUrl = PlaylistUrls.playlistUrl("abc-123")
        assertEquals("abc-123", PlaylistUrls.playlistId(playlistUrl))
        assertNull(PlaylistUrls.playlistId("https://otro.test/x"))

        val itemUrl = PlaylistUrls.itemUrl("abc-123", "item-9")
        val ref = PlaylistUrls.itemRef(itemUrl)
        assertEquals("abc-123", ref?.playlistId)
        assertEquals("item-9", ref?.itemId)
        assertNull(PlaylistUrls.itemRef("https://cualquiera.test/item"))
    }
}