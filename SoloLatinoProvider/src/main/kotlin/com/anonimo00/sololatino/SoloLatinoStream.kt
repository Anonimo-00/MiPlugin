package com.anonimo00.sololatino

import android.webkit.CookieManager
import com.anonimo00.shared.PackedPlayer
import com.anonimo00.shared.Voe
import com.anonimo00.shared.VoeSources
import com.lagradost.cloudstream3.utils.getAndUnpack
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI

/**
 * Resolutor de los reproductores externos que entrega el servidor EMBED69
 * (Voe, Streamwish, Vidhide...).
 *
 * Los reproductores publican varias calidades y dominios en su propio
 * javascript. Vidhide, por ejemplo, deja `hls2`, `hls3` y `hls4`: los dos
 * primeros son las fuentes directas del CDN, mientras que `hls4` es el proxy
 * `/stream/` del propio reproductor, que se queda colgado. Antes se devolvia
 * la primera peticion interceptada, asi que el reproductor se quedaba
 * cargando para siempre. Ahora se leen todas las fuentes de la pagina, se
 * descarta el proxy muerto y se comprueba en paralelo cuales responden.
 */
internal object SoloLatinoStream {

    /** Tiempo que se espera a cada reproductor antes de pasar al siguiente. */
    private const val TIMEOUT_MS = 8_000L

    /** Tiempo que se espera a que cargue la pagina del reproductor. */
    private const val LOAD_TIMEOUT_MS = 8_000L

    /** Tiempo maximo para comprobar que una fuente responde. */
    private const val VERIFY_TIMEOUT_MS = 3_000L

    /**
     * Tiempo que se espera a que el reproductor publique sus fuentes.
     *
     * Los mirrors de StreamWish (hglink...) ya no las dejan en el HTML
     * inicial: la pagina es un "Loading..." que por JavaScript pide el
     * reproductor real (JWPlayer) y este recien entonces pide la playlist.
     */
    private const val WAIT_SOURCES_MS = 12_000L

    /** Hosts del player SPA VidHigh que resuelve [PackedPlayer]. */
    private val VIDHIGH_HOSTS = listOf(
        "vidhigh-play.com",
        "vidhigh-player.com",
        "vidhigh-embed.com",
        "vidhigh-stream.com",
    )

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
        // Voe tiene camino propio: su reto Altcha solo lo pasa un navegador
        // real (ver resolveVoe).
        if (isVoe(name, playerUrl)) return resolveVoe(name, playerUrl, referer)
        val headers = referer?.let { mapOf("Referer" to it) } ?: emptyMap()
        if (!SoloLatinoWeb.loadOnce(playerUrl, headers, LOAD_TIMEOUT_MS)) {
            android.util.Log.w(
                SoloLatinoWeb.TAG,
                "No se pudo cargar el reproductor $playerUrl",
            )
            return emptyList()
        }

        // Camino SPA (VidHigh): la pagina redirige a vidhigh-player.com y las
        // fuentes no estan en el DOM sino en su API (`/api/stream/tracking`).
        var finalUrl = SoloLatinoWeb.pageUrl().ifBlank { playerUrl }
        val packed = packedLinks(name, finalUrl, referer)
        if (packed.isNotEmpty()) {
            android.util.Log.d(
                SoloLatinoWeb.TAG,
                "streams de $name (VidHigh): " + packed.joinToString { it.url.take(90) },
            )
            return keepWorking(packed)
        }

        // El resto (hglink, StreamWish...) publica las fuentes por JavaScript
        // unos segundos despues: se sondea el DOM y las peticiones de red que
        // intercepta el navegador hasta que aparezca la playlist.
        val deadline = System.currentTimeMillis() + WAIT_SOURCES_MS
        while (System.currentTimeMillis() < deadline) {
            val intercepted = SoloLatinoWeb.interceptedStream
            if (!intercepted.isNullOrBlank()) {
                android.util.Log.d(
                    SoloLatinoWeb.TAG,
                    "stream interceptado de $name: ${intercepted.take(90)}",
                )
                return keepWorking(
                    listOf(interceptedLink(name, intercepted, finalUrl)),
                )
            }

            val nowUrl = SoloLatinoWeb.pageUrl().ifBlank { playerUrl }
            if (nowUrl != finalUrl) {
                finalUrl = nowUrl
                val redirected = packedLinks(name, finalUrl, referer)
                if (redirected.isNotEmpty()) {
                    android.util.Log.d(
                        SoloLatinoWeb.TAG,
                        "streams de $name tras redireccion (VidHigh): " +
                            redirected.joinToString { it.url.take(90) },
                    )
                    return keepWorking(redirected)
                }
            }

            val extracted = extractSources(SoloLatinoWeb.currentDom(), finalUrl)
            if (extracted.isNotEmpty()) {
                android.util.Log.d(
                    SoloLatinoWeb.TAG,
                    "streams de $name: " + extracted.joinToString { it.take(90) },
                )
                val links = extracted.map { url -> streamLink(name, url, finalUrl) }
                return keepWorking(links)
            }
            delay(400L)
        }

        android.util.Log.w(
            SoloLatinoWeb.TAG,
            "El reproductor $playerUrl no publica fuentes en el DOM",
        )
        return emptyList()
    }

    /**
     * Tiempo que se espera a que el reto Altcha de Voe se resuelva y el
     * reproductor publique sus fuentes (la cadena de redirecciones + el
     * proof of work tarda unos segundos).
     */
    private const val VOE_WAIT_MS = 35_000L

    /** Recargas permitidas cuando Voe entrega el payload sin MP4 directo. */
    private const val VOE_MAX_RELOADS = 2

    /** Origen cuyo referer espera el CDN de Voe para el stream. */
    private const val VOE_HOME = "https://voe.sx/"

    private fun isVoe(name: String, url: String): Boolean =
        name.contains("voe", ignoreCase = true) || url.contains("voe.sx", ignoreCase = true)

    /**
     * Resuelve un reproductor Voe (`voe.sx/e/...`).
     *
     * Voe redirige a un dominio espejo rotatorio y lo protege con Altcha
     * (CAPTCHA de proof of work): el extractor de CloudStream usa OkHttp y
     * no pasa el reto (llega a la pagina "Confirm you're human" y se rinde).
     * Dentro del WebView real el propio JavaScript de Altcha resuelve la
     * prueba y envia el formulario, y se llega a la pagina final que lleva
     * la fuente cifrada en `script[type=application/json]`: se carga aqui,
     * se espera y se descifra con la misma receta del extractor de
     * CloudStream.
     */
    private suspend fun resolveVoe(
        name: String,
        playerUrl: String,
        referer: String?,
    ): List<SoloLatinoLink> {
        val headers = referer?.let { mapOf("Referer" to it) } ?: emptyMap()
        if (!SoloLatinoWeb.loadOnce(playerUrl, headers, LOAD_TIMEOUT_MS)) {
            android.util.Log.w(SoloLatinoWeb.TAG, "No se pudo cargar el reproductor Voe $playerUrl")
            return emptyList()
        }
        val deadline = System.currentTimeMillis() + VOE_WAIT_MS
        var lastDiag = 0L
        var lastClick = 0L
        var reloads = 0
        var fallback: List<SoloLatinoLink>? = null
        while (System.currentTimeMillis() < deadline) {
            // El DOM manda sobre las peticiones interceptadas: al cargar su
            // reproductor Voe pide el HLS, y si se devolviera solo ese enlace
            // se perderia el MP4 de `direct_access_url`.
            val dom = SoloLatinoWeb.currentDom()
            val encrypted = Voe.payload(dom)
            if (encrypted != null) {
                val decoded = Voe.decrypt(encrypted)
                val links = decoded?.let { decryptVoe(name, it) }.orEmpty()
                if (decoded != null && links.isNotEmpty()) {
                    val hasMp4 = links.any { it.kind == SoloLatinoKind.MP4 }
                    // A veces el servidor entrega una variante del payload sin
                    // `direct_access_url` (solo HLS), que CloudStream no puede
                    // descargar. Se guarda como reserva y se recarga Voe unas
                    // pocas veces por si la siguiente respuesta trae el MP4.
                    val remaining = deadline - System.currentTimeMillis()
                    if (!hasMp4 && reloads < VOE_MAX_RELOADS && remaining > 8_000L) {
                        fallback = links
                        reloads++
                        android.util.Log.w(
                            SoloLatinoWeb.TAG,
                            "Voe sin MP4 (claves=${decoded.fields}); " +
                                "recarga $reloads/$VOE_MAX_RELOADS",
                        )
                        lastClick = 0L
                        SoloLatinoWeb.reload(playerUrl, headers, LOAD_TIMEOUT_MS)
                        continue
                    }
                    if (!hasMp4) {
                        android.util.Log.w(
                            SoloLatinoWeb.TAG,
                            "Voe sin MP4 tras $reloads recargas " +
                                "(claves=${decoded.fields}): solo HLS",
                        )
                    }
                    android.util.Log.d(SoloLatinoWeb.TAG, "Voe resuelto en el navegador ($name)")
                    return keepWorking(links)
                }
            }
            // El reproductor tambien puede publicar la playlist por JS.
            val intercepted = SoloLatinoWeb.interceptedStream
            if (!intercepted.isNullOrBlank()) {
                return keepWorking(
                    listOf(interceptedLink(name, intercepted, SoloLatinoWeb.pageUrl())),
                )
            }
            // El reto Altcha no se resuelve solo: su checkbox hay que
            // marcarlo. Sin este clic la pagina se queda en "Confirme que es
            // humano" para siempre y el payload cifrado nunca aparece.
            val now = System.currentTimeMillis()
            if (dom.contains("altcha", ignoreCase = true) && now - lastClick > 2_000L) {
                lastClick = now
                runCatching { SoloLatinoWeb.evalAsync(CLICK_ALTCHA_JS) }
            }
            // Diagnostico (cada ~6 s): donde se atasca el reto. Sin esto no
            // se distingue "el WebView no paso el Altcha" de "paso y la
            // pagina final no trajo el payload".
            if (now - lastDiag > 6_000L) {
                lastDiag = now
                val url = runCatching { SoloLatinoWeb.pageUrl() }.getOrNull().orEmpty()
                val gate = dom.contains("altcha", ignoreCase = true) ||
                    dom.contains("Confirm you", ignoreCase = true)
                android.util.Log.d(
                    SoloLatinoWeb.TAG,
                    "Voe en espera: url=$url gateAltcha=$gate domLen=${dom.length}",
                )
            }
            delay(600L)
        }
        android.util.Log.w(
            SoloLatinoWeb.TAG,
            "El reto de Voe no dejo fuentes utilizables: $playerUrl",
        )
        return fallback?.let { keepWorking(it) }.orEmpty()
    }

    /**
     * Descifra el payload de Voe con la receta compartida y devuelve sus
     * fuentes: `source` (HLS) y `direct_access_url` (MP4).
     */
    private fun decryptVoe(name: String, decoded: VoeSources): List<SoloLatinoLink> {
        val headers = voeHeaders()
        val links = mutableListOf<SoloLatinoLink>()
        decoded.source?.let {
            links += SoloLatinoLink(name, it, SoloLatinoKind.HLS, referer = VOE_HOME, headers = headers)
        }
        decoded.directAccessUrl?.let {
            links += SoloLatinoLink(name, it, SoloLatinoKind.MP4, referer = VOE_HOME, headers = headers)
        }
        return links
    }

    /**
     * Marca el checkbox del reto Altcha de Voe. El widget no arranca la
     * prueba de trabajo hasta recibir el clic; al verificarse, su propio
     * script envia el formulario y carga la pagina final.
     */
    private const val CLICK_ALTCHA_JS =
        """(function(){""" +
            """function find(root){""" +
            """var cb=root.querySelector&&root.querySelector('input[type="checkbox"]');""" +
            """if(cb)return cb;""" +
            """var all=root.querySelectorAll?root.querySelectorAll('*'):[];""" +
            """for(var i=0;i<all.length;i++){if(all[i].shadowRoot){var f=find(all[i].shadowRoot);if(f)return f;}}""" +
            """return null;}""" +
            """var cb=find(document);if(cb){cb.click();return 'clicked';}return 'none';""" +
            """})()"""

    /** Cabeceras que el CDN de Voe espera para el stream. */
    private fun voeHeaders(): Map<String, String> = mapOf(
        "Referer" to VOE_HOME,
        "Origin" to VOE_HOME,
        "User-Agent" to SoloLatinoWeb.browserUserAgent(),
    )

    /** true si la URL pertenece a un player SPA VidHigh. */
    private fun isVidHigh(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull()?.lowercase() ?: return false
        return VIDHIGH_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    /** Resuelve un player VidHigh mediante su API (via [PackedPlayer]). */
    private suspend fun packedLinks(
        name: String,
        playerUrl: String,
        referer: String?,
    ): List<SoloLatinoLink> {
        if (!isVidHigh(playerUrl)) return emptyList()
        val sources = runCatching { PackedPlayer.resolve(playerUrl, referer) }
            .onFailure {
                android.util.Log.w(
                    SoloLatinoWeb.TAG,
                    "No se pudo resolver VidHigh $playerUrl: ${it.message}",
                )
            }
            .getOrNull()
            .orEmpty()
        return sources.filter { it.isPlaylist }.map { source ->
            SoloLatinoLink(
                name = name,
                url = source.url,
                kind = SoloLatinoKind.HLS,
                referer = source.referer,
                headers = source.headers,
            )
        }
    }

    /** Enlace a partir de una peticion de playlist interceptada por el WebView. */
    private fun interceptedLink(
        name: String,
        url: String,
        playerUrl: String,
    ): SoloLatinoLink {
        val captured = SoloLatinoWeb.interceptedHeaders
        val streamHeaders = buildMap {
            put("Referer", captured["referer"] ?: playerUrl)
            captured["origin"]?.let { put("Origin", it) }
            captured["cookie"]?.let { put("Cookie", it) }
            put("User-Agent", SoloLatinoWeb.browserUserAgent())
        }
        return SoloLatinoLink(
            name = name,
            url = url,
            kind = SoloLatinoKind.HLS,
            referer = playerUrl,
            headers = streamHeaders,
        )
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

        // `hls4` es el proxy `/stream/` del propio sitio: se queda colgado y
        // no se entrega nunca. Las demas son las fuentes directas del CDN.
        return found.entries
            .filterNot { isSiteProxy(it.key) }
            .sortedWith(compareBy { priority(it.value) })
            .map { it.key }
    }

    /**
     * El reproductor tambien publica el proxy del sitio (`<host>/stream/...`),
     * que nunca responde. Se descarta para no ofrecer un enlace muerto.
     */
    private fun isSiteProxy(url: String): Boolean {
        val path = runCatching { URI(url).path }.getOrNull() ?: return false
        return path.startsWith("/stream/")
    }

    /** Prioridad de cada fuente dentro del javascript del reproductor. */
    private fun priority(key: String): Int = when (key) {
        "hls2", "hls3", "file", "hls" -> 0
        "hls4" -> 3
        else -> 1
    }

    /**
     * Comprueba en paralelo que las fuentes responden.
     *
     * El CDN cambia de dominio y a veces deja una fuente muerta en la lista;
     * entregar solo las que contestan evita que el usuario elija un enlace
     * que no carga. Si no contesta ninguna (fallo puntual) se devuelven todas
     * para no perder la opcion.
     */
    private suspend fun keepWorking(links: List<SoloLatinoLink>): List<SoloLatinoLink> {
        if (links.size <= 1) return links
        // El MP4 de Voe puede pesar cientos de MB: un GET de comprobacion se
        // quedaria descargandolo y el timeout lo descartaria, justo el enlace
        // que interesa. Los MP4 se conservan siempre; solo se comprueba el HLS.
        val toCheck = links.filter { it.kind != SoloLatinoKind.MP4 }
        val alwaysKeep = links.filter { it.kind == SoloLatinoKind.MP4 }
        if (toCheck.isEmpty()) return links
        val results = coroutineScope {
            toCheck.map { link ->
                async {
                    val ok = withTimeoutOrNull(VERIFY_TIMEOUT_MS) {
                        runCatching {
                            SoloLatinoNet.requests.get(
                                link.url,
                                headers = link.headers,
                            ).code in 200..399
                        }.getOrDefault(false)
                    } ?: false
                    link to ok
                }
            }.awaitAll()
        }
        val working = results.filter { it.second }.map { it.first }
        if (working.size != toCheck.size) {
            android.util.Log.d(
                SoloLatinoWeb.TAG,
                "fuentes que responden: " + working.joinToString { it.url.take(70) },
            )
        }
        return (working.ifEmpty { toCheck } + alwaysKeep).distinctBy { it.url }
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
