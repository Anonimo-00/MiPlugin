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
     * IP con la que queda restringido el servidor (la del televisor
     * emparejado). `null` = abierto a toda la red local, que es el
     * comportamiento historico.
     *
     * Con una sesion activa solo deben pedir videos el televisor y, como
     * maximo, el propio movil: cerrar el resto evita que cualquier otro
     * dispositivo de la red descargue el contenido si descubre el puerto.
     */
    @Volatile
    private var allowedIp: String? = null

    /** Limita el servidor a una IP (`null` para volver a abrirlo a la red). */
    fun restrictTo(ip: String?) {
        allowedIp = ip?.trim()?.takeIf { it.isNotEmpty() }
        Log.d(TAG, if (allowedIp == null) "Servidor HTTP abierto a la red local" else "Servidor HTTP restringido a $allowedIp")
    }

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
            relayRoutes.clear()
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

    /**
     * Ruta dinamica de retransmision: escribe su propia respuesta HTTP
     * completa (la genera el [com.anonimo00.dlnacaster.relay.StreamRelay]).
     */
    fun interface RelayRoute {
        fun handle(method: String, path: String, headers: Map<String, String>, output: OutputStream)
    }

    /** Relays activos: id -> ruta. */
    private val relayRoutes = ConcurrentHashMap<String, RelayRoute>()

    /** Registra la ruta de un relay de retransmision. */
    fun addRelayRoute(id: String, route: RelayRoute) {
        relayRoutes[id] = route
    }

    /** Olvida la ruta de un relay. */
    fun removeRelayRoute(id: String) {
        relayRoutes.remove(id)
    }

    /** Atiende una peticion HTTP. */
    private fun handle(client: Socket) {
        // Endurecimiento: con una IP permitida (la del TV emparejado), las
        // conexiones de cualquier otro host se cierran sin responder ni
        // siquiera leer la peticion. Localhost siempre puede.
        val allow = allowedIp
        if (allow != null) {
            val remote = runCatching { client.inetAddress?.hostAddress }.getOrNull()
            val local = remote != null && (
                remote == allow ||
                    remote.startsWith("127.") ||
                    remote == "::1" || remote == "0:0:0:0:0:0:0:1"
                )
            if (!local) {
                Log.d(TAG, "Conexion rechazada (no es la IP del TV): ${remote ?: "?"}")
                runCatching { client.close() }
                return
            }
        }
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
                    sendSimple(
                        output, 405, "Method Not Allowed", "text/plain; charset=utf-8",
                        "", headOnly = method == "HEAD",
                    )
                    return
                }
                val ctx = context
                if (path == CATALOG_PATH) {
                    sendCatalog(output, ctx, method == "HEAD")
                    return
                }
                // Retransmision de streams (/relay/<id>/...): la respuesta la
                // escribe el propio relay (playlist reescrita, segmentos,
                // llaves o MP4 con Range).
                if (path.startsWith("/relay/")) {
                    val relayId = path.removePrefix("/relay/").substringBefore('/')
                    val route = if (relayId.isNotEmpty()) relayRoutes[relayId] else null
                    if (route == null) {
                        Log.w(TAG, "Peticion $method $rawPath -> 404 (relay desconocido)")
                        sendSimple(
                            output, 404, "Not Found", "text/plain; charset=utf-8",
                            "Relay desconocido", headOnly = method == "HEAD",
                        )
                    } else {
                        Log.d(TAG, "Peticion relay $method $path")
                        route.handle(method, path, headers, output)
                    }
                    return
                }
                // El televisor puede pedir la ruta tal cual se le dio o
                // codificada (`%5F` en vez de `_`, UTF-8 en los acentos...):
                // se buscan las dos formas para no contestar un 404 por culpa
                // de la codificacion (el TV responde entonces "716 Resource
                // not found" y despues "402 Invalid Args" al Play).
                val published = routes[path] ?: routes[decodePath(path)]
                if (published == null) {
                    Log.w(TAG, "Peticion $method $rawPath -> 404 (ruta no publicada)")
                    sendSimple(
                        output, 404, "Not Found", "text/plain; charset=utf-8",
                        "No encontrado", headOnly = method == "HEAD",
                    )
                    return
                }
                if (ctx == null) {
                    sendSimple(
                        output, 500, "Internal Server Error", "text/plain; charset=utf-8",
                        "", headOnly = method == "HEAD",
                    )
                    return
                }
                // Se registra cada peticion para poder verificar en el log si
                // el televisor llega a buscar el video (HEAD de validacion y
                // GET/Range de streaming).
                Log.d(
                    TAG,
                    "Peticion $method $path" +
                        (headers["range"]?.let { " Range=$it" } ?: ""),
                )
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
                "No se puede leer el archivo", headOnly = headOnly,
            )
            return
        }
        var start = 0L
        var end = total - 1
        var partial = false
        if (!rangeHeader.isNullOrBlank()) {
            when (val range = HttpRange.parse(rangeHeader, total)) {
                is HttpRange.Satisfiable -> {
                    start = range.start
                    end = range.end
                    partial = true
                }

                HttpRange.Unsatisfiable -> {
                    sendRangeNotSatisfiable(output, total)
                    return
                }

                HttpRange.Ignore -> {
                    // Una unidad desconocida, varios intervalos o una
                    // sintaxis invalida se ignoran y se sirve el recurso
                    // completo, como permite HTTP.
                }
            }
        }
        val length = if (end < start) 0L else end - start + 1L

        // El stream se abre antes de mandar la cabecera: si el archivo no se
        // puede leer se responde 404 y no una cabecera 200 sin contenido.
        // En HEAD tambien se abre y se cierra para comprobar que el SAF o
        // MediaStore permiten leer el recurso.
        val input: InputStream? = media.open(context, if (headOnly) 0L else start)
        if (input == null) {
            sendSimple(
                output, 404, "Not Found", "text/plain; charset=utf-8",
                "No se puede leer el archivo", headOnly = headOnly,
            )
            return
        }

        val header = buildString {
            append("HTTP/1.1 ").append(if (partial) "206 Partial Content" else "200 OK").append("\r\n")
            append("Content-Type: ").append(media.mimeType(context)).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ").append(length).append("\r\n")
            if (partial) {
                append("Content-Range: bytes ").append(start).append('-').append(end)
                    .append('/').append(total).append("\r\n")
            }
            // Cabeceras que usan los renderizadores DLNA para validar que el
            // recurso se puede reproducir en streaming. Los Samsung Tizen las
            // incluyen en su HEAD/GET de comprobacion.
            append("GetContentFeatures.dlna.org: 1\r\n")
            append("transferMode.dlna.org: Streaming\r\n")
            append("contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;")
                .append("DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n")
            append("Content-Disposition: inline; filename=\"")
                .append(sanitize(media.displayName)).append("\"\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        if (headOnly) {
            runCatching { input.close() }
            output.flush()
            return
        }

        input.use { source ->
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
    private fun sendCatalog(output: OutputStream, context: Context?, headOnly: Boolean) {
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
                        "\"mime\":${jsonString(
                            context?.let { media.mimeType(it) } ?: media.mimeType,
                        )}," +
                        "\"length\":${
                            context?.let { media.length(it) } ?: media.knownLength
                        }" +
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
     *
     * Solo se dejan caracteres ASCII seguros (letras, digitos, punto y
     * guion): el televisor tiene problemas con los acentos, los espacios y
     * los caracteres especiales en la ruta, y ademas el servidor tendria que
     * descodificarlos para encontrar el archivo.
     */
    private fun sanitize(name: String): String {
        val cleaned = name.trim().map { character ->
            when {
                character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' -> character
                character == '.' || character == '-' -> character
                else -> TRANSLITERATIONS[character.lowercaseChar()] ?: '-'
            }
        }.joinToString("")
        if (cleaned.isBlank()) return "video"

        // Se limita la parte anterior a la extension, pero nunca se corta la
        // extension: el televisor la usa para elegir el demuxer.
        val dot = cleaned.lastIndexOf('.')
        return if (dot > 0 && cleaned.length - dot <= 20) {
            cleaned.substring(0, dot).take(100) + cleaned.substring(dot)
        } else {
            cleaned.take(120)
        }
    }

    /** Acentos y letra "ñ" habituales, para que el nombre siga siendo legible. */
    private val TRANSLITERATIONS = mapOf(
        'á' to 'a', 'é' to 'e', 'í' to 'i', 'ó' to 'o', 'ú' to 'u',
        'ü' to 'u', 'ñ' to 'n', 'ç' to 'c', 'à' to 'a', 'è' to 'e',
        'ì' to 'i', 'ò' to 'o', 'ù' to 'u', 'â' to 'a', 'ê' to 'e',
        'î' to 'i', 'ô' to 'o', 'û' to 'u', 'ä' to 'a', 'ö' to 'o',
    )

    /**
     * Descodifica una ruta percent-encoded (UTF-8).
     *
     * No usa `URLDecoder` porque ese tambien convierte `+` en espacio, y en
     * una ruta el `+` es un caracter literal.
     */
    private fun decodePath(path: String): String {
        if (!path.contains('%')) return path
        val bytes = java.io.ByteArrayOutputStream()
        val result = StringBuilder()
        var index = 0
        while (index < path.length) {
            val character = path[index]
            if (character == '%' && index + 2 < path.length) {
                val value = path.substring(index + 1, index + 3).toIntOrNull(16)
                if (value != null) {
                    bytes.write(value)
                    index += 3
                    continue
                }
            }
            if (bytes.size() > 0) {
                result.append(bytes.toString("UTF-8"))
                bytes.reset()
            }
            result.append(character)
            index++
        }
        if (bytes.size() > 0) result.append(bytes.toString("UTF-8"))
        return result.toString()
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

    /** Responde 416 cuando el intervalo pedido queda fuera del recurso. */
    private fun sendRangeNotSatisfiable(
        output: OutputStream,
        total: Long,
    ) {
        val header = buildString {
            append("HTTP/1.1 416 Range Not Satisfiable\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Range: bytes */").append(total).append("\r\n")
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    /** Respuesta de error sencilla. */
    private fun sendSimple(
        output: OutputStream,
        code: Int,
        reason: String,
        type: String,
        body: String,
        headOnly: Boolean = false,
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        if (!headOnly) output.write(bytes)
        output.flush()
    }
}
