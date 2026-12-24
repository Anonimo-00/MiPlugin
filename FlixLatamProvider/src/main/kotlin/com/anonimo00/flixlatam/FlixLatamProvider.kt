package com.anonimo00.flixlatam

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.anonimo00.shared.LinkFilter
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
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Proveedor de flixlatam.com (peliculas, series y animes en espanol latino).
 *
 * El sitio usa el tema Dooplay: el catalogo esta en el HTML publico y el
 * reproductor (`/vidurl/...`) trae los enlaces de los servidores cifrados con
 * AES (ver [FlixLatamPlayer]).
 */
class FlixLatamProvider : MainAPI() {
    override var mainUrl = "https://flixlatam.com"
    override var name = "FlixLatam"
    override var lang = "es"
    override val hasMainPage = true
    // Los enlaces finales conservan Referer y cabeceras del extractor.
    override val hasChromecastSupport = false
    override val hasDownloadSupport = true
    /** La busqueda es una sola peticion: sirve para la busqueda rapida de la app. */
    override val hasQuickSearch = true

    /** La busqueda rapida reutiliza la busqueda normal. */
    override suspend fun quickSearch(query: String): List<SearchResponse> =
        SearchHelper.quickSearch(name, query) { siteSearch(it) }
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
    )

    override val mainPage = mainPageOf(
        "peliculas" to "Peliculas",
        "series" to "Series",
        "animes" to "Animes",
    )

    // ---------- helpers ----------

    /** Traduce la url de la ficha al tipo de contenido de CloudStream. */
    private fun urlType(url: String): TvType = when {
        url.contains("/pelicula/") -> TvType.Movie
        url.contains("/anime/") -> TvType.Anime
        else -> TvType.TvSeries
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = this.selectFirst("div.poster a[href]")?.attr("href")?.takeIf { it.isNotBlank() }
            ?: this.selectFirst("div.data h2 a[href]")?.attr("href")?.takeIf { it.isNotBlank() }
            ?: return null
        val title = this.selectFirst("div.data h2 a")?.text()?.trim()
            ?: this.selectFirst("div.poster img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val poster = this.selectFirst("div.poster img")?.attr("src")
        val year = this.selectFirst("div.data span")?.text()?.trim()?.toIntOrNull()
        return newContentSearchResponse(
            name = title,
            url = link,
            type = urlType(link),
            posterUrl = poster,
            year = year,
        )
    }

    private fun cards(document: Element): List<SearchResponse> =
        document.select("article.item").mapNotNull { it.toSearchResult() }

    // ---------- main page ----------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val document = app.get("$mainUrl/${request.data}?page=$page").document
        // El tema Dooplay marca la paginacion con `?page=N`.
        val hasNext = document.selectFirst("a[href*=\"?page=${page + 1}\"]") != null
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
        SearchHelper.smartSearch(name, query) { siteSearch(it) }

    /** Busqueda en el sitio (la usa [search] con consultas alternativas). */
    private suspend fun siteSearch(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val document = app.get("$mainUrl/search?s=$encoded").document
        return cards(document)
    }

    // ---------- load ----------

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document
        val meta = document.schemaData()
        val title = meta?.name ?: document.selectFirst("h1")?.text()?.trim() ?: return null
        val poster = meta?.image ?: document.selectFirst("div.poster img")?.attr("src")
        val description = meta?.description
            ?: document.selectFirst(".wp-content p.no-synopsis, .wp-content p")?.text()?.trim()
        val year = meta?.datePublished?.take(4)?.toIntOrNull()
        val tags = meta?.genre ?: emptyList()
        val rating = meta?.rating

        val episodes = document.select("#seasons div.se-a[data-season]").flatMap { season ->
            val seasonNumber = season.attr("data-season").toIntOrNull() ?: 1
            season.select("ul.episodios li").mapIndexed { index, item ->
                val link = item.selectFirst("a.episode-link") ?: return@mapIndexed null
                val href = link.attr("href")
                val fragment = Regex("""#s(\d+)-e(\d+)""").find(href)
                val episodeNumber = fragment?.groupValues?.get(2)?.toIntOrNull()
                    ?: item.selectFirst("div.numerando")?.text()?.trim()
                        ?.substringAfter("-")
                        ?.trim()
                        ?.toIntOrNull()
                    ?: (index + 1)
                val episodeUrl = href.substringBefore("#").let { path ->
                    "$path/temporada/$seasonNumber/capitulo/$episodeNumber"
                }
                // La url del episodio tiene que ser completa: CloudStream
                // pasa este mismo valor a `loadLinks`, que la pide tal cual.
                newEpisode("$mainUrl$episodeUrl") {
                    this.name = link.text().trim()
                    this.season = seasonNumber
                    this.episode = episodeNumber
                    this.posterUrl = item.selectFirst("img")?.attr("src")
                }
            }
        }.filterNotNull()

        val type = urlType(url)
        return newContentLoadResponse(
            name = title,
            url = url,
            type = type,
            dataUrl = url,
            episodes = if (type == TvType.Movie) emptyList() else episodes,
        ) {
            this.posterUrl = poster
            this.plot = description ?: ""
            this.tags = tags
            this.year = year
            this.score = Score.from(rating, 10)
        }
    }

    // ---------- links ----------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val links = FlixLatamPlayer.resolve(data)
        val allOrdered = LinkFilter.prioritize(
            links,
            nameOf = { it.name },
            urlOf = { it.url },
            preferMp4ForDownload = true,
        )
        val directLinks = allOrdered.filter { it.direct }
        val externalLinks = allOrdered.filter { !it.direct }
        val linksToEmit = when {
            directLinks.isNotEmpty() -> directLinks
            externalLinks.isNotEmpty() -> externalLinks.take(3)
            else -> emptyList()
        }
        var emitted = 0
        val linkCallback: (ExtractorLink) -> Unit = { link ->
            emitted++
            callback(link)
        }
        for (link in linksToEmit) {
            if (link.direct) {
                // El dominio rotado ya se ha resuelto hasta el HLS o el MP4.
                // Se entrega directamente, con el Referer y el user-agent que
                // pide el CDN. El MP4 (Voe) es el unico enlace descargable
                // tal cual por CloudStream.
                val type = if (link.isMp4) {
                    ExtractorLinkType.VIDEO
                } else {
                    ExtractorLinkType.M3U8
                }
                linkCallback.invoke(
                    newExtractorLink(link.name, link.name, link.url, type) {
                        this.referer = link.referer
                        this.headers = link.headers
                    },
                )
                continue
            }
            // Los enlaces apuntan a reproductores externos (Voe, Streamwish,
            // Vidhide...) que CloudStream ya trae extractores. El referer es la
            // pagina del reproductor, igual que en el reproductor del sitio.
            // Un extractor que lance una excepcion (caida del hoster) no
            // puede invalidar los demas servidores: se aislan y se sigue.
            //
            // Los enlaces que suelta el extractor se guardan y se entregan
            // ordenados: el MP4 va primero, porque es el unico que se puede
            // descargar tal cual (el HLS fMP4 se descarga sin su segmento de
            // inicializacion y el archivo resultante no lo reproduce ExoPlayer).
            val extracted = mutableListOf<ExtractorLink>()
            val loaded = try {
                loadExtractor(
                    link.url,
                    link.referer,
                    subtitleCallback,
                ) { extractedLink -> extracted += extractedLink }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(name, "Fallo al resolver ${link.url}: ${e.message}")
                false
            }
            val ordered = prioritizeExtractedLinks(extracted)
            for (extractedLink in ordered) {
                linkCallback.invoke(extractedLink)
            }
            if (!loaded || ordered.isEmpty()) {
                android.util.Log.w(name, "Ningun extractor pudo resolver ${link.url}")
            }
        }
        return emitted > 0
    }

    // ---------- schema.org ----------

    /**
     * El tema Dooplay incrusta los datos de la ficha en JSON-LD (schema.org).
     */
    private fun Element.schemaData(): SchemaData? {
        for (block in this.select("script[type=application/ld+json]").map { it.data() }) {
            val node = runCatching { mapper.readTree(block) }.getOrNull() ?: continue
            if (node["@type"]?.asText() !in SCHEMA_TYPES) continue
            return SchemaData(
                name = node["name"]?.asText(),
                description = node["description"]?.asText(),
                image = node["image"]?.asText(),
                datePublished = node["datePublished"]?.asText(),
                genre = node["genre"]?.mapNotNull { it.asText() } ?: emptyList(),
                rating = node["aggregateRating"]?.get("ratingValue")?.asDouble(),
            )
        }
        return null
    }
}

/**
 * Prepara los enlaces de un extractor para CloudStream.
 *
 * El extractor de Voe entrega el MP4 con el source `Voe MP4`, mientras que sus
 * playlists HLS usan `Voe`. CloudStream permite priorizar cada source por
 * separado y, ademas, vuelve a ordenar los enlaces por calidad durante la
 * descarga. Si el MP4 conserva otro source o una calidad inferior, el HLS
 * vuelve a colocarse delante aunque el proveedor lo haya entregado primero.
 *
 * Aqui se equipara el MP4 con la mejor alternativa: mismo source que sus HLS
 * y misma calidad maxima disponible. El orden de CloudStream es estable, por
 * lo que el MP4 conserva la primera posicion y se descarga como fichero
 * progresivo valido.
 */
internal suspend fun prioritizeExtractedLinks(links: List<ExtractorLink>): List<ExtractorLink> {
    if (links.isEmpty()) return links

    val highestQuality = links.maxOf { it.quality }
    val normalized = mutableListOf<ExtractorLink>()
    for (link in links) {
        if (!link.isDirectMp4()) {
            normalized += link
            continue
        }

        // `source` es inmutable en ExtractorLink, asi que se reconstruye el
        // enlace conservando todos los datos que necesita el reproductor.
        normalized += newExtractorLink(
            source = link.source.withoutMp4Suffix(),
            name = link.name,
            url = link.url,
            type = link.type,
        ) {
            this.referer = link.referer
            this.headers = link.headers
            this.quality = normalizedDownloadQuality(link.quality, highestQuality)
            this.extractorData = link.extractorData
            this.audioTracks = link.audioTracks
        }
    }

    return LinkFilter.prioritize(
        normalized,
        nameOf = { it.name },
        urlOf = { it.url },
        preferMp4ForDownload = true,
    )
}

/** Un MP4 progresivo real, no una playlist HLS con extension mp4. */
private fun ExtractorLink.isDirectMp4(): Boolean =
    type == ExtractorLinkType.VIDEO &&
        url.substringBefore('?').substringBefore('#').lowercase().endsWith(".mp4")

/** `Voe MP4` y `Voe` deben compartir la prioridad de source de CloudStream. */
internal fun String.withoutMp4Suffix(): String =
    replace(Regex("\\s+MP4$", RegexOption.IGNORE_CASE), "").trim()

/** La calidad del MP4 debe ser equivalente a la mejor alternativa disponible. */
internal fun normalizedDownloadQuality(quality: Int, highestQuality: Int): Int =
    maxOf(quality, highestQuality)

/** Tipos de schema.org que contienen los datos de la ficha. */
private val SCHEMA_TYPES = setOf("Movie", "TVSeries", "TVEpisode", "CreativeWorkSeries")

/** Datos de la ficha extraidos del JSON-LD de schema.org. */
@JsonIgnoreProperties(ignoreUnknown = true)
internal data class SchemaData(
    val name: String? = null,
    val description: String? = null,
    val image: String? = null,
    val datePublished: String? = null,
    val genre: List<String> = emptyList(),
    val rating: Double? = null,
)

