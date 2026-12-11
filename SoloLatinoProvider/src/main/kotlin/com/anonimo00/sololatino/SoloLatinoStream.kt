package com.anonimo00.sololatino

import android.webkit.CookieManager
import kotlinx.coroutines.delay

/**
 * Resolutor de los reproductores externos que entrega el servidor EMBED69
 * (Voe, Streamwish, Vidhide...).
 *
 * ## Por que hay que resolverlos aqui
 *
 * Estos reproductores no se pueden resolver con una peticion normal:
 *
 *  - el enlace al video esta dentro de un script empaquetado (packer) o
 *    cifrado (Voe);
 *  - algunos piden una prueba de trabajo en el navegador (Voe usa Altcha);
 *  - otros cargan el video desde un dominio que cambia cada rato
 *    (Streamwish: `streamwish.to` -> `niramirus.com` -> `huntrexus.com`).
 *
 * Ademas, el extractor de WebView que usa CloudStream tiene un limite de 15
 * segundos y a veces se cancela justo cuando ya ha encontrado la playlist
 * (eso hacia que las descargas acabaran en "no se han encontrado enlaces").
 *
 * ## Como se hace
 *
 * Se carga la pagina del reproductor en el navegador y se vigilan las
 * peticiones que hace: en cuanto pide la playlist (o el video) se guarda esa
 * url, que es la que se devuelve.
 */
internal object SoloLatinoStream {

    /** Tiempo que se espera a cada reproductor antes de pasar al siguiente. */
    private const val TIMEOUT_MS = 20_000L

    /** Tiempo que se espera a que cargue la pagina del reproductor. */
    private const val LOAD_TIMEOUT_MS = 12_000L

    /**
     * Resuelve el reproductor [playerUrl] y devuelve el stream que sirve, o
     * `null` si no se ha podido.
     *
     * @param name nombre del servidor (para el log y para el enlace).
     * @param playerUrl pagina del reproductor.
     * @param referer pagina desde la que se abre (algunos lo piden).
     */
    suspend fun resolve(name: String, playerUrl: String, referer: String?): SoloLatinoLink? {
        SoloLatinoWeb.interceptedStream = null
        SoloLatinoWeb.interceptedHeaders = emptyMap()
        val headers = referer?.let { mapOf("Referer" to it) } ?: emptyMap()
        if (!SoloLatinoWeb.loadOnce(playerUrl, headers, LOAD_TIMEOUT_MS)) {
            android.util.Log.w(
                SoloLatinoWeb.TAG,
                "No se pudo cargar el reproductor $playerUrl",
            )
            return null
        }
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val stream = SoloLatinoWeb.interceptedStream
            if (!stream.isNullOrBlank()) {
                val requestHeaders = SoloLatinoWeb.interceptedHeaders
                // El reproductor pide la playlist con su propio referer (y a
                // veces con una cookie): se repiten para que la peticion
                // funcione igual que desde el navegador.
                val page = requestHeaders["referer"] ?: referer ?: playerUrl
                val streamHeaders = buildMap {
                    put("Referer", page)
                    // El reproductor de CloudStream usa su propio user-agent
                    // (y a veces no manda cookies): muchos CDN los rechazan,
                    // asi que se repite el del navegador.
                    put("User-Agent", SoloLatinoWeb.browserUserAgent())
                    requestHeaders["origin"]?.let { put("Origin", it) }
                    requestHeaders["cookie"]?.let { put("Cookie", it) }
                    // Cookies que tiene el navegador para ese dominio.
                    runCatching { CookieManager.getInstance().getCookie(stream) }
                        .getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?.let { put("Cookie", it) }
                }
                android.util.Log.d(
                    SoloLatinoWeb.TAG,
                    "stream de $name: $stream",
                )
                // Un `.mp4` no puede entregarse como si fuera una playlist
                // HLS: CloudStream lo reproduce como video directamente.
                val kind = if (stream.substringBefore('?').endsWith(".mp4", true)) {
                    SoloLatinoKind.MP4
                } else {
                    SoloLatinoKind.HLS
                }
                return SoloLatinoLink(
                    name = name,
                    url = stream,
                    kind = kind,
                    referer = page,
                    headers = streamHeaders,
                )
            }
            delay(250)
        }
        android.util.Log.w(
            SoloLatinoWeb.TAG,
            "El reproductor $playerUrl no ha pedido ninguna playlist",
        )
        return null
    }
}
