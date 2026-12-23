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
        seriesUrl: String? = null,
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
        seriesUrl = seriesUrl,
    )

    /**
     * Items de una serie en el orden de la lista: solo los episodios con url
     * utilizable, con un título legible aunque el episode venga sin nombre.
     *
     * [seriesUrl] es la pagina del contenido (la serie) de la que salen los
     * episodios: se guarda para poder sincronizar el "visto" con el
     * contenido original.
     */
    fun itemsFromEpisodes(
        episodes: List<EpisodeData>,
        site: String,
        fallbackTitle: String,
        tvType: String?,
        seriesUrl: String? = null,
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
                seriesUrl = seriesUrl,
            )
        }

    /**
     * Etiqueta que se muestra en la lista para un item.
     *
     * Los proveedores suelen nombrar los episodios con una numeración
     * corrida ("Episodio 5", "Trinity Temporada 1 Capítulo 1") que dentro de
     * una lista no aporta nada. La etiqueta preferida es el codigo
     * temporada/episodio ("T1E2"), conservando el nombre solo cuando ademas
     * informa (un titulo real del capitulo). Las peliculas se muestran con
     * su nombre.
     */
    fun displayLabel(item: PlaylistItem): String {
        val title = item.title.trim()
        if (item.kind == ItemKind.PELICULA) return title.ifBlank { item.kind.label }
        if (item.kind == ItemKind.ESPECIAL) return title.ifBlank { item.kind.label }
        val season = item.season
        val episode = item.episode
        if (season == null || episode == null) return title.ifBlank { item.kind.label }
        val code = "T${season}E${episode}"
        if (title.isEmpty()) return code
        // El titulo ya trae un codigo (p.ej. el "Serie T1E5" de reserva) o es
        // una numeración corrida del site: el codigo basta.
        if (CODE_IN_TITLE.containsMatchIn(title)) return code
        if (REDUNDANT_EPISODE_NAME.containsMatchIn(title)) return code
        return "$code — $title"
    }

    /** Un codigo "T<number>E<number>" suelto dentro del titulo. */
    private val CODE_IN_TITLE = Regex("""\bT\d+E\d+\b""", RegexOption.IGNORE_CASE)

    /** Nombres de episodio que solo numeran ("Episodio 5", "Capítulo 12"...). */
    private val REDUNDANT_EPISODE_NAME = Regex(
        """(?i)\b(episode|episodio|cap[ií]tulo|chapter)\s*\.?\s*\d+""",
    )
}