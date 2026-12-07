package com.anonimo00.dlnacaster.media

import android.content.Context
import android.os.Environment
import java.io.File

/**
 * Busqueda de los videos ya descargados en el movil.
 *
 * CloudStream guarda las descargas en el directorio externo de la aplicacion
 * (y a veces en la carpeta publica de peliculas), asi que se miran los dos
 * sitios y se listan los archivos de video.
 */
object VideoFiles {

    /** Video descargado con su ruta. */
    data class Video(val file: File, val subtitles: File?) {
        val name: String get() = file.name
    }

    /** Extensiones que se consideran video. */
    private val VIDEO_EXTENSIONS = setOf(
        "mp4", "m4v", "mkv", "ts", "avi", "webm", "mov", "flv", "mpg", "mpeg", "wmv",
    )

    /** Subtitulos que se pueden enviar al televisor. */
    private val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa", "sub")

    /** Carpetas donde puede estar lo descargado. */
    private fun folders(context: Context): List<File> {
        val out = mutableListOf<File>()
        runCatching {
            context.getExternalFilesDir(null)?.let { out += it }
            context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)?.let { out += it }
            context.filesDir?.let { out += it }
        }
        runCatching {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
                ?.let { out += it }
        }
        runCatching {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                ?.let { out += it }
        }
        return out.map { it }.distinctBy { it.absolutePath }
    }

    /** Lista los videos descargados (del mas reciente al mas antiguo). */
    fun list(context: Context): List<Video> {
        val files = mutableListOf<File>()
        for (folder in folders(context)) {
            if (!folder.exists()) continue
            runCatching {
                folder.walkTopDown()
                    .maxDepth(3)
                    .filter { it.isFile }
                    .forEach { file ->
                        val extension = file.extension.lowercase()
                        if (extension in VIDEO_EXTENSIONS && file.length() > 0) files += file
                    }
            }
        }
        return files
            .distinctBy { it.absolutePath }
            .sortedByDescending { it.lastModified() }
            .map { file ->
                Video(file, subtitleFor(file))
            }
    }

    /** Subtitulo con el mismo nombre (o el que empieza por el mismo nombre). */
    private fun subtitleFor(video: File): File? {
        val base = video.nameWithoutExtension
        val folder = video.parentFile ?: return null
        val candidates = runCatching {
            folder.listFiles()?.filter { file ->
                file.isFile && file.extension.lowercase() in SUBTITLE_EXTENSIONS &&
                    file.nameWithoutExtension.equals(base, ignoreCase = true)
            }
        }.getOrNull().orEmpty()
        return candidates.firstOrNull()
    }
}
