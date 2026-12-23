package com.anonimo00.dlnacaster.relay

import android.util.Log
import android.util.LruCache
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Retransmision ("relay") de streams hacia la television.
 *
 * El problema: la TV no siempre tiene internet (varias solo alcanzan la
 * red local). Cuando el enlace que se emite vive en internet, la TV no
 * puede bajarlo. La solucion: el movil (que si tiene internet) baja el
 * stream por fragmentos y se lo sirve a la TV por la red local, con
 * predescarga de los 2 fragmentos siguientes para que no se congele:
 *
 *  - **HLS** (lo habitual: `.m3u8` + segmentos `.ts`/`.m4s`): se descarga
 *    la playlist, se reescriben las urls de segmentos/llaves/variantes
 *    para que apunten a este relay, y cada segmento se sirve desde una
 *    cache pequena (24 MB) con prefetch de los 2 siguientes. Las lineas
 *    `#EXT-X-MEDIA` (subtitulos/audios alternos) se descartan: apuntan a
 *    recursos que la TV sin internet nunca podria abrir.
 *  - **MP4 directo**: se sirve con paso de `Range` bajo demanda desde el
 *    origen (sin cache en esta primera version).
 *
 * [stop] limpia la cache y olvida la sesion: al terminar el cast no queda
 * nada ocupando memoria ni escuchando.
 *
 * El trafico hacia el origen lleva el `Referer`/cabeceras del enlace
 * original (muchos CDNs las exigen) y un User-Agent de navegador comun.
 * Las redirecciones se siguen a mano (hasta 5) porque algunos CDNs
 * cambian de protocolo en el camino.
 */
class StreamRelay {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val sessions = ConcurrentHashMap<String, Session>()

    /** Resultado de iniciar un relay. */
    data class Started(
        /** Id del relay (va en la url que recibe la TV). */
        val id: String,
        /** true si el origen es una playlist HLS; si no, un MP4 directo. */
        val hls: Boolean,
    )

    /** Datos del enlace a retransmitir. */
    data class Source(
        val url: String,
        val referer: String?,
        val headers: Map<String, String>,
    )

    /** Estado de un relay activo. */
    private class Session(
        val id: String,
        val source: Source,
        val hls: Boolean,
    ) {
        /** url original de cada indice (segmentos, llaves o variantes). */
        val segmentUrls = ConcurrentHashMap<Int, String>()
        val keyUrls = ConcurrentHashMap<Int, String>()
        val variantUrls = ConcurrentHashMap<Int, String>()

        /** Estabilidad entre relecturas (live): misma url = mismo indice. */
        private val segmentByUri = ConcurrentHashMap<String, Int>()
        private val keyByUri = ConcurrentHashMap<String, Int>()
        private val variantByUri = ConcurrentHashMap<String, Int>()
        val nextIndex = AtomicInteger(0)

        /** Cache pequena de segmentos/llaves ya bajados (en bytes). */
        val cache = object : LruCache<Int, ByteArray>(MAX_CACHE_BYTES) {
            override fun sizeOf(key: Int, value: ByteArray): Int = value.size
        }

        /** Indices de prefetch en vuelo (no duplicar peticiones). */
        val inFlight = ConcurrentHashMap.newKeySet<Int>()

        fun segmentIndex(absolute: String): Int =
            segmentByUri.computeIfAbsent(absolute) { url ->
                val index = nextIndex.getAndIncrement()
                segmentUrls[index] = url
                index
            }

        fun keyIndex(absolute: String): Int =
            keyByUri.computeIfAbsent(absolute) { url ->
                val index = nextIndex.getAndIncrement()
                keyUrls[index] = url
                index
            }

        fun variantIndex(absolute: String): Int =
            variantByUri.computeIfAbsent(absolute) { url ->
                val index = nextIndex.getAndIncrement()
                variantUrls[index] = url
                index
            }
    }

    // ------------------------------------------------------------------
    // Ciclo de vida
    // ------------------------------------------------------------------

    /**
     * Arranca un relay para [source]. Devuelve el id (y si es HLS) o null
     * si el origen no se pudo sondear.
     *
     * El sondeo pide los primeros bytes (con tope, por si el servidor
     * ignora el Range): si parecen una playlist HLS se trata como tal;
     * si no, como MP4.
     */
    fun start(source: Source): Started? {
        val probe = fetch(source.url, source.headers, range = "bytes=0-4095", maxBytes = 8 * 1024)
            ?: return null
        val text = probe.bytes.toString(Charsets.UTF_8)
        val hls = text.contains("#EXTM3U") || text.contains("#EXTINF") ||
            text.contains("#EXT-X-") ||
            probe.contentType?.contains("mpegurl") == true ||
            probe.contentType?.contains("m3u") == true
        val id = newId()
        sessions[id] = Session(id = id, source = source, hls = hls)
        Log.i(TAG, "Relay iniciado ($id): ${source.url} " + if (hls) "[HLS]" else "[MP4]")
        return Started(id, hls)
    }

    /** Para un relay: olvida la sesion y limpia su cache. */
    fun stop(id: String) {
        val session = sessions.remove(id) ?: return
        session.cache.evictAll()
        session.inFlight.clear()
        Log.i(TAG, "Relay detenido ($id)")
    }

    /** Para todos los relays (al descargar el plugin). */
    fun stopAll() {
        sessions.keys.toList().forEach { stop(it) }
    }

    // ------------------------------------------------------------------
    // Servir peticiones de la TV (lo llama el servidor HTTP local)
    // ------------------------------------------------------------------

    /**
     * Atiende una peticion bajo `/relay/<id>/...`:
     *  - `playlist.m3u8` / `variant-N.m3u8`: playlist reescrita;
     *  - `seg-N`: segmento (cache + prefetch de los 2 siguientes);
     *  - `key-N`: llave AES;
     *  - `file`: MP4 con paso de Range.
     */
    fun serve(
        id: String,
        method: String,
        path: String,
        headers: Map<String, String>,
        output: OutputStream,
    ) {
        val headOnly = method == "HEAD"
        val session = sessions[id]
        if (session == null) {
            write(output, 404, "Not Found", "text/plain; charset=utf-8", ByteArray(0), headOnly)
            return
        }
        if (method != "GET" && method != "HEAD") {
            write(output, 405, "Method Not Allowed", "text/plain; charset=utf-8", ByteArray(0), headOnly)
            return
        }
        val tail = path.substringAfter("/relay/", path).substringAfter('/', "")
        when {
            tail == "playlist.m3u8" ->
                servePlaylist(session, session.source.url, output, headOnly)

            tail.startsWith("variant-") && tail.endsWith(".m3u8") -> {
                val index = tail.removePrefix("variant-").removeSuffix(".m3u8").toIntOrNull()
                val url = index?.let { session.variantUrls[it] }
                if (url == null) notFound(output, headOnly) else servePlaylist(session, url, output, headOnly)
            }

            tail.startsWith("seg-") -> {
                val index = tail.removePrefix("seg-").toIntOrNull()
                if (index == null) notFound(output, headOnly) else serveSegment(session, index, output, headOnly)
            }

            tail.startsWith("key-") -> {
                val index = tail.removePrefix("key-").toIntOrNull()
                if (index == null) notFound(output, headOnly) else serveKey(session, index, output, headOnly)
            }

            tail == "file" -> serveFile(session, headers["range"], output, headOnly)
            else -> notFound(output, headOnly)
        }
    }

    private fun servePlaylist(session: Session, url: String, output: OutputStream, headOnly: Boolean) {
        val fetched = fetch(url, session.source.headers)
        if (fetched == null) {
            write(output, 502, "Bad Gateway", "text/plain; charset=utf-8",
                "No se pudo leer la playlist del origen".toByteArray(), headOnly)
            return
        }
        val rewritten = rewritePlaylist(
            text = fetched.bytes.toString(Charsets.UTF_8),
            baseUrl = url,
            onVariant = { absolute -> "variant-${session.variantIndex(absolute)}.m3u8" },
            onSegment = { absolute -> "seg-${session.segmentIndex(absolute)}" },
            onKey = { absolute -> "key-${session.keyIndex(absolute)}" },
        )
        write(output, 200, "OK", "application/vnd.apple.mpegurl",
            rewritten.toByteArray(Charsets.UTF_8), headOnly)
    }

    private fun serveSegment(session: Session, index: Int, output: OutputStream, headOnly: Boolean) {
        val url = session.segmentUrls[index]
        if (url == null) {
            notFound(output, headOnly)
            return
        }
        val cached = session.cache.get(index)
        val bytes = cached ?: run {
            val fetched = fetch(url, session.source.headers, maxBytes = MAX_SEGMENT_BYTES)
            if (fetched == null) {
                write(output, 502, "Bad Gateway", "text/plain; charset=utf-8",
                    "No se pudo bajar el segmento".toByteArray(), headOnly)
                return
            }
            session.cache.put(index, fetched.bytes)
            fetched.bytes
        }
        write(output, 200, "OK", contentTypeForSegment(url), bytes, headOnly,
            extra = mapOf("Cache-Control" to "no-store"))
        if (!headOnly) {
            // Los 2 fragmentos siguientes, por delante (pedido del usuario).
            prefetchSegments(session, index + 1, PREFETCH_AHEAD)
        }
    }

    private fun serveKey(session: Session, index: Int, output: OutputStream, headOnly: Boolean) {
        val url = session.keyUrls[index]
        if (url == null) {
            notFound(output, headOnly)
            return
        }
        // Las llaves viven en la misma cache, con claves negativas.
        val cacheKey = -index - 1
        val bytes = session.cache.get(cacheKey) ?: run {
            val fetched = fetch(url, session.source.headers, maxBytes = 1024 * 1024)
            if (fetched == null) {
                write(output, 502, "Bad Gateway", "text/plain; charset=utf-8",
                    "No se pudo bajar la llave".toByteArray(), headOnly)
                return
            }
            session.cache.put(cacheKey, fetched.bytes)
            fetched.bytes
        }
        write(output, 200, "OK", "application/octet-stream", bytes, headOnly)
    }

    /**
     * MP4 directo: paso de `Range` bajo demanda desde el origen. Cada
     * peticion se sirve al momento (la cache de fragmentos es para HLS).
     */
    private fun serveFile(session: Session, range: String?, output: OutputStream, headOnly: Boolean) {
        val connection = open(session.source.url, session.source.headers, range)
        if (connection == null) {
            write(output, 502, "Bad Gateway", "text/plain; charset=utf-8",
                "No se pudo abrir el video".toByteArray(), headOnly)
            return
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                write(output, 502, "Bad Gateway", "text/plain; charset=utf-8",
                    "El origen respondio $code".toByteArray(), headOnly)
                return
            }
            val header = buildString {
                append("HTTP/1.1 ").append(code).append(' ')
                    .append(if (code == 206) "Partial Content" else "OK").append("\r\n")
                append("Content-Type: ").append(connection.contentType ?: "video/mp4").append("\r\n")
                if (connection.contentLengthLong >= 0) {
                    append("Content-Length: ").append(connection.contentLengthLong).append("\r\n")
                }
                connection.getHeaderField("Content-Range")
                    ?.let { append("Content-Range: ").append(it).append("\r\n") }
                append("Accept-Ranges: bytes\r\n")
                append("Cache-Control: no-store\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.ISO_8859_1))
            if (headOnly) {
                output.flush()
                return
            }
            output.flush()
            connection.inputStream.use { input ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                }
            }
            output.flush()
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    // ------------------------------------------------------------------
    // Prefetch
    // ------------------------------------------------------------------

    private fun prefetchSegments(session: Session, from: Int, count: Int) {
        for (offset in 0 until count) {
            val index = from + offset
            val url = session.segmentUrls[index] ?: continue
            if (session.cache.get(index) != null) continue
            if (!session.inFlight.add(index)) continue
            scope.launch {
                try {
                    val fetched = fetch(url, session.source.headers, maxBytes = MAX_SEGMENT_BYTES)
                    if (fetched != null) session.cache.put(index, fetched.bytes)
                } catch (_: Exception) {
                    // Un segmento que falle se re-pedira cuando la TV lo pida.
                } finally {
                    session.inFlight.remove(index)
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // HTTP hacia el origen
    // ------------------------------------------------------------------

    private class Fetched(
        val bytes: ByteArray,
        val contentType: String?,
    )

    /**
     * Baja [url] completo (con tope de [maxBytes] para no morar la memoria
     * si un servidor ignora el Range) siguiendo redirecciones a mano.
     */
    private fun fetch(
        url: String,
        headers: Map<String, String>,
        range: String? = null,
        maxBytes: Int = MAX_SEGMENT_BYTES,
    ): Fetched? {
        val connection = open(url, headers, range) ?: return null
        return try {
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "El origen respondio $code a $url")
                null
            } else {
                val bytes = connection.inputStream.use { input ->
                    val buffer = ByteArray(BUFFER)
                    val out = java.io.ByteArrayOutputStream()
                    var total = 0
                    while (total < maxBytes) {
                        val read = input.read(buffer, 0, minOf(buffer.size, maxBytes - total))
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        total += read
                    }
                    out.toByteArray()
                }
                Fetched(bytes, connection.contentType)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Fallo al bajar $url: ${e.message}")
            null
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    /** Abre una conexion GET con cabeceras; sigue redirecciones (manual). */
    private fun open(url: String, headers: Map<String, String>, range: String?): HttpURLConnection? {
        var target = url
        repeat(MAX_REDIRECTS + 1) {
            val connection = runCatching {
                URI(target).toURL().openConnection() as HttpURLConnection
            }.getOrNull() ?: return null
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", USER_AGENT)
            headers.forEach { (name, value) ->
                if (value.isNotBlank()) runCatching { connection.setRequestProperty(name, value) }
            }
            if (range != null) connection.setRequestProperty("Range", range)
            val code = runCatching { connection.responseCode }.getOrNull()
            if (code == null) {
                runCatching { connection.disconnect() }
                return null
            }
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                runCatching { connection.disconnect() }
                target = location?.let { resolveUri(target, it) } ?: return null
                return@repeat
            }
            return connection
        }
        return null
    }

    // ------------------------------------------------------------------
    // Escritura de respuestas HTTP
    // ------------------------------------------------------------------

    private fun write(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        bytes: ByteArray,
        headOnly: Boolean,
        extra: Map<String, String> = emptyMap(),
    ) {
        runCatching {
            val header = buildString {
                append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Content-Length: ").append(bytes.size).append("\r\n")
                extra.forEach { (name, value) ->
                    append(name).append(": ").append(value).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.ISO_8859_1))
            if (!headOnly) output.write(bytes)
            output.flush()
        }.onFailure {
            Log.w(TAG, "No se pudo escribir la respuesta: ${it.message}")
        }
    }

    private fun notFound(output: OutputStream, headOnly: Boolean) {
        write(output, 404, "Not Found", "text/plain; charset=utf-8", ByteArray(0), headOnly)
    }

    private fun contentTypeForSegment(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            clean.endsWith(".m4s") -> "video/iso.mp4"
            clean.endsWith(".mp4") -> "video/mp4"
            clean.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
            else -> "video/MP2T"
        }
    }

    private fun newId(): String =
        java.util.UUID.randomUUID().toString().replace("-", "").take(10)

    private companion object {
        const val TAG = "DlnaCaster"

        /** Cache de segmentos: 24 MB sobran para los actuales + 2 por delante. */
        const val MAX_CACHE_BYTES = 24 * 1024 * 1024

        /** Fragmentos que se bajan por delante de lo que se esta sirviendo. */
        const val PREFETCH_AHEAD = 2

        const val BUFFER = 64 * 1024
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 30_000
        const val MAX_REDIRECTS = 5

        /** Tope defensivo de segmento (un segmento real nunca llega a esto). */
        const val MAX_SEGMENT_BYTES = 32 * 1024 * 1024

        /** User-Agent de navegador comun (los CDNs lo piden). */
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}

// ----------------------------------------------------------------------
// Reescritura de playlists (logica pura, fuera de la clase para poder
// probarla en la JVM sin Android).
// ----------------------------------------------------------------------

/**
 * Reescribe una playlist HLS: las urls de variantes, segmentos, llaves y
 * segmentos de inicializacion (`#EXT-X-MAP`) pasan a ser relativas al
 * relay; las lineas `#EXT-X-MEDIA` (audios/subtitulos alternos) se
 * descartan porque apuntan a recursos que la TV sin internet no puede
 * abrir. El resto de lineas se copia tal cual.
 *
 * Los callbacks reciben la url absoluta ya resuelta y devuelven la nueva
 * uri relativa que se escribe en la playlist.
 */
internal fun rewritePlaylist(
    text: String,
    baseUrl: String,
    onVariant: (String) -> String,
    onSegment: (String) -> String,
    onKey: (String) -> String,
): String {
    val lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    val out = mutableListOf<String>()
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()
        when {
            // Directivas cuya linea siguiente es la uri.
            trimmed.startsWith("#EXT-X-STREAM-INF") || trimmed.startsWith("#EXTINF") -> {
                out += line
                val next = lines.getOrNull(i + 1)
                val nextTrimmed = next?.trim().orEmpty()
                if (next != null && nextTrimmed.isNotEmpty() && !nextTrimmed.startsWith("#")) {
                    val absolute = resolveUri(baseUrl, nextTrimmed)
                    out += if (absolute == null) next else when {
                        trimmed.startsWith("#EXT-X-STREAM-INF") -> onVariant(absolute)
                        else -> onSegment(absolute)
                    }
                    i += 2
                } else {
                    i++
                }
            }

            trimmed.startsWith("#EXT-X-KEY") -> {
                out += rewriteAttrUri(line, baseUrl, onKey)
                i++
            }

            trimmed.startsWith("#EXT-X-MAP") -> {
                out += rewriteAttrUri(line, baseUrl, onSegment)
                i++
            }

            trimmed.startsWith("#EXT-X-MEDIA") -> {
                // Audio/subtitulo alterno: la TV sin internet no puede abrirlo;
                // se omite para no romper la reproduccion.
                i++
            }

            else -> {
                out += line
                i++
            }
        }
    }
    return out.joinToString("\n")
}

private val URI_ATTR = Regex("""URI="([^"]*)"""")

private fun rewriteAttrUri(line: String, baseUrl: String, mapper: (String) -> String): String =
    URI_ATTR.replace(line) { match ->
        val absolute = resolveUri(baseUrl, match.groupValues[1])
        if (absolute == null) match.value else "URI=\"${mapper(absolute)}\""
    }

/** Resuelve una uri relativa contra la base; null si no es http(s). */
internal fun resolveUri(baseUrl: String, uri: String): String? = runCatching {
    if (uri.isBlank() || uri.startsWith("data:")) return null
    URI(baseUrl).resolve(uri)?.toString()?.takeIf {
        it.startsWith("http://") || it.startsWith("https://")
    }
}.getOrNull()
