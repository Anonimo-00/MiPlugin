package com.anonimo00.sololatino

import android.webkit.CookieManager
import com.lagradost.cloudstream3.utils.getAndUnpack
import kotlinx.coroutines.delay
import java.net.URI

/**
 * Resolutor de los reproductores externos que entrega el servidor EMBED69
 * (Voe, Streamwish, Vidhide...).
 *
 * Los reproductores publican varias calidades y dominios en su propio
 * javascript. Vidhide, por ejemplo, deja `hls2`, `hls3` y `hls4`, pero el
 * primero que pide el navegador (`hls4`, el proxy del propio reproductor) no
 * responde; el que si funciona es `hls3`. Antes se devolvia la primera
 * peticion interceptada, asi que el reproductor se quedaba cargando para
 * siempre. Ahora se leen todas las fuentes de la pagina y se ordenan para
 * probar primero la que funciona.
 */
internal object SoloLatinoStream {

    /** Tiempo que se espera a cada reproductor antes de pasar al siguiente. */
    private const val TIMEOUT_MS = 8_000L

    /** Tiempo que se espera a que cargue la pagina del reproductor. */
    private const val LOAD_TIMEOUT_MS = 8_000L

    /** Fuentes que el reproductor deja en su javascript. */
    private val SOURCE_REGEX = Regex("\"(hls\\d*|file)\"\\s*:\\s*\"([^\"]+)\"")

    /** Fuentes sueltas que no estan en el objeto `links`. */
    private val URL_REGEX = Regex("""https?://[^"'\s\\]+\.(?:m3u8|txt)(?:\?[^"'\s\\]*)?""")

    /**
     * Resuelve el reproductor [playerUrl] y devuelve todos los streams que
     * sirve. Se devuelven varias calidades/dominios porque no todos
     * responden y el reproductor de CloudStream puede elegir otro.
     *
     * @param name nombre del servidor (para el log y para el enlace).
     * @param playerUrl pagina del reproductor.
     * @param referer pagina desde la que se abre (algunos lo piden).
     */
    suspend fun resolve(name: String, playerUrl: String, referer: String?): List<SoloLatinoLink> {
        SoloLatinoWeb.interceptedStream = null
        SoloLatinoWeb.interceptedHeaders = emptyMap()
        val headers = referer?.let { mapOf("Referer" to it) } ?: emptyMap()
        if (!SoloLatinoWeb.loadOnce(playerUrl, headers, LOAD_TIMEOUT_MS)) {
            android.util.Log.w(
                SoloLatinoWeb.TAG,
                "No se pudo cargar el reproductor $playerUrl",
            )
            return emptyList()
        }

        // Primero se leen las fuentes del javascript de la pagina: es
        // inmediato y no hay que esperar a que el reproductor falle.
        val extracted = extractSources(SoloLatinoWeb.currentDom(), playerUrl)
        if (extracted.isNotEmpty()) {
            android.util.Log.d(
                SoloLatinoWeb.TAG,
                "streams de $name: " + extracted.joinToString { it.take(90) },
            )
            return extracted.map { url ->
                streamLink(name, url, playerUrl)
            }
        }

        // Si la pagina no publica las fuentes, se espera a que el navegador
        // pida la playlist.
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val stream = SoloLatinoWeb.interceptedStream
            if (!stream.isNullOrBlank()) {
                val requestHeaders = SoloLatinoWeb.interceptedHeaders
                // El Referer bueno es la pagina del propio reproductor: el
                // `referer` que llega aqui es la pagina de EMBED69, no la del
                // CDN.
                val page = requestHeaders["referer"] ?: playerUrl
                android.util.Log.d(SoloLatinoWeb.TAG, "stream de $name: $stream")
                return listOf(
                    streamLink(
                        name,
                        stream,
                        page,
                        requestHeaders["origin"],
                        requestHeaders["cookie"],
                    ),
                )
            }
            delay(250)
        }
        android.util.Log.w(
            SoloLatinoWeb.TAG,
            "El reproductor $playerUrl no ha pedido ninguna playlist",
        )
        return emptyList()
    }

    /** Construye un enlace con las cabeceras que necesita el CDN. */
    private fun streamLink(
        name: String,
        url: String,
        referer: String,
        origin: String? = null,
        cookie: String? = null,
    ): SoloLatinoLink {
        val streamHeaders = buildMap {
            put("Referer", referer)
            // El reproductor de CloudStream usa su propio user-agent (y a
            // veces no manda cookies): muchos CDN los rechazan, asi que se
            // repite el del navegador.
            put("User-Agent", SoloLatinoWeb.browserUserAgent())
            origin?.let { put("Origin", it) }
            cookie?.let { put("Cookie", it) }
            // Cookies que tiene el navegador para ese dominio.
            runCatching { CookieManager.getInstance().getCookie(url) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { put("Cookie", it) }
        }
        // Un `.mp4` no puede entregarse como si fuera una playlist HLS.
        val kind = if (url.substringBefore('?').endsWith(".mp4", true)) {
            SoloLatinoKind.MP4
        } else {
            SoloLatinoKind.HLS
        }
        return SoloLatinoLink(
            name = name,
            url = url,
            kind = kind,
            referer = referer,
            headers = streamHeaders,
        )
    }

    /**
     * Saca las fuentes de la pagina. El javascript suele venir empaquetado
     * con el packer de Dean Edwards, asi que se desempaqueta antes.
     */
    private fun extractSources(html: String, pageUrl: String): List<String> {
        if (html.isBlank()) return emptyList()
        val unpacked = runCatching { getAndUnpack(html) }.getOrNull().orEmpty()
        val text = if (unpacked.isNotBlank()) unpacked else html
        val found = LinkedHashMap<String, String>()

        for (match in SOURCE_REGEX.findAll(text)) {
            val raw = match.groupValues[2].replace("\\/", "/")
            val source = absolute(raw, pageUrl) ?: continue
            if (!isStream(source)) continue
            found[source] = match.groupValues[1].lowercase()
        }
        for (match in URL_REGEX.findAll(text)) {
            val source = absolute(match.value.replace("\\/", "/"), pageUrl) ?: continue
            if (!isStream(source)) continue
            found.putIfAbsent(source, "url")
        }

        // Vidhide: hls3 es el que responde; hls4 es el proxy que se queda
        // colgado. Se prueban en ese orden.
        return found.entries
            .sortedWith(compareBy { priority(it.value) })
            .map { it.key }
    }

    /** Prioridad de cada fuente dentro del javascript del reproductor. */
    private fun priority(key: String): Int = when (key) {
        // Vidhide: hls3 responde; hls2 y hls4 son el mismo proxy muerto.
        "hls3" -> 0
        "file", "hls" -> 1
        "hls4" -> 3
        "hls2" -> 2
        else -> 2
    }

    /** true si la url parece una playlist o un video. */
    private fun isStream(url: String): Boolean {
        val clean = url.substringBefore('?').lowercase()
        return clean.endsWith(".m3u8") ||
            clean.endsWith(".txt") ||
            clean.endsWith(".mp4") ||
            clean.contains("/stream/")
    }

    /** Convierte una url relativa del reproductor en absoluta. */
    private fun absolute(url: String, pageUrl: String): String? {
        if (url.isBlank()) return null
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        if (url.startsWith("//")) return "https:$url"
        if (!url.startsWith("/")) return null
        val uri = runCatching { URI(pageUrl) }.getOrNull() ?: return null
        val scheme = uri.scheme ?: "https"
        val authority = uri.authority ?: return null
        return "$scheme://$authority$url"
    }
}
