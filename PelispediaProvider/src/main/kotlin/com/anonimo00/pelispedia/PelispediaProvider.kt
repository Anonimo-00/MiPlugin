package com.anonimo00.pelispedia

import android.util.Log
import com.anonimo00.shared.SearchHelper
import com.anonimo00.shared.newContentLoadResponse
import com.anonimo00.shared.newContentSearchResponse
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Proveedor de Pelispedia (peliculas y series en espanol).
 *
 * El sitio (WordPress, tema "torofilm") no tiene API REST publica, asi que
 * todo se parsea del HTML. Rutas principales:
 *
 *  - Catalogo: `/cartelera-peliculas/`, `/cartelera-series/`, `/category/<slug>/`.
 *  - Busqueda: `/?s=<query>`; todos los resultados caben en una sola pagina.
 *  - Ficha: `/pelicula/<slug>/` o `/serie/<slug>/`; el `postid` del contenido
 *    viene en la clase del `<body>`.
 *  - Episodios: no estan en el HTML estatico. Se piden por AJAX a
 *    `/wp-admin/admin-ajax.php` con `action=action_select_season`,
 *    `season=<n>` y `post=<postId>`; la respuesta trae `article.episodes`
 *    con enlaces a `/capitulo/<slug>/`.
 *  - Reproductores: las fichas y capitulos exponen URLs `trembed`
 *    (`?trembed=<n>&trid=<postId>&trtype=<1|2>`: 1 pelicula, 2 episodio) que
 *    envuelven en un iframe al reproductor real (`fastream.to`), que CloudStream
 *    ya sabe extraer.
 */
class PelispediaProvider : MainAPI() {
    override var mainUrl = "https://pelispedia.is"
    override var name = "Pelispedia"
    override var lang = "es"
    override val hasMainPage = true
    // El extractor final necesita Referer; Chromecast no lo reenvia.
    override val hasChromecastSupport = false
    /** La busqueda es una sola peticion: sirve para la busqueda rapida de la app. */
    override val hasQuickSearch = true

    /** La busqueda rapida reutiliza la busqueda normal. */
    override suspend fun quickSearch(query: String): List<SearchResponse> =
        SearchHelper.quickSearch(name, query) { searchPage(it) }

    // El sitio no tiene seccion de anime (ni ruta ni categoria propia),
    // asi que solo se anuncian peliculas y series.
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
    )

    /** Margen para la carga de enlaces: cada reproductor se resuelve por separado. */
    override val loadLinksTimeoutMs: Long = 180_000

    override val mainPage = mainPageOf(
        "cartelera-peliculas" to "Peliculas",
        "cartelera-series" to "Series",
        "category/accion" to "Acción",
        "category/animacion" to "Animación",
        "category/terror" to "Terror",
        "category/comedia" to "Comedia",
    )

    // ---------- helpers ----------

    /** Traduce la url de la ficha al tipo de contenido de CloudStream. */
    private fun urlType(url: String): TvType = when {
        url.contains("/serie/") -> TvType.TvSeries
        else -> TvType.Movie
    }

    /** Resuelve URLs relativas y direcciones que empiezan por `//`. */
    private fun absoluteUrl(url: String): String = when {
        url.startsWith("//") -> "https:$url"
        url.startsWith("/") -> "$mainUrl$url"
        else -> url
    }

    /**
     * La nota del sitio es la de TMDB: en las tarjetas viene como texto
     * ("TMDB 6.045") y en las fichas como `span.num` ("7.0").
     */
    private fun parseVote(text: String?): Score? {
        val cleaned = text.orEmpty()
            .replace("TMDB", "", ignoreCase = true)
            .trim()
            .replace(',', '.')
        val value = cleaned.toDoubleOrNull() ?: return null
        if (value <= 0.0 || value > 10.0) return null
        return Score.from(value, 10)
    }

    /**
     * Tarjeta de catalogo o de busqueda: `li#post-<id>` con
     * `h2.entry-title`, portada, anno, voto y `a.lnk-blk` a la ficha.
     */
    private fun Element.toSearchResult(): SearchResponse? {
        val link = selectFirst("a.lnk-blk")?.attr("href")
            ?.takeIf { it.isNotBlank() }
            ?.let(::absoluteUrl)
            ?: return null
        if (!link.contains("/pelicula/") && !link.contains("/serie/")) return null

        val title = selectFirst("h2.entry-title")?.text()?.trim()
            ?: return null
        val poster = selectFirst(".post-thumbnail img")?.attr("src")
            ?.let(::absoluteUrl)
        val year = selectFirst("span.year")?.text()?.trim()?.toIntOrNull()
        val score = parseVote(selectFirst("span.vote")?.text())
        val type = if (hasClass("type-series") || link.contains("/serie/")) {
            TvType.TvSeries
        } else {
            TvType.Movie
        }
        return newContentSearchResponse(
            name = title,
            url = link,
            type = type,
            posterUrl = fixUrlNull(poster),
            year = year,
            score = score,
        )
    }

    private fun cards(document: Element): List<SearchResponse> =
        document.select("li[id^='post-']").mapNotNull { it.toSearchResult() }

    // ---------- main page ----------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data.trim('/')
        val url = if (page > 1) "$mainUrl/$path/page/$page" else "$mainUrl/$path"
        val document = app.get(url).document
        val hasNext = PAGE_LINK_REGEX.findAll(document.html())
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .any { it == page + 1 }
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = cards(document),
                isHorizontalImages = false,
            ),
            hasNext = hasNext,
        )
    }

    // ---------- search ----------

    override suspend fun search(query: String): List<SearchResponse> =
        SearchHelper.smartSearch(name, query) { searchPage(it) }

    /** El sitio no pagina la busqueda: todas las paginas devuelven lo mismo. */
    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val list = SearchHelper.smartSearch(name, query) { searchPage(it) }
        return newSearchResponseList(list, hasNext = false)
    }

    private suspend fun searchPage(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val document = app.get("$mainUrl/?s=$encoded").document
        return cards(document)
    }

    // ---------- load ----------

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document
        val title = document.selectFirst("h1.entry-title")?.text()?.trim() ?: return null
        val poster = document.selectFirst(".post-thumbnail img")?.attr("src")
            ?.let(::absoluteUrl)
            // La ficha sirve la portada pequena; TMDB permite pedirla mayor.
            ?.replace("/t/p/w185/", "/t/p/w500/")
            ?: document.selectFirst("img.TPostBg")?.attr("src")?.let(::absoluteUrl)
        val description = document.selectFirst("div.description p")?.text()?.trim()
            ?: document.selectFirst("div.description")?.text()?.trim()
        val year = document.selectFirst("span.year")?.text()?.trim()?.toIntOrNull()
        val tags = document.select("span.genres a")
            .map { it.text().trim().trimEnd(',') }
            .filter { it.isNotBlank() }
            .distinct()
        val score = parseVote(
            document.selectFirst("span.vote .num")?.text()
                ?: document.selectFirst("span.vote")?.text(),
        )

        val type = urlType(url)
        val episodes = if (type == TvType.Movie) {
            emptyList()
        } else {
            parseSeriesEpisodes(document).map { episode ->
                newEpisode(episode.url) {
                    this.name = episode.name
                    this.season = episode.season
                    this.episode = episode.episode
                }
            }
        }

        return newContentLoadResponse(
            name = title,
            url = url,
            type = type,
            dataUrl = url,
            episodes = episodes,
        ) {
            this.posterUrl = fixUrlNull(poster)
            this.plot = description ?: ""
            this.tags = tags
            this.year = year
            this.score = score
        }
    }

    /** Datos minimos de un capitulo. */
    private data class ParsedEpisode(
        val url: String,
        val name: String,
        val season: Int,
        val episode: Int,
    )

    /**
     * Los capitulos de una serie no vienen en el HTML de la ficha: se
     * piden por temporada al AJAX del tema. Las series con una sola temporada
     * no tienen selector de temporadas, asi que se asume la 1. Si el AJAX no
     * responde, se intenta con los capitulos estaticos que haya en la pagina.
     */
    private suspend fun parseSeriesEpisodes(document: Element): List<ParsedEpisode> {
        val postId = POSTID_REGEX.find(document.html())?.groupValues?.get(1)?.toIntOrNull()
        val seasons = document.select(".sel-temp a")
            .mapNotNull { it.attr("data-season").toIntOrNull() }
            .distinct()
            .sorted()

        if (postId != null) {
            val result = LinkedHashMap<String, ParsedEpisode>()
            for (season in seasons.ifEmpty { listOf(1) }) {
                for (episode in fetchSeasonEpisodes(postId, season)) {
                    result.putIfAbsent(episode.url, episode)
                }
            }
            if (result.isNotEmpty()) return result.values.toList()
        }

        // Respaldo: algunas fichas incluyen los capitulos en el HTML estatico.
        val result = LinkedHashMap<String, ParsedEpisode>()
        for (element in document.select("#episode_by_temp article.episodes")) {
            parseEpisodeElement(element)?.let { result.putIfAbsent(it.url, it) }
        }
        return result.values.toList()
    }

    /** Pide los capitulos de una temporada al AJAX del tema. */
    private suspend fun fetchSeasonEpisodes(postId: Int, season: Int): List<ParsedEpisode> {
        val html = try {
            app.post(
                "$mainUrl/wp-admin/admin-ajax.php",
                data = mapOf(
                    "action" to "action_select_season",
                    "season" to season.toString(),
                    "post" to postId.toString(),
                ),
                headers = mapOf(
                    "Referer" to "$mainUrl/",
                    "X-Requested-With" to "XMLHttpRequest",
                ),
            ).text
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(name, "Fallo el AJAX de la temporada $season: ${e.message}")
            return emptyList()
        }
        if (html.isBlank()) return emptyList()
        return Jsoup.parse(html).select("article.episodes").mapNotNull { parseEpisodeElement(it) }
    }

    /** Parsea un `article.episodes` (viene del AJAX o del HTML estatico). */
    private fun parseEpisodeElement(element: Element): ParsedEpisode? {
        val url = element.selectFirst("a.lnk-blk")?.attr("href")
            ?.takeIf { it.isNotBlank() }
            ?.let(::absoluteUrl)
            ?: return null
        val title = element.selectFirst("h2.entry-title")?.text()?.trim().orEmpty()
        val numEpi = element.selectFirst("span.num-epi")?.text()?.trim().orEmpty()
        val numbers = EPISODE_NUMBER_REGEX.find(numEpi)?.groupValues
        val season = numbers?.get(1)?.toIntOrNull()
            ?: SEASON_SLUG_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: 1
        val episode = numbers?.get(2)?.toIntOrNull()
            ?: EPISODE_SLUG_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: 1
        return ParsedEpisode(url, title.ifBlank { "Capítulo $episode" }, season, episode)
    }

    // ---------- links ----------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = app.get(data).document

        // Peliculas y capitulos exponen sus reproductores como URLs trembed,
        // ya sea en el src de un iframe o en un atributo data-src.
        val serverUrls = linkedSetOf<String>()
        for (element in document.select("iframe[src*=trembed], [data-src*=trembed]")) {
            val candidate = element.attr("data-src").ifBlank { element.attr("src") }
            if (candidate.isNotBlank()) serverUrls += absoluteUrl(candidate)
        }

        if (serverUrls.isEmpty()) {
            Log.w(name, "La pagina $data no tiene ningun reproductor")
            return false
        }

        // Nombres de las pestanas de servidor ("Castellano"...); solo decorativo.
        val serverNames = document.select("ul.aa-tbs-video li").map { element ->
            element.selectFirst(".server")?.text()?.trim()?.trimStart('-')?.trim()
                ?.takeIf { it.isNotBlank() }
        }

        var emitted = 0
        val linkCallback: (ExtractorLink) -> Unit = { link ->
            emitted++
            callback(link)
        }

        var index = 0
        for (trembedUrl in serverUrls.take(MAX_SERVERS)) {
            val serverName = serverNames.getOrNull(index)?.takeIf { it.isNotBlank() }
                ?: "Opción ${index + 1}"
            index++
            try {
                // La URL trembed envuelve al reproductor real en un iframe.
                val wrapper = app.get(
                    trembedUrl,
                    headers = mapOf("Referer" to "$mainUrl/"),
                ).text
                val inner = INNER_IFRAME_REGEX.find(wrapper)?.groupValues?.get(1)
                    ?.replace("&amp;", "&")
                    ?.trim()
                if (inner.isNullOrBlank()) {
                    Log.w(name, "El servidor $trembedUrl no devolvio iframe interno")
                    continue
                }
                // fastream.to (y el resto de reproductores conocidos) los
                // resuelve el extractor que CloudStream ya trae.
                val loaded = loadExtractor(inner, data, subtitleCallback, linkCallback)
                if (!loaded) {
                    Log.w(name, "Ningun extractor pudo resolver el reproductor $inner ($serverName)")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(name, "Fallo al resolver el servidor $trembedUrl: ${e.message}")
            }
        }
        if (emitted == 0) {
            Log.w(name, "No se obtuvo ningun enlace para $data")
        }
        return emitted > 0
    }

    companion object {
        private val POSTID_REGEX = Regex("""postid-(\d+)""")
        private val PAGE_LINK_REGEX = Regex("""/page/(\d+)""")
        private val EPISODE_NUMBER_REGEX = Regex("""(\d+)\s*x\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val SEASON_SLUG_REGEX = Regex("""temporada-(\d+)""")
        private val EPISODE_SLUG_REGEX = Regex("""capitulo-(\d+)""")
        private val INNER_IFRAME_REGEX = Regex(
            """<iframe[^>]*?\bsrc=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE,
        )

        /** Limite de reproductores a probar por contenido. */
        private const val MAX_SERVERS = 6
    }
}
