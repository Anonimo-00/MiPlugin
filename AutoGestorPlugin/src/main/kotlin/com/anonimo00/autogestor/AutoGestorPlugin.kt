package com.anonimo00.autogestor

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

/**
 * Gestor automatico de descargas de CloudStream.
 *
 * Vigila lo que se esta reproduciendo y, segun lo configurado:
 *
 *  - **borra** los episodios ya vistos (al instante, o conservando los
 *    ultimos N para poder volver atras si se pierden en la historia);
 *  - **predescarga** los siguientes episodios de la serie (1-3) mientras se
 *    ve el actual, para que esten listos cuando terminen.
 *
 * Las dos partes se pueden desactivar por separado. El borrado es una
 * operacion local (funciona sin internet); la predescarga solo se lanza con
 * conexion (y nunca descarga nada que ya este descargado o en cola).
 *
 * El ajuste se abre desde los ajustes del plugin (icono de engranaje).
 */
@CloudstreamPlugin
class AutoGestorPlugin : Plugin() {

    private var monitor: AutoMonitor? = null

    override fun load(context: Context) {
        // `load` puede repetirse si CloudStream recarga el plugin: primero se
        // libera la instancia anterior.
        detach()
        val app = context.applicationContext
        Log.i(TAG, "Plugin cargado (${app.javaClass.name})")
        val settings = AutoSettings(app)
        openSettings = { ctx -> SettingsScreen.show(ctx, settings) }
        monitor = AutoMonitor(app, settings).also { it.start() }
    }

    override fun beforeUnload() {
        detach()
    }

    private fun detach() {
        monitor?.stop()
        monitor = null
        openSettings = null
    }

    private companion object {
        const val TAG = "AutoGestor"
    }
}
