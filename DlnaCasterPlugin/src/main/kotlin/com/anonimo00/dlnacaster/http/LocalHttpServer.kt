package com.anonimo00.dlnacaster.http

import android.content.Context
import android.util.Log
import com.anonimo00.dlnacaster.media.LocalMedia
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Servidor HTTP minimo para servir los videos al televisor.
 *
 * El televisor solo reproduce por HTTP, asi que hace falta un servidor propio
 * en el movil. Se hace con `ServerSocket` a pelo (sin dependencias).
 *
 * Detalles importantes:
 *
 *  - **El servidor no se para entre capitulos.** Si se parara y arrancara en
 *    cada envio, el televisor se quedaria con una URL muerta y ademas el puerto
 *    cambiaria, asi que hay que dejarlo vivo.
 *  - **Cada item se publica en una ruta nueva** (`/m1/...`, `/m2/...`...). Asi
 *    el televisor no sirve de cache un capitulo viejo cuando se cambia de
 *    episode.
 *  - **Soporte de `Range`**: sin esto el televisor no puede avanzar ni
 *    retroceder (y algunos ni siquiera empiezan a reproducir).
 *  - **Los archivos se leen de donde estan** (SAF o MediaStore), sin copiarlos
 *    a la cache: no hace falta ningun permiso de almacenamiento y no se
 *    duplican gigas en el telefono.
 */
class LocalHttpServer {

    private companion object {
        const val TAG = "DlnaCaster"
        const val BUFFER = 64 * 1024

        /** Cuantos items se quedan publicados (para que el TV pueda seguir
         *  reproduciendo el anterior mientras llega el nuevo). */
        const val MAX_ROUTES = 8

        const val CATALOG_PATH = "/catalog.json"
    }

    /** Un item publicado en el servidor. */
    data class Published(
        val media: LocalMedia,
        val subtitles: LocalMedia?,
        val mediaPath: String,
        val subtitlePath: String?,
    )

    /** Archivos publicados: ruta -> item. */
    private val routes = ConcurrentHashMap<String, Published>()

    /** Orden de publicacion (para ir quitando los antiguos). */
    private val order = ArrayDeque<String>()

    private val lock = Any()

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val counter = AtomicInteger(0)

    /** Contexto para leer los archivos (lo pone quien arranca el servidor). */
    private var context: Context? = null

    /** Puerto en el que esta escuchando. */
    var port: Int = 0
        private set

    /** Direccion local del movil (la que se pone en la url). */
    var address: String = "127.0.0.1"
        private set

    /**
     * Arranca el servidor si no esta en marcha (o si cambio la IP).
     *
     * @return true si el servidor esta escuchando.
     */
    fun ensureStarted(context: Context, address: String): Boolean = synchronized(lock) {
        this.context = context.applicationContext ?: context
        if (running.get() && this.address == address && port != 0) return true
        closeSocket()
        return runCatching {
            val socket = ServerSocket(0)
            socket.reuseAddress = true
            serverSocket = socket
            port = socket.localPort
            this.address = address
            running.set(true)
            Thread({ acceptLoop(socket) }, "dlna-http").apply {
                isDaemon = true
                start()
            }
            Log.d(TAG, "Servidor HTTP escuchando en http://$address:$port")
            true
        }.onFailure {
            Log.w(TAG, "No se pudo arrancar el servidor HTTP: ${it.message}")
            closeSocket()
        }.getOrDefault(false)
    }

    /**
     * Publica un video (y opcionalmente su subtitulo).
     *
     * @return los datos de lo publicado, o null si el servidor no esta en
     *         marcha.
     */
    fun publish(media: LocalMedia, subtitles: LocalMedia? = null): Published? {
        if (!running.get() || port == 0) return null
        val index = counter.incrementAndGet()
        val folder = "/m$index"
        val mediaPath = "$folder/${sanitize(media.displayName)}"
        val subtitlePath = subtitles?.let { "$folder/${sanitize(it.displayName)}" }
        val published = Published(media, subtitles, mediaPath, subtitlePath)
        synchronized(lock) {
            routes[mediaPath] = published
            order.addLast(mediaPath)
            if (subtitlePath != null) {
                routes[subtitlePath] = Published(subtitles, null, subtitlePath, null)
                order.addLast(subtitlePath)
            }
            while (order.size > MAX_ROUTES) {
                routes.remove(order.removeFirst())
            }
        }
        Log.d(TAG, "Publicado ${media.displayName} en ${url(mediaPath)}")
        return published
    }

    /** Para el servidor y olvida lo publicado. */
    fun stop() {
        synchronized(lock) {
            closeSocket()
            routes.clear()
            order.clear()
        }
    }

    /** .Url completa de una ruta publicada. */
    fun url(path: String): String = "http://$address:$port$path"

    /** Cierra el socket (sin borrar lo publicado). */
    private fun closeSocket() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        port = 0
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            // Cada conexion va en su propio hilo: el DOWNLOAD del video deja
            // la conexion abierta mucho rato y no puede bloquear al resto.
            Thread({ handle(client) }, "dlna-http-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** Atiende una peticion HTTP. */
    private fun handle(client: Socket) {
        runCatching {
            client.use { socket ->
                val input = BufferedInputStream(socket.getInputStream())
                val output = BufferedOutputStream(socket.getOutputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0)?.uppercase() ?: "GET"
                val rawPath = parts.getOrNull(1) ?: "/"
                val headers = readHeaders(input)
                val path = rawPath.substringBefore("?")
                if (method != "GET" && method != "HEAD") {
                    sendSimple(output, 405, "Method Not Allowed", "text/plain; charset=utf-8", "")
                    return
                }
                if (path == CATALOG_PATH) {
                    sendCatalog(output, method == "HEAD")
                    return
                }
                val published = routes[path]
                if (published == null) {
                    sendSimple(output, 404, "Not Found", "text/plain; charset=utf-8", "No encontrado")
                    return
                }
                val ctx = context
                if (ctx == null) {
                    sendSimple(output, 500, "Internal Server Error", "text/plain; charset=utf-8", "")
                    return
                }
                serve(output, ctx, published.media, headers["range"], method == "HEAD")
            }
        }.onFailure {
            Log.w(TAG, "Error atendiendo una peticion: ${it.message}")
        }
    }

    /**
     * Envia el archivo respetando la cabecera Range.
     *
     * Sin Range se responde 200 con el archivo entero; con Range se responde
     * 206 Partial Content con el trozo pedido (asi el televisor puede buscar
     * a partir de cualquier punto).
     */
    private fun serve(
        output: OutputStream,
        context: Context,
        media: LocalMedia,
        rangeHeader: String?,
        headOnly: Boolean,
    ) {
        val total = media.length(context)
        if (total <= 0L) {
            sendSimple(
                output, 404, "Not Found", "text/plain; charset=utf-8",
                "No se puede leer el archivo",
            )
            return
        }
        var start = 0L
        var end = total - 1
        var partial = false
        if (!rangeHeader.isNullOrBlank()) {
            val range = parseRange(rangeHeader, total)
            if (range != null) {
                start = range.first
                end = range.second
                partial = true
            }
        }
        val length = if (end < start) 0L else end - start + 1L

        // El stream se abre antes de mandar la cabecera: si el archivo no se
        // puede leer se responde 404 y no una cabecera 200 sin contenido.
        val input: InputStream? = if (headOnly) null else media.open(context, start)
        if (!headOnly && input == null) {
            sendSimple(
                output, 404, "Not Found", "text/plain; charset=utf-8",
                "No se puede leer el archivo",
            )
            return
        }

        val header = buildString {
            append("HTTP/1.1 ").append(if (partial) "206 Partial Content" else "200 OK").append("\r\n")
            append("Content-Type: ").append(media.mimeType).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ").append(length).append("\r\n")
            if (partial) {
                append("Content-Range: bytes ").append(start).append('-').append(end)
                    .append('/').append(total).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        if (headOnly) {
            output.flush()
            return
        }

        input?.use { source ->
            var remaining = length
            val buffer = ByteArray(BUFFER)
            while (remaining > 0) {
                val read = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read <= 0) break
                output.write(buffer, 0, read)
                remaining -= read
            }
        }
        output.flush()
    }

    /**
     * Lista de lo publicado (para que un cliente externo pueda sincronizar su
     * lista de medios con la del movil).
     */
    private fun sendCatalog(output: OutputStream, headOnly: Boolean) {
        val items = synchronized(lock) {
            order.mapNotNull { routes[it] }
                // Solo los items principales (los subtitulos se filtran solos:
                // su entrada no tiene ruta de subtitulo).
                .filter { it.subtitlePath == null }
                .distinctBy { it.mediaPath }
                .map { published ->
                    val media = published.media
                    "{" +
                        "\"name\":${jsonString(media.displayName)}," +
                        "\"url\":${jsonString(url(published.mediaPath))}," +
                        "\"mime\":${jsonString(media.mimeType)}," +
                        "\"length\":${media.knownLength}" +
                        "}"
                }
        }
        val body = "{\"items\":[${items.joinToString(",")}]}"
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        if (!headOnly) output.write(bytes)
        output.flush()
    }

    /** Escapa una cadena para meterla en JSON. */
    private fun jsonString(value: String): String {
        val builder = StringBuilder()
        builder.append('"')
        for (character in value) {
            when (character) {
                '"' -> builder.append("\\\"")
                '\\' -> builder.append("\\\\")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                else -> if (character.code < 0x20) {
                    builder.append("\\u").append(character.code.toString(16).padStart(4, '0'))
                } else {
                    builder.append(character)
                }
            }
        }
        builder.append('"')
        return builder.toString()
    }

    /**
     * Limpia un nombre para poder usarlo en una URL (conserva la extension).
     */
    private fun sanitize(name: String): String {
        val cleaned = name.trim().map { character ->
            if (character.isLetterOrDigit() || character == '.' || character == '-' ||
                character == '_'
            ) {
                character
            } else {
                '_'
            }
        }.joinToString("")
        return if (cleaned.isBlank()) "video" else cleaned.take(120)
    }

    /** Lee "bytes=100-200" (tambien "bytes=100-" y "bytes=-500"). */
    private fun parseRange(header: String, total: Long): Pair<Long, Long>? {
        val value = header.substringAfter("=", "").trim()
        if (value.isEmpty() || !value.contains("-")) return null
        val parts = value.split("-")
        val rawStart = parts.getOrNull(0)?.trim().orEmpty()
        val rawEnd = parts.getOrNull(1)?.trim().orEmpty()
        if (rawStart.isEmpty() && rawEnd.isEmpty()) return null
        if (rawStart.isEmpty()) {
            // Los ultimos bytes: "bytes=-500".
            val suffix = rawEnd.toLongOrNull() ?: return null
            if (suffix <= 0) return null
            val start = maxOf(0L, total - suffix)
            return start to (total - 1)
        }
        val start = rawStart.toLongOrNull() ?: return null
        val end = rawEnd.takeIf { it.isNotEmpty() }?.toLongOrNull() ?: (total - 1)
        if (start >= total || start > end) return null
        return start to minOf(end, total - 1)
    }

    /** Lee una linea terminada en CRLF. */
    private fun readLine(input: InputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte == -1) return if (builder.isEmpty()) null else builder.toString()
            if (byte == '\n'.code) return builder.toString().removeSuffix("\r")
            builder.append(byte.toChar())
        }
    }

    /** Lee las cabeceras de la peticion. */
    private fun readHeaders(input: InputStream): Map<String, String> {
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator <= 0) continue
            headers[line.substring(0, separator).trim().lowercase()] = line.substring(separator + 1).trim()
        }
        return headers
    }

    /** Respuesta de error sencilla. */
    private fun sendSimple(
        output: OutputStream,
        code: Int,
        reason: String,
        type: String,
        body: String,
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }
}
