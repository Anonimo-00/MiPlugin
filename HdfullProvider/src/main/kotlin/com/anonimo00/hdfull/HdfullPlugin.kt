package com.anonimo00.hdfull

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

/**
 * hdfull necesita una cuenta, asi que la extension expone un panel de ajustes
 * (el boton que CloudStream muestra junto a la extension) para escribir el
 * usuario y la contrasena.
 */
@CloudstreamPlugin
class HdfullPlugin : Plugin() {
    private var provider: HdfullProvider? = null

    override fun load(context: Context) {
        provider?.close()
        val loadedProvider = HdfullProvider(context)
        provider = loadedProvider
        registerMainAPI(loadedProvider)
        openSettings = { ctx -> loadedProvider.openSettings(ctx) }
    }

    override fun beforeUnload() {
        provider?.close()
        provider = null
    }
}
