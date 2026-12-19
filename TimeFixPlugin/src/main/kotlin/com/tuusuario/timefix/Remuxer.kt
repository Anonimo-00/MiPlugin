package com.tuusuario.timefix

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Remux de un archivo de video: se reconstruye su indice de tiempos **sin
 * recodificar**.
 *
 * ## Como funciona
 *
 *  - [MediaExtractor] lee las pistas originales del archivo roto.
 *  - [MediaMuxer] escribe un archivo nuevo copiando los mismos datos de
 *    muestra (bytes y tiempos), sin tocar el video ni el audio: la calidad es
 *    identica, solo cambia la tabla de tiempos.
 *
 * Las pistas de video y audio se seleccionan a la vez. Asi `MediaExtractor`
 * devuelve las muestras en orden temporal y `sampleTrackIndex` indica con
 * precision a que pista pertenece cada muestra; el remux anterior las
 * recorria una por una y podia perder el audio o desordenar las muestras.
 *
 * Al terminar, el temporal (`fixed_nombre.mp4`) sustituye al original.
 */
object Remuxer {

    private const val TAG = "TimeFix"

    /** Tamano inicial del buffer de copia (4 MB). */
    private const val BUFFER_SIZE = 4 * 1024 * 1024

    /** Limite para ampliar un buffer cuando una muestra es muy grande. */
    private const val MAX_BUFFER_SIZE = 64 * 1024 * 1024

    /** Remuxea un archivo local. */
    fun remux(source: File): File? = remux(MediaSource.file(source))

    /**
     * Remuxea [source] y deja el resultado en un archivo MP4 temporal.
     *
     * @return el archivo reparado, o null si no se ha podido.
     */
    internal fun remux(source: MediaSource): File? {
        val target = targetFor(source)
        runCatching { target.parentFile?.mkdirs() }
        // Se borra el temporal anterior si quedo de un intento fallido.
        runCatching { if (target.exists()) target.delete() }

        var extractor: MediaExtractor? = null
        var prepared: PreparedMediaSource? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val container = source.inspectContainer()
            if (container.kind == ContainerSniffer.Kind.FRAGMENTED_MPEG_4 &&
                !container.hasMovieBox
            ) {
                Log.w(TAG, "${source.displayName} no tiene la inicializacion fMP4")
                return null
            }
            if (container.kind == ContainerSniffer.Kind.MATROSKA) {
                // `MediaMuxer` solo puede escribir MP4. Convertir MKV/WebM
                // perderia subtitulos, capitulos y codecs no soportados.
                Log.w(TAG, "${source.displayName}: no se remueven contenedores Matroska")
                return null
            }
            if (container.kind == ContainerSniffer.Kind.UNKNOWN) {
                Log.w(TAG, "${source.displayName}: contenedor desconocido; no se modifica")
                return null
            }

            extractor = MediaExtractor()
            prepared = source.prepare(extractor, container)

            // Se copian todas las pistas de video y audio. Si el archivo no
            // tiene audio, el remux sigue siendo valido.
            val allTracks = buildList {
                for (index in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(index)
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    add(Track(index, format, mime))
                }
            }
            val audioVideoTracks = allTracks.filter {
                it.mime.startsWith("video/") || it.mime.startsWith("audio/")
            }
            val unsupportedTracks = allTracks.filter { track ->
                !track.mime.startsWith("video/") && !track.mime.startsWith("audio/")
            }
            if (unsupportedTracks.isNotEmpty()) {
                // Un remux a MP4 no puede conservar subtitulos, datos ni otras
                // pistas. Antes que perderlos silenciosamente, el archivo se
                // deja intacto.
                Log.w(
                    TAG,
                    "${source.displayName}: contiene pistas no soportadas " +
                        unsupportedTracks.joinToString { it.mime.ifBlank { "desconocida" } } +
                        "; no se modifica",
                )
                return null
            }
            if (audioVideoTracks.none { it.mime.startsWith("video/") }) {
                Log.w(TAG, "${source.displayName} no tiene una pista de video")
                return null
            }
            // `MediaMuxer` solo admite varias pistas de audio/video desde
            // Android 8. En versiones anteriores se acepta como mucho una
            // pista de video y una de audio; el archivo se rechaza en vez de
            // perder silenciosamente una pista durante el remux.
            val videoTracks = audioVideoTracks.filter { it.mime.startsWith("video/") }
            val audioTracks = audioVideoTracks.filter { it.mime.startsWith("audio/") }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O &&
                (videoTracks.size > 1 || audioTracks.size > 1)
            ) {
                Log.w(
                    TAG,
                    "${source.displayName}: este Android no admite varias pistas A/V",
                )
                return null
            }
            val selectedTracks = audioVideoTracks

            // Todas las pistas se dejan seleccionadas al mismo tiempo. El
            // extractor avanza entre ellas por timestamp y sampleTrackIndex
            // permite escribir cada muestra en la pista correcta.
            selectedTracks.forEach { extractor.selectTrack(it.index) }

            val outputMuxer = MediaMuxer(
                target.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            )
            muxer = outputMuxer
            // El mux index lo lleva la pista original.
            val map = selectedTracks.associate { it.index to outputMuxer.addTrack(it.format) }
            outputMuxer.start()
            muxerStarted = true

            var buffer = ByteBufferPool.acquire(initialBufferSize(selectedTracks))
            val samples = mutableMapOf<Int, Int>()
            try {
                while (true) {
                    val extractorTrack = extractor.sampleTrackIndex
                    if (extractorTrack < 0) break

                    // Android 9 conoce el tamano exacto de la muestra. En
                    // versiones anteriores se usa KEY_MAX_INPUT_SIZE y, si el
                    // extractor se queja, se amplía el buffer sin avanzar.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        val sampleSize = extractor.getSampleSize()
                        if (sampleSize > MAX_BUFFER_SIZE) {
                            throw IllegalArgumentException(
                                "la muestra supera el buffer maximo de TimeFix",
                            )
                        }
                        if (sampleSize > buffer.capacity()) {
                            ByteBufferPool.release(buffer)
                            buffer = ByteBufferPool.acquire(sampleSize.toInt())
                        }
                    }

                    var size: Int
                    while (true) {
                        buffer.clear()
                        try {
                            size = extractor.readSampleData(buffer, 0)
                        } catch (error: RuntimeException) {
                            if (buffer.capacity() >= MAX_BUFFER_SIZE) throw error
                            val larger = (buffer.capacity() * 2).coerceAtMost(MAX_BUFFER_SIZE)
                            ByteBufferPool.release(buffer)
                            buffer = ByteBufferPool.acquire(larger)
                            continue
                        }
                        if (size < 0 &&
                            extractor.sampleTime >= 0L &&
                            extractor.sampleTrackIndex >= 0 &&
                            buffer.capacity() < MAX_BUFFER_SIZE
                        ) {
                            // Algunos extractores signaled EOF en vez de
                            // lanzar cuando el buffer es pequeno. Se intenta
                            // otra vez con mas espacio antes de perder la pista.
                            val larger = (buffer.capacity() * 2).coerceAtMost(MAX_BUFFER_SIZE)
                            ByteBufferPool.release(buffer)
                            buffer = ByteBufferPool.acquire(larger)
                            continue
                        }
                        break
                    }
                    if (size < 0) break
                    val outputTrack = map[extractorTrack]
                    val presentationTime = extractor.sampleTime
                    if (outputTrack == null || presentationTime < 0L) {
                        if (!extractor.advance()) break
                        continue
                    }

                    val info = MediaCodec.BufferInfo()
                    val flags = if (
                        (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    ) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    info.set(0, size, presentationTime, flags)
                    outputMuxer.writeSampleData(outputTrack, buffer, info)
                    samples[extractorTrack] = (samples[extractorTrack] ?: 0) + 1

                    if (!extractor.advance()) break
                }
            } finally {
                ByteBufferPool.release(buffer)
            }

            val totalSamples = samples.values.sum()
            val emptyTracks = selectedTracks.filter { (samples[it.index] ?: 0) <= 0 }
            if (totalSamples <= 0 || emptyTracks.isNotEmpty()) {
                val detail = if (emptyTracks.isEmpty()) {
                    "no ha copiado muestras"
                } else {
                    "no ha copiado muestras de ${emptyTracks.joinToString { it.mime }}"
                }
                Log.w(TAG, "El remux de ${source.displayName} $detail")
                runCatching { outputMuxer.stop() }
                runCatching { outputMuxer.release() }
                muxer = null
                muxerStarted = false
                runCatching { target.delete() }
                return null
            }
            for (track in selectedTracks) {
                Log.d(
                    TAG,
                    "${source.displayName}: ${samples[track.index] ?: 0} muestras de ${track.mime}",
                )
            }

            if (muxerStarted) {
                muxer.stop()
                muxerStarted = false
            }
            muxer.release()
            muxer = null

            if (!target.isFile || target.length() <= 0L) {
                Log.w(TAG, "El remux de ${source.displayName} no ha producido ningun archivo")
                runCatching { target.delete() }
                return null
            }
            Log.i(
                TAG,
                "remux correcto: ${source.displayName} (${source.currentLength()} bytes) -> " +
                    "${target.name} (${target.length()} bytes)",
            )
            return target
        } catch (error: Throwable) {
            Log.w(TAG, "Fallo el remux de ${source.displayName}: ${error.message}")
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { target.delete() }
            return null
        } finally {
            runCatching { extractor?.release() }
            runCatching { prepared?.close() }
        }
    }

    /** Sustituye un archivo local por el reparado. */
    fun replace(original: File, fixed: File): Boolean =
        replace(MediaSource.file(original), fixed)

    /**
     * Sustituye el contenido de [source] por el archivo reparado [fixed].
     *
     * [expectedLength] y [guard] cierran la carrera con una reanudacion: el
     * guard se vuelve a ejecutar antes de tocar el original. En un documento
     * SAF se guarda primero una copia de seguridad. Si la escritura o la
     * comprobacion posterior fallan, el original se restaura y se verifica.
     */
    internal fun replace(
        source: MediaSource,
        fixed: File,
        expectedLength: Long = source.currentLength(),
        guard: () -> Boolean = { true },
    ): Boolean {
        // Se comprueba primero que el reparado es valido: si el remux ha
        // salido mal, no se pisa el original.
        when (val verdict = VideoHealth.check(fixed)) {
            is VideoHealth.Verdict.Healthy -> Unit
            else -> {
                Log.w(TAG, "El archivo reparado no es valido; se descarta")
                runCatching { fixed.delete() }
                return false
            }
        }
        if (!guard()) {
            Log.w(TAG, "El origen cambio antes de sustituirlo; no se modifica")
            runCatching { fixed.delete() }
            return false
        }

        source.file?.let { return replaceFile(it, fixed, expectedLength, guard) }
        return replaceUri(source, fixed, expectedLength, guard)
    }

    /**
     * Sustituye un archivo normal conservando una copia de seguridad.
     *
     * El original no se aparta con un rename: se copia a un backup unico y el
     * archivo reparado se instala mediante un rename atomico sobre el
     * original. Asi no existe un intervalo en el que el video desaparezca.
     */
    private fun replaceFile(
        original: File,
        fixed: File,
        expectedLength: Long,
        guard: () -> Boolean,
    ): Boolean {
        val parent = original.parentFile ?: return false
        var backup: File? = null
        var installed = false
        return try {
            val lengthBefore = original.length()
            val modifiedBefore = original.lastModified()
            if (expectedLength > 0L && lengthBefore != expectedLength) {
                Log.w(TAG, "${original.name} cambio antes de crear la copia de seguridad")
                runCatching { fixed.delete() }
                return false
            }
            if (!guard()) {
                Log.w(TAG, "${original.name}: la descarga cambio antes del respaldo")
                runCatching { fixed.delete() }
                return false
            }
            val free = parent.usableSpace
            if (free > 0L && free < lengthBefore) {
                Log.w(TAG, "${original.name}: no hay espacio para la copia de seguridad")
                runCatching { fixed.delete() }
                return false
            }

            backup = File.createTempFile(".timefix-backup-", ".bak", parent)
            original.inputStream().use { input ->
                backup.outputStream().use { output -> input.copyTo(output) }
            }
            if (original.length() != lengthBefore ||
                original.lastModified() != modifiedBefore ||
                backup.length() != lengthBefore
            ) {
                Log.w(TAG, "${original.name} cambio durante la copia de seguridad")
                runCatching { backup.delete() }
                runCatching { fixed.delete() }
                return false
            }
            if (!guard()) {
                Log.w(TAG, "${original.name}: la descarga cambio durante el respaldo")
                runCatching { backup.delete() }
                runCatching { fixed.delete() }
                return false
            }

            // El temporal se creo en el mismo directorio. `rename` sustituye
            // el destino de forma atomica en Android/Linux.
            if (!guard()) {
                Log.w(TAG, "${original.name}: la descarga cambio justo antes de instalar")
                runCatching { backup.delete() }
                runCatching { fixed.delete() }
                return false
            }
            installed = fixed.renameTo(original)
            if (!installed) {
                Log.w(TAG, "No se pudo instalar el archivo reparado")
                runCatching { backup.delete() }
                runCatching { fixed.delete() }
                return false
            }

            when (val verdict = VideoHealth.check(MediaSource.file(original))) {
                is VideoHealth.Verdict.Healthy -> {
                    if (guard()) {
                        runCatching { backup.delete() }
                        runCatching { fixed.delete() }
                        true
                    } else {
                        Log.w(TAG, "${original.name}: la descarga se reanudo; se restaura")
                        val restored = restoreFile(original, backup)
                        if (restored) {
                            runCatching { backup.delete() }
                        } else {
                            Log.e(TAG, "Se conserva el backup en ${backup.absolutePath}")
                        }
                        runCatching { fixed.delete() }
                        false
                    }
                }

                else -> {
                    Log.w(TAG, "El archivo local reparado no es valido; se restaura")
                    val restored = restoreFile(original, backup)
                    if (restored) {
                        runCatching { backup.delete() }
                    } else {
                        Log.e(TAG, "Se conserva el backup en ${backup.absolutePath}")
                    }
                    runCatching { fixed.delete() }
                    false
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "No se pudo sustituir ${original.name}: ${error.message}")
            if (installed && backup != null) {
                val restored = restoreFile(original, backup)
                if (restored) {
                    runCatching { backup.delete() }
                } else {
                    Log.e(TAG, "Se conserva el backup en ${backup.absolutePath}")
                }
            } else {
                backup?.let { runCatching { it.delete() } }
            }
            runCatching { fixed.delete() }
            false
        }
    }

    /** Restaura un archivo local desde el backup y verifica su contenido. */
    private fun restoreFile(original: File, backup: File): Boolean {
        val parent = original.parentFile ?: return false
        val restored = runCatching {
            val temporary = File.createTempFile(".timefix-restore-", ".tmp", parent)
            try {
                backup.inputStream().use { input ->
                    temporary.outputStream().use { output -> input.copyTo(output) }
                }
                if (!temporary.renameTo(original)) {
                    backup.copyTo(original, overwrite = true)
                    temporary.delete()
                }
                sameContent(original, backup)
            } catch (error: Throwable) {
                temporary.delete()
                throw error
            }
        }.onFailure {
            Log.w(TAG, "No se pudo restaurar ${original.name}: ${it.message}")
        }.getOrDefault(false)
        return restored
    }

    /** Compara dos archivos byte a byte. */
    private fun sameContent(first: File, second: File): Boolean {
        if (first.length() != second.length()) return false
        return runCatching {
            first.inputStream().use { left ->
                second.inputStream().use { right ->
                    sameStreams(left, right)
                }
            }
        }.getOrDefault(false)
    }

    /** Compara el contenido de dos streams. */
    private fun sameStreams(
        left: java.io.InputStream,
        right: java.io.InputStream,
    ): Boolean {
        val leftBuffer = ByteArray(64 * 1024)
        val rightBuffer = ByteArray(leftBuffer.size)
        while (true) {
            val leftRead = left.read(leftBuffer)
            val rightRead = right.read(rightBuffer)
            if (leftRead != rightRead) return false
            if (leftRead < 0) return true
            if (!java.util.Arrays.equals(
                    leftBuffer,
                    0,
                    leftRead,
                    rightBuffer,
                    0,
                    leftRead,
                )
            ) {
                return false
            }
        }
    }

    /**
     * Sustituye un documento SAF y restaura el original si algo falla.
     *
     * El backup se conserva hasta que la escritura y la comprobacion
     * posterior hayan terminado. Si no se puede restaurar, el backup **no**
     * se borra: es la unica copia recuperable del original.
     */
    private fun replaceUri(
        source: MediaSource,
        fixed: File,
        expectedLength: Long,
        guard: () -> Boolean,
    ): Boolean {
        val context = source.context ?: return false
        val uri = source.uri ?: return false
        var backup: File? = null
        var writeAttempted = false
        return try {
            val originalLength = if (expectedLength > 0L) {
                expectedLength
            } else {
                source.currentLength()
            }
            if (!guard()) {
                Log.w(TAG, "${source.displayName}: la descarga cambio antes del respaldo")
                runCatching { fixed.delete() }
                return false
            }
            val free = context.filesDir.usableSpace
            if (free > 0L && free < originalLength) {
                Log.w(TAG, "${source.displayName}: no hay espacio para la copia de seguridad")
                runCatching { fixed.delete() }
                return false
            }
            val backupDirectory = File(workingDirectory(context), "backups")
            backupDirectory.mkdirs()
            backup = File.createTempFile("timefix-backup-", ".bin", backupDirectory)
            source.copyTo(backup)
            if (backup.length() != originalLength ||
                source.currentLength() != originalLength
            ) {
                Log.w(TAG, "${source.displayName} cambio durante la copia de seguridad")
                runCatching { backup.delete() }
                runCatching { fixed.delete() }
                return false
            }
            if (!guard()) {
                Log.w(TAG, "${source.displayName}: la descarga cambio durante el respaldo")
                runCatching { backup.delete() }
                runCatching { fixed.delete() }
                return false
            }

            if (!guard()) {
                Log.w(TAG, "${source.displayName}: la descarga cambio justo antes de escribir")
                runCatching { backup.delete() }
                runCatching { fixed.delete() }
                return false
            }
            writeAttempted = true
            val written = writeUri(context, uri, fixed)
            if (!written) {
                Log.w(TAG, "No se pudo escribir el archivo reparado en SAF")
                val restored = restoreUri(context, uri, backup)
                if (restored) {
                    runCatching { backup.delete() }
                } else {
                    Log.e(TAG, "Se conserva el backup en ${backup.absolutePath}")
                }
                runCatching { fixed.delete() }
                false
            } else {
                when (val verdict = VideoHealth.check(source)) {
                    is VideoHealth.Verdict.Healthy -> {
                        if (guard()) {
                            runCatching { backup.delete() }
                            runCatching { fixed.delete() }
                            true
                        } else {
                            Log.w(TAG, "${source.displayName}: la descarga se reanudo; se restaura")
                            val restored = restoreUri(context, uri, backup)
                            if (restored) {
                                runCatching { backup.delete() }
                            } else {
                                Log.e(TAG, "Se conserva el backup en ${backup.absolutePath}")
                            }
                            runCatching { fixed.delete() }
                            false
                        }
                    }

                    else -> {
                        Log.w(TAG, "El archivo SAF reparado no es valido; se restaura")
                        val restored = restoreUri(context, uri, backup)
                        if (restored) {
                            runCatching { backup.delete() }
                        } else {
                            Log.e(TAG, "Se conserva el backup en ${backup.absolutePath}")
                        }
                        runCatching { fixed.delete() }
                        false
                    }
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "No se pudo sustituir ${source.displayName}: ${error.message}")
            if (writeAttempted && backup != null) {
                val restored = restoreUri(context, uri, backup)
                if (restored) {
                    runCatching { backup.delete() }
                } else {
                    Log.e(TAG, "Se conserva el backup en ${backup.absolutePath}")
                }
            } else {
                backup?.let { runCatching { it.delete() } }
            }
            runCatching { fixed.delete() }
            false
        }
    }

    /** Escribe [fixed] en el documento SAF, truncando el contenido anterior. */
    private fun writeUri(context: android.content.Context, uri: Uri, fixed: File): Boolean {
        val output = openTruncatedOutput(context, uri) ?: return false
        val copied = output.use { stream ->
            val count = fixed.inputStream().use { input -> input.copyTo(stream) }
            stream.flush()
            count
        }
        if (copied != fixed.length()) {
            Log.w(TAG, "La escritura SAF termino antes de copiar todo el archivo")
            return false
        }
        return true
    }

    /** Restaura una copia de seguridad en el documento SAF y la verifica. */
    private fun restoreUri(
        context: android.content.Context,
        uri: Uri,
        backup: File,
    ): Boolean {
        val written = runCatching {
            val output = openTruncatedOutput(context, uri) ?: return@runCatching false
            output.use { stream ->
                backup.inputStream().use { input -> input.copyTo(stream) }
                stream.flush()
            }
            true
        }.onFailure {
            Log.w(TAG, "No se pudo restaurar el archivo SAF: ${it.message}")
        }.getOrDefault(false)
        if (!written) return false

        val verified = runCatching {
            val input = context.contentResolver.openInputStream(uri)
                ?: return@runCatching false
            input.use { stream ->
                backup.inputStream().use { original -> sameStreams(stream, original) }
            }
        }.onFailure {
            Log.w(TAG, "No se pudo verificar la restauracion SAF: ${it.message}")
        }.getOrDefault(false)
        if (!verified) {
            Log.w(TAG, "El archivo SAF restaurado no coincide con el backup")
        }
        return verified
    }

    /** Abre el documento para escritura, truncando el archivo anterior. */
    private fun openTruncatedOutput(
        context: android.content.Context,
        uri: Uri,
    ): OutputStream? {
        val resolver = context.contentResolver
        for (mode in listOf("rwt", "wt")) {
            val stream = runCatching { resolver.openOutputStream(uri, mode) }.getOrNull()
            if (stream != null) return stream
        }
        return null
    }

    /** Tamano inicial segun el limite de entrada declarado por las pistas. */
    private fun initialBufferSize(tracks: List<Track>): Int {
        val maximumInput = tracks.mapNotNull { track ->
            if (track.format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                runCatching {
                    track.format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                }.getOrNull()
            } else {
                null
            }
        }.maxOrNull() ?: 0
        return maxOf(BUFFER_SIZE, maximumInput.coerceIn(0, MAX_BUFFER_SIZE))
    }

    /**
     * Crea un temporal de salida nuevo y unico.
     *
     * No se usa un nombre previsible como `fixed_episodio.mp4`: podria
     * BORRAR una descarga real que ya tuviera ese nombre. `createTempFile`
     * reserva un nombre que no pertenece a ningun otro archivo.
     */
    private fun targetFor(source: MediaSource): File {
        val directory = source.file?.parentFile ?: workingDirectory(source.context)
        directory.mkdirs()
        return File.createTempFile(".timefix-", ".mp4", directory)
    }

    /** Carpeta de trabajo persistente de la app para SAF/MediaStore. */
    private fun workingDirectory(context: android.content.Context?): File {
        val base = context?.getExternalFilesDir(null)
            ?: context?.filesDir
            ?: File(".")
        return File(base, "timefix")
    }

    /** Una pista del archivo original. */
    private data class Track(
        val index: Int,
        val format: MediaFormat,
        val mime: String,
    )
}
