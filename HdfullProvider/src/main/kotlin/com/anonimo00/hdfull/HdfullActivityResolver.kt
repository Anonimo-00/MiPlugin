package com.anonimo00.hdfull

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.util.Log

/**
 * Resuelve una Activity segura para mostrar el dialogo de credenciales.
 *
 * CloudStream carga plugins con un contexto de aplicacion en segundo plano.
 * `AlertDialog` necesita una Activity, por que se usa primero la Activity que
 * llega en el callback y, como fallback, el singleton interno `CommonActivity`
 * (accedido por reflexion para no depender de su API publica).
 */
internal object HdfullActivityResolver {
    private const val TAG = "HDFull"

    fun currentActivity(fallback: Context? = null): Activity? {
        val fromContext = fallback?.findActivity()
        if (isUsable(fromContext)) return fromContext

        val reflected = runCatching {
            val clazz = Class.forName("com.lagradost.cloudstream3.CommonActivity")
            val instance = clazz.getField("INSTANCE").get(null)
            clazz.getMethod("getActivity").invoke(instance) as? Activity
        }.onFailure {
            Log.d(TAG, "CloudStream no expone CommonActivity; no se puede abrir el login")
        }.getOrNull()
        return reflected.takeIf(::isUsable)
    }

    fun isUsable(activity: Activity?): Boolean {
        if (activity == null) return false
        if (activity.isFinishing) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1 || !activity.isDestroyed
    }

    private fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> if (baseContext === this) null else baseContext.findActivity()
        else -> null
    }
}
