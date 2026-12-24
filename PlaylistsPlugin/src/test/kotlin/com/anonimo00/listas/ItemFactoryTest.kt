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

    @Test
    fun `items remember the series url for watched sync`() {
        val items = ItemFactory.itemsFromEpisodes(
            episodes = listOf(episode("https://site.test/ep1", "Piloto", 1, 1)),
            site = "Gnula",
            fallbackTitle = "Serie",
            tvType = "TvSeries",
            seriesUrl = "https://site.test/serie/x/",
        )
        assertEquals("https://site.test/serie/x/", items[0].seriesUrl)
        // Los itemOf de pelicula tambien aceptan la url del contenido.
        val movie = ItemFactory.itemOf(
            title = "Pelicula",
            site = "Gnula",
            siteUrl = "https://site.test/pelicula/x/",
            kind = ItemKind.PELICULA,
            seriesUrl = "https://site.test/pelicula/x/",
        )
        assertEquals("https://site.test/pelicula/x/", movie.seriesUrl)
    }

    @Test
    fun `display label prefers the season episode code`() {
        // Numeracion corrida del site: el codigo basta.
        val corrido = ItemFactory.itemOf(
            title = "Episodio 5",
            site = "Gnula",
            siteUrl = "https://site.test/ep5/",
            kind = ItemKind.EPISODIO,
            season = 1,
            episode = 5,
        )
        assertEquals("T1E5", ItemFactory.displayLabel(corrido))
        // Titulo con la serie y codigo de reserva: tampoco aporta.
        val reserva = ItemFactory.itemOf(
            title = "Anime Largo T2E2",
            site = "Gnula",
            siteUrl = "https://site.test/e2/",
            kind = ItemKind.EPISODIO,
            season = 2,
            episode = 2,
        )
        assertEquals("T2E2", ItemFactory.displayLabel(reserva))
        // "Trinity Temporada 1 Capítulo 1" es numeracion corrida disfrazada.
        val capitulo = ItemFactory.itemOf(
            title = "Trinity Temporada 1 Capítulo 1",
            site = "Pelispedia",
            siteUrl = "https://site.test/c1/",
            kind = ItemKind.EPISODIO,
            season = 1,
            episode = 1,
        )
        assertEquals("T1E1", ItemFactory.displayLabel(capitulo))
    }

    @Test
    fun `display label keeps informative episode names`() {
        val real = ItemFactory.itemOf(
            title = "La batalla de los cinco ejércitos",
            site = "Gnula",
            siteUrl = "https://site.test/ep7/",
            kind = ItemKind.EPISODIO,
            season = 3,
            episode = 7,
        )
        assertEquals("T3E7 — La batalla de los cinco ejércitos", ItemFactory.displayLabel(real))
        // Peliculas: su nombre, sin codigo.
        val movie = ItemFactory.itemOf(
            title = "La bola negra",
            site = "Pelispedia",
            siteUrl = "https://site.test/pelicula/bola-negra/",
            kind = ItemKind.PELICULA,
        )
        assertEquals("La bola negra", ItemFactory.displayLabel(movie))
        // Especiales: el titulo tal cual (no tienen T/E utiles).
        val especial = ItemFactory.itemOf(
            title = "Especial de verano",
            site = "Latanime",
            siteUrl = "https://site.test/sp/",
            kind = ItemKind.ESPECIAL,
            season = 1,
            episode = 0,
        )
        assertEquals("Especial de verano", ItemFactory.displayLabel(especial))
        // Sin temporada/episodio conocidos: el titulo se queda.
        val sinNumero = ItemFactory.itemOf(
            title = "OVA especial",
            site = "Gnula",
            siteUrl = "https://site.test/ova/",
            kind = ItemKind.OVA,
        )
        assertEquals("OVA especial", ItemFactory.displayLabel(sinNumero))
    }
}