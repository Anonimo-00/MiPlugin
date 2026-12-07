package com.anonimo00.dlnacaster.player

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.io.File

/**
 * Puente con el reproductor de CloudStream.
 *
 * El player de CS3 es un fragment XML que usa un `androidx.media3.ui.PlayerView`
 * con el layout `PlayerCustomLayoutBinding`. El objeto `CS3IPlayer` tiene el
 * campo `currentLink` con el enlace online que se esta reproduciendo (con sus
 * cabeceras y su referer).
 *
 * Si lo que se reproduce es un **archivo local** (una descarga), el
 * `currentLink` no sirve: el TV no puede abrir un `file://` ni un
 * `content://`. En ese caso se saca la ruta real del archivo (del propio
 * player) y se sirve por HTTP desde el movil (ver `LocalHttpServer`).
 *
 * Todo esto se lee por reflexion para no depender de clases internas que
 * puedan cambiar de una version a otra.
 */
object PlayerBridge {

    /** Lo que se esta reproduciendo ahora mismo. */
    data class Current(
        /** Enlace (remoto o local). */
        val url: String,
        /** Nombre del enlace. */
        val name: String,
        val referer: String?,
        val headers: Map<String, String>,
        /** Archivo local si lo que se reproduce esta en el movil. */
        val localFile: File? = null,
    ) {
        /** true si el contenido es remoto y el TV puede abrirlo directamente. */
        val isRemote: Boolean get() = localFile == null && url.startsWith("http")
    }

    /** Devuelve lo que se esta reproduciendo (null si no se puede saber). */
    fun currentLink(activity: Activity): Current? {
        val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
            ?: return null
        val player = findPlayer(root) ?: return null

        // 1) Enlace online (campo currentLink del CS3IPlayer).
        readCurrentLink(player)?.let { link ->
            val url = link.url?.takeIf { it.isNotBlank() } ?: return@let
            val local = localFileOf(activity, url)
            return Current(
                url = url,
                name = link.name?.takeIf { it.isNotBlank() } ?: "Video",
                referer = link.referer,
                headers = link.headers.orEmpty(),
                localFile = local,
            )
        }

        // 2) URI real que esta reproduciendo el ExoPlayer (sirve para los
        //    archivos locales).
        val uri = readCurrentUri(player) ?: return null
        val local = localFileOf(activity, uri)
        val name = local?.nameWithoutExtension ?: uri.substringAfterLast('/')
        return Current(
            url = uri,
            name = name.ifBlank { "Video" },
            referer = null,
            headers = emptyMap(),
            localFile = local,
        )
    }

    /** Pausa la reproduccion local (para no oirla a la vez que en la TV). */
    fun pauseLocal(activity: Activity) {
        val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
            ?: return
        val player = findPlayer(root) ?: return
        runCatching {
            val method = player.javaClass.methods.firstOrNull {
                it.name == "pause" && it.parameterCount == 0
            } ?: return
            method.invoke(player)
        }
    }

    /** Instancia del player (CS3IPlayer) que esta reproduciendo. */
    private fun findPlayer(root: ViewGroup): Any? {
        // 1) El PlayerView de media3 tiene el player asignado.
        val playerView = findPlayerView(root)
        if (playerView != null) {
            val player = runCatching {
                val method = playerView.javaClass.methods.firstOrNull {
                    it.name == "getPlayer" && it.parameterCount == 0
                } ?: return@runCatching null
                method.invoke(playerView)
            }.getOrNull()
            if (player != null) return player
        }
        // 2) Respaldo: un campo del fragment que sea el CS3IPlayer.
        val fragment = findPlayerFragment(root)
        if (fragment != null) {
            var clazz: Class<*>? = fragment.javaClass
            while (clazz != null) {
                val field = clazz.declaredFields.firstOrNull {
                    it.type.name.endsWith("CS3IPlayer")
                }
                if (field != null) {
                    field.isAccessible = true
                    val value = runCatching { field.get(fragment) }.getOrNull()
                    if (value != null) return value
                }
                clazz = clazz.superclass
            }
        }
        return null
    }

    /** Busca el PlayerView de media3 en el arbol de vistas. */
    private fun findPlayerView(root: ViewGroup): View? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        var fallback: View? = null
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            val name = view.javaClass.name
            if (name == "androidx.media3.ui.PlayerView") return view
            if (name.endsWith("PlayerView") && fallback == null) fallback = view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return fallback
    }

    /** Fragment del reproductor (si esta en pantalla). */
    private fun findPlayerFragment(root: ViewGroup): Any? {
        val activity = root.context as? Activity ?: return null
        val manager = runCatching {
            val method = activity.javaClass.methods.firstOrNull {
                it.name == "getSupportFragmentManager" && it.parameterCount == 0
            } ?: return null
            method.invoke(activity)
        }.getOrNull() ?: return null
        return collectFragments(manager).firstOrNull { fragment ->
            val name = fragment.javaClass.name
            name.contains("ui.player") && !name.contains("downloaded")
        }
    }

    /** Todos los fragments (incluidos los de los NavHostFragment). */
    private fun collectFragments(manager: Any?): List<Any> {
        if (manager == null) return emptyList()
        val direct = runCatching {
            val method = manager.javaClass.methods.firstOrNull {
                it.name == "getFragments" && it.parameterCount == 0
            } ?: return emptyList()
            method.invoke(manager) as? List<*>
        }.getOrNull().orEmpty()
        val result = mutableListOf<Any>()
        for (fragment in direct) {
            if (fragment == null) continue
            result += fragment
            val child = runCatching {
                val method = fragment.javaClass.methods.firstOrNull {
                    it.name == "getChildFragmentManager" && it.parameterCount == 0
                } ?: return@runCatching null
                method.invoke(fragment)
            }.getOrNull()
            result.addAll(collectFragments(child))
        }
        return result
    }

    /** Campo privado `currentLink` del CS3IPlayer. */
    private fun readCurrentLink(player: Any): ExtractorLink? {
        var clazz: Class<*>? = player.javaClass
        while (clazz != null) {
            val field = clazz.declaredFields.firstOrNull { it.name == "currentLink" }
            if (field != null) {
                field.isAccessible = true
                return runCatching { field.get(player) as? ExtractorLink }.getOrNull()
            }
            clazz = clazz.superclass
        }
        return null
    }

    /** URI que esta reproduciendo el ExoPlayer ahora mismo. */
    private fun readCurrentUri(player: Any): String? {
        var clazz: Class<*>? = player.javaClass
        var exoPlayer: Any? = null
        while (clazz != null && exoPlayer == null) {
            val field = clazz.declaredFields.firstOrNull { it.name == "exoPlayer" }
            if (field != null) {
                field.isAccessible = true
                exoPlayer = runCatching { field.get(player) }.getOrNull()
            }
            clazz = clazz.superclass
        }
        val exo = exoPlayer ?: return null
        val mediaItem = runCatching {
            val method = exo.javaClass.methods.firstOrNull {
                it.name == "getCurrentMediaItem" && it.parameterCount == 0
            } ?: return@runCatching null
            method.invoke(exo)
        }.getOrNull() ?: return null
        val configuration = runCatching {
            val method = mediaItem.javaClass.methods.firstOrNull {
                it.name == "getLocalConfiguration" && it.parameterCount == 0
            } ?: return@runCatching null
            method.invoke(mediaItem)
        }.getOrNull() ?: return null
        return runCatching {
            val method = configuration.javaClass.methods.firstOrNull {
                it.name == "getUri" && it.parameterCount == 0
            } ?: return@runCatching null
            method.invoke(configuration)?.toString()
        }.getOrNull()
    }

    /**
     * Si la URI apunta a un archivo del movil, devuelve ese archivo.
     *
     *  - `file://...` -> la ruta directa.
     *  - `content://...` -> se copia a la cache para poder servirlo.
     */
    private fun localFileOf(context: Context, uri: String): File? {
        val parsed = runCatching { Uri.parse(uri) }.getOrNull() ?: return null
        return when (parsed.scheme?.lowercase()) {
            "file" -> parsed.path?.let { File(it) }?.takeIf { it.exists() }
            "content" -> copyContent(context, parsed)
            else -> null
        }
    }

    /** Copia un contenido `content://` a la cache del plugin. */
    private fun copyContent(context: Context, uri: Uri): File? = runCatching {
        val name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "video${System.currentTimeMillis()}"
        val target = File(context.cacheDir, "dlna_$name")
        if (!target.exists() || target.length() == 0L) {
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            } ?: return null
        }
        target
    }.getOrNull()
}
