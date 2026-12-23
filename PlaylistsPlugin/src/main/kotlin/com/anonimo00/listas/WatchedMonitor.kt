package com.anonimo00.listas

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.lang.ref.WeakReference

/**
 * Vigila la reproduccion y marca como vistos los items de las listas cuando
 * terminan.
 *
 * Cuando el episodio que suena es un item de una lista (su url de datos es
 * `listas.invalid/item/...`), el monitor observa al reproductor (misma
 * tecnica que [PlayerWatcher] y que el vigilante de AutoGestor):
 *
 *  - la reproduccion llega al final (a <=30 s del cierre) o el usuario pasa
 *    al siguiente episodio -> el item se da por terminado;
 *  - se marca como visto en la lista ([PlaylistStore.markWatched] y el
 *    estado sintético de la app) y se sincroniza con el contenido original
 *    ([WatchedSync]);
 *  - cada item se anota una sola vez por sesion de reproduccion (un latch
 *    evita reescribir el store en cada sondeo).
 *
 * El ciclo de vida es el mismo patron que [AddToPlaylistHook]: callbacks de
 * activity + un sondeo ligero; si no hay reproductor utilizable, no se hace
 * nada.
 */
class WatchedMonitor(
    private val context: Context,
    private val store: PlaylistStore,
) {

    private companion object {
        const val TAG = "MisListas"

        /** Cada cuanto se sondea el reproductor. */
        const val POLL_MS = 5_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var application: Application? = null
    private var callbacks: Application.ActivityLifecycleCallbacks? = null
    private var watched: WeakReference<Activity>? = null
    private var polling = false

    /** Item de lista que se esta reproduciendo (clave "lista/item"). */
    private var lastKey: String? = null

    /** true si el item actual ya se anoto como terminado en este sondeo. */
    private var finishedLatched = false

    /** Arranca la vigilancia de las activities. */
    fun start() {
        stop()
        val app = context as? Application ?: return
        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit

            override fun onActivityResumed(activity: Activity) {
                watched = WeakReference(activity)
                startPolling()
            }

            override fun onActivityPaused(activity: Activity) {
                if (watched?.get() === activity) {
                    watched = null
                }
                val current = currentActivity()
                if (current == null || current === activity) {
                    stopPolling()
                }
            }

            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        application = app
        callbacks = lifecycle
        app.registerActivityLifecycleCallbacks(lifecycle)
        startPolling()
    }

    /** Deja de vigilar (las operaciones pendientes terminan solas). */
    fun stop() {
        stopPolling()
        val app = application
        val lifecycle = callbacks
        if (app != null && lifecycle != null) {
            runCatching { app.unregisterActivityLifecycleCallbacks(lifecycle) }
        }
        application = null
        callbacks = null
        watched = null
        lastKey = null
        finishedLatched = false
    }

    private fun startPolling() {
        if (polling) return
        if (currentActivity() == null) return
        polling = true
        handler.post(pollRunnable)
    }

    private fun stopPolling() {
        polling = false
        handler.removeCallbacks(pollRunnable)
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            val activity = currentActivity()
            if (activity == null) {
                stopPolling()
                return
            }
            try {
                poll(activity)
            } catch (e: Exception) {
                Log.w(TAG, "Error en el sondeo de vistos: ${e.message}")
            }
            handler.postDelayed(this, POLL_MS)
        }
    }

    private fun poll(activity: Activity) {
        val state = PlayerWatcher.read(activity)
        val ref = state?.episode?.data?.let(PlaylistUrls::itemRef)
        if (state == null || ref == null) {
            // No hay reproductor o lo que suena no es un item de lista.
            lastKey = null
            finishedLatched = false
            return
        }
        val key = "${ref.playlistId}/${ref.itemId}"
        if (key != lastKey) {
            // Cambio de item: el anterior se da por terminado (el usuario lo
            // dejo o paso al siguiente), igual que hace el vigilante de
            // AutoGestor.
            lastKey?.let { markFinishedById(it) }
            lastKey = key
            finishedLatched = false
        }
        if (!finishedLatched && state.atEnd) {
            finishedLatched = true
            markFinishedById(key)
        }
    }

    /** Anota como visto el item "listaId/itemId" si existe y no esta visto. */
    private fun markFinishedById(key: String) {
        val (playlistId, itemId) = key.split('/', limit = 2)
            .takeIf { it.size == 2 }
            ?: return
        val playlist = store.get(playlistId) ?: return
        val index = playlist.items.indexOfFirst { it.id == itemId }
        if (index < 0) return
        val item = playlist.items[index]
        if (item.watchedAt != null) return

        store.markWatched(playlistId, itemId)
        // El episodio sintético de la lista (para que la propia app lo
        // ensena como visto) y el contenido original (la serie/pelicula de
        // donde salio el item).
        WatchedSync.setPlaylistEpisodeWatched(playlistId, index, true)
        WatchedSync.setOriginalWatched(item, true)
        Log.i(TAG, "Visto anotado: ${item.title}")
    }

    /**
     * Activity en uso: la observada por los callbacks o, si no hay, la
     * singleton de CloudStream por reflejo (mismo fallback que el resto de
     * plugins del repo).
     */
    private fun currentActivity(): Activity? {
        val observed = watched?.get()
        if (observed != null && !observed.isFinishing && !observed.isDestroyed) {
            return observed
        }
        val common = runCatching {
            val clazz = Class.forName("com.lagradost.cloudstream3.CommonActivity")
            val instance = clazz.getField("INSTANCE").get(null)
            clazz.getMethod("getActivity").invoke(instance) as? Activity
        }.getOrNull()
        if (common != null && !common.isFinishing && !common.isDestroyed) {
            return common
        }
        return null
    }
}
