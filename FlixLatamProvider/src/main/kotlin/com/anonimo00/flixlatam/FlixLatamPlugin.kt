package com.anonimo00.flixlatam

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FlixLatamPlugin : Plugin() {
    override fun load(context: Context) {
        // El WebView que resuelve los reproductores bloqueados por Cloudflare
        // necesita el contexto de Android (y la Activity actual para poder
        // adjuntarse a una ventana).
        FlixLatamWeb.attach(context)
        registerMainAPI(FlixLatamProvider())
    }

    /** Destruye el WebView cuando CloudStream recarga o descarga el plugin. */
    override fun beforeUnload() {
        FlixLatamWeb.release()
    }
}