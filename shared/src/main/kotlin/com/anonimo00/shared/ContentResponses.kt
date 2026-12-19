package com.anonimo00.shared

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse

/**
 * Constructores de respuesta comunes para los proveedores de contenido.
 *
 * CloudStream distingue las series normales de los animes: un `AnimeLoadResponse`
 * conserva los episodios agrupados por [DubStatus] y permite que la app y el
 * gestor de recordatoriosusen el estado de doblaje real. Devolver un
 * `TvSeriesLoadResponse` para un anime no pierde el archivo, pero sí el
 * comportamiento de la UI de anime.
 *
 * Estos helpers mantienen la decision en un solo sitio:
 *
 *  - [TvType.Anime] y [TvType.OVA] usan los builders de anime.
 *  - [TvType.Movie] usa el builder de pelicula.
 *  - El resto usa el builder de serie.
 */
internal fun MainAPI.newContentSearchResponse(
    name: String,
    url: String,
    type: TvType,
    posterUrl: String? = null,
    year: Int? = null,
    score: Score? = null,
): SearchResponse {
    val response = when (type) {
        TvType.Anime, TvType.OVA -> newAnimeSearchResponse(name, url, type) {
            this.posterUrl = posterUrl
            this.year = year
            this.score = score
        }

        TvType.Movie -> newMovieSearchResponse(name, url, type) {
            this.posterUrl = posterUrl
            this.year = year
            this.score = score
        }

        else -> newTvSeriesSearchResponse(name, url, type) {
            this.posterUrl = posterUrl
            this.year = year
            this.score = score
        }
    }
    return response
}

/**
 * Constructor de ficha que respeta el tipo real del contenido.
 *
 * Los animes se devuelven como `AnimeLoadResponse` y sus episodios se
 * agrupan bajo [dubStatus]. Si el sitio no permite saber si estan doblados o
 * subtitulados, se usa [DubStatus.None] en lugar de inventar una categoria.
 */
internal suspend fun MainAPI.newContentLoadResponse(
    name: String,
    url: String,
    type: TvType,
    dataUrl: String = url,
    episodes: List<Episode> = emptyList(),
    dubStatus: DubStatus = DubStatus.None,
    initializer: suspend LoadResponse.() -> Unit = { },
): LoadResponse {
    val response = when (type) {
        TvType.Anime, TvType.OVA -> newAnimeLoadResponse(
            name = name,
            url = url,
            type = type,
            comingSoonIfNone = true,
        ) {
            addEpisodes(dubStatus, episodes)
            initializer(this)
        }

        TvType.Movie -> newMovieLoadResponse(name, url, type, dataUrl) {
            initializer(this)
        }

        else -> newTvSeriesLoadResponse(name, url, type, episodes) {
            initializer(this)
        }
    }
    return response
}
