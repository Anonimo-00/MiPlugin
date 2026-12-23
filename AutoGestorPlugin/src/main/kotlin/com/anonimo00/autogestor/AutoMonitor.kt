package com.anonimo00.autogestor

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.buildResultEpisode
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * El vigilante: sondea el reproductor y aplica las reglas configuradas.
 *
 *  - **Episodio terminado** (posicion a <=30 s del final, o cambio de
 *    episodio): se anota en el historial de vistos y se aplica el borrado
 *    (conservando los N ultimos si asi se configuro). Es local: funciona
 *    sin internet.
 *  - **Episodio nuevo iniciado**: si la predescarga esta activa y hay
 *    internet, se encolan los N siguientes episodios de la serie (los que
 *    no esten ya descargados o en cola). La app resuelve los enlaces al
 *    bajarlos, asi que aqui solo se encola la referencia.
 *
 * Para encolar un episodio se reconstruye el `ResultEpisode` de la app con
 * `buildResultEpisode` y se usa la misma formula de ids que la app
 * (`mainId + temporada*100000 + episodio + 1`), validada antes contra el
 * episodio actual: si no cuadra, no se encola nada (mas vale no descargar
 * que descargar mal).
 */
class AutoMonitor(
    private val context: Context,
    private val settings: AutoSettings,
) {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var application: Application? = null
    private var callbacks: Application.ActivityLifecycleCallbacks? = null
    private var watched: WeakReference<Activity>? = null
    private var polling = false

    /** Episodio que se esta viendo ahora (para detectar el cambio). */
    private var lastEpisodeId: Int? = null

    /** Ids ya procesados como "terminado" y como "predescarga lanzada". */
    private var finishedLatched: Int? = null
    private var predlLatched: Int? = null

    // ------------------------------------------------------------------
    // Ciclo de vida + sondeo
    // ------------------------------------------------------------------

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
    }

    private fun startPolling() {
        if (polling) return
        polling = true
        handler.post(pollRunnable)
    }

    private fun stopPolling() {
        polling = false
        handler.removeCallbacks(pollRunnable)
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            val activity = watched?.get()
            if (activity == null || activity.isFinishing) {
                // Sin activity que vigilar: el sondeo arrancara en el
                // proximo onResume (asi no queda un Runnable eterno).
                polling = false
                return
            }
            runCatching { poll(activity) }
            handler.postDelayed(this, POLL_MS)
        }
    }

    // ------------------------------------------------------------------
    // Logica de reproduccion
    // ------------------------------------------------------------------

    private fun poll(activity: Activity) {
        // Con las dos reglas desactivadas no hay nada que vigilar: ni se
        // lee el reproductor (ahora bateria) ni se anota nada.
        if (settings.deleteKeep < 0 && settings.predescarga <= 0) return
        val state = PlayerReader.read(activity) ?: run {
            lastEpisodeId = null
            finishedLatched = null
            predlLatched = null
            return
        }
        val id = state.episodeId ?: return

        if (id != lastEpisodeId) {
            // Cambio de episodio: el anterior se da por terminado (se salio
            // o paso al siguiente) y el nuevo dispara la predescarga.
            val anterior = lastEpisodeId
            lastEpisodeId = id
            finishedLatched = null
            predlLatched = null
            if (anterior != null) onFinished(anterior)
            state.episode?.let { onStarted(it) }
        }

        if (finishedLatched != id && state.durationMs > 0 &&
            state.positionMs >= state.durationMs - WATCHED_THRESHOLD_MS
        ) {
            finishedLatched = id
            onFinished(id)
        }
    }

    private fun onFinished(id: Int) {
        settings.addVisto(id)
        aplicarBorrado()
    }

    /** Conserva los [AutoSettings.deleteKeep] ultimos vistos y borra los antiguos. */
    private fun aplicarBorrado() {
        val keep = settings.deleteKeep
        if (keep < 0) return // desactivado
        val vistos = settings.vistos()
        if (vistos.size <= keep) return
        val antiguos = vistos.dropLast(keep).toSet()
        val descargados = DownloadBridge.idsDescargados(context)
        val aBorrar = antiguos.filter { it in descargados }.toSet()
        if (aBorrar.isNotEmpty()) DownloadBridge.borrar(context, aBorrar)
    }

    private fun onStarted(meta: ResultEpisode) {
        val k = settings.predescarga
        if (k <= 0) return
        if (predlLatched == meta.id) return
        predlLatched = meta.id
        if (!hayInternet()) {
            Log.d(TAG, "Predescarga omitida: sin internet")
            return
        }
        scope.launch { predescargar(meta, k) }
    }

    // ------------------------------------------------------------------
    // Predescarga
    // ------------------------------------------------------------------

    private suspend fun predescargar(meta: ResultEpisode, k: Int) {
        try {
            val content = findContentFragment() ?: run {
                PlayerReader.warnOnce(
                    "nocontent",
                    "Predescarga: no se encontro la pantalla del contenido detas del reproductor",
                )
                return
            }
            val api = APIHolder.getApiFromNameNull(content.apiName) ?: return
            val response = withContext(Dispatchers.IO) {
                withTimeoutOrNull(LOAD_TIMEOUT_MS) { api.load(content.url) }
            } ?: return

            val mainId = meta.parentId
            // La formula de ids de la app, validada con el episodio actual.
            val esperado = mainId + ((meta.season ?: 0) * 100_000) + meta.episode + 1
            if (meta.id != esperado) {
                Log.d(TAG, "Predescarga omitida: la formula de id no aplica a este contenido")
                return
            }

            // Los episodios solo existen en los subtipos de LoadResponse:
            // series en una lista; anime, una lista por estado de doblaje.
            val listaEpisodios = when (response) {
                is TvSeriesLoadResponse -> response.episodes
                is AnimeLoadResponse -> response.episodes.values.flatten()
                else -> emptyList()
            }
            val ordenados = listaEpisodios.sortedBy {
                (it.season?.times(10_000) ?: 0) + (it.episode ?: 0)
            }
            val idx = ordenados.indexOfFirst { it.data == meta.data }
            if (idx < 0) {
                Log.d(TAG, "Predescarga omitida: el episodio actual no esta en la lista")
                return
            }
            val pendientes = ordenados.withIndex().drop(idx + 1).take(k)
            if (pendientes.isEmpty()) return

            val ya = DownloadBridge.idsDescargados(context) + DownloadBridge.idsEnCurso()
            var encolados = 0
            for ((index, ep) in pendientes) {
                val epNum = ep.episode ?: (index + 1)
                val id = mainId + ((ep.season ?: 0) * 100_000) + epNum + 1
                if (id in ya) continue
                val episode = buildResultEpisode(
                    headerName = response.name,
                    name = ep.name,
                    poster = ep.posterUrl,
                    episode = epNum,
                    seasonIndex = ep.season,
                    season = ep.season,
                    data = ep.data,
                    apiName = response.apiName,
                    id = id,
                    index = index,
                    rating = ep.score,
                    description = ep.description,
                    isFiller = null,
                    tvType = response.type,
                    parentId = mainId,
                    totalEpisodeIndex = null,
                    airDate = ep.date,
                    runTime = ep.runTime,
                    seasonData = null,
                )
                DownloadBridge.encolar(
                    DownloadObjects.DownloadQueueItem(
                        episode = episode,
                        isMovie = response.type == TvType.Movie ||
                            response.type == TvType.AnimeMovie,
                        resultName = response.name,
                        resultType = response.type,
                        resultPoster = response.posterUrl,
                        apiName = response.apiName,
                        resultId = mainId,
                        resultUrl = content.url,
                    )
                )
                encolados++
                Log.i(TAG, "Predescarga encolada: ${response.name} T${ep.season ?: 0}:E$epNum")
            }
            if (encolados == 0) {
                Log.d(TAG, "Predescarga: los siguientes episodios ya estan descargados o en cola")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Predescarga fallo: ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    // Pantalla de contenido detras del reproductor (url + apiName)
    // ------------------------------------------------------------------

    private data class Content(val url: String, val apiName: String)

    /**
     * La pantalla de contenido sigue en la pila de fragments detras del
     * reproductor; de sus `arguments` se leen `url` y `apiName` (el mismo
     * mecanismo que usa el boton "+ Lista" de las listas).
     */
    private fun findContentFragment(): Content? = runCatching {
        val activity = watched?.get() ?: return null
        val manager = activity.javaClass.methods.firstOrNull {
            it.name == "getSupportFragmentManager" && it.parameterCount == 0
        }?.invoke(activity) ?: return null
        for (fragment in collectFragments(manager)) {
            val arguments = fragment.javaClass.methods.firstOrNull {
                it.name == "getArguments" && it.parameterCount == 0
            }?.invoke(fragment) ?: continue
            val url = stringArg(arguments, "url") ?: continue
            val apiName = stringArg(arguments, "apiName") ?: continue
            // Las listas usan una url ficticia propia: no son contenido.
            if (url.startsWith(FICTICIOUS_BASE)) continue
            return Content(url, apiName)
        }
        null
    }.getOrNull()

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

    private fun stringArg(bundle: Any, key: String): String? = runCatching {
        val method = bundle.javaClass.methods.firstOrNull {
            it.name == "getString" && it.parameterCount == 1 &&
                it.parameterTypes[0] == String::class.java
        } ?: return null
        method.invoke(bundle, key) as? String
    }.getOrNull()

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    /** true si hay red con internet (la predescarga la exige). */
    private fun hayInternet(): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)

    private companion object {
        const val TAG = "AutoGestor"

        /** Cada cuanto se sondea el reproductor. */
        const val POLL_MS = 4_000L

        /** A <=30 s del final el episodio cuenta como visto. */
        const val WATCHED_THRESHOLD_MS = 30_000L

        const val LOAD_TIMEOUT_MS = 30_000L

        /** Base ficticia de las urls de las listas (no son contenido). */
        const val FICTICIOUS_BASE = "http://listas.invalid"
    }
}
