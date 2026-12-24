package com.anonimo00.listas

import android.util.Log
import com.lagradost.cloudstream3.APIHolder

/**
 * Mantiene el "visto" en sincronía entre los items de una lista y el
 * contenido original.
 *
 * CloudStream guarda el estado de visto por **id de episodio**
 * (`VideoWatchState` en `DataStoreHelper`). El id se calcula como
 * `parentId + temporada * 100000 + episodio + 1`, donde `parentId` es el
 * hashCode de la url del contenido sin el `mainUrl` del proveedor ni las
 * barras (la misma formula que usa la app, validada por AutoGestor).
 *
 * `DataStoreHelper` y `VideoWatchState` viven en la app (no en la libreria
 * de plugins), asi que se accede por reflexion: si una version futura de
 * CloudStream cambia esa estructura, se degrada sin crash (el visto de la
 * lista propia sigue funcionando).
 */
object WatchedSync {

    private const val TAG = "MisListas"

    /**
     * Id del episodio original (o de la pelicula entera si no se conoce
     * temporada/episodio). [contentUrl] debe ser la pagina del contenido del
     * que sale el id: la de la SERIE para los episodios (el id se calcula
     * desde la ficha de la serie, no desde la del capitulo) y la de la
     * pelicula para estas.
     */
    fun originalId(mainUrl: String, contentUrl: String, season: Int?, episode: Int?): Int {
        val parentId = contentUrl.replace(mainUrl, "").replace("/", "").hashCode()
        return if (season != null && episode != null) {
            parentId + season * 100_000 + episode + 1
        } else {
            parentId
        }
    }

    /**
     * Id del episodio sintético de una lista: las listas se sirven como
     * series con temporada 1 y el numero de cada item es su posicion + 1
     * (ver [PlaylistsProvider.load]).
     */
    fun playlistEpisodeId(playlistId: String, index: Int): Int {
        val parentId = PlaylistUrls.playlistUrl(playlistId)
            .replace(PlaylistUrls.BASE, "")
            .replace("/", "")
            .hashCode()
        return parentId + 1 * 100_000 + (index + 1) + 1
    }

    /**
     * Marca o desmarca el contenido ORIGINAL como visto (mejor esfuerzo).
     *
     * Los episodios necesitan la url de la serie ([PlaylistItem.seriesUrl])
     * y su temporada/episodio; los items antigos sin ese dato se omiten
     * (marcar el id equivocado veria "visto" un episodio ajeno).
     */
    fun setOriginalWatched(item: PlaylistItem, watched: Boolean) {
        val site = item.site ?: return
        val contentUrl = when (item.kind) {
            ItemKind.PELICULA -> item.seriesUrl ?: item.siteUrl
            else -> item.seriesUrl?.takeIf { item.season != null && item.episode != null }
        }
        if (contentUrl.isNullOrBlank()) {
            Log.d(TAG, "Item sin url de serie: el visto no se sincroniza con el original")
            return
        }
        val mainUrl = runCatching { APIHolder.getApiFromNameNull(site)?.mainUrl }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return
        setVideoWatchState(originalId(mainUrl, contentUrl, item.season, item.episode), watched)
    }

    /** Marca/desmarca el episodio sintético de una lista. */
    fun setPlaylistEpisodeWatched(playlistId: String, index: Int, watched: Boolean) {
        setVideoWatchState(playlistEpisodeId(playlistId, index), watched)
    }

    /**
     * Al quitar un item de una lista su marca de visto se va con el: la
     * sintética (su posicion puede recaer en otro item despues de
     * reordenar) y la del contenido original (pedido explicito del usuario).
     */
    fun onItemRemoved(playlist: Playlist, item: PlaylistItem, index: Int) {
        setPlaylistEpisodeWatched(playlist.id, index, false)
        setOriginalWatched(item, false)
    }

    private fun setVideoWatchState(id: Int, watched: Boolean) {
        runCatching {
            val helper = Class.forName("com.lagradost.cloudstream3.utils.DataStoreHelper")
            val instance = helper.getField("INSTANCE").get(null)
            val stateClass = Class.forName("com.lagradost.cloudstream3.ui.result.VideoWatchState")
            val wanted = if (watched) "Watched" else "None"
            val constant = stateClass.enumConstants.firstOrNull {
                (it as Enum<*>).name == wanted
            } ?: return
            val method = helper.methods.firstOrNull { it.name == "setVideoWatchState" } ?: return
            method.invoke(instance, id, constant)
        }.onFailure {
            Log.d(TAG, "No se pudo escribir el estado de visto: ${it.message}")
        }
    }
}
