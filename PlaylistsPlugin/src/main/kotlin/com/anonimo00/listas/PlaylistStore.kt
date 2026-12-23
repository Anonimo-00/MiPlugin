package com.anonimo00.listas

import android.content.Context
import android.util.Log
import com.fasterxml.jackson.core.type.TypeReference
import com.lagradost.cloudstream3.mapper
import java.util.UUID

/**
 * Persistencia de las listas en las preferencias de la aplicacion.
 *
 * Se guarda un unico JSON con todas las listas (son datos pequenos: basta
 * para decenas de listas con cientos de items). Cada mutacion reescribe el
 * fichero completo, igual que hacen las preferencias de CloudStream.
 *
 * Si el JSON no se puede leer (version antigua, fichero corrupto) se
 * empieza de cero en vez de crashear: las listas son un gusto personal y
 * no pueden tumbar la app.
 */
class PlaylistStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Un candado evita que dos dialogos reordenen/guarden a la vez. */
    private val lock = Any()

    /** Todas las listas, de la mas reciente a la mas antigua. */
    fun list(): List<Playlist> = synchronized(lock) {
        read().sortedByDescending { it.createdAt }
    }

    fun get(id: String): Playlist? = synchronized(lock) {
        read().firstOrNull { it.id == id }
    }

    /** Crea una lista vacia y la devuelve. */
    fun create(name: String): Playlist {
        val playlist = Playlist(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "Lista" },
            createdAt = System.currentTimeMillis(),
        )
        synchronized(lock) {
            write(read() + playlist)
        }
        return playlist
    }

    fun rename(id: String, name: String) = mutate(id) { playlist ->
        playlist.copy(name = name.trim().ifBlank { playlist.name })
    }

    /** Cambia la descripcion (personalizacion); vaciarla la deja en null. */
    fun setDescription(id: String, description: String) = mutate(id) { playlist ->
        playlist.copy(description = description.trim().ifBlank { null })
    }

    fun delete(id: String) = synchronized(lock) {
        write(read().filterNot { it.id == id })
        invalidateLoadCache()
    }

    /** Anade un item al final de la lista. */
    fun addItem(playlistId: String, item: PlaylistItem) = mutate(playlistId) { playlist ->
        playlist.copy(items = playlist.items + item)
    }

    fun removeItem(playlistId: String, itemId: String) = mutate(playlistId) { playlist ->
        playlist.copy(items = playlist.items.filterNot { it.id == itemId })
    }

    /**
     * Guarda la portada de un item existente (el backfill de los items
     * antigos que se anadieron antes de guardarla). Si la portada ya no
     * cambia, no reescribe nada.
     */
    fun updateItemPoster(playlistId: String, itemId: String, posterUrl: String) =
        mutate(playlistId) { playlist ->
            val items = playlist.items.map {
                if (it.id == itemId && it.posterUrl.isNullOrBlank()) {
                    it.copy(posterUrl = posterUrl)
                } else {
                    it
                }
            }
            playlist.copy(items = items)
        }

    /**
     * Marca un item como visto (cuando su reproduccion desde la lista
     * termino). Si ya estaba visto, no cambia nada.
     */
    fun markWatched(playlistId: String, itemId: String, at: Long = System.currentTimeMillis()) =
        mutate(playlistId) { playlist ->
            playlist.copy(items = playlist.items.map {
                if (it.id == itemId && it.watchedAt == null) it.copy(watchedAt = at) else it
            })
        }

    /** Quita la marca de visto de un item. */
    fun clearWatched(playlistId: String, itemId: String) = mutate(playlistId) { playlist ->
        playlist.copy(items = playlist.items.map {
            if (it.id == itemId && it.watchedAt != null) it.copy(watchedAt = null) else it
        })
    }

    /** Mueve un item [delta] posiciones (positivo = hacia abajo). */
    fun moveItem(playlistId: String, itemId: String, delta: Int) = mutate(playlistId) { playlist ->
        val items = playlist.items.toMutableList()
        val from = items.indexOfFirst { it.id == itemId }
        val to = from + delta
        if (from >= 0 && to in items.indices) {
            items.add(to, items.removeAt(from))
        }
        playlist.copy(items = items)
    }

    private fun mutate(playlistId: String, transform: (Playlist) -> Playlist) {
        synchronized(lock) {
            val all = read()
            val index = all.indexOfFirst { it.id == playlistId }
            if (index < 0) {
                Log.w(TAG, "No existe la lista $playlistId")
                return
            }
            // read() puede devolver una lista inmutable (viene de Jackson):
            // se reconstruye en lugar de asignar por indice.
            write(
                all.mapIndexed { position, playlist ->
                    if (position == index) transform(playlist) else playlist
                },
            )
            invalidateLoadCache()
        }
    }

    /**
     * CloudStream guarda el resultado de `load()` 10 minutos por
     * proveedor+url (la cache de `APIRepository`). Si se anade o quita un
     * item y la lista se reabre dentro de esa ventana, la app ensena datos
     * antigos y solo un reinicio los limpiaba. Cada mutacion del store
     * borra por reflejo nuestras entradas de esa cache, asi al reabrir la
     * lista se ve lo nuevo al instante. Si una version futura de la app
     * cambia esa estructura interna, se degrada sin daño: la cache
     * caduca sola a los 10 minutos.
     */
    private fun invalidateLoadCache() {
        runCatching {
            val repoClass = Class.forName("com.lagradost.cloudstream3.ui.APIRepository")
            val companion = repoClass.getField("Companion").get(null)
            val field = companion.javaClass.getDeclaredField("cache")
            field.isAccessible = true
            val cache = field.get(companion) as? MutableList<Any?> ?: return
            synchronized(cache) {
                // filterNotNull: las entradas nunca son null, pero la lista
                // es de Any? y el compilador exige descartarlos antes de
                // tocarlas por reflejo.
                val stale = cache.filterNotNull().filter { entry ->
                    runCatching {
                        val hashField = entry.javaClass.getDeclaredField("hash")
                        hashField.isAccessible = true
                        val hash = hashField.get(entry) as? Pair<*, *>
                        (hash?.second as? String)?.startsWith(PlaylistUrls.BASE) == true
                    }.getOrDefault(false)
                }
                if (stale.isNotEmpty()) cache.removeAll(stale)
            }
        }.onFailure {
            Log.d(TAG, "No se pudo invalidar la cache de carga: ${it.message}")
        }
    }

    private fun read(): List<Playlist> = runCatching {
        val json = prefs.getString(KEY_PLAYLISTS, null) ?: return emptyList()
        val parsed = mapper.readValue(json, object : TypeReference<PlaylistFile>() {})
        parsed.playlists
    }.getOrElse {
        Log.w(TAG, "No se pudieron leer las listas: ${it.message}")
        emptyList()
    }

    private fun write(playlists: List<Playlist>) {
        runCatching {
            val json = mapper.writeValueAsString(PlaylistFile(playlists = playlists))
            prefs.edit().putString(KEY_PLAYLISTS, json).apply()
        }.onFailure {
            Log.w(TAG, "No se pudieron guardar las listas: ${it.message}")
        }
    }

    private companion object {
        const val TAG = "MisListas"
        const val PREFS_NAME = "mis_listas"
        const val KEY_PLAYLISTS = "playlists_v1"
    }
}