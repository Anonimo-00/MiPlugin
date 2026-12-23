package com.anonimo00.autogestor

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.utils.DataStore.getKeys
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope

/**
 * Acceso a las descargas y a la cola de CloudStream.
 *
 * Usa las APIs publicas del propio gestor de descargas (`VideoDownloadManager`
 * y `DownloadQueueManager`), asi que lo que este plugin borra o encola es
 * exactamente lo que la app muestra en su pestana de descargas: sin copias
 * ni estados paralelos.
 *
 * La cola deduplica por id de episodio ("do not add the same episode
 * twice"), asi que encolar dos veces lo mismo es inofensivo.
 */
object DownloadBridge {

    private const val TAG = "AutoGestor"

    /** Carpeta de CloudStream con la info de cada descarga terminada. */
    private const val KEY_DOWNLOAD_INFO = "download_info"

    private val scope: CoroutineScope by lazy { MainScope() }

    /** Ids de las descargas que existen (terminadas o en curso). */
    fun idsDescargados(context: Context): Set<Int> = runCatching {
        context.getKeys(KEY_DOWNLOAD_INFO)
            .mapNotNull { it.substringAfterLast('/').toIntOrNull() }
            .toSet()
    }.getOrElse {
        Log.w(TAG, "No se pudieron listar las descargas: ${it.message}")
        emptySet()
    }

    /** Ids con descarga activa, pausada o pendiente (no tocar). */
    fun idsEnCurso(): Set<Int> {
        val activos = runCatching { VideoDownloadManager.currentDownloads.value }
            .getOrDefault(emptySet())
        val estados = runCatching { VideoDownloadManager.downloadStatus.keys }
            .getOrDefault(emptySet())
        val enCola = runCatching {
            DownloadQueueManager.queue.value.map { it.id }.toSet()
        }.getOrDefault(emptySet())
        return activos + estados + enCola
    }

    /**
     * Borra las descargas indicadas con el propio metodo de la app (borra
     * archivo + subtitulos + entrada de preferencias). Es local: funciona
     * sin internet.
     */
    fun borrar(context: Context, ids: Set<Int>) {
        if (ids.isEmpty()) return
        Log.i(TAG, "Borrando descargas vistas: $ids")
        runCatching {
            VideoDownloadManager.deleteFilesAndUpdateSettings(context, ids, scope)
        }.onFailure {
            Log.w(TAG, "No se pudieron borrar las descargas: ${it.message}")
        }
    }

    /** Encola una descarga nueva (la app resuelve los enlaces al bajarla). */
    fun encolar(item: DownloadObjects.DownloadQueueItem) {
        runCatching {
            DownloadQueueManager.addToQueue(item.toWrapper())
        }.onFailure {
            Log.w(TAG, "No se pudo encolar la descarga: ${it.message}")
        }
    }
}
