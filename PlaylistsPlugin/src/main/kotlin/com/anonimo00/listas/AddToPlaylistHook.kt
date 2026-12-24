package com.anonimo00.listas

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.APIHolder
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Boton de listas en las pantallas de contenido de CloudStream.
 *
 * **No hay ningun boton dentro del reproductor** (pedido explicito del
 * usuario): todo el flujo vive fuera de el.
 *
 *  - En cualquier pantalla de resultado (la que se abre al tocar una
 *    pelicula, una serie o una lista) aparece un chip "+ Lista" (o "Listas"
 *    dentro de una lista guardada), colocado entre las insignas de metadatos
 *    o, si no es posible, sobre el poster.
 *  - Pelicula: elegir lista (o crear una) y se añade directamente.
 *  - Serie/anime: selector de episodios con casillas (en orden) y luego la
 *    lista destino.
 *  - Dentro de una lista guardada, el chip abre su menu: anadir contenido
 *    buscando en TODOS los providers instalados, renombrar, borrar y
 *    gestionar elementos (subir/bajar/borrar).
 *
 * La integracion es el mismo patron que usa DlnaCasterPlugin: callbacks de
 * ciclo de vida + un sondeo ligero que coloca el chip cuando hay una
 * pantalla de contenido visible. Se lee que contenido es desde los
 * `arguments` públicos del fragment ([ResultScreen]); no se toca nada mas.
 */
class AddToPlaylistHook(
    private val context: Context,
    private val store: PlaylistStore,
) {

    private companion object {
        const val TAG = "MisListas"

        /** Nombre del propio proveedor (se excluye de las busquedas). */
        const val SELF_NAME = "Mis Listas"

        /** Maximo de episodios ofrecidos en el selector. */
        const val MAX_EPISODES = 400

        /** Maximo de resultados de la busqueda multi-provider. */
        const val MAX_RESULTS = 60

        /** Tiempo por provider en la busqueda multi-provider. */
        const val SEARCH_TIMEOUT_MS = 12_000L

        /** Tiempo maximo para cargar la ficha de un contenido. */
        const val LOAD_TIMEOUT_MS = 30_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var application: Application? = null
    private var callbacks: Application.ActivityLifecycleCallbacks? = null
    private var watched: WeakReference<Activity>? = null
    private var polling = false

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
                // Se para si la activity pausada es la que se este usando
                // (observada o la de CloudStream por reflejo): al volver,
                // `onActivityResumed` relanza el sondeo.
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
        // El plugin puede cargarse con la app YA en primer plano (carga
        // perezosa): ese `onActivityResumed` ya paso y no se repetira hasta
        // que el usuario cambie de app. Sin este arranque inmediato el sondeo
        // quedaba muerto en silencio y el boton "+ Lista" nunca aparecia.
        startPolling()
    }

    /**
     * Activity en uso: la observada por los callbacks o, si no hay (el
     * plugin se cargo despues del primer [Application.ActivityLifecycleCallbacks.onActivityResumed]),
     * la singleton de CloudStream por reflejo — el mismo fallback que usa
     * DlnaCasterPlugin (`CommonActivity.INSTANCE.getActivity()`).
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

    /**
     * Deja de vigilar. Ojo: NO cancela el scope de corrutinas, porque
     * `start()` llama a `stop()` para reiniciar la vigilancia y un scope
     * cancelado no se puede reutilizar. Las operaciones pendientes
     * terminan solas.
     */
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
        // Sin Activity no hay nada que colocar: el sondeo arrancara en el
        // proximo `onActivityResumed` (o en el proximo `start()`).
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
                refresh(activity)
            } catch (e: Exception) {
                Log.w(TAG, "Error en el sondeo de listas: ${e.message}")
            }
            handler.postDelayed(this, 1_500)
        }
    }

    /** Coloca (o refresca) el chip de la pantalla de contenido visible. */
    private fun refresh(activity: Activity) {
        val current = ResultScreen.find(activity) ?: return
        val text = if (current.isPlaylist) "Listas" else "+ Lista"
        if (current.isPlaylist) backfillPortadas(current.playlistId)
        ResultScreen.placeChip(activity, current, text) {
            onChipClick(activity, current)
        }
    }

    /** Listas cuyo backfill de portadas ya se lanzo (una vez por sesion). */
    private val portadasBackfilled = mutableSetOf<String>()

    /**
     * Los items anadidos antes de empezar a guardar la portada no tienen
     * [PlaylistItem.posterUrl] y la lista se ve sin caratulas. Al abrir una
     * lista, los items a los que les falte se re-sacagan de la ficha del
     * contenido en segundo plano (una carga por item) y se guardan: la
     * portada aparece al volver a abrirla. Nunca descarga el contenido:
     * solo lee la ficha.
     */
    private fun backfillPortadas(playlistId: String?) {
        if (playlistId == null) return
        if (!portadasBackfilled.add(playlistId)) return
        scope.launch {
            val playlist = withContext(Dispatchers.IO) { store.get(playlistId) }
                ?: return@launch
            for (item in playlist.items) {
                if (!item.posterUrl.isNullOrBlank()) continue
                val site = item.site ?: continue
                val siteUrl = item.siteUrl ?: continue
                val api = APIHolder.getApiFromNameNull(site) ?: continue
                val poster = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                    runCatching { api.load(siteUrl)?.posterUrl }.getOrNull()
                }
                if (!poster.isNullOrBlank()) {
                    withContext(Dispatchers.IO) {
                        store.updateItemPoster(playlistId, item.id, poster)
                    }
                    Log.d(TAG, "Portada recuperada para '${item.title}'")
                }
            }
        }
    }

    private fun onChipClick(activity: Activity, current: ResultScreen.Current) {
        if (current.isPlaylist) {
            val playlistId = current.playlistId
            if (playlistId != null) showPlaylistMenu(activity, playlistId)
            return
        }
        addCurrentContent(activity, current)
    }

    // ---------------- añadir el contenido de la pantalla ----------------

    /**
     * Carga la ficha del contenido que se esta viendo y la ofrece para
     * añadir: pelicula directa, serie con selector de episodios.
     */
    private fun addCurrentContent(activity: Activity, current: ResultScreen.Current) {
        val progress = showProgress(activity, "Cargando el contenido...")
        scope.launch {
            val load = withContext(Dispatchers.IO) {
                runCatching {
                    // Con timeout: un provider colgado no puede dejar el
                    // dialogo de progreso abierto para siempre.
                    withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                        APIHolder.getApiFromNameNull(current.apiName)?.load(current.url)
                    }
                }.getOrNull()
            }
            safeDismiss(progress)
            if (load == null) {
                toast(activity, "No se pudo cargar la ficha de este contenido")
                return@launch
            }
            val episodes = LoadConvert.episodesOf(load)
            val title = load.name
            if (episodes.isEmpty()) {
                // Pelicula (o contenido sin episodios): se añade directamente.
                val kind = ItemFactory.kindOf(load.type.name, title, null)
                pickPlaylistThen(activity) { playlistId ->
                    store.addItem(
                        playlistId,
                        ItemFactory.itemOf(
                            title = title,
                            site = load.apiName,
                            siteUrl = current.url,
                            kind = kind,
                            posterUrl = load.posterUrl,
                            seriesUrl = current.url,
                        ),
                    )
                    toastAdded(activity, playlistId, 1)
                }
            } else {
                showEpisodePicker(
                    activity = activity,
                    episodes = episodes,
                    seriesTitle = title,
                    onSelected = { selected ->
                        pickPlaylistThen(activity) { playlistId ->
                            addEpisodes(
                                activity = activity,
                                playlistId = playlistId,
                                selected = selected,
                                apiName = load.apiName,
                                seriesTitle = title,
                                tvType = load.type.name,
                                seriesUrl = current.url,
                            )
                        }
                    },
                )
            }
        }
    }

    /** Convierte episodios elegidos en items y los añade a la lista. */
    private fun addEpisodes(
        activity: Activity,
        playlistId: String,
        selected: List<EpisodeData>,
        apiName: String,
        seriesTitle: String,
        tvType: String?,
        seriesUrl: String? = null,
    ) {
        val items = ItemFactory.itemsFromEpisodes(selected, apiName, seriesTitle, tvType, seriesUrl)
        for (item in items) store.addItem(playlistId, item)
        toastAdded(activity, playlistId, items.size)
    }

    // ---------------- añadir buscando en todos los providers ----------------

    /** Busqueda multi-provider desde el menu de una lista guardada. */
    private fun showAddContentDialog(activity: Activity, playlist: Playlist) {
        val queryField = EditText(activity).apply {
            hint = "Pelicula, serie o anime..."
            setSingleLine(true)
        }
        val results = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var job: Job? = null
        // El dialog se referencia desde la busqueda, pero se construye con el
        // contenedor que la busqueda rellena: se declara antes como hueco.
        var dialog: AlertDialog? = null

        fun runSearch() {
            val query = queryField.text?.toString()?.trim().orEmpty()
            if (query.isEmpty()) return
            job?.cancel()
            results.removeAllViews()
            results.addView(statusText(activity, "Buscando en todos los providers..."))
            job = scope.launch {
                val found = withContext(Dispatchers.IO) { searchAcrossProviders(query) }
                results.removeAllViews()
                if (found.isEmpty()) {
                    results.addView(statusText(activity, "Sin resultados"))
                    return@launch
                }
                for (hit in found.take(MAX_RESULTS)) {
                    results.addView(
                        smallButton(activity, "${hit.name}  (${hit.apiName})") {
                            dialog?.dismiss()
                            onSearchResultPicked(activity, playlist, hit)
                        },
                    )
                }
            }
        }

        val container = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        container.addView(queryField)
        container.addView(smallButton(activity, "Buscar") { runSearch() })
        container.addView(results)
        val scroll = ScrollView(activity).apply { addView(container) }

        dialog = AlertDialog.Builder(activity)
            .setTitle("+ Anadir a \"${playlist.name}\"")
            .setView(scroll)
            .setNegativeButton("Cerrar", null)
            .create()
        dialog?.show()

        queryField.setOnEditorActionListener { _, _, _ ->
            runSearch()
            true
        }
    }

    /** Un resultado de busqueda con lo justo para ofrecerlo. */
    private data class SearchHit(
        val name: String,
        val url: String,
        val apiName: String,
    )

    /** Busca en paralelo en todos los providers instalados (salvo este). */
    private suspend fun searchAcrossProviders(query: String): List<SearchHit> =
        coroutineScope {
            val providers = runCatching {
                // La lista de providers es atomica: se copia con su candado
                // para iterar en paralelo sin condiciones de carrera.
                APIHolder.allProviders.withLock { APIHolder.allProviders.toList() }
            }.getOrDefault(emptyList())
                .filter { it.name != SELF_NAME }
            providers.map { provider ->
                async {
                    runCatching {
                        withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                            provider.search(query)
                        }
                    }.getOrNull().orEmpty()
                }
            }.awaitAll().flatten()
                .mapNotNull { response ->
                    val url = response.url.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    SearchHit(
                        name = response.name,
                        url = url,
                        apiName = response.apiName,
                    )
                }
        }

    /** Resultado elegido en la busqueda: pelicula directa o episodios. */
    private fun onSearchResultPicked(
        activity: Activity,
        playlist: Playlist,
        hit: SearchHit,
    ) {
        val progress = showProgress(activity, "Cargando ${hit.name}...")
        scope.launch {
            val load = withContext(Dispatchers.IO) {
                runCatching {
                    withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                        APIHolder.getApiFromNameNull(hit.apiName)?.load(hit.url)
                    }
                }.getOrNull()
            }
            safeDismiss(progress)
            val episodes = LoadConvert.episodesOf(load)
            if (load == null || episodes.isEmpty()) {
                // Pelicula (o ficha no cargable): se añade como item unico.
                val title = load?.name ?: hit.name
                val kind = ItemFactory.kindOf(load?.type?.name, title, null)
                store.addItem(
                    playlist.id,
                    ItemFactory.itemOf(
                        title = title,
                        site = hit.apiName,
                        siteUrl = hit.url,
                        kind = kind,
                        posterUrl = load?.posterUrl,
                        seriesUrl = hit.url,
                    ),
                )
                toastAdded(activity, playlist.id, 1)
            } else {
                showEpisodePicker(
                    activity = activity,
                    episodes = episodes,
                    seriesTitle = load.name,
                    onSelected = { selected ->
                        addEpisodes(
                            activity = activity,
                            playlistId = playlist.id,
                            selected = selected,
                            apiName = hit.apiName,
                            seriesTitle = load.name,
                            tvType = load.type.name,
                            seriesUrl = hit.url,
                        )
                    },
                )
            }
        }
    }

    // ---------------- menus de la lista guardada ----------------

    /** Menu de una lista guardada (desde su pantalla de detalle). */
    private fun showPlaylistMenu(activity: Activity, playlistId: String) {
        val playlist = store.get(playlistId)
        if (playlist == null) {
            toast(activity, "Esa lista ya no existe")
            return
        }
        val options = listOf(
            "+ Anadir contenido...",
            "Renombrar",
            "Borrar lista",
            "Gestionar elementos...",
        )
        AlertDialog.Builder(activity)
            .setTitle(playlist.name)
            .setItems(options.toTypedArray()) { _, which ->
                when (which) {
                    0 -> showAddContentDialog(activity, playlist)
                    1 -> askRename(activity, playlist)
                    2 -> confirmDeletePlaylist(activity, playlist)
                    3 -> showItemsMenu(activity, playlist)
                }
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    /** Elementos de la lista: elegir uno para subir/bajar/borrar. */
    private fun showItemsMenu(activity: Activity, playlist: Playlist) {
        val labels = playlist.items.mapIndexed { index, item ->
            "${index + 1}. ${item.title}"
        }.toMutableList()
        labels += "Volver"
        AlertDialog.Builder(activity)
            .setTitle("Elementos de \"${playlist.name}\"")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < playlist.items.size) {
                    showItemMenu(activity, playlist, playlist.items[which], which)
                } else {
                    showPlaylistMenu(activity, playlist.id)
                }
            }
            .show()
    }

    private fun showItemMenu(
        activity: Activity,
        playlist: Playlist,
        item: PlaylistItem,
        index: Int,
    ) {
        val labels = mutableListOf<String>()
        if (index > 0) labels += "Subir"
        if (index < playlist.items.size - 1) labels += "Bajar"
        labels += "Borrar"
        labels += "Volver"
        AlertDialog.Builder(activity)
            .setTitle(ItemFactory.displayLabel(item))
            .setMessage(
                buildString {
                    append(item.kind.label)
                    if (!item.site.isNullOrBlank()) append(" · ${item.site}")
                    if (item.watchedAt != null) append(" · Visto")
                },
            )
            .setItems(labels.toTypedArray()) { _, which ->
                when (labels[which]) {
                    "Subir" -> store.moveItem(playlist.id, item.id, -1)
                    "Bajar" -> store.moveItem(playlist.id, item.id, 1)
                    "Borrar" -> {
                        // Al quitar el item se va su marca de visto, tambien
                        // la del contenido original (pedido explicito).
                        WatchedSync.onItemRemoved(playlist, item, index)
                        store.removeItem(playlist.id, item.id)
                        toast(activity, "Quitado de la lista: ${item.title}")
                    }
                    else -> Unit
                }
                val refreshed = store.get(playlist.id)
                if (refreshed != null && labels[which] != "Volver") {
                    showItemsMenu(activity, refreshed)
                }
            }
            .show()
    }

    private fun askRename(activity: Activity, playlist: Playlist) {
        val input = EditText(activity).apply {
            setText(playlist.name)
            setSelection(playlist.name.length)
        }
        AlertDialog.Builder(activity)
            .setTitle("Renombrar lista")
            .setView(input)
            .setPositiveButton("Guardar") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isNotBlank()) store.rename(playlist.id, name)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmDeletePlaylist(activity: Activity, playlist: Playlist) {
        AlertDialog.Builder(activity)
            .setTitle("Borrar lista")
            .setMessage("Se borra '${playlist.name}' y sus ${playlist.items.size} elementos.")
            .setPositiveButton("Borrar") { _, _ ->
                store.delete(playlist.id)
                toast(activity, "Lista borrada")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ---------------- dialogos comunes ----------------

    /**
     * Selector de episodios con casillas (en el orden de la serie). Los
     * elegidos se entregan a [onSelected] en ese mismo orden.
     *
     * Cuando la serie tiene varias temporadas, los episodios se agrupan con
     * cabeceras y aparece una fila de botones "T1", "T2"...: cada uno marca
     * o desmarca todos los episodios de su temporada (pedido del usuario:
     * poder elegir por temporada, no episodio a episodio).
     */
    private fun showEpisodePicker(
        activity: Activity,
        episodes: List<EpisodeData>,
        seriesTitle: String,
        onSelected: (List<EpisodeData>) -> Unit,
    ) {
        val usable = episodes.filter { it.data.isNotBlank() }
        if (usable.isEmpty()) {
            toast(activity, "Esta serie no tiene episodios utilizables")
            return
        }
        val capped = usable.take(MAX_EPISODES)
        val seasons = capped.map { it.season ?: 1 }.distinct().sorted()
        val multiSeason = seasons.size > 1
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var shownSeason: Int? = null
        val boxes = capped.mapIndexed { index, episode ->
            val season = episode.season ?: 1
            if (multiSeason && season != shownSeason) {
                shownSeason = season
                list.addView(seasonHeader(activity, season))
            }
            val label = "T${season}E${episode.episode ?: index + 1}" +
                (episode.name?.takeIf { it.isNotBlank() }?.let { " — $it" } ?: "")
            CheckBox(activity).apply {
                text = label
                textSize = 12f
                list.addView(this)
            }
        }
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(smallButton(activity, "Seleccionar todo") { boxes.forEach { it.isChecked = true } })
            addView(smallButton(activity, "Ninguno") { boxes.forEach { it.isChecked = false } })
        }
        val container = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        container.addView(topRow)
        if (multiSeason) {
            val seasonRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            for (season in seasons) {
                seasonRow.addView(
                    smallButton(activity, "T$season") {
                        val targets = capped.indices.filter { (capped[it].season ?: 1) == season }
                        val allChecked = targets.all { boxes[it].isChecked }
                        targets.forEach { boxes[it].isChecked = !allChecked }
                    },
                )
            }
            container.addView(HorizontalScrollView(activity).apply { addView(seasonRow) })
        }
        if (usable.size > capped.size) {
            container.addView(
                statusText(activity, "Solo los primeros $MAX_EPISODES episodios"),
            )
        }
        container.addView(list)
        AlertDialog.Builder(activity)
            .setTitle("Episodios de $seriesTitle")
            .setView(ScrollView(activity).apply { addView(container) })
            .setPositiveButton("Siguiente") { _, _ ->
                val selected = boxes.mapIndexedNotNull { index, box ->
                    if (box.isChecked) capped[index] else null
                }
                if (selected.isEmpty()) {
                    toast(activity, "No se eligio ningun episodio")
                } else {
                    onSelected(selected)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /** Elige lista destino (o crea una nueva) y ejecuta [onChosen]. */
    private fun pickPlaylistThen(activity: Activity, onChosen: (String) -> Unit) {
        val playlists = store.list()
        val labels = playlists.map { "${it.name} (${it.items.size})" }.toMutableList()
        labels += "+ Nueva lista..."
        AlertDialog.Builder(activity)
            .setTitle("¿A que lista anadir?")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < playlists.size) {
                    onChosen(playlists[which].id)
                } else {
                    askNewListName(activity) { playlist -> onChosen(playlist.id) }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /** Pide el nombre de una lista nueva e informa de la lista creada. */
    private fun askNewListName(activity: Activity, onCreated: (Playlist) -> Unit) {
        val input = EditText(activity).apply {
            hint = "Nombre de la lista"
            setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 20), dp(activity, 12))
        }
        AlertDialog.Builder(activity)
            .setTitle("Nueva lista")
            .setView(input)
            .setPositiveButton("Crear") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isNotBlank()) onCreated(store.create(name))
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showProgress(activity: Activity, message: String): AlertDialog =
        AlertDialog.Builder(activity)
            .setMessage(message)
            .setCancelable(false)
            .create()
            .also { it.show() }

    /**
     * Cierra un dialogo sin morir en el intento: la operacion puede
     * terminar cuando la activity ya se destruyo (WindowLeaked/BadToken).
     */
    private fun safeDismiss(dialog: AlertDialog) {
        runCatching {
            if (dialog.isShowing) dialog.dismiss()
        }
    }

    private fun smallButton(context: Context, text: String, action: () -> Unit): Button =
        Button(context).apply {
            this.text = text
            textSize = 12f
            isAllCaps = false
            setOnClickListener { action() }
        }

    /** Cabecera de temporada dentro del selector de episodios. */
    private fun seasonHeader(activity: Activity, season: Int): TextView =
        TextView(activity).apply {
            text = "— Temporada $season —"
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(dp(activity, 4), dp(activity, 12), dp(activity, 4), dp(activity, 4))
        }

    private fun statusText(context: Context, text: String): TextView =
        TextView(context).apply {
            this.text = text
            textSize = 13f
            setPadding(dp(context, 4), dp(context, 8), dp(context, 4), dp(context, 8))
        }

    private fun toastAdded(activity: Activity, playlistId: String, count: Int) {
        val name = store.get(playlistId)?.name ?: "lista"
        val what = if (count == 1) "1 elemento" else "$count elementos"
        toast(activity, "Anadido a $name: $what")
    }

    private fun toast(activity: Activity, message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}