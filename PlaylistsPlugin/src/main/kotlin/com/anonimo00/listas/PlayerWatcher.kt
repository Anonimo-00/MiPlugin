package com.anonimo00.listas

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import com.lagradost.cloudstream3.ui.result.ResultEpisode

/**
 * Lectura del reproductor de CloudStream por reflexion: que episodio suena
 * ahora y en que posicion va.
 *
 * Es la misma tecnica ya probada en los plugins DLNA y AutoGestor (Player
 * Bridge / PlayerReader): el reproductor es un fragment
 * (`AbstractPlayerFragment`) con un `androidx.media3.ui.PlayerView`, y la
 * metadata del episodio (`currentMeta`) sale del propio fragment. Todo se
 * lee con `runCatching`: si una version futura de CloudStream cambia la
 * forma interna, esto devuelve null y el monitor simplemente no hace nada
 * (sin crash).
 */
object PlayerWatcher {

    /** Lo que se sabe del reproductor en este instante. */
    data class State(
        /** Metadata del episodio que suena (ResultEpisode de la app). */
        val episode: ResultEpisode,
        val positionMs: Long,
        val durationMs: Long,
        /** true si la reproduccion esta (casi) en el final. */
        val atEnd: Boolean,
    )

    /** Margen para considerar terminado un reproduccion. */
    private const val END_THRESHOLD_MS = 30_000L

    /** Lectura completa; null si no hay reproductor activo utilizable. */
    fun read(activity: Activity): State? {
        val root = activity.window?.decorView
            ?.findViewById<ViewGroup>(android.R.id.content) ?: return null
        val fragment = findPlayerFragment(root) ?: return null
        val meta = currentMeta(fragment) as? ResultEpisode ?: return null
        val position = readLong(root, "getCurrentPosition")
        val duration = readLong(root, "getDuration")
        return State(
            episode = meta,
            positionMs = position,
            durationMs = duration,
            atEnd = duration > 0 && position >= duration - END_THRESHOLD_MS,
        )
    }

    // ------------------------------------------------------------------
    // Estado del ExoPlayer (posicion/duracion)
    // ------------------------------------------------------------------

    private fun readLong(root: ViewGroup, method: String): Long =
        runCatching {
            val exo = exoPlayerOf(root) ?: return 0L
            exo.javaClass.methods.firstOrNull {
                it.name == method && it.parameterCount == 0
            }?.invoke(exo) as? Long ?: 0L
        }.getOrDefault(0L)

    /** El ExoPlayer en pantalla (el que reproduce de verdad). */
    private fun exoPlayerOf(root: ViewGroup): Any? = runCatching {
        val playerView = findPlayerView(root) ?: return null
        playerView.javaClass.methods.firstOrNull {
            it.name == "getPlayer" && it.parameterCount == 0
        }?.invoke(playerView)
    }.getOrNull()

    /** Busca el PlayerView de media3 en el arbol de vistas. */
    private fun findPlayerView(root: View): View? {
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

    // ------------------------------------------------------------------
    // Identidad del episodio (fragment del reproductor)
    // ------------------------------------------------------------------

    /**
     * Metadata del episodio actual: del ViewModel del reproductor no sale
     * directamente, se lee del fragment (`getCurrentMeta()` o el campo
     * `currentMeta`), como en AutoGestor.
     */
    private fun currentMeta(fragment: Any): Any? =
        noArgMethod(fragment, "getCurrentMeta")
            ?: readFieldAnywhere(fragment, "currentMeta")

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

    /** El fragment del reproductor que esta en pantalla. */
    private fun findPlayerFragment(root: ViewGroup): Any? {
        val activity = root.context as? Activity ?: return null
        val manager = runCatching {
            activity.javaClass.methods.firstOrNull {
                it.name == "getSupportFragmentManager" && it.parameterCount == 0
            }?.invoke(activity)
        }.getOrNull() ?: return null
        val fragments = collectFragments(manager).filter { isPlayerFragment(it) }
        for (fragment in fragments) {
            if (currentMeta(fragment) != null) return fragment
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
    private fun collectFragments(manager: Any): List<Any> {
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
            }.getOrNull() ?: continue
            result.addAll(collectFragments(child))
        }
        return result
    }
}
