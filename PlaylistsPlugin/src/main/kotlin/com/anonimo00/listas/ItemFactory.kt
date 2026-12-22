package com.anonimo00.listas

import java.util.UUID

/**
 * Datos de episodio, independentes de las clases de CloudStream.
 *
 * La construcción de items es lógica pura (orden, tipos, títulos de
 * reserva), así que trabaja sobre este tipo propio: la conversión desde
 * `LoadResponse`/`Episode` vive en [LoadConvert] (lado de la app) y las
 * pruebas JVM no necesitan el classpath de CloudStream.
 */
data class EpisodeData(
    /** Url de la pagina del episodio en el site (lo que resuelve loadLinks). */
    val data: String,
    val name: String?,
    val season: Int?,
    val episode: Int?,
    /** Portada del episodio, si el provider la ofrece. */
    val posterUrl: String? = null,
)

/**
 * Construcción de items de lista a partir del contenido ya cargado por los
 * proveedores.
 */
object ItemFactory {

    /**
     * Tipo del item a partir del tipo de contenido (nombre del enum TvType),
     * el título y el número de episodio. Un episodio 0 o un título con
     * "especial" cuenta como especial (así se pueden mezclar en la lista sin
     * depender del site).
     */
    fun kindOf(tvType: String?, title: String?, episode: Int?): ItemKind = when {
        episode == 0 -> ItemKind.ESPECIAL
        title != null &&
            (title.contains("especial", true) || title.contains("special", true)) ->
            ItemKind.ESPECIAL
        tvType == "OVA" -> ItemKind.OVA
        tvType == "Movie" || tvType == "AnimeMovie" -> ItemKind.PELICULA
        else -> ItemKind.EPISODIO
    }

    /** Crea un item con id estable propio. */
    fun itemOf(
        title: String,
        site: String,
        siteUrl: String,
        kind: ItemKind,
        season: Int? = null,
        episode: Int? = null,
        directUrl: String? = null,
        posterUrl: String? = null,
    ): PlaylistItem = PlaylistItem(
        id = UUID.randomUUID().toString(),
        title = title,
        kind = kind,
        site = site,
        siteUrl = siteUrl,
        season = season,
        episode = episode,
        directUrl = directUrl,
        posterUrl = posterUrl,
    )

    /**
     * Items de una serie en el orden de la lista: solo los episodios con url
     * utilizable, con un título legible aunque el episode venga sin nombre.
     */
    fun itemsFromEpisodes(
        episodes: List<EpisodeData>,
        site: String,
        fallbackTitle: String,
        tvType: String?,
    ): List<PlaylistItem> = episodes
        .filter { it.data.isNotBlank() }
        .map { episode ->
            val position = episode.episode ?: 0
            val title = episode.name?.takeIf { it.isNotBlank() }
                ?: "$fallbackTitle T${episode.season ?: 1}E$position"
            itemOf(
                title = title,
                site = site,
                siteUrl = episode.data,
                kind = kindOf(tvType, title, episode.episode),
                season = episode.season,
                episode = episode.episode,
                posterUrl = episode.posterUrl,
            )
        }
}