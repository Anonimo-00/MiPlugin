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
 * Las URLs de las listas usan una base `http` ficticia (ver [PlaylistUrls.BASE]):
 *
 *  - `<base>/playlist/<id>` abre la lista como una serie sintetica;
 *  - `<base>/item/<listaId>/<itemId>` es la "data" de cada episodio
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
    /** Portada del contenido, si se conocia al anadirlo (la usa la lista). */
    val posterUrl: String? = null,
    /** Url de la pagina del contenido (serie o pelicula) del que se anadio
     *  el item: con ella se calcula el id del episodio original para
     *  sincronizar el "visto" (los items antigos pueden no tenerla). */
    val seriesUrl: String? = null,
    /** Momento en que el item se marco como visto (cuando su reproduccion
     *  desde la lista termino). Null = sin ver. */
    val watchedAt: Long? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class Playlist(
    val id: String,
    val name: String,
    val createdAt: Long,
    val items: List<PlaylistItem> = emptyList(),
    /** Descripcion opcional (personalizacion): se muestra como plot. */
    val description: String? = null,
)

/** Formato del fichero JSON guardado en las preferencias. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PlaylistFile(
    val version: Int = 1,
    val playlists: List<Playlist> = emptyList(),
)

/**
 * Construye y analiza las urls de las listas.
 *
 * La base es `http` a proposito y ficticia: estas urls son identificadores,
 * no se descargan nunca. El `fixUrl()` de CloudStream solo deja pasar
 * intactas las urls que empiezan por "http"; con otro esquema (antes era
 * `listas://`) le antepone el `mainUrl` y la url llega deformada a `load()`,
 * que deja de reconocerla — era la causa del "Error loading" al abrir una
 * lista. El dominio `.invalid` esta reservado (RFC 2606) y nunca resuelve.
 */
object PlaylistUrls {
    const val BASE = "http://listas.invalid"
    private const val PLAYLIST_PREFIX = "$BASE/playlist/"
    private const val ITEM_PREFIX = "$BASE/item/"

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