package com.anonimo00.sololatino

import com.anonimo00.shared.Embed69
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder

/** Tipo de enlace resuelto. */
internal enum class SoloLatinoKind {
    /** Playlist HLS directa (ya resuelta por el proxy del sitio). */
    HLS,

    /** Video en un solo archivo. */
    MP4,

    /** Reproductor externo (Voe, Streamwish, Vidhide...) que resuelve CloudStream. */
    EMBED,
}

/** Enlace de streaming ya resuelto y listo para reproducirse. */
internal data class SoloLatinoLink(
    val name: String,
    val url: String,
    val kind: SoloLatinoKind,
    val referer: String?,
)

/**
 * Resolutor de enlaces de sololatino.net.
 *
 * El sitio esta protegido por Cloudflare y su API (`/api/player-url` y
 * `/sanctum/csrf-cookie`) esta bloqueada a nivel de firewall (error 1006)
 * para IPs que no son del navegador. Por eso el flujo actual es:
 *
 *  1. Se descarga la pagina del episodio. Cada boton de servidor trae la
 *     url ya resuelta en `data-resolved-url` (y su tipo en
 *     `data-resolved-type`), asi que se puede usar directamente **sin
 *     tocar la API**. Solo si el boton no trae la url resuelta se recurre a
 *     `POST /api/player-url`, que exige la cabecera `X-SL-Render` que
 *     calcula el sitio con un SHA-256 truncado (ver [SoloLatinoShield]).
 *
 *  2. El reproductor real es `player.pelisserieshoy.com`. Su pagina incluye
 *     el token de sesion (`_t`), el identificador del contenido (`_qc`) y un
 *     token firmado (`rt`) repartido en un array de 4 trozos para dificultar
 *     la extraccion.
 *
 *  3. `POST /s.php` con `a=1` devuelve los servidores disponibles, `a=click`
 *     valida la reproduccion y `a=2` resuelve cada servidor a una url m3u8
 *     firmada (`sig`). Los servidores vienen agrupados por idioma
 *     (`langs_s`), asi que se resuelven tanto la version latino como la
 *     subtitulada.
 *
 *  4. El m3u8 se reproduce a traves del proxy del propio sitio
 *     (`/p.php?url=...&sig=...`), que es el unico que acepta las peticiones:
 *     con un `Referer` de sololatino.net responde 403.
 *
 * El segundo boton de servidor apunta a `embed69.org`, que es el reproductor
 * EMBED69 protegido con Anubis (proof of work) y del que se sacan fuentes
 * adicionales (ver [Embed69]).
 */
internal object SoloLatinoPlayer {
    private const val BASE = "https://sololatino.net"
    private const val PLAYER = "https://player.pelisserieshoy.com"

    /**
     * Tiempo total disponible para resolver un episodio. CloudStream corta
     * `loadLinks` a los 2 minutos por defecto (y a 4 como maximo), asi que
     * aqui se deja margen: resolver un reto de Cloudflare puede costar 60 s
     * y hacen falta dos (el del sitio y el del reproductor).
     */
    private const val BUDGET_MS = 200_000L

    /** Espera entre intentos de resolver el episodio completo. */
    private const val RETRY_DELAY_MS = 4_000L

    /** Numero de intentos de resolver el episodio completo. */
    private const val MAX_ATTEMPTS = 3

    /** Numero de intentos por peticion individual. */
    private const val MAX_REQUEST_ATTEMPTS = 2

    private val TOKEN_REGEX = Regex("""_t\s*=\s*'([^']+)'""")
    private val CONTENT_REGEX = Regex("""_qc\s*=\s*"([^"]*)"""")
    private val SHARDS_REGEX = Regex("""_qk\s*=\s*\[([^\]]*)]""")

    /** Caducidad del token `et=v1.<unix>.<hash>` de las urls resueltas. */
    private val EXPIRY_REGEX = Regex("""[?&]et=v\d+\.(\d+)\.""")

    /** Segundos de cortesia antes de dar por caducado el token `et`. */
    private const val EXPIRY_GRACE_SECONDS = 60L

    /** Sesion de Laravel: cookie de sesion y token XSRF. */
    private class Session(val cookie: String, val xsrf: String) {
        /** Cabeceras con la cookie de sesion (si se ha abierto sesion). */
        fun headers(): Map<String, String> =
            if (cookie.isBlank()) emptyMap() else mapOf("Cookie" to cookie)
    }

    /**
     * Resuelve todos los servidores de una pelicula o de un episodio.
     *
     * @param pageUrl url de la pelicula (`/pelicula/...`) o del episodio
     *                (`/serie/.../temporada-1/episodio-1`).
     */
    suspend fun resolve(pageUrl: String): List<SoloLatinoLink> {
        val deadline = System.currentTimeMillis() + BUDGET_MS
        var best = emptyList<SoloLatinoLink>()

        for (attempt in 1..MAX_ATTEMPTS) {
            if (System.currentTimeMillis() >= deadline) break
            try {
                val links = resolveOnce(pageUrl, deadline)
                if (links.size > best.size) best = links
                // En cuanto hay enlaces utilizables se devuelven: seguir
                // reintentando solo consume el presupuesto y acaba con un
                // "Enlaces no encontrados" cuando CloudStream corta la carga.
                if (best.isNotEmpty()) return best
            } catch (e: Exception) {
                // Se reintenta en el siguiente intento.
            }
            if (attempt < MAX_ATTEMPTS &&
                System.currentTimeMillis() + RETRY_DELAY_MS < deadline
            ) {
                kotlinx.coroutines.delay(RETRY_DELAY_MS)
            }
        }
        return best
    }

    /** Un intento completo de resolucion. */
    private suspend fun resolveOnce(pageUrl: String, deadline: Long): List<SoloLatinoLink> {
        var page = fetchPage(pageUrl)
        var buttons = page.select("button.server-btn")

        // Si el HTML trae urls ya caducadas es una copia vieja del CDN: se
        // pide una version fresca del documento (con un parametro extra que
        // evita la cache) para que los tokens `et` sirvan de algo.
        if (buttons.any { isExpired(it.attr("data-resolved-url")) }) {
            val fresh = runCatching { fetchPage(cacheBust(pageUrl)) }.getOrNull()
            if (fresh != null) {
                page = fresh
                buttons = fresh.select("button.server-btn")
            }
        }

        val links = LinkedHashMap<String, SoloLatinoLink>()

        // 1) Servidores que el sitio ya dejo resueltos en el HTML. No
        //    necesitan la API (que esta bloqueada por el firewall).
        for (button in buttons) {
            val url = button.attr("data-resolved-url").trim()
            if (url.isEmpty()) continue
            val type = button.attr("data-resolved-type").trim()
            val label = button.text().trim().ifEmpty { "Principal" }
            for (link in resolveUrl(url, type, label, pageUrl)) {
                links.putIfAbsent(link.url, link)
            }
            // El servidor principal suele bastar; si ya hay enlaces no hace
            // falta seguir gastando tiempo con los demas.
            if (links.isNotEmpty()) return links.values.toList()
        }

        // 2) Fallback: la API del sitio, solo para los botones sin url
        //    resuelta. Se pide primero la pagina (arriba) para que la cookie
        //    `cf_clearance` de sololatino.net ya este resuelta y estas
        //    peticiones no vuelvan a abrir un WebView.
        val tokens = buttons
            .mapNotNull { it.attr("data-player-token").trim().takeIf { token -> token.isNotBlank() } }
            .distinct()
        if (tokens.isEmpty()) return links.values.toList()

        val session = openSession()
        for (token in tokens) {
            if (System.currentTimeMillis() >= deadline) break
            for (link in resolveToken(token, pageUrl, session)) {
                links.putIfAbsent(link.url, link)
            }
        }
        return links.values.toList()
    }

    /**
     * Traduce la url (y el tipo) de un servidor a enlaces reproducibles.
     */
    private suspend fun resolveUrl(
        url: String,
        type: String,
        label: String,
        pageUrl: String,
    ): List<SoloLatinoLink> {
        val absolute = when {
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$BASE$url"
            else -> url
        }
        if (absolute.isBlank()) return emptyList()
        return when {
            absolute.contains("pelisserieshoy") -> resolvePlayer(absolute, pageUrl)

            absolute.contains("embed69") -> Embed69.resolve(absolute, pageUrl).map {
                SoloLatinoLink(it.name, it.url, SoloLatinoKind.EMBED, referer = it.referer)
            }

            type.equals("mp4", true) || absolute.endsWith(".mp4") -> listOf(
                SoloLatinoLink(label, absolute, SoloLatinoKind.MP4, referer = pageUrl)
            )

            type.equals("hls", true) || type.equals("m3u8", true) ||
                absolute.endsWith(".m3u8") -> listOf(
                SoloLatinoLink(label, absolute, SoloLatinoKind.HLS, referer = pageUrl)
            )

            else -> emptyList()
        }
    }

    /** Descarga la pagina del episodio (con reto de Cloudflare resuelto). */
    private suspend fun fetchPage(pageUrl: String) =
        SoloLatinoNet.requests.get(
            pageUrl,
            headers = mapOf(
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "es-ES,es;q=0.9",
            ),
            interceptor = SoloLatinoNet.cloudflareKiller,
        ).document

    /** Indica si el token `et` de la url ya ha caducado. */
    private fun isExpired(url: String): Boolean {
        val stamp = EXPIRY_REGEX.find(url)?.groupValues?.get(1)?.toLongOrNull() ?: return false
        val now = System.currentTimeMillis() / 1000
        return stamp + EXPIRY_GRACE_SECONDS < now
    }

    /** Anade un parametro aleatorio para saltar la cache del CDN. */
    private fun cacheBust(url: String): String {
        val separator = if (url.contains("?")) "&" else "?"
        return "$url${separator}_sl=${System.currentTimeMillis()}"
    }

    /**
     * Abre sesion en el sitio. El backend es Laravel/Sanctum, asi que hace
     * falta la cookie `XSRF-TOKEN` (y su session) para poder llamar a la API.
     */
    private suspend fun openSession(): Session {
        val response = SoloLatinoNet.requests.get(
            "$BASE/sanctum/csrf-cookie",
            headers = mapOf("Accept" to "application/json, text/plain, */*"),
            interceptor = SoloLatinoNet.cloudflareKiller,
        )
        val jar = response.headers.values("Set-Cookie")
            .map { it.substringBefore(";").trim() }
            .filter { it.contains("=") }
        val xsrf = decodePercent(
            jar.firstOrNull { it.startsWith("XSRF-TOKEN=") }
                ?.substringAfter("XSRF-TOKEN=")
                .orEmpty()
        )
        return Session(jar.joinToString("; "), xsrf)
    }

    /** Resuelve un boton de servidor concreto a traves de la API. */
    private suspend fun resolveToken(
        token: String,
        pageUrl: String,
        session: Session,
    ): List<SoloLatinoLink> {
        for (attempt in 1..MAX_REQUEST_ATTEMPTS) {
            try {
                val response = SoloLatinoNet.requests.post(
                    "$BASE/api/player-url",
                    headers = mapOf(
                        "Accept" to "application/json, text/plain, */*",
                        "Content-Type" to "application/json",
                        "X-Requested-With" to "XMLHttpRequest",
                        "X-XSRF-TOKEN" to session.xsrf,
                        "X-SL-Render" to SoloLatinoShield.render(token),
                        "Referer" to pageUrl,
                        "Origin" to BASE,
                    ) + session.headers(),
                    data = null,
                    json = JsonAsString("""{"t":"$token"}"""),
                    interceptor = SoloLatinoNet.cloudflareKiller,
                )
                val json = runCatching { JSONObject(response.text) }.getOrNull()
                    ?: return emptyList()
                val url = json.optString("url")
                val type = json.optString("type")
                return resolveUrl(url, type, "Principal", pageUrl)
            } catch (e: Exception) {
                if (attempt < MAX_REQUEST_ATTEMPTS) {
                    kotlinx.coroutines.delay(1_000L * attempt)
                    continue
                }
            }
        }
        return emptyList()
    }

    /** Resuelve los servidores que expone el reproductor del sitio. */
    private suspend fun resolvePlayer(playerUrl: String, pageUrl: String): List<SoloLatinoLink> {
        // Obtener pagina del reproductor con reintentos.
        var html = ""
        for (attempt in 1..MAX_REQUEST_ATTEMPTS) {
            try {
                html = SoloLatinoNet.requests.get(
                    playerUrl,
                    headers = mapOf(
                        "Referer" to pageUrl,
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    ),
                    interceptor = SoloLatinoNet.cloudflareKiller,
                ).text
                if (html.isNotEmpty()) break
            } catch (e: Exception) {
                if (attempt < MAX_REQUEST_ATTEMPTS) {
                    kotlinx.coroutines.delay(1_000L * attempt)
                    continue
                }
                return emptyList()
            }
        }
        if (html.isEmpty()) return emptyList()

        val sessionToken = TOKEN_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val contentId = CONTENT_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val shards = SHARDS_REGEX.find(html)?.groupValues?.get(1)
            ?.split(",")
            ?.map { it.trim().trim('"', '\'') }
            ?: return emptyList()
        if (shards.size < 4) return emptyList()

        // El token firmado va repartido en 4 trozos que se recomponen en otro orden.
        val signedToken = shards[1] + shards[3] + shards[0] + shards[2]
        val proof = SoloLatinoShield.fnv1a("$signedToken|clk|$contentId")

        val common = mapOf(
            "tok" to sessionToken,
            "rt" to encode(signedToken),
            "tk" to proof,
            "ao" to encode(BASE),
        )

        val headers = mapOf(
            "Referer" to playerUrl,
            "Origin" to PLAYER,
            "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
        )

        // Iniciar reproduccion (a=1) con reintentos.
        var started = false
        for (attempt in 1..MAX_REQUEST_ATTEMPTS) {
            try {
                JSONObject(playerPost(headers, mapOf("a" to "1") + common))
                started = true
                break
            } catch (e: Exception) {
                if (attempt < MAX_REQUEST_ATTEMPTS) {
                    kotlinx.coroutines.delay(1_000L * attempt)
                    continue
                }
            }
        }
        if (!started) return emptyList()

        // Marcar reproduccion como iniciada (a=click). No es imprescindible,
        // asi que un fallo aqui no debe tumbar la resolucion.
        runCatching { playerPost(headers, mapOf("a" to "click", "ts" to "1") + common) }

        // Obtener lista de servidores (a=1) con reintentos.
        var list: JSONObject? = null
        for (attempt in 1..MAX_REQUEST_ATTEMPTS) {
            try {
                list = JSONObject(playerPost(headers, mapOf("a" to "1") + common))
                break
            } catch (e: Exception) {
                if (attempt < MAX_REQUEST_ATTEMPTS) {
                    kotlinx.coroutines.delay(1_000L * attempt)
                    continue
                }
            }
        }
        if (list == null) return emptyList()

        val links = LinkedHashMap<String, SoloLatinoLink>()
        for ((language, servers) in serversByLanguage(list!!)) {
            for (index in 0 until servers.length()) {
                val server = servers.optJSONArray(index) ?: continue
                val label = server.optString(0)
                val id = server.optString(1)
                if (id.isBlank()) continue

                // Resolver servidor con reintentos (a=2 devuelve la `sig`).
                var resolved: JSONObject? = null
                for (attempt in 1..MAX_REQUEST_ATTEMPTS) {
                    try {
                        resolved = JSONObject(playerPost(headers, mapOf("a" to "2", "v" to id) + common))
                        break
                    } catch (e: Exception) {
                        if (attempt < MAX_REQUEST_ATTEMPTS) {
                            kotlinx.coroutines.delay(1_000L * attempt)
                            continue
                        }
                    }
                }
                val json = resolved ?: continue

                val type = json.optString("type")
                val direct = json.optString("u")
                val signature = json.optString("sig")
                when {
                    // Reproductor embebido: el propio sitio lo mete en un iframe.
                    type == "iframe" && json.optString("url").isNotBlank() -> links.putIfAbsent(
                        json.optString("url"),
                        SoloLatinoLink(
                            "$language [$label]",
                            json.optString("url"),
                            SoloLatinoKind.MP4,
                            referer = playerUrl,
                        ),
                    )

                    // Playlist HLS firmada: hay que pasar por el proxy del sitio.
                    direct.startsWith("http") -> {
                        val proxy = "$PLAYER/p.php?url=${encode(direct)}&sig=${encode(signature)}"
                        links.putIfAbsent(
                            proxy,
                            SoloLatinoLink(
                                "$language [$label]",
                                proxy,
                                SoloLatinoKind.HLS,
                                referer = playerUrl,
                            ),
                        )
                    }
                }
            }
        }
        return links.values.toList()
    }

    /**
     * Servidores agrupados por idioma. El sitio los publica en `langs_s`
     * (por ejemplo `LAT` y `SUB`); si no, se usa la lista por defecto `s`.
     */
    private fun serversByLanguage(list: JSONObject): Map<String, org.json.JSONArray> {
        val languages = list.optJSONObject("langs_s")
        if (languages != null && languages.length() > 0) {
            val result = LinkedHashMap<String, org.json.JSONArray>()
            for (key in languages.keys()) {
                val servers = languages.optJSONArray(key) ?: continue
                result[key] = servers
            }
            if (result.isNotEmpty()) return result
        }
        val fallback = list.optJSONArray("s") ?: return emptyMap()
        return mapOf("LAT" to fallback)
    }

    /** POST del reproductor con cuerpo de formulario. */
    private suspend fun playerPost(
        headers: Map<String, String>,
        data: Map<String, String>,
    ): String = SoloLatinoNet.requests.post(
        "$PLAYER/s.php",
        headers = headers,
        data = data,
        interceptor = SoloLatinoNet.cloudflareKiller,
    ).text

    /** Codifica un valor para un cuerpo `application/x-www-form-urlencoded`. */
    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    /**
     * Decodifica percent-encoding sin tocar el `+`, que en una cookie significa
     * `+` y no un espacio (a diferencia de [URLEncoder]).
     */
    private fun decodePercent(value: String): String {
        if ('%' !in value) return value
        val out = ByteArrayOutputStream(value.length)
        var i = 0
        while (i < value.length) {
            val char = value[i]
            if (char == '%' && i + 2 < value.length) {
                val byte = value.substring(i + 1, i + 3).toIntOrNull(16)
                if (byte != null) {
                    out.write(byte)
                    i += 3
                    continue
                }
            }
            out.write(char.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}
