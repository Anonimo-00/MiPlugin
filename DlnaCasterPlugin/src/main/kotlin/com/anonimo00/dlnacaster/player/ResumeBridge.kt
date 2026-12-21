package com.anonimo00.dlnacaster.player

import android.util.Log

/**
 * Puente con el "continuar viendo" y el "reproducido" de CloudStream.
 *
 * CloudStream guarda por episodio (en `DataStoreHelper`):
 *
 *  - la posicion y la duracion (`setViewPos`), de donde sale el "continuar
 *    viendo" del movil;
 *  - el ultimo episodio visto (`setLastWatched`, con umbral del 90% de la
 *    duracion);
 *  - el estado de reproducido (`setVideoWatchState`).
 *
 * El propio reproductor lo alimenta cada pocos segundos desde
 * `playerPositionChanged`. Este puente hace lo mismo con la posicion que
 * reporta la television, asi que lo que se ve en la TV cuenta como progreso:
 * al volver al movil se continua donde lo dejo la tele y los episodios
 * terminados en la TV aparecen como reproducidos.
 *
 * Todo se hace por reflexion con `runCatching`: `DataStoreHelper` es interno
 * de CloudStream y puede cambiar de una version a otra. Si algo falla, la
 * transmision sigue funcionando y simplemente no se escribe el progreso.
 */
object ResumeBridge {

    private const val TAG = "DlnaCaster"

    /** Umbral (ms del final) a partir del cual el episodio cuenta como visto. */
    private const val WATCHED_THRESHOLD_MS = 30_000L

    /** Evita repetir en el log el mismo fallo una y otra vez. */
    private val warned = mutableSetOf<String>()

    private fun warnOnce(key: String, message: String) {
        if (warned.add(key)) Log.w(TAG, message)
    }

    /**
     * Posicion (ms) que CloudStream tiene guardada para [episodeId], o null
     * si no hay nada guardado (episodio nuevo) o no se pudo leer.
     */
    fun readPosition(episodeId: Int?): Long? {
        if (episodeId == null) return null
        val helper = datastore() ?: return null
        return runCatching {
            val method = helper.javaClass.methods.firstOrNull {
                it.name == "getViewPos" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == Integer::class.java
            } ?: run {
                warnOnce("getViewPos", "getViewPos no existe en DataStoreHelper")
                return null
            }
            val posDur = method.invoke(helper, episodeId) ?: return null
            readLongField(posDur, "pos") ?: readLongMethod(posDur, "getPos")
        }.getOrNull()
    }

    /**
     * Guarda el progreso visto en la TV como si se viera en el movil:
     * posicion, duracion, "ultimo visto" y siguiente episodio.
     *
     * [currentMeta] y [nextMeta] son los objetos de metadata que usa el
     * propio reproductor (`ResultEpisode` y companhia); se pasan tal cual a
     * `setViewPosAndResume`, que sabe interpretarlos.
     *
     * @return true si la escritura se hizo (false si no hay episodio o falla).
     */
    fun writeProgress(
        episodeId: Int?,
        positionMs: Long,
        durationMs: Long,
        currentMeta: Any?,
        nextMeta: Any?,
    ): Boolean {
        if (episodeId == null || durationMs <= 0) return false
        val helper = datastore() ?: return false
        return runCatching {
            val method = helper.javaClass.methods.firstOrNull {
                it.name == "setViewPosAndResume" && it.parameterCount == 5
            } ?: run {
                warnOnce("setViewPosAndResume", "setViewPosAndResume no existe en DataStoreHelper")
                return false
            }
            method.invoke(
                helper,
                episodeId,
                positionMs,
                durationMs,
                currentMeta,
                nextMeta,
            )
            true
        }.getOrElse {
            warnOnce("writeProgress", "No se pudo escribir el progreso: ${it.message}")
            false
        }
    }

    /** Marca el episodio como reproducido (cerca del final de la TV). */
    fun markWatched(episodeId: Int?): Boolean {
        if (episodeId == null) return false
        val helper = datastore() ?: return false
        return runCatching {
            val setter = helper.javaClass.methods.firstOrNull {
                it.name == "setVideoWatchState" && it.parameterCount == 2
            } ?: run {
                warnOnce("setVideoWatchState", "setVideoWatchState no existe en DataStoreHelper")
                return false
            }
            val enumClass = Class.forName("com.lagradost.cloudstream3.ui.result.VideoWatchState")
            val watched = enumClass.enumConstants?.firstOrNull {
                it.toString().endsWith("Watched")
            } ?: return false
            setter.invoke(helper, episodeId, watched)
            true
        }.getOrElse {
            warnOnce("markWatched", "No se pudo marcar como visto: ${it.message}")
            false
        }
    }

    /** true si la posicion esta lo bastante cerca del final para marcar visto. */
    fun isNearEnd(positionMs: Long, durationMs: Long): Boolean =
        durationMs > 0 && positionMs >= durationMs - WATCHED_THRESHOLD_MS

    /**
     * Instancia del object `DataStoreHelper` de CloudStream.
     *
     * Las funciones de un `object` de Kotlin son metodos de instancia
     * accesibles a traves del campo estatico `INSTANCE`.
     */
    private fun datastore(): Any? = runCatching {
        val clazz = Class.forName("com.lagradost.cloudstream3.utils.DataStoreHelper")
        val instanceField = clazz.getDeclaredField("INSTANCE")
        instanceField.isAccessible = true
        instanceField.get(null)
    }.getOrElse {
        warnOnce("datastore", "DataStoreHelper no esta disponible: ${it.message}")
        null
    }

    private fun readLongField(target: Any, name: String): Long? = runCatching {
        var clazz: Class<*>? = target.javaClass
        while (clazz != null) {
            val field = clazz.declaredFields.firstOrNull { it.name == name }
            if (field != null) {
                field.isAccessible = true
                return field.get(target) as? Long
            }
            clazz = clazz.superclass
        }
        null
    }.getOrNull()

    private fun readLongMethod(target: Any, name: String): Long? = runCatching {
        target.javaClass.methods.firstOrNull {
            it.name == name && it.parameterCount == 0
        }?.invoke(target) as? Long
    }.getOrNull()
}