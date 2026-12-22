package com.anonimo00.listas

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse

/**
 * Conversión de las fichas de CloudStream a los datos puros que usa
 * [ItemFactory]. Vive aquí (y no en ItemFactory) para que la lógica de
 * construcción de items sea testeable en la JVM sin el classpath de
 * CloudStream.
 */
object LoadConvert {

    /**
     * Episodios de una ficha, sea del tipo que sea.
     *
     * Las series guardan una lista plana y los animes un mapa por estado de
     * doblaje; ambos se aplanan aquí. Las películas devuelven lista vacía.
     */
    fun episodesOf(load: LoadResponse?): List<EpisodeData> = when (load) {
        is AnimeLoadResponse -> load.episodes.values.flatten().map { it.toData() }
        is TvSeriesLoadResponse -> load.episodes.map { it.toData() }
        else -> emptyList()
    }

    private fun com.lagradost.cloudstream3.Episode.toData(): EpisodeData =
        EpisodeData(
            data = data,
            name = name,
            season = season,
            episode = episode,
            posterUrl = posterUrl,
        )
}