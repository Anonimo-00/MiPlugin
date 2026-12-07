package com.anonimo00.dlnacaster.http

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Servidor HTTP minimo para servir el video al televisor.
 *
 * El televisor reproduce por HTTP asi que hace falta un servidor propio en
 * el movil. Solo tiene que servir un archivo de video y, si existe, su
 * subtitulo, asi que se hace con `ServerSocket` a pelo (sin dependencias).
 *
 * Lo importante es el soporte de `Range`: sin el, el televisor no puede
 * avanzar ni retroceder (y algunos ni siquiera empiezan a reproducir).
 */
class LocalHttpServer {

    private companion object {
        const val TAG = "DlnaCaster"
        const val BUFFER = 64 * 1024
    }

    /** Archivos publicados: ruta -> archivo. */
    private val routes = ConcurrentHashMap<String, File>()

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)

    /** Puerto en el que esta escuchando. */
    var port: Int = 0
        private set

    /** Direccion local del movil (la que se pone en la url). */
    var address: String = "127.0.0.1"
        private set

    /**
     * Publica un video (y opcionalmente sus subtitulos) y arranca el
     * servidor.
     *
     * @return la url base del servidor, o null si no se pudo arrancar.
     */
    fun start(
        address: String,
        video: File,
        subtitles: File? = null,
        videoPath: String = "/media.mp4",
        subtitlePath: String = "/subs.srt",
    ): String? {
        stop()
        routes[videoPath] = video
        if (subtitles != null && subtitles.exists()) routes[subtitlePath] = subtitles
        this.address = address
        return runCatching {
            val socket = ServerSocket(0)
            socket.reuseAddress = true
            serverSocket = socket
            port = socket.localPort
            running.set(true)
            Thread({ acceptLoop(socket) }, "dlna-http").apply {
                isDaemon = true
                start()
            }
            "http://$address:$port"
        }.onFailure {
            Log.w(TAG, "No se pudo arrancar el servidor HTTP: ${it.message}")
            stop()
        }.getOrNull()
    }

    /** Para el servidor. */
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        routes.clear()
    }

    /**.Url completa de una ruta publicada. */
    fun url(path: String): String = "http://$address:$port$path"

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
                val file = routes[path]
                if (file == null || !file.exists()) {
                    sendSimple(output, 404, "Not Found", "text/plain; charset=utf-8", "No encontrado")
                    return
                }
                if (method != "GET" && method != "HEAD") {
                    sendSimple(output, 405, "Method Not Allowed", "text/plain; charset=utf-8", "")
                    return
                }
                serve(output, file, headers["range"], method == "HEAD")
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
        file: File,
        rangeHeader: String?,
        headOnly: Boolean,
    ) {
        val total = file.length()
        val type = contentType(file.name)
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
        val length = if (end < start) 0 else end - start + 1
        val header = buildString {
            append("HTTP/1.1 ").append(if (partial) "206 Partial Content" else "200 OK").append("\r\n")
            append("Content-Type: ").append(type).append("\r\n")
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
        FileInputStream(file).use { input ->
            input.skip(start)
            var remaining = length
            val buffer = ByteArray(BUFFER)
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read <= 0) break
                output.write(buffer, 0, read)
                remaining -= read
            }
        }
        output.flush()
    }

    /** Lee "bytes=100-200" (tambien "bytes=100-"). */
    private fun parseRange(header: String, total: Long): Pair<Long, Long>? {
        val value = header.substringAfter("=", "").trim()
        if (value.isEmpty() || !value.contains("-")) return null
        val parts = value.split("-")
        val start = parts.getOrNull(0)?.trim()?.toLongOrNull() ?: 0
        val end = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull()
            ?: (total - 1)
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

    /** Tipo MIME segun la extension. */
    private fun contentType(name: String): String {
        val extension = name.substringAfterLast('.', "").lowercase()
        return when (extension) {
            "mp4" -> "video/mp4"
            "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "ts" -> "video/mp2t"
            "avi" -> "video/x-msvideo"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "flv" -> "video/x-flv"
            "m3u8" -> "application/vnd.apple.mpegurl"
            "srt" -> "application/x-subrip"
            "vtt" -> "text/vtt"
            else -> "application/octet-stream"
        }
    }
}
