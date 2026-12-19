package com.tuusuario.timefix

import android.content.Context
import android.os.FileObserver
import android.net.Uri
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Vigilante de las descargas de CloudStream.
 *
 * La fuente principal es el registro real de CloudStream: cada pocos segundos
 * se consultan sus URIs, se descartan las descargas que aun estan activas y se
 * revisan las que llevan un rato sin cambiar de tamano. Esto funciona tanto
 * con archivos normales como con documentos SAF.
 *
 * Como respaldo se vigilan las carpetas antiguas de `Downloads/CloudStream`.
 * El `FileObserver` solo cubre el sistema de archivos; el polling del registro
 * es el que permite trabajar con un arbol SAF elegido por el usuario.
 */
class DownloadWatcher(private val context: Context) {

    private companion object {
        private const val TAG = "TimeFix"

        /** Extensiones que se comprueban en el respaldo por carpeta. */
        val EXTENSIONS = setOf("mp4", "ts", "m2ts", "mkv", "webm")

        /** Tiempo que un archivo tiene que estar quieto para darla por terminada. */
        const val QUIET_MS = 6_000L

        /** Cada cuanto se revisa el estado cuando hay trabajo. */
        const val CHECK_INTERVAL_MS = 5_000L

        /** Intervalo de reposo cuando no hay descargas ni pendientes. */
        const val IDLE_CHECK_INTERVAL_MS = 30_000L

        /** Cuanto se espera antes de dar por terminado un archivo nuevo. */
        const val MIN_AGE_MS = 8_000L

        /** Intentos maximos de remux para el mismo URI y longitud. */
        const val MAX_FIX_ATTEMPTS = 2

        /** Espera tras un error transitorio al leer el registro. */
        const val ERROR_BACKOFF_MS = 15_000L
    }

    /** Archivos que se han visto y estan esperando a que terminen. */
    private val pending = ConcurrentHashMap<String, PendingMedia>()

    /** Firma del contenido que ya se ha comprobado o reparado. */
    private val handled = ConcurrentHashMap<String, String>()

    /** Intentos fallidos de remux, por URI y longitud. */
    private val failures = ConcurrentHashMap<String, Failure>()

    /** Un archivo que todavia se esta escribiendo. */
    private data class PendingMedia(
        val source: MediaSource,
        /** Id de descarga de CloudStream, si el archivo aparece en el registro. */
        var targetId: Int? = null,
        /** URI original del registro (tambien para archivos `file://`). */
        var targetUri: Uri? = null,
        /** Longitud esperada segun CloudStream (puede ser aproximada). */
        var expectedLength: Long = 0L,
        /** true si CloudStream sigue escribiendo este archivo. */
        var active: Boolean = false,
        /** Estado real de la descarga; solo COMPLETE permite sustituir. */
        var state: DownloadState = DownloadState.INCOMPLETE,
        var lastSize: Long,
        var lastChangeAt: Long,
        var unknownAttempts: Int = 0,
    )

    /** Numero de intentos fallidos para una firma concreta. */
    private data class Failure(val signature: String, val attempts: Int)

    /** El observador del sistema de archivos (null si no se pudo crear). */
    private var observer: FileObserver? = null

    /** Carpeta vigilada actualmente por [observer]. */
    private var observedFolder: File? = null

    /**
     * Arranca el vigilante.
     *
     * Se queda en el bucle hasta que se cancele la corrutina.
     */
    suspend fun start() {
        DownloadFolder.attach(context)
        try {
            var folder = DownloadFolder.resolve()
            if (folder != null) {
                Log.i(TAG, "Carpeta de descargas localizada: ${folder.absolutePath}")
                startObserver(folder)
            } else {
                Log.i(TAG, "No hay carpeta local; se vigilara el registro de CloudStream")
            }

            // Bucle de comprobacion: consulta el registro y revisa los archivos
            // que llevan un rato sin cambiar. Un error puntual no debe matar
            // el vigilante para siempre.
            while (currentCoroutineContext().isActive) {
                try {
                    val targets = DownloadRegistry.list(context)
                    refreshRegistered(targets)

                    // Se re-resuelve la carpeta en cada ciclo: el usuario puede
                    // cambiar el directorio de descargas desde la configuracion.
                    folder = DownloadFolder.resolve() ?: folder
                    if (folder != null) {
                        if (observedFolder?.absolutePath != folder.absolutePath) {
                            startObserver(folder)
                        }
                        addFolderFallback(folder)
                    }
                    checkPending(targets)
                    // Sin descargas ni trabajo pendiente se reduce mucho la
                    // frecuencia; una nueva descarga se detectara igual, solo
                    // que puede tardar hasta 30 s en aparecer.
                    val interval = if (targets.isEmpty() && pending.isEmpty()) {
                        IDLE_CHECK_INTERVAL_MS
                    } else {
                        CHECK_INTERVAL_MS
                    }
                    delay(interval)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    Log.w(TAG, "Error transitorio del vigilante: ${error.message}")
                    delay(ERROR_BACKOFF_MS)
                }
            }
        } finally {
            stopWatching()
        }
    }

    /** Detiene el observador local. */
    fun stopWatching() {
        observer?.stopWatching()
        observer = null
        observedFolder = null
    }

    /** Crea el [FileObserver] que avisa de los cambios en la carpeta. */
    private fun startObserver(folder: File) {
        if (observedFolder?.absolutePath == folder.absolutePath && observer != null) return
        observer?.stopWatching()
        observer = null
        observedFolder = folder
        runCatching {
            val mask = FileObserver.CREATE or FileObserver.MODIFY or FileObserver.MOVED_TO
            val obs = object : FileObserver(folder.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == null) return
                    val file = File(folder, path)
                    if (file.isDirectory) return
                    if (file.extension.lowercase() !in EXTENSIONS) return
                    rememberFile(file)
                }
            }
            obs.startWatching()
            observer = obs
            Log.d(TAG, "FileObserver activo en ${folder.absolutePath}")
        }.onFailure {
            Log.w(TAG, "No se pudo crear el FileObserver: ${it.message}")
        }
    }

    /** Anota un archivo del respaldo por carpeta como pendiente. */
    private fun rememberFile(file: File) {
        val now = System.currentTimeMillis()
        val source = MediaSource.file(file)
        val existing = pending[source.key]
        if (existing == null) {
            pending[source.key] = PendingMedia(
                source = source,
                lastSize = file.length(),
                lastChangeAt = now,
            )
        } else {
            synchronized(existing) {
                val size = file.length()
                if (size != existing.lastSize) {
                    existing.lastSize = size
                    existing.lastChangeAt = now
                    existing.unknownAttempts = 0
                }
            }
        }
    }

    /** Actualiza el estado de las descargas registradas en CloudStream. */
    private fun refreshRegistered(targets: List<DownloadTarget>) {
        val now = System.currentTimeMillis()
        for (target in targets) {
            val source = MediaSource.uri(
                context = context,
                uri = target.uri,
                displayName = target.displayName,
                length = target.fileLength,
            )
            val existing = pending[source.key]
            if (existing == null) {
                pending[source.key] = PendingMedia(
                    source = source,
                    targetId = target.id,
                    targetUri = target.uri,
                    expectedLength = target.expectedLength,
                    active = target.active,
                    state = target.state,
                    lastSize = target.fileLength,
                    lastChangeAt = now,
                )
                continue
            }

            synchronized(existing) {
                val wasActive = existing.active
                existing.targetId = target.id
                existing.targetUri = target.uri
                existing.expectedLength = target.expectedLength
                existing.active = target.active
                existing.state = target.state
                if (target.fileLength != existing.lastSize) {
                    existing.lastSize = target.fileLength
                    existing.lastChangeAt = now
                    existing.unknownAttempts = 0
                } else if (wasActive && !target.active) {
                    // Se da un pequeño margen tras terminar la descarga para
                    // que el proveedor termine de cerrar el documento.
                    existing.lastChangeAt = now
                }
            }
        }
    }

    /** Añade los archivos de la carpeta local como respaldo del registro. */
    private fun addFolderFallback(folder: File) {
        for (file in listMediaFiles(folder, depth = 0)) {
            rememberFile(file)
        }
    }

    /** Lista recursivamente los videos de una carpeta de CloudStream. */
    private fun listMediaFiles(folder: File, depth: Int): List<File> {
        if (depth > 4) return emptyList()
        val result = mutableListOf<File>()
        folder.listFiles()?.forEach { file ->
            when {
                file.isDirectory -> result += listMediaFiles(file, depth + 1)
                file.isFile && file.extension.lowercase() in EXTENSIONS -> result += file
            }
        }
        return result
    }

    /** Revisa los archivos pendientes y arregla los que esten rotos. */
    private suspend fun checkPending(targets: List<DownloadTarget>) {
        val now = System.currentTimeMillis()
        val targetsById = targets.associateBy { it.id }

        for ((key, item) in pending.entries) {
            val size = item.source.currentLength()
            if (size <= 0L) {
                pending.remove(key, item)
                continue
            }

            var changed = false
            var quiet = 0L
            var active = false
            var state = DownloadState.INCOMPLETE
            synchronized(item) {
                if (size != item.lastSize) {
                    item.lastSize = size
                    item.lastChangeAt = now
                    item.unknownAttempts = 0
                    changed = true
                } else {
                    active = item.active
                    state = item.state
                    quiet = now - item.lastChangeAt
                }
            }
            if (changed) continue
            if (active || state != DownloadState.COMPLETE || quiet < QUIET_MS) continue

            item.source.file?.let { localFile ->
                if (now - localFile.lastModified() < MIN_AGE_MS) continue
            }

            // Un archivo encontrado solo por carpeta no tiene un estado de
            // descarga fiable. Se conserva un tiempo por si CloudStream lo
            // registra, pero nunca se sustituye de forma destructiva.
            if (item.targetId == null) {
                synchronized(item) { item.unknownAttempts++ }
                if (item.unknownAttempts >= MAX_FIX_ATTEMPTS) {
                    pending.remove(key, item)
                }
                continue
            }

            val signature = size.toString()
            if (handled[key] == signature) {
                pending.remove(key, item)
                continue
            }
            val previousFailure = failures[key]
            if (previousFailure?.signature == signature &&
                previousFailure.attempts >= MAX_FIX_ATTEMPTS
            ) {
                Log.w(TAG, "${item.source.displayName}: no se reintenta mas el remux")
                pending.remove(key, item)
                continue
            }

            // Si CloudStream ha cambiado el archivo mientras se esperaba, se
            // vuelve a observar en la siguiente iteracion.
            val targetId = item.targetId
            if (targetId != null) {
                val current = targetsById[targetId]
                if (current == null || current.active ||
                    current.state != DownloadState.COMPLETE ||
                    current.uri != item.targetUri
                ) {
                    continue
                }
            }

            val container = runCatching { item.source.inspectContainer() }.getOrNull()
            if (container?.kind == ContainerSniffer.Kind.FRAGMENTED_MPEG_4 &&
                !container.hasMovieBox
            ) {
                Log.w(
                    TAG,
                    "${item.source.displayName}: fMP4 sin inicializacion; se deja como esta",
                )
                pending.remove(key, item)
                continue
            }

            // Un MPEG-TS se normaliza siempre a MP4. Asi tambien se elimina
            // el prefijo PNG que algunos extractores anteponen al video.
            val isTransportStream = container?.kind == ContainerSniffer.Kind.MPEG_TS ||
                container?.kind == ContainerSniffer.Kind.PNG_MPEG_TS
            val verdict = if (isTransportStream) {
                VideoHealth.Verdict.Unknown("MPEG-TS: se normaliza a MP4")
            } else {
                VideoHealth.check(item.source)
            }

            when (verdict) {
                is VideoHealth.Verdict.Healthy -> {
                    handled[key] = signature
                    pending.remove(key, item)
                    Log.d(TAG, "${item.source.displayName} esta sano, no se toca")
                }

                is VideoHealth.Verdict.Broken -> {
                    Log.w(TAG, "${item.source.displayName} esta roto (${verdict.reason}): se arregla")
                    if (fix(item.source, targetId, item.targetUri, size)) {
                        handled[key] = signature
                        pending.remove(key, item)
                    }
                }

                is VideoHealth.Verdict.Unknown -> {
                    if (isTransportStream) {
                        if (fix(item.source, targetId, item.targetUri, size)) {
                            handled[key] = signature
                            pending.remove(key, item)
                        }
                    } else {
                        synchronized(item) { item.unknownAttempts++ }
                        if (item.unknownAttempts >= MAX_FIX_ATTEMPTS) {
                            Log.d(TAG, "${item.source.displayName}: ${verdict.reason}")
                            pending.remove(key, item)
                        }
                    }
                }
            }
        }
    }

    /**
     * Remuxea el archivo roto y lo sustituye por el reparado.
     *
     * La longitud y la URI se vuelven a comprobar antes y despues del remux:
     * si CloudStream ha seguido escribiendo, se aborta sin tocar el original.
     */
    private suspend fun fix(
        source: MediaSource,
        targetId: Int?,
        targetUri: Uri?,
        originalSize: Long,
    ): Boolean {
        if (!stillUnchanged(targetId, targetUri, source, originalSize)) return false

        val fixed = Remuxer.remux(source)
        if (fixed == null) {
            recordFailure(source.key, originalSize)
            showResult(source, false)
            return false
        }

        if (!stillUnchanged(targetId, targetUri, source, originalSize)) {
            runCatching { fixed.delete() }
            return false
        }
        // El guard se vuelve a ejecutar dentro de la sustitucion, antes de
        // escribir el destino. Asi una descarga reanudada entre el remux y la
        // escritura no puede ser pisada.
        val ok = Remuxer.replace(
            source = source,
            fixed = fixed,
            expectedLength = originalSize,
            guard = { stillUnchanged(targetId, targetUri, source, originalSize) },
        )
        if (ok) {
            failures.remove(source.key)
            showResult(source, true)
        } else {
            recordFailure(source.key, originalSize)
            showResult(source, false)
        }
        return ok
    }

    /** Comprueba que la descarga no haya cambiado durante el procesamiento. */
    private fun stillUnchanged(
        targetId: Int?,
        targetUri: Uri?,
        source: MediaSource,
        size: Long,
    ): Boolean {
        if (targetId == null) {
            return false
        }
        val target = runCatching {
            DownloadRegistry.list(context).firstOrNull { it.id == targetId }
        }.getOrNull() ?: return false
        // `fileLength` puede ser una copia antigua del proveedor. La longitud
        // real se consulta otra vez desde el documento; el registro solo se
        // usa para confirmar identidad y estado.
        return !target.active &&
            target.state == DownloadState.COMPLETE &&
            target.uri == targetUri &&
            source.currentLength() == size
    }

    /** Registra un fallo de remux sin reintentar indefinidamente. */
    private fun recordFailure(key: String, size: Long) {
        val signature = size.toString()
        val previous = failures[key]
        failures[key] = Failure(
            signature = signature,
            attempts = if (previous?.signature == signature) previous.attempts + 1 else 1,
        )
    }

    /** Muestra el resultado al usuario. */
    private suspend fun showResult(source: MediaSource, ok: Boolean) {
        withContext(Dispatchers.Main) {
            runCatching {
                Toast.makeText(
                    context,
                    if (ok) {
                        "TimeFix: ${source.displayName} arreglado (sin recodificar)"
                    } else {
                        "TimeFix: no se ha podido arreglar ${source.displayName}"
                    },
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
}
