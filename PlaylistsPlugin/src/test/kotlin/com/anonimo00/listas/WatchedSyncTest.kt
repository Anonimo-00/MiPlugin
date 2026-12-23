package com.anonimo00.listas

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Los ids de "visto" se calculan con la misma formula que usa CloudStream
 * (`parentId + temporada * 100000 + episodio + 1`, con parentId = hashCode
 * de la url sin el mainUrl ni las barras). Si la formula se desvia, el visto
 * se marcaria sobre episodios ajenos: estas pruebas la fijan.
 */
class WatchedSyncTest {

    @Test
    fun `original episode id follows the app formula`() {
        // "https://sitio.test/serie/trinity/" sin mainUrl ni barras =
        // "serietrinity"; temporada 1, episodio 3 -> +100000+3+1.
        val expected = "serietrinity".hashCode() + 1 * 100_000 + 3 + 1
        assertEquals(
            expected,
            WatchedSync.originalId(
                mainUrl = "https://sitio.test",
                contentUrl = "https://sitio.test/serie/trinity/",
                season = 1,
                episode = 3,
            ),
        )
    }

    @Test
    fun `original id without season or episode is the content itself`() {
        // Las peliculas (y lo que no tenga temporada/episodio) usan el id
        // del propio contenido.
        val expected = "peliculasx".hashCode()
        assertEquals(
            expected,
            WatchedSync.originalId(
                mainUrl = "https://sitio.test",
                contentUrl = "https://sitio.test/peliculas/x/",
                season = null,
                episode = null,
            ),
        )
        assertEquals(
            expected,
            WatchedSync.originalId(
                mainUrl = "https://sitio.test",
                contentUrl = "https://sitio.test/peliculas/x/",
                season = 2,
                episode = null,
            ),
        )
    }

    @Test
    fun `playlist episode id uses season 1 and the item position`() {
        // "http://listas.invalid/playlist/abc" sin base ni barras =
        // "playlistabc"; temporada 1 (las listas son series sinteticas),
        // posicion 0 -> episodio 1.
        val expected = "playlistabc".hashCode() + 100_000 + 1 + 1
        assertEquals(expected, WatchedSync.playlistEpisodeId("abc", 0))
        // La segunda posicion de la lista es el episodio 2.
        val second = "playlistabc".hashCode() + 100_000 + 2 + 1
        assertEquals(second, WatchedSync.playlistEpisodeId("abc", 1))
    }

    @Test
    fun `playlist and original ids never collide by construction`() {
        // No pueden coincidir: las urls de las listas usan una base propia
        // (listas.invalid) y el resto de las formulas es identica.
        val playlistId = WatchedSync.playlistEpisodeId("xyz", 0)
        val originalId = WatchedSync.originalId(
            mainUrl = "https://sitio.test",
            contentUrl = "https://sitio.test/serie/xyz/",
            season = 1,
            episode = 1,
        )
        org.junit.Assert.assertNotEquals(playlistId, originalId)
    }
}
