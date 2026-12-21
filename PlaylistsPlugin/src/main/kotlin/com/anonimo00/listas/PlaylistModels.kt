package com.anonimo00.listas

import com.fasterxml.jackson.annotation.JsonIgnoreProperties

/**
 * Modelos de las listas de reproduccion.
 *
 * Una [Playlist] es una secuencia ordenada de [PlaylistItem]s. Cada item
 * apunta a un contenido real (episodio de una temporada, pelicula, OVA o
 * especial) de una de tres formas:
 *
 *  1. por su **descarga** local (`downloadId` / `downloadUri`), que es lo
 *     que se prefiere si existe;
 *  2. por su **referencia en el sitio** original (`site` + `siteUrl`), que
 *     permite volver a resolver el enlace en tiempo de reproduccion usando
 *     la instancia del proveedor que aun esta cargada en CloudStream;
 *  3. por una **url directa** guardada (`directUrl`), ultimo recurso (los
 *     enlaces de los sitios suelen caducar).
 *
 * Las URLs de la lista usan el esquema propio `listas://`:
 *
 *  - `listas://playlist/<id>` abre la lista como una serie sintetica;
 *  - `listas://item/<listaId>/<itemId>` es la "data" de cada episodio
 *     sintetico (lo que recibe `loadLinks`).
 */
enum class ItemKind(val label: String) {
    PELICULA("Pelicula"),
    EPISODIO("Episodio"),
    OVA("OVA"),
    ESPECIAL("Especial"),
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class PlaylistItem(
    /** Identificador estable (UUID): las urls de los items no se desalinean
     *  si la lista se reordena o se borra algo del medio. */
    val id: String,
    val title: String,
    val kind: ItemKind = ItemKind.EPISODIO,
    /** Nombre del proveedor original (el `apiName`, p.ej. "Cinecalidad"). */
    val site: String? = null,
    /** Url de la pagina del episodio/pelicula en el site (la "data" del
     *  ResultEpisode original: lo que recibe su loadLinks). */
    val siteUrl: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    /** Enlace de red guardado al anadir el item (mejor esfuerzo: caduca). */
    val directUrl: String? = null,
    /** Id de la descarga de CloudStream, si al anadirlo ya estaba descargado. */
    val downloadId: Int? = null,
    /** Uri (content:// o file://) de la descarga, si se conocia. */
    val downloadUri: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class Playlist(
    val id: String,
    val name: String,
    val createdAt: Long,
    val items: List<PlaylistItem> = emptyList(),
)

/** Formato del fichero JSON guardado en las preferencias. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PlaylistFile(
    val version: Int = 1,
    val playlists: List<Playlist> = emptyList(),
)

/** Construye y analiza las urls propias del esquema `listas://`. */
object PlaylistUrls {
    const val SCHEME = "listas"
    private const val PLAYLIST_PREFIX = "$SCHEME://playlist/"
    private const val ITEM_PREFIX = "$SCHEME://item/"

    fun playlistUrl(id: String): String = "$PLAYLIST_PREFIX$id"

    fun itemUrl(playlistId: String, itemId: String): String = "$ITEM_PREFIX$playlistId/$itemId"

    /** Id de lista de una url `listas://playlist/<id>`. */
    fun playlistId(url: String): String? =
        url.takeIf { it.startsWith(PLAYLIST_PREFIX) }
            ?.removePrefix(PLAYLIST_PREFIX)
            ?.takeIf { it.isNotBlank() }

    /** Referencia (lista + item) de una url `listas://item/<lista>/<item>`. */
    data class ItemRef(val playlistId: String, val itemId: String)

    fun itemRef(url: String): ItemRef? {
        if (!url.startsWith(ITEM_PREFIX)) return null
        val parts = url.removePrefix(ITEM_PREFIX).split('/')
        val playlistId = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return null
        val itemId = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
        return ItemRef(playlistId, itemId)
    }
}