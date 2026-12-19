package com.anonimo00.dlnacaster.ui

import android.app.Activity
import android.util.Log

/**
 * Adaptador opcional para la Activity interna de CloudStream.
 *
 * `CommonActivity` no forma parte de la API publica del plugin. El acceso
 * reflexivo se aisla aqui para que el resto de la interfaz dependa solo de
 * los callbacks de `Application.ActivityLifecycleCallbacks`. Si una version
 * futura cambia el nombre o elimina el singleton, unicamente se pierde este
 * fallback: el plugin sigue funcionando con la Activity observada.
 */
internal object CloudStreamActivityAdapter {

    private const val TAG = "DlnaCaster"

    /** Activity activa de CloudStream, o null si no se puede obtener. */
    fun currentActivity(): Activity? = runCatching {
        val clazz = Class.forName("com.lagradost.cloudstream3.CommonActivity")
        val instance = clazz.getField("INSTANCE").get(null)
        clazz.getMethod("getActivity").invoke(instance) as? Activity
    }.onFailure {
        Log.d(TAG, "CloudStream no expone CommonActivity: se usa la Activity observada")
    }.getOrNull()
}
