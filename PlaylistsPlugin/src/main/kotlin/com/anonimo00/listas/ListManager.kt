package com.anonimo00.listas

import android.app.AlertDialog
import android.content.Context
import android.widget.EditText
import android.widget.Toast

/**
 * Gestor global de "Mis listas": la UI dedicada que abre el boton de ajustes
 * del plugin (openSettings). Un plugin de CloudStream no puede instalar sus
 * propias pantallas (el .cs3 no lleva manifest), pero si puede mostrar
 * dialogs con el Context que le pasa la app. Aqui se ven todas las listas
 * juntas y se gestionan (renombrar, descripcion, reordenar, borrar, crear)
 * sin entrar una a una desde su ficha.
 *
 * Usa dialogs con setItems: cada eleccion cierra el dialog anterior, asi que
 * nunca se apilan (siempre hay a lo sumo uno visible). Tras cada cambio se
 * vuelve a abrir el gestor para que se vea actualizado.
 */
object ListManager {

    /** Abre el gestor: todas las listas + crear una nueva. */
    fun show(context: Context, store: PlaylistStore) {
        val playlists = store.list()
        if (playlists.isEmpty()) {
            AlertDialog.Builder(context)
                .setTitle("Mis listas")
                .setMessage(
                    "Aun no hay listas. Anade contenido desde cualquier " +
                        "pelicula/serie (boton \"+ Lista\") o crea una ahora.",
                )
                .setPositiveButton("Nueva lista") { _, _ -> newList(context, store) }
                .setNegativeButton("Cerrar", null)
                .show()
            return
        }
        val labels = playlists.map { "${it.name}  (${it.items.size})" }.toMutableList()
        labels += "+ Nueva lista"
        AlertDialog.Builder(context)
            .setTitle("Mis listas")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < playlists.size) showListMenu(context, store, playlists[which])
                else newList(context, store)
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun showListMenu(context: Context, store: PlaylistStore, playlist: Playlist) {
        val options = listOf(
            "Renombrar",
            "Cambiar descripcion",
            "Gestionar elementos (orden)",
            "Borrar lista",
        )
        AlertDialog.Builder(context)
            .setTitle(playlist.name)
            .setItems(options.toTypedArray()) { _, which ->
                when (which) {
                    0 -> askRename(context, store, playlist)
                    1 -> askDescription(context, store, playlist)
                    2 -> showItemsMenu(context, store, playlist)
                    3 -> confirmDelete(context, store, playlist)
                }
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun askRename(context: Context, store: PlaylistStore, playlist: Playlist) {
        val input = editText(context, playlist.name)
        AlertDialog.Builder(context)
            .setTitle("Renombrar")
            .setView(input)
            .setPositiveButton("Guardar") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isNotBlank()) store.rename(playlist.id, name)
                show(context, store)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun askDescription(context: Context, store: PlaylistStore, playlist: Playlist) {
        val input = editText(context, playlist.description.orEmpty())
        AlertDialog.Builder(context)
            .setTitle("Descripcion de \"${playlist.name}\"")
            .setView(input)
            .setPositiveButton("Guardar") { _, _ ->
                store.setDescription(playlist.id, input.text?.toString().orEmpty())
                show(context, store)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmDelete(context: Context, store: PlaylistStore, playlist: Playlist) {
        AlertDialog.Builder(context)
            .setTitle("Borrar lista")
            .setMessage("Se borra \"${playlist.name}\" y sus ${playlist.items.size} elementos.")
            .setPositiveButton("Borrar") { _, _ ->
                store.delete(playlist.id)
                toast(context, "Lista borrada")
                show(context, store)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showItemsMenu(context: Context, store: PlaylistStore, playlist: Playlist) {
        val fresh = store.get(playlist.id) ?: playlist
        val labels = fresh.items.mapIndexed { i, item ->
            "${i + 1}. ${ItemFactory.displayLabel(item)}" +
                (if (item.watchedAt != null) "  ✓" else "")
        }.toMutableList()
        labels += "Volver"
        AlertDialog.Builder(context)
            .setTitle("Elementos de \"${fresh.name}\"")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < fresh.items.size) {
                    showItemMenu(context, store, fresh, fresh.items[which], which)
                } else {
                    show(context, store)
                }
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun showItemMenu(
        context: Context,
        store: PlaylistStore,
        playlist: Playlist,
        item: PlaylistItem,
        index: Int,
    ) {
        val labels = mutableListOf<String>()
        if (index > 0) labels += "Subir"
        if (index < playlist.items.size - 1) labels += "Bajar"
        labels += "Borrar"
        labels += "Volver"
        AlertDialog.Builder(context)
            .setTitle(ItemFactory.displayLabel(item))
            .setMessage(
                item.kind.label + (if (item.watchedAt != null) " · Visto" else ""),
            )
            .setItems(labels.toTypedArray()) { _, which ->
                val action = labels[which]
                when (action) {
                    "Subir" -> store.moveItem(playlist.id, item.id, -1)
                    "Bajar" -> store.moveItem(playlist.id, item.id, 1)
                    "Borrar" -> {
                        // Al quitar el item se va su marca de visto, tambien
                        // la del contenido original (pedido explicito).
                        WatchedSync.onItemRemoved(playlist, item, index)
                        store.removeItem(playlist.id, item.id)
                    }
                }
                if (action == "Volver") {
                    showItemsMenu(context, store, playlist)
                } else {
                    val refreshed = store.get(playlist.id)
                    if (refreshed != null) showItemsMenu(context, store, refreshed)
                    else show(context, store)
                }
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun newList(context: Context, store: PlaylistStore) {
        val input = editText(context, "")
        AlertDialog.Builder(context)
            .setTitle("Nueva lista")
            .setView(input)
            .setPositiveButton("Crear") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isNotBlank()) {
                    store.create(name)
                    toast(context, "Lista creada: $name")
                }
                show(context, store)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun editText(context: Context, value: String): EditText =
        EditText(context).apply {
            setText(value)
            setSelection(value.length)
        }

    private fun toast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}