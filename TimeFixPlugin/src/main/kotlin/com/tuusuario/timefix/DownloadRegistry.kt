package com.tuusuario.timefix

import android.content.Context
import android.net.Uri
import com.lagradost.cloudstream3.utils.DataStore.getKeys
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.DownloadType

/**
 * Descarga registrada por CloudStream.
 *
 * El URI es la fuente de verdad: puede ser un archivo normal, un elemento de
 * MediaStore o un documento del arbol SAF que el usuario ha elegido.
 */
internal data class DownloadTarget(
    val id: Int,
    val uri: Uri,
    val fileLength: Long,
    val expectedLength: Long,
    val displayName: String,
    val active: Boolean,
    /**
     * Estado real de la descarga segun CloudStream.
     *
     * Solo [DownloadState.COMPLETE] autoriza una sustitucion. Una descarga
     * pausada, pendiente o activa puede tener un tamaño estable durante unos
     * segundos y parecer terminada.
     */
    val state: DownloadState,
)

/** Estado seguro de una descarga registrada. */
internal enum class DownloadState {
    /** Se ha terminado y no queda trabajo de reanudacion. */
    COMPLETE,

    /** Se esta descargando, pausada o esperando en la cola. */
    IN_PROGRESS,

    /** Ha fallado, se ha cancelado o conserva un paquete de reanudacion. */
    INCOMPLETE,
}

/**
 * Acceso al registro real de descargas de CloudStream.
 *
 * No se recorren carpetas a ciegas ni se conversion los `content://` en una
 * ruta del sistema de archivos. Se leen las claves que CloudStream guarda y
 * se pide a [VideoDownloadManager] la URI real de cada descarga.
 */
internal object DownloadRegistry {

    /** Prefijo de la informacion de cada archivo descargado. */
    private const val DOWNLOAD_INFO = "download_info"

    /** Cache de capitulos descargados; cubre algunas entradas antiguas. */
    private const val DOWNLOAD_EPISODE_CACHE = "download_episode_cache"

    /** Lista las descargas que CloudStream conoce actualmente. */
    fun list(context: Context): List<DownloadTarget> {
        val ids = linkedSetOf<Int>()
        ids += extractIds(context.getKeys(DOWNLOAD_INFO))
        ids += extractIds(context.getKeys(DOWNLOAD_EPISODE_CACHE))

        val activeIds = runCatching {
            VideoDownloadManager.currentDownloads.value
        }.getOrDefault(emptySet())
        val result = mutableListOf<DownloadTarget>()
        for (id in ids) {
            val info = runCatching {
                VideoDownloadManager.getDownloadFileInfo(context, id)
            }.getOrNull() ?: continue
            val uri = info.path
            val fileLength = info.fileLength
            if (fileLength <= 0L) continue

            val status = runCatching {
                VideoDownloadManager.downloadStatus[id]
            }.getOrNull()
            val resumable = runCatching {
                VideoDownloadManager.getDownloadResumePackage(context, id) != null
            }.getOrDefault(true)
            val queued = runCatching {
                VideoDownloadManager.getDownloadQueuePackage(context, id) != null
            }.getOrDefault(true)
            val expectedLength = info.totalBytes.coerceAtLeast(0L)

            result += DownloadTarget(
                id = id,
                uri = uri,
                fileLength = fileLength,
                expectedLength = expectedLength,
                displayName = displayName(uri),
                active = id in activeIds,
                state = classify(
                    statusName = status?.name,
                    active = id in activeIds,
                    fileLength = fileLength,
                    expectedLength = expectedLength,
                    resumable = resumable,
                    queued = queued,
                ),
            )
        }
        return result
    }

    /**
     * Clasifica el estado sin depender de clases internas de CloudStream.
     *
     * La fuente mas fuerte es el estado que CloudStream publica. Si no hay
     * estado (por ejemplo, tras reiniciar la aplicacion), se usan las señales
     * secundarias: una descarga reanudable o en cola nunca se considera
     * completa y un archivo claramente menor que el total tampoco.
     */
    internal fun classify(
        statusName: String?,
        active: Boolean,
        fileLength: Long,
        expectedLength: Long,
        resumable: Boolean,
        queued: Boolean,
    ): DownloadState = when {
        active -> DownloadState.IN_PROGRESS
        statusName == DownloadType.IsDownloading.name ||
            statusName == DownloadType.IsPaused.name ||
            statusName == DownloadType.IsPending.name -> DownloadState.IN_PROGRESS

        statusName == DownloadType.IsFailed.name ||
            statusName == DownloadType.IsStopped.name -> DownloadState.INCOMPLETE

        statusName == DownloadType.IsDone.name -> DownloadState.COMPLETE
        resumable || queued -> DownloadState.INCOMPLETE
        expectedLength > 0L && fileLength < expectedLength -> DownloadState.INCOMPLETE
        else -> DownloadState.COMPLETE
    }

    /** Extrae los ids numericos de las claves con formato `prefijo/.../id`. */
    internal fun extractIds(keys: List<String>): Set<Int> {
        val output = linkedSetOf<Int>()
        for (key in keys) {
            val id = key.substringAfterLast('/').toIntOrNull() ?: continue
            if (id > 0) output += id
        }
        return output
    }

    /** Nombre visible de un documento SAF o de MediaStore. */
    private fun displayName(uri: Uri): String {
        val segment = uri.lastPathSegment ?: return "Video"
        return runCatching { Uri.decode(segment) }.getOrDefault(segment)
            .ifBlank { "Video" }
    }
}
