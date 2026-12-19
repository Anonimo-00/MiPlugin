package com.anonimo00.hdfull

import org.jsoup.nodes.Element
import java.net.URI

/** Episodio normalizado, sin dependencias de Android, para poder probarlo en JVM. */
internal data class HdfullEpisodeInfo(
    val url: String,
    val name: String,
    val season: Int,
    val episode: Int,
)

/** Temporada enlazada desde la ficha. */
internal data class HdfullSeasonInfo(
    val number: Int,
    val url: String,
)

/**
 * Extrae y normaliza episodios y temporadas del HTML de HDFull.
 *
 * El sitio suele repetir el mismo enlace (miniatura y titulo), por lo que se
 * deduplica por URL canonica y se conserva el titulo mas descriptivo.
 */
internal object HdfullEpisodeParser {
    private val EPISODE_URL_REGEX = Regex("""/temporada-(\d+)/episodio-(\d+)""")
    private val SEASON_URL_REGEX = Regex("""/temporada-(\d+)""")
    private val SEASON_TEXT_REGEX = Regex("""(?i)temporada\s*(\d+)""")

    fun episodes(document: Element, baseUrl: String): List<HdfullEpisodeInfo> {
        val parsed = document.select("a[href*='/episodio-']").mapNotNull { link ->
            val href = link.attr("href").trim()
            if (href.isBlank()) return@mapNotNull null
            val url = absoluteUrl(baseUrl, href) ?: return@mapNotNull null
            val match = EPISODE_URL_REGEX.find(url) ?: return@mapNotNull null
            val season = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val episode = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val title = link.text().trim().takeIf { it.isNotBlank() }
                ?: "Episodio $episode"
            HdfullEpisodeInfo(url, title, season, episode)
        }
        return merge(parsed)
    }

    /**
     * Devuelve todas las temporadas enlazadas. No se interrumpe en el primer
     * hueco: una serie puede no tener temporada 3 y sí tener la 4.
     */
    fun seasons(document: Element, baseUrl: String): List<HdfullSeasonInfo> {
        val candidates = LinkedHashSet<Element>()
        document.select("#season-list a").forEach { candidates += it }
        document.select("a[href*='/temporada-']").forEach { candidates += it }
        document.select("img[original-title], img[title]").forEach { image ->
            val anchor: Element? = image.closest("a")
            if (anchor != null) candidates += anchor
        }
        document.select("[data-season]").forEach { element ->
            val anchor: Element? = element.closest("a")
            if (anchor != null) candidates += anchor
        }

        val documentSlug = slugFromDocument(document)
        val byNumber = linkedMapOf<Int, HdfullSeasonInfo>()
        for (link in candidates) {
            val href = link.attr("href").trim()
            val absolute = if (href.isBlank() || href.startsWith("javascript:", ignoreCase = true)) {
                null
            } else {
                absoluteUrl(baseUrl, href)
            }
            val number = seasonNumber(link, absolute)
            if (number == null || number <= 0) continue
            val slug = slugFromUrl(absolute) ?: documentSlug
            val url = when {
                absolute != null && absolute.contains("/temporada-$number") -> absolute
                slug != null -> "${baseUrl.trimEnd('/')}/serie/$slug/temporada-$number"
                absolute != null -> absolute
                else -> continue
            }
            val current = byNumber[number]
            if (current == null || !current.url.contains("/temporada-$number")) {
                byNumber[number] = HdfullSeasonInfo(number, url)
            }
        }
        return byNumber.values.sortedBy { it.number }
    }

    private fun seasonNumber(link: Element, absoluteUrl: String?): Int? {
        SEASON_URL_REGEX.find(absoluteUrl ?: "")?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        val hints = listOf(
            link.text(),
            link.attr("title"),
            link.attr("data-season"),
            link.selectFirst("img")?.attr("original-title").orEmpty(),
            link.selectFirst("img")?.attr("title").orEmpty(),
        )
        for (hint in hints) {
            val text = hint.trim()
            SEASON_TEXT_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
            text.toIntOrNull()?.let { return it }
        }
        return null
    }

    private fun slugFromDocument(document: Element): String? {
        val urls = buildList {
            document.select("a[href*='/serie/']").forEach { add(it.attr("href")) }
            document.select("meta[property='og:url']").forEach { add(it.attr("content")) }
        }
        return urls.firstNotNullOfOrNull(::slugFromUrl)
    }

    private fun slugFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val marker = "/serie/"
        val index = url.indexOf(marker)
        if (index < 0) return null
        return url.substring(index + marker.length)
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .takeIf { it.isNotBlank() }
    }

    /** Combina listas de distintas fuentes sin duplicar ni perder titulos. */
    fun merge(vararg lists: List<HdfullEpisodeInfo>): List<HdfullEpisodeInfo> {
        val byUrl = linkedMapOf<String, HdfullEpisodeInfo>()
        for (list in lists) {
            for (candidate in list) {
                val key = canonicalUrl(candidate.url)
                val current = byUrl[key]
                if (current == null) {
                    byUrl[key] = candidate
                    continue
                }
                val generic = "Episodio ${candidate.episode}"
                val betterName = when {
                    current.name == generic && candidate.name != generic -> candidate.name
                    else -> current.name
                }
                byUrl[key] = current.copy(name = betterName)
            }
        }
        return byUrl.values.sortedWith(
            compareBy<HdfullEpisodeInfo> { it.season }
                .thenBy { it.episode }
                .thenBy { it.url },
        )
    }

    internal fun canonicalUrl(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull()
            ?: return url.substringBefore('?').substringBefore('#').trimEnd('/')
        val path = uri.rawPath.orEmpty().trimEnd('/')
        return buildString {
            if (!uri.scheme.isNullOrBlank()) {
                append(uri.scheme)
                append("://")
            }
            if (!uri.host.isNullOrBlank()) append(uri.host)
            append(path)
        }.ifBlank { url }
    }

    private fun absoluteUrl(baseUrl: String, href: String): String? {
        return runCatching {
            val base = URI(baseUrl.trimEnd('/') + "/")
            base.resolve(href).toString()
        }.getOrNull()
    }
}
