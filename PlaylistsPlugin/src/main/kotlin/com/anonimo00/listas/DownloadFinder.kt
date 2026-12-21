package com.anonimo00.listas

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.utils.DataStore
import com.lagradost.cloudstream3.utils.DataStore.getKeys
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import org.json.JSONObject

/**
 * Las descargas terminadas de CloudStream, para poder preferirlas al
 * reproducir una lista.
 *
 * Se apoya en los mismos datos que usa CloudStream (la carpeta de
 * preferencias `rebuild_preference` y `VideoDownloadManager`), asi que no
 * pide ningun permiso de almacenamiento y la lista esta siempre sincronizada
 * con lo que la app tiene descargado. Las descargas activas o incompletas se
 * ignoran: solo interesa lo que se puede reproducir ya.
 */
object DownloadFinder {

    private const val TAG = "MisListas"

    /** Carpeta de CloudStream donde se guarda la info de cada descarga. */
    private const val KEY_DOWNLOAD_INFO = "download_info"

    /** Prefijo de las preferencias internas de CloudStream. */
    private const val PREFERENCES_NAME = "rebuild_preference"

    /** Estados en los que el archivo todavia no es una descarga terminada. */
    private val INCOMPLETE_STATUSES = setOf(
        "IsDownloading",
        "IsPaused",
        "IsPending",
        "IsFailed",
        "IsStopped",
    )

    /** Una descarga terminada y reproducible. */
    data class Download(
        val id: Int,
        val name: String,
        val uri: String,
    )

    /** Lista las descargas terminadas (de la mas reciente a la mas antigua). */
    fun list(context: Context): List<Download> = runCatching {
        val keys = context.getKeys(KEY_DOWNLOAD_INFO).orEmpty()
        val activeIds = runCatching {
            VideoDownloadManager.currentDownloads.value
        }.getOrDefault(emptySet())
        keys.mapNotNull { key ->
            val id = key.substringAfterLast('/').toIntOrNull() ?: return@mapNotNull null
            if (id in activeIds) return@mapNotNull null
            val status = runCatching {
                VideoDownloadManager.downloadStatus[id]?.name
            }.getOrNull()
            if (status in INCOMPLETE_STATUSES) return@mapNotNull null
            val info = runCatching { VideoDownloadManager.getDownloadFileInfo(context, id) }
                .getOrNull() ?: return@mapNotNull null
            // info.path es un Uri: se guarda como texto plano.
            val uri = info.path.toString().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = displayName(context, id) ?: nameOfUri(uri) ?: "Video $id"
            Download(id = id, name = name, uri = uri)
        }
    }.getOrElse {
        Log.w(TAG, "No se pudieron leer las descargas: ${it.message}")
        emptyList()
    }

    /** Nombre con el que CloudStream guardo la descarga (si lo dejo anotado). */
    private fun displayName(context: Context, id: Int): String? = runCatching {
        val prefs = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(
            DataStore.getFolderName(KEY_DOWNLOAD_INFO, id.toString()),
            null,
        ) ?: return null
        JSONObject(json).optString("displayName").takeIf { it.isNotBlank() }
    }.getOrNull()

    /** Ultimo tramo de la uri, como nombre legible del archivo. */
    private fun nameOfUri(uri: String): String? = runCatching {
        uri.substringAfterLast('/').takeIf { it.isNotBlank() }
    }.getOrNull()
}