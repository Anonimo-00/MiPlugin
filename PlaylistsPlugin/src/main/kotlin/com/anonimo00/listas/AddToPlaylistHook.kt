package com.anonimo00.listas

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import com.anonimo00.listas.PlayerSnapshot.toItem
import java.lang.ref.WeakReference

/**
 * Boton "Lista" en el reproductor de CloudStream.
 *
 * Mismo patron de integracion que el plugin DLNA: callbacks de ciclo de vida
 * de la activity + un sondeo ligero que coloca el boton en la fila de
 * controles cuando hay un reproductor en pantalla (y lo abandona cuando no
 * lo hay). No se modifica ninguna vista existente: se ANYADE un boton mas a
 * la fila, con el mismo aspecto que sus hermanos.
 *
 * - **Pulsar**: captura lo que se esta reproduciendo ([PlayerSnapshot]) y
 *   ofrece anadirlo a una lista existente o crear una nueva.
 * - **Pulsacion larga**: gestiona las listas (renombrar, borrar, reordenar
 *   y quitar items).
 */
class AddToPlaylistHook(
    private val context: Context,
    private val store: PlaylistStore,
) {

    private companion object {
        const val TAG = "MisListas"
        const val BUTTON_TAG = "com.anonimo00.listas.button"
    }

    private val handler = Handler(Looper.getMainLooper())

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
    }

    /** Deja de vigilar y libera todo. */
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
                stopPolling()
                return
            }
            placeButton(activity)
            handler.postDelayed(this, 1_500)
        }
    }

    /** Coloca el boton en la fila de controles si hay reproductor. */
    private fun placeButton(activity: Activity) {
        runCatching {
            val root = activity.window?.decorView
                ?.findViewById<ViewGroup>(android.R.id.content) ?: return
            if (root.findViewWithTag<View>(BUTTON_TAG) != null) return
            val playerView = findPlayerView(root) ?: return
            val sibling = findControlButton(root, activity)
            val row = sibling?.parent as? ViewGroup
            val button = buildButton(activity, sibling)
            if (row != null) {
                // Al principio de la fila: al final queda fuera de la pantalla
                // (la fila vive dentro de un HorizontalScrollView).
                row.addView(button, 0, buttonParams(sibling, activity))
            } else if (playerView is ViewGroup) {
                val params = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.TOP or android.view.Gravity.END,
                ).apply {
                    topMargin = dp(activity, 12)
                    marginEnd = dp(activity, 12)
                }
                playerView.addView(button, params)
            }
        }.onFailure {
            Log.w(TAG, "No se pudo anadir el boton de listas: ${it.message}")
        }
    }

    /** El boton con el mismo aspecto que sus hermanos de fila. */
    private fun buildButton(activity: Activity, sibling: View?): Button = Button(activity).apply {
        text = "Lista"
        textSize = 11f
        isAllCaps = false
        setTextColor(0xFFFFFFFF.toInt())
        val padding = dp(activity, 10)
        setPadding(padding, dp(activity, 6), padding, dp(activity, 6))
        val background = sibling?.background?.constantState?.newDrawable()?.mutate()
        this.background = background ?: GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(activity, 18).toFloat()
            setColor(0x33FFFFFF)
        }
        tag = BUTTON_TAG
        setOnClickListener {
            val snapshot = PlayerSnapshot.capture(activity)
            if (snapshot == null) {
                toast(activity, "No hay nada reproduciendo que se pueda anadir")
            } else {
                showAddDialog(activity, snapshot)
            }
        }
        setOnLongClickListener {
            showManageDialog(activity)
            true
        }
    }

    // ---------------- dialogos ----------------

    /** Elegir a que lista anadir lo que suena (o crear una nueva). */
    private fun showAddDialog(activity: Activity, snapshot: PlayerSnapshot.Snapshot) {
        val playlists = store.list()
        val labels = playlists.map { "${it.name} (${it.items.size})" }.toMutableList()
        labels += "＋ Nueva lista..."
        AlertDialog.Builder(activity)
            .setTitle("Anadir a una lista")
            .setMessage("Elemento: ${snapshot.title}")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < playlists.size) {
                    addItem(activity, playlists[which].id, snapshot)
                } else {
                    askNewListName(activity, snapshot)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /** Anade el item a la lista, registrando la descarga si ya existe. */
    private fun addItem(activity: Activity, playlistId: String, snapshot: PlayerSnapshot.Snapshot) {
        var item = snapshot.toItem()
        // Si el contenido ya esta descargado, se anota ahora: asi la lista
        // lo prefiere sin depender de la coincidencia de titulo mas tarde.
        PlaylistResolver.findDownload(item, DownloadFinder.list(context))?.let { download ->
            item = item.copy(downloadId = download.id, downloadUri = download.uri)
        }
        store.addItem(playlistId, item)
        val playlistName = store.get(playlistId)?.name ?: "lista"
        toast(activity, "Anadido a $playlistName: ${item.title}")
    }

    /** Pide el nombre de una lista nueva y (opcionalmente) anade un item. */
    private fun askNewListName(activity: Activity, snapshot: PlayerSnapshot.Snapshot?) {
        val input = EditText(activity).apply {
            hint = "Nombre de la lista"
            setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 20), dp(activity, 12))
        }
        AlertDialog.Builder(activity)
            .setTitle("Nueva lista")
            .setView(input)
            .setPositiveButton("Crear") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isBlank()) return@setPositiveButton
                val playlist = store.create(name)
                if (snapshot != null) {
                    addItem(activity, playlist.id, snapshot)
                } else {
                    toast(activity, "Lista creada: $name")
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /** Gestion: elegir lista (o crear una vacia). */
    private fun showManageDialog(activity: Activity) {
        val playlists = store.list()
        val labels = playlists.map { "${it.name} (${it.items.size})" }.toMutableList()
        labels += "＋ Nueva lista..."
        labels += "Cerrar"
        AlertDialog.Builder(activity)
            .setTitle("Gestionar listas")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < playlists.size -> showPlaylistMenu(activity, playlists[which])
                    which == playlists.size -> askNewListName(activity, null)
                    else -> Unit
                }
            }
            .show()
    }

    /** Menu de una lista: renombrar, borrar o tocar cada item. */
    private fun showPlaylistMenu(activity: Activity, playlist: Playlist) {
        val labels = mutableListOf("Renombrar", "Borrar lista")
        labels += playlist.items.mapIndexed { index, item ->
            "${index + 1}. ${item.title}"
        }
        labels += "Volver"
        AlertDialog.Builder(activity)
            .setTitle(playlist.name)
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which == 0 -> askRename(activity, playlist)
                    which == 1 -> confirmDeletePlaylist(activity, playlist)
                    which < 2 + playlist.items.size ->
                        showItemMenu(activity, playlist, playlist.items[which - 2], which - 2)
                    else -> showManageDialog(activity)
                }
            }
            .show()
    }

    /** Acciones sobre un item de la lista. */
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
            .setTitle(item.title)
            .setMessage("${item.kind.label}${item.site?.let { " · $it" } ?: ""}")
            .setItems(labels.toTypedArray()) { _, which ->
                when (labels[which]) {
                    "Subir" -> store.moveItem(playlist.id, item.id, -1)
                    "Bajar" -> store.moveItem(playlist.id, item.id, 1)
                    "Borrar" -> {
                        store.removeItem(playlist.id, item.id)
                        toast(activity, "Quitado de la lista: ${item.title}")
                    }
                    else -> Unit
                }
                if (labels[which] != "Volver") {
                    showPlaylistMenu(activity, store.get(playlist.id) ?: playlist)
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
                if (name.isNotBlank()) {
                    store.rename(playlist.id, name)
                }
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

    // ---------------- utilidades de vistas ----------------

    /** Boton de la fila de controles (Fuente, Bloquear...). */
    private fun findControlButton(root: ViewGroup, activity: Activity): View? {
        for (name in listOf("playerSourcesBtt", "playerLock", "playerSkipEpisode", "playerSpeedBtt")) {
            val view = findById(root, activity, name)
            if (view != null) return view
        }
        return findViewWithText(root, listOf("fuente", "source", "bloquear", "lock", "redimensionar"))
    }

    private fun findById(root: ViewGroup, activity: Activity, name: String): View? {
        val id = activity.resources.getIdentifier(name, "id", activity.packageName)
        if (id == 0) return null
        return root.findViewById<View>(id)
    }

    private fun findViewWithText(root: ViewGroup, texts: List<String>): View? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            if (view is android.widget.TextView) {
                val text = view.text?.toString()?.trim()?.lowercase().orEmpty()
                if (text.isNotEmpty() && texts.any { it == text }) return view
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return null
    }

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

    private fun buttonParams(sibling: View?, activity: Activity): ViewGroup.LayoutParams {
        val params = sibling?.layoutParams?.let { ViewGroup.LayoutParams(it) }
            ?: ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        val margin = dp(activity, 4)
        (params as? ViewGroup.MarginLayoutParams)?.let {
            it.marginStart = margin
            it.marginEnd = margin
        }
        return params
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun toast(activity: Activity, message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }
}