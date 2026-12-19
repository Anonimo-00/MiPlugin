package com.anonimo00.sololatino

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class SoloLatinoPlugin : Plugin() {
    override fun load(context: Context) {
        // El navegador necesita un contexto de Android para poder pedir las
        // paginas del sitio (Cloudflare no deja pasar a los clientes que no
        // son navegadores).
        SoloLatinoWeb.attach(context)
        registerMainAPI(SoloLatinoProvider())
    }

    /** Destruye el WebView cuando CloudStream recarga o descarga el plugin. */
    override fun beforeUnload() {
        SoloLatinoWeb.release()
    }
}
