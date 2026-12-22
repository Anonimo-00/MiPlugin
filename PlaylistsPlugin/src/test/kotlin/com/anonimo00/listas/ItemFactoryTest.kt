package com.anonimo00.listas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * La construcción de items es lógica pura (orden, tipos, títulos de
 * reserva) y trabaja sobre [EpisodeData], independiente de las clases de
 * CloudStream: se prueba entera en la JVM sin Android ni red.
 */
class ItemFactoryTest {

    private fun episode(
        data: String,
        name: String? = null,
        season: Int? = null,
        episodeNumber: Int? = null,
    ) = EpisodeData(
        data = data,
        name = name,
        season = season,
        episode = episodeNumber,
    )

    @Test
    fun `series episodes become items in order`() {
        val episodes = listOf(
            episode("https://site.test/ep1", "Piloto", 1, 1),
            episode("https://site.test/ep2", "Segundo", 1, 2),
        )
        val items = ItemFactory.itemsFromEpisodes(
            episodes = episodes,
            site = "Cinecalidad",
            fallbackTitle = "Mi Serie",
            tvType = "TvSeries",
        )
        assertEquals(2, items.size)
        assertEquals("Piloto", items[0].title)
        assertEquals("https://site.test/ep1", items[0].siteUrl)
        assertEquals("Cinecalidad", items[0].site)
        assertEquals(ItemKind.EPISODIO, items[0].kind)
        assertEquals(1, items[0].episode)
        assertEquals("Segundo", items[1].title)
        // Los ids son distintos: el orden de la lista no se desalinea.
        assertTrue(items[0].id != items[1].id)
    }

    @Test
    fun `episodes without a usable url are skipped`() {
        val episodes = listOf(
            episode("", "Sin url"),
            episode("https://site.test/ep1", "Valido", 1, 1),
        )
        val items = ItemFactory.itemsFromEpisodes(
            episodes = episodes,
            site = "Gnula",
            fallbackTitle = "Serie",
            tvType = "TvSeries",
        )
        assertEquals(1, items.size)
        assertEquals("Valido", items[0].title)
    }

    @Test
    fun `missing names get a readable fallback title`() {
        val items = ItemFactory.itemsFromEpisodes(
            episodes = listOf(episode("https://site.test/ep2", null, 2, 2)),
            site = "Gnula",
            fallbackTitle = "Anime Largo",
            tvType = "Anime",
        )
        assertEquals("Anime Largo T2E2", items[0].title)
    }

    @Test
    fun `kind inference covers movies, ovas and specials`() {
        assertEquals(ItemKind.PELICULA, ItemFactory.kindOf("Movie", "Pelicula", null))
        assertEquals(ItemKind.PELICULA, ItemFactory.kindOf("AnimeMovie", "Pelicula anime", null))
        assertEquals(ItemKind.OVA, ItemFactory.kindOf("OVA", "OVA", null))
        assertEquals(ItemKind.EPISODIO, ItemFactory.kindOf("Anime", "Episodio", 3))
        // Un episodio 0 o un titulo con "especial" son especiales aunque el
        // site los marque como anime normal.
        assertEquals(ItemKind.ESPECIAL, ItemFactory.kindOf("Anime", "Episodio", 0))
        assertEquals(ItemKind.ESPECIAL, ItemFactory.kindOf("Anime", "Especial de verano", 12))
        assertEquals(ItemKind.ESPECIAL, ItemFactory.kindOf("TvSeries", "Special", null))
    }

    @Test
    fun `episode numbers survive into the items`() {
        val items = ItemFactory.itemsFromEpisodes(
            episodes = listOf(
                episode("https://site.test/s2e5", "Episodio", 2, 5),
            ),
            site = "Latanime",
            fallbackTitle = "Anime",
            tvType = "Anime",
        )
        assertEquals(2, items[0].season)
        assertEquals(5, items[0].episode)
    }
}