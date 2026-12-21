package com.anonimo00.listas

/**
 * Decide COMO se resuelve cada item de una lista, en orden de prioridad.
 *
 * La logica vive separada de la red y de Android para poder probarla en la
 * JVM: [candidates] recibe el item y las descargas disponibles y devuelve
 * la cadena de intentos tal cual se deben probar.
 */
sealed class Resolution {

    /** La descarga de CloudStream coincide: se reproduce el archivo local. */
    data class Download(val id: Int, val uri: String, val name: String) : Resolution()

    /**
     * Hay que re-resolver en el site original: la instancia del proveedor
     * sigue cargada en CloudStream y recibe su `loadLinks` con la url de la
     * pagina del contenido.
     */
    data class ProviderResolve(val apiName: String, val dataUrl: String) : Resolution()

    /** Enlace de red guardado al anadir el item (mejor esfuerzo: caduca). */
    data class DirectUrl(val url: String) : Resolution()

    /** No hay nada que probar. */
    object None : Resolution()
}

object PlaylistResolver {

    /**
     * Cadena de resolucion de un item, de mayor a menor prioridad:
     *
     *  1. **descarga** (lo pedido explicitamente: si esta descargado, se
     *     prefiere lo descargado);
     *  2. **re-resolucion en el site** original (mas fiable que un enlace
     *     guardado, que puede haber caducado);
     *  3. **url directa** guardada (ultimo recurso).
     *
     * Se devuelven todas las candidatos viables: el reproductor va
     * probando hasta que una entrega enlaces.
     */
    fun candidates(
        item: PlaylistItem,
        downloads: List<DownloadFinder.Download>,
    ): List<Resolution> = buildList {
        val download = findDownload(item, downloads)
        if (download != null) {
            add(Resolution.Download(download.id, download.uri, download.name))
        }
        val site = item.site
        val siteUrl = item.siteUrl
        if (!site.isNullOrBlank() && !siteUrl.isNullOrBlank()) {
            add(Resolution.ProviderResolve(site, siteUrl))
        }
        item.directUrl?.takeIf { it.isNotBlank() }?.let { add(Resolution.DirectUrl(it)) }
    }

    /**
     * Descarga que corresponde al item: por id conocido, por uri conocida o
     * por coincidencia de titulo (senal de reserva para lo que se descargo
     * despues de anadir el item a la lista).
     */
    fun findDownload(
        item: PlaylistItem,
        downloads: List<DownloadFinder.Download>,
    ): DownloadFinder.Download? {
        item.downloadId?.let { id ->
            downloads.firstOrNull { it.id == id }?.let { return it }
        }
        item.downloadUri?.let { uri ->
            downloads.firstOrNull { it.uri == uri }?.let { return it }
        }
        return downloads.firstOrNull { titlesMatch(item.title, it.name) }
    }

    /**
     * true si dos nombres corresponden al mismo contenido.
     *
     * Se normaliza (minusculas, sin signos) y se acepta igualdad o
     * contencion en cualquiera de los dos sentidos. Los titulos de las
     * listas y los de los archivos descargados no suelen ser identicos,
     * asi que la contencion es la senal util.
     */
    fun titlesMatch(a: String, b: String): Boolean {
        val left = normalize(a)
        val right = normalize(b)
        if (left.isEmpty() || right.isEmpty()) return false
        if (left == right) return true
        // Contenciones cortas (< 8 caracteres) pueden ser coincidencias
        // falsas ("Ep 1" dentro de cualquier cosa): se piden mas de 7.
        if (left.length >= 8 && right.contains(left)) return true
        if (right.length >= 8 && left.contains(right)) return true
        return false
    }

    /** Normaliza un nombre para comparar: minusculas y solo letras/digitos. */
    fun normalize(name: String): String {
        val base = name.substringBeforeLast('.', name)
        return base.map { character ->
            if (character.isLetterOrDigit()) character.lowercaseChar() else ' '
        }.joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}