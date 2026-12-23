package com.anonimo00.autogestor

import android.content.Context

/**
 * Ajustes persistidos e historial de episodios vistos.
 *
 *  - [deleteKeep]: -1 = borrado desactivado; 0 = borrar al instante tras
 *    verlo; N = conservar los N ultimos vistos (para poder volver atras).
 *  - [predescarga]: 0 = desactivada; N = predescargar los N siguientes.
 *
 * El historial de vistos es una lista ordenada (el mas reciente al final)
 * con los ids de episodio del que usa CloudStream para las descargas, de
 * modo que cruzar "visto" con "descargado" es una comparacion directa.
 */
class AutoSettings(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var deleteKeep: Int
        get() = prefs.getInt(KEY_DELETE, DEF_DELETE)
        set(value) {
            prefs.edit().putInt(KEY_DELETE, value).apply()
        }

    var predescarga: Int
        get() = prefs.getInt(KEY_PREDL, DEF_PREDL)
        set(value) {
            prefs.edit().putInt(KEY_PREDL, value).apply()
        }

    /** Ids de episodios vistos, del mas antiguo al mas reciente. */
    fun vistos(): List<Int> =
        prefs.getString(KEY_VISTOS, "").orEmpty()
            .split(",")
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it > 0 }

    /** Anota un episodio como visto (moverlo al final si ya estaba). */
    fun addVisto(id: Int) {
        if (id <= 0) return
        val list = vistos().toMutableList()
        list.remove(id)
        list.add(id)
        val trimmed = if (list.size > MAX_VISTOS) list.takeLast(MAX_VISTOS) else list
        prefs.edit().putString(KEY_VISTOS, trimmed.joinToString(",")).apply()
    }

    fun limpiarVistos() {
        prefs.edit().remove(KEY_VISTOS).apply()
    }

    companion object {
        private const val PREFS = "auto_gestor"
        private const val KEY_DELETE = "delete_keep"
        private const val KEY_PREDL = "predescarga"
        private const val KEY_VISTOS = "vistos"

        const val DEF_DELETE = -1
        const val DEF_PREDL = 0

        /** Evita un historial desmedido (son ids pequenos; sobra). */
        private const val MAX_VISTOS = 300

        fun deleteLabel(value: Int): String = when (value) {
            -1 -> "Desactivado"
            0 -> "Al instante tras verlo"
            1 -> "Conservar el ultimo visto"
            else -> "Conservar los $value ultimos vistos"
        }

        fun predlLabel(value: Int): String = when (value) {
            0 -> "Desactivada"
            1 -> "1 episodio siguiente"
            else -> "$value episodios siguientes"
        }
    }
}
