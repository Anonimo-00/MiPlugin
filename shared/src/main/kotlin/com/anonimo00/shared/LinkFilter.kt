package com.anonimo00.shared

/**
 * Filtro y priorizador de enlaces de reproducción/descarga.
 *
 * Se coloca entre el proveedor y CloudStream para que, de todos los enlaces
 * que el proveedor puede extraer, solo se entreguen los relevantes y en el
 * mejor orden:
 *
 *  1. **Idioma**: se prioriza español latino (LAT) sobre castellano (ES). Los
 *     enlaces sin etiqueta de idioma se mantienen (no se descarta nada válido
 *     por no llevar etiqueta).
 *  2. **Calidad**: se ordenan por resolución (1080 > 720 > 480 > otros).
 *  3. **Formato para descarga**: si se pide, los MP4 directo van primero
 *     (para que la descarga no se cancele probando un HLS vacío antes).
 *
 * Es una **función pura, sin IO y sincrónica**: no puede bloquear a
 * CloudStream ni retrasar la interfaz. Es genérica: funciona con cualquier
 * tipo que exponga un nombre y una URL.
 */
internal object LinkFilter {

    /**
     * Devuelve los elementos ordenados por prioridad.
     *
     * @param items enlaces tal y como los entrega el proveedor.
     * @param nameOf función que extrae el nombre legible de cada elemento.
     * @param urlOf función que extrae la URL de cada elemento.
     * @param preferMp4ForDownload si es cierto, los enlaces MP4 directo van
     *        primero (útil para descargas). Si es falso, se respeta el orden
     *        de calidad.
     */
    fun <T> prioritize(
        items: List<T>,
        nameOf: (T) -> String,
        urlOf: (T) -> String,
        preferMp4ForDownload: Boolean = false,
    ): List<T> {
        if (items.isEmpty()) return items
        return items.sortedWith(compareBy(
            { -languageRank(nameOf(it)) },    // LAT (0) antes que ES (1) antes que otros (2)
            { -qualityRank(nameOf(it)) },     // más resolución primero
            { mp4Rank(nameOf(it), urlOf(it), preferMp4ForDownload) }, // MP4/voe primero si se pide
            { nameOf(it) },
        ))
    }

    /** 0 = LAT/LATINO, 1 = ES/ESPAÑOL/CASTELLANO, 2 = otro o sin etiqueta. */
    private fun languageRank(name: String): Int {
        val n = name.lowercase()
        return when {
            n.contains("lat") || n.contains("latino") -> 0
            n.contains("es") || n.contains("español") || n.contains("castellano") -> 1
            else -> 2
        }
    }

    /** 0 = 1080/FHD, 1 = 720/HD, 2 = 480/SD, 3 = sin resolución conocida. */
    private fun qualityRank(name: String): Int {
        val n = name.lowercase()
        return when {
            n.contains("1080") || n.contains("full hd") || n.contains("fhd") -> 0
            n.contains("720") || n.contains("hd") -> 1
            n.contains("480") || n.contains("sd") -> 2
            else -> 3
        }
    }

    /** 0 = MP4 directo o Voe (si se pide priorizar para descarga), 1 = cualquier otro. */
    private fun mp4Rank(name: String, url: String, preferMp4: Boolean): Int =
        if (preferMp4 && (url.contains(".mp4", ignoreCase = true) || name.contains("voe", ignoreCase = true))) 0 else 1
}
