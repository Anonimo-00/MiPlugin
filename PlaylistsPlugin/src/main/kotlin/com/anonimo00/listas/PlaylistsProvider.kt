package com.anonimo00.listas

import android.content.Context
import android.net.Uri
import android.util.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.io.File

/**
 * Proveedor "Mis Listas": expone las listas de reproduccion guardadas como
 * si fueran series sinteticas.
 *
 * Cada lista se abre como una serie cuyos episodios SON los items de la
 * lista, en su orden: asi el "siguiente episodio" de CloudStream recorre la
 * lista entera (temporadas, peliculas, OVAs y especiales mezclados) sin
 * necesidad de ninguna pantalla extra.
 *
 * Al darle a reproducir un item, [loadLinks] resuelve el contenido con esta
 * cadena de prioridad (ver [PlaylistResolver]):
 *
 *  1. la descarga local, si la hay;
 *  2. la re-resolucion en el site original, usando la instancia del
 *     proveedor que CloudStream tiene cargada ([APIHolder.getApiFromNameNull]);
 *  3. la url directa guardada (mejor esfuerzo).
 *
 * Como los items se resuelven a enlaces/descargas normales del reproductor,
 * el boton DLNA de otros plugins (DlnaCaster) funciona sobre las listas sin
 * ningun cambio adicional.
 */
class PlaylistsProvider(
    private val context: Context,
    private val store: PlaylistStore,
) : MainAPI() {

    override var name = "Mis Listas"
    override var lang = "es"

    // Base http ficticia (ver PlaylistUrls.BASE): evita que fixUrl() deforme
    // las urls de las listas y hace que getApiFromUrlNull nos identifique.
    override var mainUrl = PlaylistUrls.BASE
    override val hasMainPage = true
    /** La busqueda es local (preferencias): responde al instante. */
    override val hasQuickSearch = true
    override val hasChromecastSupport = false
    override val hasDownloadSupport = false
    override val mainPage = mainPageOf("listas" to "Mis listas")

    override suspend fun search(query: String): List<SearchResponse> =
        store.list().filter { matches(it.name, query) }.map { searchResponseOf(it) }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        if (page > 1) return newSearchResponseList(emptyList())
        return newSearchResponseList(search(query))
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        if (page > 1) return newHomePageResponse(request.name, emptyList())
        return newHomePageResponse(request.name, store.list().map { searchResponseOf(it) })
    }

    /** Abre una lista como una serie sintetica con sus items como episodios. */
    override suspend fun load(url: String): LoadResponse? {
        val playlistId = PlaylistUrls.playlistId(url) ?: return null
        val playlist = store.get(playlistId) ?: return null
        // Portada y fondo de la lista: los del primer item que tenga imagen.
        val poster = playlist.items.firstOrNull { !it.posterUrl.isNullOrBlank() }?.posterUrl
        val episodes = playlist.items.mapIndexed { index, item ->
            newEpisode(
                url = PlaylistUrls.itemUrl(playlist.id, item.id),
                fix = false,
                initializer = {
                    // Etiqueta legible ("T1E2 — nombre" o el nombre de la
                    // pelicula) en vez de la numeracion corrida del site.
                    name = ItemFactory.displayLabel(item)
                    season = 1
                    // El numero dentro de la lista es el que da el orden de
                    // reproduccion (y el "siguiente episodio" de la app).
                    episode = index + 1
                    posterUrl = item.posterUrl
                    description = buildString {
                        append(item.kind.label)
                        if (!item.site.isNullOrBlank()) append(" · ${item.site}")
                        if (item.watchedAt != null) append(" · Visto")
                    }
                },
            )
        }
        return newTvSeriesLoadResponse(
            name = playlist.name,
            url = url,
            type = TvType.TvSeries,
            episodes = episodes,
        ) {
            plot = playlist.description?.takeIf { it.isNotBlank() }
                ?: "Lista de reproduccion con ${playlist.items.size} elementos en orden"
            posterUrl = poster
            backgroundPosterUrl = poster
        }
    }

    /** Resuelve un item de la lista con la cadena de prioridad. */
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val ref = PlaylistUrls.itemRef(data) ?: return false
        val playlist = store.get(ref.playlistId) ?: return false
        val item = playlist.items.firstOrNull { it.id == ref.itemId }
        if (item == null) {
            Log.w(TAG, "El item ${ref.itemId} ya no esta en la lista ${ref.playlistId}")
            return false
        }

        val downloads = DownloadFinder.list(context)
        for (candidate in PlaylistResolver.candidates(item, downloads)) {
            when (candidate) {
                is Resolution.Download -> {
                    if (uriReadable(candidate.uri)) {
                        Log.d(TAG, "Item '${item.title}' reproducido desde la descarga")
                        callback(
                            newExtractorLink(
                                source = SOURCE,
                                name = item.title,
                                url = candidate.uri,
                                type = ExtractorLinkType.VIDEO,
                            ),
                        )
                        return true
                    }
                    Log.w(TAG, "La descarga '${candidate.name}' ya no se puede leer")
                }

                is Resolution.ProviderResolve -> {
                    // La instancia original del proveedor sigue cargada en
                    // CloudStream: se le pide que resuelva la url del sitio.
                    val api = APIHolder.getApiFromNameNull(candidate.apiName)
                    if (api == null) {
                        Log.w(TAG, "El proveedor '${candidate.apiName}' no esta disponible")
                    } else if (api === this) {
                        // Nunca a si mismo: evitaria una recursion infinita.
                        Log.w(TAG, "Referencia circular en la lista")
                    } else {
                        var resolved = false
                        try {
                            api.loadLinks(candidate.dataUrl, isCasting, subtitleCallback) { link ->
                                callback(link)
                                resolved = true
                            }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            // Todo el loadLinks fue cancelado desde fuera (el
                            // reproductor libero la coroutine): probar con el
                            // siguiente candidato seria inutil, se propaga.
                            throw cancelled
                        } catch (error: Exception) {
                            Log.w(TAG, "La re-resolucion en ${candidate.apiName} fallo: ${error.message}")
                        }
                        if (resolved) {
                            Log.d(TAG, "Item '${item.title}' re-resuelto en ${candidate.apiName}")
                            return true
                        }
                    }
                }

                is Resolution.DirectUrl -> {
                    Log.d(TAG, "Item '${item.title}' con la url directa guardada")
                    callback(
                        newExtractorLink(
                            source = SOURCE,
                            name = item.title,
                            url = candidate.url,
                            type = typeOfUrl(candidate.url),
                        ),
                    )
                    return true
                }

                Resolution.None -> Unit
            }
        }
        Log.w(TAG, "No se pudo resolver '${item.title}' (ni descarga, ni site, ni url)")
        return false
    }

    /** Comportamiento de busqueda: contiene el nombre, sin mayusculas. */
    private fun matches(name: String, query: String): Boolean {
        val clean = query.trim()
        if (clean.isEmpty()) return true
        return name.contains(clean, ignoreCase = true)
    }

    private fun searchResponseOf(playlist: Playlist): SearchResponse {
        // La lista se muestra con la portada de su primer item que tenga.
        val poster = playlist.items.firstOrNull { !it.posterUrl.isNullOrBlank() }?.posterUrl
        return newTvSeriesSearchResponse(
            name = playlist.name,
            url = PlaylistUrls.playlistUrl(playlist.id),
            type = TvType.TvSeries,
            // Las urls propias no se pueden "arreglar" contra mainUrl.
            fix = false,
        ).apply { posterUrl = poster }
    }

    /** true si la uri se puede abrir para leer (content:// o file://). */
    private fun uriReadable(uri: String): Boolean = runCatching {
        when {
            uri.startsWith("content://") ->
                context.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { true } == true
            uri.startsWith("file://") ->
                File(Uri.parse(uri).path ?: uri.removePrefix("file://")).exists()
            else -> false
        }
    }.getOrDefault(false)

    /** Tipo de enlace segun la extension de la url. */
    private fun typeOfUrl(url: String): ExtractorLinkType {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".m3u8") -> ExtractorLinkType.M3U8
            else -> ExtractorLinkType.VIDEO
        }
    }

    private companion object {
        const val TAG = "MisListas"

        /** Origen de los enlaces que emite este proveedor. */
        const val SOURCE = "MisListas"
    }
}