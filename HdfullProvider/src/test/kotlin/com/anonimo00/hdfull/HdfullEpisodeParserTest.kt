package com.anonimo00.hdfull

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HdfullEpisodeParserTest {
    @Test
    fun episodesAreDeduplicatedAndSorted() {
        val document = Jsoup.parse(
            """
            <div>
              <a href="/serie/demo/temporada-1/episodio-2"><img src="thumb.jpg"></a>
              <a href="/serie/demo/temporada-1/episodio-2">Episodio dos</a>
              <a href="/serie/demo/temporada-1/episodio-1?ref=card">Episodio uno</a>
              <a href="/serie/demo/temporada-2/episodio-1">Final</a>
            </div>
            """.trimIndent(),
        )

        val episodes = HdfullEpisodeParser.episodes(document, "https://hdfull.org")

        assertEquals(3, episodes.size)
        assertEquals(listOf(1, 1, 2), episodes.map { it.season })
        assertEquals(listOf(1, 2, 1), episodes.map { it.episode })
        assertEquals("Episodio dos", episodes[1].name)
        assertEquals(
            "https://hdfull.org/serie/demo/temporada-1/episodio-1?ref=card",
            episodes[0].url,
        )
    }

    @Test
    fun allLinkedSeasonsAreKeptIncludingGaps() {
        val document = Jsoup.parse(
            """
            <ul id="season-list">
              <li><a href="/serie/demo/temporada-1">Temporada 1</a></li>
              <li><a href="/serie/demo/temporada-3">Temporada 3</a></li>
              <li><a href="/serie/demo/temporada-4">Temporada 4</a></li>
            </ul>
            <a href="/serie/demo/temporada-1/episodio-1">Episodio actual</a>
            """.trimIndent(),
        )

        val seasons = HdfullEpisodeParser.seasons(document, "https://hdfull.org")

        assertEquals(listOf(1, 3, 4), seasons.map { it.number })
        assertEquals(
            "https://hdfull.org/serie/demo/temporada-3",
            seasons[1].url,
        )
    }

    @Test
    fun seasonCardsWithoutUsableHrefStillProduceSeasonUrls() {
        val document = Jsoup.parse(
            """
            <meta property="og:url" content="https://hdfull.org/serie/demo">
            <div class="season-card"><a href="#"><img original-title="Temporada 5"></a></div>
            """.trimIndent(),
        )

        val seasons = HdfullEpisodeParser.seasons(document, "https://hdfull.org")

        assertEquals(1, seasons.size)
        assertEquals(5, seasons.single().number)
        assertEquals(
            "https://hdfull.org/serie/demo/temporada-5",
            seasons.single().url,
        )
    }

    @Test
    fun episodesFromSeveralSeasonDocumentsMergeWithoutDuplicates() {
        val first = Jsoup.parse(
            """<a href="/serie/demo/temporada-1/episodio-1">Uno</a>""",
        )
        val third = Jsoup.parse(
            """
            <a href="/serie/demo/temporada-3/episodio-1"><img></a>
            <a href="/serie/demo/temporada-3/episodio-1">Tres</a>
            """.trimIndent(),
        )

        val merged = HdfullEpisodeParser.merge(
            HdfullEpisodeParser.episodes(first, "https://hdfull.org"),
            HdfullEpisodeParser.episodes(third, "https://hdfull.org"),
        )

        assertEquals(2, merged.size)
        assertEquals(listOf(1, 3), merged.map { it.season })
        assertEquals("Tres", merged[1].name)
        assertTrue(merged.all { it.url.startsWith("https://hdfull.org/serie/demo/") })
    }
}
