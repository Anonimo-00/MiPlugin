package com.anonimo00.dlnacaster.media

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * Un archivo del movil que se puede servir por HTTP al televisor.
 *
 * **No se copia a la cache.** Se lee del sitio original (el arbol SAF que el
 * usuario concedio a CloudStream o MediaStore) con las mismas APIs que usa la
 * propia aplicacion para reproducirlo, asi que:
 *
 *  - no hace falta pedir ningun permiso de almacenamiento (el plugin no puede
 *    declararlos: el `.cs3` no lleva el `AndroidManifest.xml` del plugin), y
 *  - no se duplican gigas en el telefono.
 */
class LocalMedia(
    val uri: Uri,
    val displayName: String,
    /** Tamano en bytes si ya se conoce (-1 si no). */
    val knownLength: Long = -1L,
) {

    val name: String get() = displayName

    /** Extension en minusculas, sin punto ("mp4", "mkv"...). */
    val extension: String get() = displayName.substringAfterLast('.', "").lowercase()

    /** Tipo MIME segun la extension. */
    val mimeType: String get() = mimeTypeOf(displayName)

    /**
     * Tipo MIME real del archivo.
     *
     * SAF y MediaStore suelen conocer el tipo aunque el nombre no tenga
     * extension. Se usa ese valor y solo se recurre a la extension si el
     * proveedor no devuelve nada util.
     */
    fun mimeType(context: Context): String {
        val fromProvider = runCatching {
            context.contentResolver.getType(uri)
        }.getOrNull()
        return fromProvider
            ?.takeIf { it.isNotBlank() && !it.equals("application/octet-stream", true) }
            ?: mimeType
    }

    /** Tamano del archivo en bytes (-1 si no se puede saber). */
    fun length(context: Context): Long {
        // Se pregunta siempre al proveedor: `knownLength` puede ser la copia
        // que CloudStream guardo al iniciar la descarga y quedar obsoleta.
        return queryLength(context)
            ?.takeIf { it > 0L }
            ?: knownLength.takeIf { it > 0L }
            ?: -1L
    }

    /**
     * Abre el archivo para leerlo desde `offset` bytes.
     *
     * Devuelve null si el archivo no existe o no se puede leer (por ejemplo,
     * si se ha borrado la descarga mientras se reproduce).
     */
    fun open(context: Context, offset: Long): InputStream? {
        val scheme = uri.scheme?.lowercase()
        if (scheme == "file") {
            val path = uri.path ?: return null
            val file = File(path)
            if (!file.isFile) return null
            return runCatching {
                val stream = FileInputStream(file)
                try {
                    skipFully(stream, offset)
                    stream
                } catch (error: Throwable) {
                    runCatching { stream.close() }
                    throw error
                }
            }.getOrNull()
        }

        val resolver = context.contentResolver
        // SAF y MediaStore entregan un descriptor de fichero real, asi que se
        // puede saltar al punto pedido (necesario para el Range del TV).
        val descriptor = runCatching { resolver.openAssetFileDescriptor(uri, "r") }.getOrNull()
        if (descriptor != null) {
            val stream = runCatching { descriptor.createInputStream() }.getOrNull()
            if (stream != null) {
                return runCatching {
                    // `createInputStream()` ya empieza en `startOffset`, que es
                    // el byte cero de la representacion servida. El offset HTTP
                    // se mide desde ese byte cero, no desde el fichero fisico.
                    if (offset > 0) skipFully(stream, offset)
                    // El descriptor hay que cerrarlo a mano: el stream no lo
                    // hace (y si no, se quedan descriptores abiertos).
                    CompositeInputStream(stream, descriptor)
                }.getOrElse {
                    runCatching { stream.close() }
                    runCatching { descriptor.close() }
                    null
                }
            }
            runCatching { descriptor.close() }
        }

        // Respaldo: descriptor simple (sin offset inicial).
        val parcel = runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return null
        val stream = runCatching { FileInputStream(parcel.fileDescriptor) }.getOrNull()
        if (stream == null) {
            runCatching { parcel.close() }
            return null
        }
        return runCatching {
            if (offset > 0) skipFully(stream, offset)
            CompositeInputStream(stream, parcel)
        }.getOrElse {
            runCatching { stream.close() }
            runCatching { parcel.close() }
            null
        }
    }

    /** true si el archivo se puede leer. */
    fun readable(context: Context): Boolean = length(context) > 0L

    private fun queryLength(context: Context): Long? {
        val scheme = uri.scheme?.lowercase()
        if (scheme == "file") {
            val path = uri.path ?: return null
            val file = File(path)
            return if (file.isFile) file.length() else null
        }

        // `AssetFileDescriptor` describe la representacion que realmente se
        // sirve. Su `startOffset` importa cuando el proveedor entrega solo
        // una parte del documento.
        var startOffset = 0L
        val assetDescriptor = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")
        }.getOrNull()
        if (assetDescriptor != null) {
            assetDescriptor.use { descriptor ->
                startOffset = descriptor.startOffset.coerceAtLeast(0L)
                if (descriptor.length != AssetFileDescriptor.UNKNOWN_LENGTH &&
                    descriptor.length > 0L
                ) {
                    return descriptor.length
                }
            }
        }

        val physicalLength = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                descriptor.statSize.takeIf { it >= 0L }
            }
        }.getOrNull()
        if (physicalLength != null) {
            val represented = (physicalLength - startOffset).coerceAtLeast(0L)
            if (represented > 0L) return represented
        }

        val queriedLength = runCatching {
            context.contentResolver
                .query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) {
                        cursor.getLong(index)
                    } else {
                        null
                    }
                }
        }.getOrNull()
        if (queriedLength != null && queriedLength > 0L) {
            return (queriedLength - startOffset).coerceAtLeast(0L)
        }

        Log.w(TAG, "No se pudo averiguar el tamano de $uri")
        return null
    }

    companion object {
        private const val TAG = "DlnaCaster"

        /**
         * Nombre real del archivo (con extension) segun el proveedor de
         * contenido (SAF o MediaStore).
         */
        fun displayName(context: Context, uri: Uri): String? {
            val fromQuery = runCatching {
                context.contentResolver
                    .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) {
                            cursor.getString(index)
                        } else {
                            null
                        }
                    }
            }.getOrNull()
            if (!fromQuery.isNullOrBlank()) return fromQuery

            // SAF: el ultimo segmento es el id del documento
            // ("primary:Movies/Anime/Serie/Episodio 1.mp4").
            val segment = uri.lastPathSegment
            if (!segment.isNullOrBlank()) {
                val decoded = runCatching { Uri.decode(segment) }.getOrDefault(segment)
                val candidate = decoded.substringAfterLast('/')
                if (candidate.contains('.')) return candidate
            }
            return null
        }

        /** Tipo MIME segun la extension del archivo. */
        fun mimeTypeOf(name: String): String {
            val extension = name.substringAfterLast('.', "").lowercase()
            return when (extension) {
                "mp4", "m4v" -> "video/mp4"
                "mkv" -> "video/x-matroska"
                "ts", "m2ts" -> "video/mp2t"
                "avi" -> "video/x-msvideo"
                "webm" -> "video/webm"
                "mov" -> "video/quicktime"
                "flv" -> "video/x-flv"
                "mpg", "mpeg" -> "video/mpeg"
                "wmv" -> "video/x-ms-wmv"
                "3gp" -> "video/3gpp"
                "m3u8" -> "application/vnd.apple.mpegurl"
                "srt", "sub" -> "application/x-subrip"
                "vtt" -> "text/vtt"
                "ass", "ssa" -> "text/x-ssa"
                // No se etiqueta a ciegas como MP4: un MIME falso provoca que
                // Tizen rechace el recurso con 704/714. Si el proveedor no
                // conoce el tipo y el nombre no tiene extension, se deja el
                // MIME generico honesto.
                else -> "application/octet-stream"
            }
        }

        /** Tipo MIME a partir de una URL (mira la extension de la ruta). */
        fun mimeTypeOfUrl(url: String): String {
            val path = url.substringBefore('?').substringBefore('#')
            val extension = path.substringAfterLast('.', "").lowercase()
            return if (extension.isEmpty()) {
                "application/octet-stream"
            } else {
                mimeTypeOf("x.$extension")
            }
        }

        /** Salta `count` bytes del stream (a veces hay que repetir). */
        private fun skipFully(stream: InputStream, count: Long) {
            if (count <= 0) return
            var pending = count
            while (pending > 0) {
                val skipped = stream.skip(pending)
                if (skipped > 0) {
                    pending -= skipped
                } else {
                    // `skip` devuelve 0: se lee a mano un byte.
                    if (stream.read() < 0) return
                    pending--
                }
            }
        }
    }
}

/**
 * Stream que ademas cierra el descriptor del que procede.
 *
 * `FileInputStream(ParcelFileDescriptor.fileDescriptor)` no cierra el
 * descriptor, asi que hay que hacerlo a mano.
 */
private class CompositeInputStream(
    private val stream: InputStream,
    private val extra: Closeable?,
) : InputStream() {

    override fun read(): Int = stream.read()

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        stream.read(buffer, offset, length)

    override fun skip(count: Long): Long = stream.skip(count)

    override fun available(): Int = stream.available()

    override fun close() {
        runCatching { stream.close() }
        runCatching { extra?.close() }
    }
}
