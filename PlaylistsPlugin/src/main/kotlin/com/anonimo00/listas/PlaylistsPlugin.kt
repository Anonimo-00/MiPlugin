package com.anonimo00.listas

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

/**
 * Plugin de listas de reproduccion.
 *
 * Registra dos cosas:
 *
 *  - [PlaylistsProvider]: la pestana "Mis Listas" (busqueda y pagina
 *    principal con las listas guardadas, cada una como una serie sintetica
 *    cuyos episodios son los items de la lista en su orden);
 *  - [AddToPlaylistHook]: el boton "Lista" del reproductor para anadir lo
 *    que se esta viendo a una lista y para gestionarlas.
 *
 * Las listas se resuelven con prioridad a lo descargado y, si no, se
 * re-resuelven en el site original usando las instancias de proveedor que
 * CloudStream ya tiene cargadas. Como el resultado son enlaces normales del
 * reproductor, el boton DLNA de DlnaCaster funciona sobre las listas sin
 * cambios adicionales.
 *
 * [WatchedMonitor] marca como vistos los items cuando su reproduccion desde
 * una lista termina (en la lista y en el contenido original).
 */
@CloudstreamPlugin
class PlaylistsPlugin : Plugin() {

    private var hook: AddToPlaylistHook? = null
    private var watchedMonitor: WatchedMonitor? = null

    override fun load(context: Context) {
        // `load` puede repetirse si CloudStream recarga el plugin: primero se
        // libera la instancia anterior.
        detach()
        val app = context.applicationContext
        Log.i("MisListas", "Plugin de listas cargado")
        val store = PlaylistStore(app)
        registerMainAPI(PlaylistsProvider(app, store))
        // Boton de ajustes del plugin: gestor dedicado de todas las listas.
        openSettings = { ctx -> ListManager.show(ctx, store) }
        hook = AddToPlaylistHook(app, store).also { it.start() }
        watchedMonitor = WatchedMonitor(app, store).also { it.start() }
    }

    override fun beforeUnload() {
        detach()
    }

    private fun detach() {
        hook?.stop()
        hook = null
        watchedMonitor?.stop()
        watchedMonitor = null
        openSettings = null
    }
}