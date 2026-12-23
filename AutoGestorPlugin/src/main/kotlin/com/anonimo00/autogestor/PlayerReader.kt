package com.anonimo00.autogestor

import android.app.Activity
import android.util.Log
import android.view.View
import android.view.ViewGroup
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.player.ExtractorUri

/**
 * Lectura del reproductor de CloudStream por reflexion.
 *
 * Es la misma tecnica ya probada del plugin DLNA (PlayerBridge): el
 * reproductor es un fragment (`GeneratorPlayer`) con un
 * `androidx.media3.ui.PlayerView`, y los objetos de metadata del episodio
 * (`currentMeta`/`nextMeta`) salen del propio fragment. Todo se lee con
 * `runCatching`: si una version futura de CloudStream cambia la forma
 * interna, esto devuelve null y el gestor simplemente no hace nada (sin
 * crash).
 *
 * Objetos distintos (no confundir):
 *  - el **ExoPlayer** de `PlayerView.getPlayer()`: reproduce; da la
 *    posicion/duracion reales;
 *  - el **CS3IPlayer** (`AbstractPlayerFragment.getPlayer()`): guarda el
 *    enlace o la descarga actual (`currentDownloadedFile.id` = id de la
 *    descarga si lo que suena es un archivo local).
 */
object PlayerReader {

    private const val TAG = "AutoGestor"

    /** Esquemas que apuntan a un archivo del propio movil. */
    private val LOCAL_SCHEMES = setOf("file", "content")

    /** Lo que se sabe del reproductor en este instante. */
    data class State(
        val playing: Boolean,
        val positionMs: Long,
        val durationMs: Long,
        /** true si la reproduccion esta (casi) en el final. */
        val atEnd: Boolean,
        /** Id de episodio que usa CloudStream (mismo esquema que descargas). */
        val episodeId: Int?,
        /** Metadata del episodio actual (ResultEpisode de la app), si hay. */
        val episode: ResultEpisode?,
        /** Id de la descarga sonando, si lo que suena es un archivo local. */
        val downloadId: Int?,
    )

    /** Lectura completa del estado; null si no hay reproductor activo. */
    fun read(activity: Activity): State? {
        val root = activity.window?.decorView
            ?.findViewById<ViewGroup>(android.R.id.content) ?: return null
        val fragment = findPlayerFragment(root) ?: return null

        val playing = readPlaying(root)
        val position = readPosition(root)
        val duration = readDuration(root)

        val refs = episodeRefs(fragment)
        val meta = refs?.currentMeta as? ResultEpisode
        val episodeId = meta?.id ?: refs?.id

        val downloadId = findCs3Player(fragment)?.let { readDownloadedFileId(it) }
        // Si lo que suena es un enlace de internet no hay descarga.
        val localPlaying = runCatching {
            val uri = currentMediaUri(root)?.scheme?.lowercase()
            uri in LOCAL_SCHEMES
        }.getOrDefault(false)

        return State(
            playing = playing,
            positionMs = position,
            durationMs = duration,
            atEnd = duration > 0 && position >= duration - 1_500,
            episodeId = episodeId,
            episode = meta,
            downloadId = if (localPlaying || downloadId != null) downloadId else null,
        )
    }

    // ------------------------------------------------------------------
    // Estado del ExoPlayer (posicion/duracion/play)
    // ------------------------------------------------------------------

    private fun readPlaying(root: ViewGroup): Boolean =
        runCatching {
            val exo = exoPlayerOf(root) ?: return false
            exo.javaClass.methods.firstOrNull {
                it.name == "getPlayWhenReady" && it.parameterCount == 0
            }?.invoke(exo) as? Boolean ?: false
        }.getOrDefault(false)

    private fun readPosition(root: ViewGroup): Long =
        runCatching {
            val exo = exoPlayerOf(root) ?: return 0L
            exo.javaClass.methods.firstOrNull {
                it.name == "getCurrentPosition" && it.parameterCount == 0
            }?.invoke(exo) as? Long ?: 0L
        }.getOrDefault(0L)

    private fun readDuration(root: ViewGroup): Long =
        runCatching {
            val exo = exoPlayerOf(root) ?: return 0L
            exo.javaClass.methods.firstOrNull {
                it.name == "getDuration" && it.parameterCount == 0
            }?.invoke(exo) as? Long ?: 0L
        }.getOrDefault(0L)

    /** Uri que reproduce el ExoPlayer ahora mismo. */
    private fun currentMediaUri(root: ViewGroup): android.net.Uri? = runCatching {
        val exo = exoPlayerOf(root) ?: return null
        val item = exo.javaClass.methods.firstOrNull {
            it.name == "getCurrentMediaItem" && it.parameterCount == 0
        }?.invoke(exo) ?: return null
        val config = item.javaClass.methods.firstOrNull {
            it.name == "getLocalConfiguration" && it.parameterCount == 0
        }?.invoke(item) ?: return null
        val value = config.javaClass.methods.firstOrNull {
            it.name == "getUri" && it.parameterCount == 0
        }?.invoke(config) ?: return null
        android.net.Uri.parse(value.toString())
    }.getOrNull()

    // ------------------------------------------------------------------
    // Identidad del episodio (fragment del reproductor)
    // ------------------------------------------------------------------

    private data class EpisodeRefs(
        val id: Int?,
        val currentMeta: Any?,
    )

    /**
     * Id del episodio y su metadata, leidos del ViewModel del reproductor
     * (`state.generatorState.id`) y del fragment (`currentMeta`).
     */
    private fun episodeRefs(fragment: Any): EpisodeRefs? = runCatching {
        val viewModel = noArgMethod(fragment, "getViewModel")
        val state = viewModel?.let { noArgMethod(it, "getState") }
        val generatorState = state?.let { noArgMethod(it, "getGeneratorState") }
        val id = generatorState?.let { noArgMethod(it, "getId") } as? Int
        val current = noArgMethod(fragment, "getCurrentMeta")
            ?: readFieldAnywhere(fragment, "currentMeta")
        EpisodeRefs(id, current)
    }.getOrNull()

    // ------------------------------------------------------------------
    // Reflejos genericos (misma patron que el plugin DLNA)
    // ------------------------------------------------------------------

    private fun noArgMethod(target: Any, name: String): Any? = runCatching {
        target.javaClass.methods.firstOrNull {
            it.name == name && it.parameterCount == 0
        }?.invoke(target)
    }.getOrNull()

    private fun readFieldAnywhere(target: Any, name: String): Any? {
        var clazz: Class<*>? = target.javaClass
        while (clazz != null) {
            val field = clazz.declaredFields.firstOrNull { it.name == name }
            if (field != null) {
                field.isAccessible = true
                return runCatching { field.get(target) }.getOrNull()
            }
            clazz = clazz.superclass
        }
        return null
    }

    /** El CS3IPlayer del fragment (el IPlayer de AbstractPlayerFragment). */
    private fun findCs3Player(fragment: Any): Any? {
        val methods = fragment.javaClass.methods.filter {
            it.name == "getPlayer" && it.parameterCount == 0
        }
        val method = methods.firstOrNull {
            it.declaringClass.name.endsWith("AbstractPlayerFragment")
        } ?: methods.firstOrNull() ?: return null
        return runCatching { method.invoke(fragment) }.getOrNull()
    }

    /** Id de la descarga local que suena (currentDownloadedFile.id). */
    private fun readDownloadedFileId(player: Any): Int? {
        var clazz: Class<*>? = player.javaClass
        while (clazz != null) {
            val field = clazz.declaredFields.firstOrNull {
                it.name == "currentDownloadedFile"
            }
            if (field != null) {
                field.isAccessible = true
                return runCatching { (field.get(player) as? ExtractorUri)?.id }.getOrNull()
            }
            clazz = clazz.superclass
        }
        return null
    }

    /** El fragment del reproductor que esta en pantalla (con player vivo). */
    private fun findPlayerFragment(root: ViewGroup): Any? {
        val activity = root.context as? Activity ?: return null
        val manager = runCatching {
            activity.javaClass.methods.firstOrNull {
                it.name == "getSupportFragmentManager" && it.parameterCount == 0
            }?.invoke(activity)
        }.getOrNull() ?: return null
        val fragments = collectFragments(manager).filter { isPlayerFragment(it) }
        for (fragment in fragments) {
            if (findCs3Player(fragment) != null) return fragment
        }
        return fragments.firstOrNull()
    }

    private fun isPlayerFragment(fragment: Any): Boolean {
        var clazz: Class<*>? = fragment.javaClass
        while (clazz != null) {
            if (clazz.name.endsWith("AbstractPlayerFragment")) return true
            clazz = clazz.superclass
        }
        return false
    }

    /** Todos los fragments (incluidos los de los NavHostFragment). */
    private fun collectFragments(manager: Any?): List<Any> {
        if (manager == null) return emptyList()
        val direct = runCatching {
            manager.javaClass.methods.firstOrNull {
                it.name == "getFragments" && it.parameterCount == 0
            }?.invoke(manager) as? List<*>
        }.getOrNull().orEmpty()
        val result = mutableListOf<Any>()
        for (fragment in direct) {
            if (fragment == null) continue
            result += fragment
            val child = runCatching {
                fragment.javaClass.methods.firstOrNull {
                    it.name == "getChildFragmentManager" && it.parameterCount == 0
                }?.invoke(fragment)
            }.getOrNull()
            result.addAll(collectFragments(child))
        }
        return result
    }

    /** El ExoPlayer en pantalla (el que reproduce de verdad). */
    private fun exoPlayerOf(root: ViewGroup): Any? {
        val playerView = findPlayerView(root) ?: return null
        return runCatching {
            playerView.javaClass.methods.firstOrNull {
                it.name == "getPlayer" && it.parameterCount == 0
            }?.invoke(playerView)
        }.getOrNull()
    }

    /** Busca el PlayerView de media3 en el arbol de vistas. */
    private fun findPlayerView(root: ViewGroup): View? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        var fallback: View? = null
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            if (view.javaClass.name == "androidx.media3.ui.PlayerView") return view
            if (view.javaClass.name.endsWith("PlayerView") && fallback == null) fallback = view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return fallback
    }

    /** Log de diagnostico una sola vez por tipo de fallo. */
    internal fun warnOnce(key: String, message: String) {
        if (warned.add(key)) Log.w(TAG, message)
    }

    private val warned = mutableSetOf<String>()
}
