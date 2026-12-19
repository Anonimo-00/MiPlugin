package com.anonimo00.dlnacaster.media

import android.content.Context
import android.net.Uri
import android.util.Log
import com.lagradost.cloudstream3.utils.DataStore
import com.lagradost.cloudstream3.utils.DataStore.getKeys
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import org.json.JSONObject

/**
 * Lista de las descargas de CloudStream.
 *
 * **No pide ningun permiso.** Se apoya en los datos que la propia aplicacion
 * guarda de cada descarga (la carpeta de preferencias `rebuild_preference`) y
 * en `VideoDownloadManager`, que es el que sabe resolver la ruta real de cada
 * archivo ( SAF o MediaStore). De esa forma la lista esta siempre sincronizada
 * con lo que CloudStream tiene descargado, sin tocar el almacenamiento.
 */
object DownloadLibrary {

    private const val TAG = "DlnaCaster"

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

    /** Una descarga lista para enviar al televisor. */
    data class Item(
        val id: Int,
        val name: String,
        val media: LocalMedia,
        val subtitles: LocalMedia?,
        val relativePath: String?,
        val basePath: String?,
    ) {
        val size: Long get() = media.knownLength
    }

    /** Lista las descargas (de la mas reciente a la mas antigua). */
    fun list(context: Context): List<Item> {
        val items = mutableListOf<Item>()
        val keys = runCatching { context.getKeys(KEY_DOWNLOAD_INFO) }
            .getOrNull()
            .orEmpty()
        Log.d(TAG, "Descargas registradas en CloudStream: ${keys.size}")
        val activeIds = runCatching {
            VideoDownloadManager.currentDownloads.value
        }.getOrDefault(emptySet())
        for (key in keys) {
            val id = key.substringAfterLast('/').toIntOrNull() ?: continue
            // Una descarga activa puede tener un tamaño estable durante unos
            // segundos. No se ofrece al televisor hasta que CloudStream la da
            // por terminada.
            if (id in activeIds) continue
            val status = runCatching {
                VideoDownloadManager.downloadStatus[id]?.name
            }.getOrNull()
            if (status in INCOMPLETE_STATUSES) continue
            val info = runCatching { VideoDownloadManager.getDownloadFileInfo(context, id) }
                .getOrNull() ?: continue
            val uri = info.path ?: continue
            val metadata = metadataOf(context, id)
            val name = metadata?.displayName?.takeIf { it.isNotBlank() }
                ?: LocalMedia.displayName(context, uri)
                ?: "Video $id"
            val media = LocalMedia(uri, name, info.fileLength)
            items += Item(
                id = id,
                name = name,
                media = media,
                subtitles = subtitlesFor(
                    context = context,
                    relativePath = metadata?.relativePath,
                    basePath = metadata?.basePath,
                    videoName = name,
                ),
                relativePath = metadata?.relativePath,
                basePath = metadata?.basePath,
            )
        }
        return items.sortedByDescending { it.id }
    }

    /**
     * Busca el subtitulo que acompaña a un video.
     *
     * Usa las mismas carpetas que CloudStream (la carpeta relativa de la
     * descarga dentro del arbol SAF) asi que no hace falta ningun permiso.
     */
    fun subtitlesFor(
        context: Context,
        relativePath: String?,
        basePath: String?,
        videoName: String,
    ): LocalMedia? {
        if (relativePath.isNullOrBlank()) return null
        val files = folderFiles(context, relativePath, basePath)
        if (files.isEmpty()) return null
        val subtitle = files.firstOrNull { (name, _) ->
            isSubtitle(name) && matches(videoName, name)
        } ?: files.firstOrNull { (name, _) ->
            isSubtitle(name) && matches(videoName, name, loose = true)
        } ?: return null
        val uri = subtitle.second
        val name = subtitle.first
        return LocalMedia(uri, name)
    }

    /** true si el nombre parece el de un subtitulo. */
    private fun isSubtitle(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in SUBTITLE_EXTENSIONS

    private val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa", "sub")

    /**
     * true si el nombre del subtitulo corresponde al del video.
     *
     * CloudStream llama al subtitulo como el video, o como el video seguido de
     * un numero ("Episodio 1.srt" para "Episodio 1 - Serie.mp4").
     */
    private fun matches(videoName: String, subtitleName: String, loose: Boolean = false): Boolean {
        val video = normalize(videoName)
        val subtitle = normalize(subtitleName)
        if (video.isEmpty() || subtitle.isEmpty()) return false
        if (subtitle == video) return true
        if (!subtitle.startsWith(video)) return false
        val rest = subtitle.removePrefix(video).trim()
        if (rest.isEmpty()) return true
        if (rest.all { it.isDigit() }) return true
        return loose
    }

    /** Normaliza un nombre para comparar (minusculas, sin signos ni espacios raros). */
    private fun normalize(name: String): String {
        val base = name.substringBeforeLast('.', name)
        return base.map { if (it.isLetterOrDigit()) it.lowercaseChar() else ' ' }
            .joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /** Datos que CloudStream guarda de una descarga. */
    private data class Metadata(
        val displayName: String?,
        val relativePath: String?,
        val basePath: String?,
    )

    /** Lee los datos de una descarga de las preferencias de CloudStream. */
    private fun metadataOf(context: Context, id: Int): Metadata? {
        val json = runCatching {
            val prefs = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            prefs.getString(DataStore.getFolderName(KEY_DOWNLOAD_INFO, id.toString()), null)
        }.getOrNull() ?: return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        return Metadata(
            displayName = obj.optString("displayName").takeIf { it.isNotBlank() },
            relativePath = obj.optString("relativePath").takeIf { it.isNotBlank() },
            basePath = obj.optString("basePath").takeIf { it.isNotBlank() },
        )
    }

    /**
     * Lista los archivos de la carpeta de una descarga.
     *
     * `DownloadFileManagement.getFolder` es interno de CloudStream, asi que se
     * llama por reflexion (si en el futuro desaparece, simplemente no habra
     * subtitulos, pero el video se seguira mandando).
     */
    private fun folderFiles(
        context: Context,
        relativePath: String,
        basePath: String?,
    ): List<Pair<String, Uri>> {
        val manager = runCatching {
            Class.forName("com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement")
        }.getOrNull() ?: return emptyList()
        val instance = runCatching { manager.getField("INSTANCE").get(null) }.getOrNull()
            ?: return emptyList()
        val method = sequenceOf("getFolder\$app", "getFolder")
            .mapNotNull { name ->
                runCatching {
                    manager.getDeclaredMethod(name, Context::class.java, String::class.java, String::class.java)
                }.getOrNull()
            }
            .firstOrNull() ?: return emptyList()
        method.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return runCatching {
            method.invoke(instance, context, relativePath, basePath)
                as? List<Pair<String, Uri>> ?: emptyList()
        }.onFailure {
            Log.w(TAG, "No se pudo listar la carpeta de la descarga: ${it.message}")
        }.getOrDefault(emptyList())
    }
}
