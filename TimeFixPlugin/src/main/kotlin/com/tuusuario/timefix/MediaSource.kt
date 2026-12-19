package com.tuusuario.timefix

import android.content.Context
import android.media.MediaExtractor
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * Origen de un video que puede estar en un archivo normal o en un documento
 * SAF seleccionado por el usuario.
 *
 * Android no siempre expone las descargas de CloudStream como [File]: en un
 * arbol SAF la ruta real es un `content://...`. Esta clase abstrae ambos casos
 * para que la deteccion del contenedor, el remux y la sustitucion trabajen
 * igual con un archivo local y con un documento SAF.
 */
internal class MediaSource private constructor(
    val context: Context?,
    val uri: Uri?,
    val file: File?,
    val displayName: String,
    private val lengthHint: Long,
) {

    /** Clave estable para no procesar dos veces el mismo documento. */
    val key: String = when {
        file != null -> "file:${file.absolutePath}"
        uri?.scheme?.equals("file", ignoreCase = true) == true && uri.path != null -> {
            "file:${File(uri.path!!).absolutePath}"
        }
        else -> "uri:${uri}"
    }

    /** Longitud actual del contenido. */
    fun currentLength(): Long {
        file?.let { return it.length() }
        val resolver = context?.contentResolver ?: return lengthHint.coerceAtLeast(0L)
        val targetUri = uri ?: return lengthHint.coerceAtLeast(0L)

        // Se consulta al proveedor cada vez. `lengthHint` solo es un ultimo
        // recurso: SAF y MediaStore pueden seguir escribiendo el documento y
        // su tamano cambia aunque el objeto MediaSource no se reconstruya.
        val descriptorLength = runCatching {
            resolver.openAssetFileDescriptor(targetUri, "r")?.use { descriptor ->
                if (descriptor.length >= 0L) descriptor.length else -1L
            }
        }.getOrNull()?.takeIf { it >= 0L }
        if (descriptorLength != null) return descriptorLength

        val fileDescriptorLength = runCatching {
            resolver.openFileDescriptor(targetUri, "r")?.use { descriptor ->
                descriptor.statSize.takeIf { it >= 0L }
            }
        }.getOrNull()
        if (fileDescriptorLength != null) return fileDescriptorLength

        val queriedLength = runCatching {
            resolver.query(
                targetUri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) {
                    cursor.getLong(index).takeIf { it >= 0L }
                } else {
                    null
                }
            }
        }.getOrNull()
        return queriedLength ?: lengthHint.coerceAtLeast(0L)
    }

    /** Identifica el contenedor leyendo solo la cabecera necesaria. */
    fun inspectContainer(): ContainerSniffer.Container {
        val totalLength = currentLength()
        val header = readHeader(SNIFF_HEADER_SIZE)
        return ContainerSniffer.sniff(header, totalLength)
    }

    /**
     * Prepara [extractor] para leer solo la carga multimedia real.
     *
     * Si el archivo tiene un prefijo PNG, el extractor recibe el offset y la
     * longitud del MPEG-TS que empieza despues. En versiones anteriores a
     * Android 7 se crea una copia temporal porque las APIs modernas de
     * `MediaExtractor` no admiten un offset.
     */
    fun prepare(
        extractor: MediaExtractor,
        container: ContainerSniffer.Container,
    ): PreparedMediaSource {
        val offset = container.payloadOffset.coerceAtLeast(0L)
        val totalLength = currentLength()
        val payloadLength = (totalLength - offset).coerceAtLeast(0L)
        if (payloadLength <= 0L) {
            throw IllegalArgumentException("el video esta vacio")
        }

        file?.let { localFile ->
            if (offset == 0L) {
                extractor.setDataSource(localFile.absolutePath)
                return PreparedMediaSource()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val randomAccess = RandomAccessFile(localFile, "r")
                try {
                    extractor.setDataSource(randomAccess.fd, offset, payloadLength)
                    return PreparedMediaSource(closeable = randomAccess)
                } catch (error: Throwable) {
                    runCatching { randomAccess.close() }
                    throw error
                }
            }
        }

        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val descriptor = context?.contentResolver
                ?.openFileDescriptor(uri, "r")
                ?: throw IllegalStateException("no se ha podido abrir el video")
            try {
                extractor.setDataSource(descriptor.fileDescriptor, offset, payloadLength)
                return PreparedMediaSource(closeable = descriptor)
            } catch (error: Throwable) {
                runCatching { descriptor.close() }
                throw error
            }
        }

        // Android 6 y anteriores: se copia la carga a un temporal y se lee ese
        // archivo. Es una situacion excepcional y evita depender de una API
        // que no existe en esos dispositivos.
        val temporary = materializePayload(offset, payloadLength)
        try {
            extractor.setDataSource(temporary.absolutePath)
        } catch (error: Throwable) {
            runCatching { temporary.delete() }
            throw error
        }
        return PreparedMediaSource(temporaryFile = temporary)
    }

    /** Copia el contenido completo a [target]. */
    fun copyTo(target: File) {
        target.parentFile?.mkdirs()
        openInput()?.use { input ->
            FileOutputStream(target).use { output ->
                input.copyTo(output, COPY_BUFFER_SIZE)
            }
        } ?: throw IllegalStateException("no se ha podido abrir el video")
    }

    /** Abre el contenido para lectura. */
    fun openInput(): InputStream? = when {
        file != null -> FileInputStream(file)
        uri != null -> context?.contentResolver?.openInputStream(uri)
        else -> null
    }

    /** Crea una copia temporal que empieza en [offset]. */
    private fun materializePayload(offset: Long, length: Long): File {
        val directory = context?.cacheDir ?: file?.parentFile
            ?: throw IllegalStateException("no hay una carpeta temporal disponible")
        directory.mkdirs()
        val temporary = File.createTempFile("timefix-payload-", ".bin", directory)
        try {
            openInput()?.use { input ->
                skipFully(input, offset)
                FileOutputStream(temporary).use { output ->
                    copyExactly(input, output, length)
                }
            } ?: throw IllegalStateException("no se ha podido abrir el video")
            return temporary
        } catch (error: Throwable) {
            runCatching { temporary.delete() }
            throw error
        }
    }

    /** Lee como mucho [size] bytes del principio del contenido. */
    private fun readHeader(size: Int): ByteArray {
        val input = openInput() ?: return ByteArray(0)
        input.use { stream ->
            val result = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val read = stream.read(result, offset, size - offset)
                if (read <= 0) break
                offset += read
            }
            return if (offset == size) result else result.copyOf(offset)
        }
    }

    companion object {
        private const val SNIFF_HEADER_SIZE = 1024 * 1024
        private const val COPY_BUFFER_SIZE = 1024 * 1024

        /** Crea un origen para un archivo local. */
        fun file(file: File): MediaSource = MediaSource(
            context = null,
            uri = null,
            file = file,
            displayName = file.name,
            lengthHint = file.length(),
        )

        /** Crea un origen para un documento local o SAF. */
        fun uri(
            context: Context,
            uri: Uri,
            displayName: String? = null,
            length: Long = 0L,
        ): MediaSource {
            val path = uri.path
            if (uri.scheme.equals("file", ignoreCase = true) && path != null) {
                val local = File(path)
                if (local.isFile) return file(local)
            }
            val name = displayName
                ?.takeIf { it.isNotBlank() }
                ?: uri.lastPathSegment?.let { segment ->
                    runCatching { Uri.decode(segment) }.getOrDefault(segment)
                }
                ?: "video"
            return MediaSource(
                context = context.applicationContext,
                uri = uri,
                file = null,
                displayName = name,
                lengthHint = length,
            )
        }

        /** Salta exactamente [count] bytes. */
        private fun skipFully(input: InputStream, count: Long) {
            var remaining = count
            while (remaining > 0L) {
                val skipped = input.skip(remaining)
                if (skipped > 0L) {
                    remaining -= skipped
                    continue
                }
                if (input.read() < 0) {
                    throw IllegalArgumentException("el video es mas corto de lo esperado")
                }
                remaining--
            }
        }

        /** Copia exactamente [length] bytes. */
        private fun copyExactly(input: InputStream, output: OutputStream, length: Long) {
            var remaining = length
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            while (remaining > 0L) {
                val wanted = minOf(remaining, buffer.size.toLong()).toInt()
                val read = input.read(buffer, 0, wanted)
                if (read <= 0) {
                    throw IllegalArgumentException("el video es mas corto de lo esperado")
                }
                output.write(buffer, 0, read)
                remaining -= read
            }
        }
    }
}

/**
 * Recursos que deben mantenerse abiertos mientras se usa un [MediaExtractor].
 *
 * En un documento SAF, el descriptor es el que impide que el proveedor cierre
 * el archivo antes de que termine el remux.
 */
internal class PreparedMediaSource(
    private val closeable: Closeable? = null,
    private val temporaryFile: File? = null,
) : Closeable {

    override fun close() {
        runCatching { closeable?.close() }
        temporaryFile?.let { runCatching { it.delete() } }
    }
}
