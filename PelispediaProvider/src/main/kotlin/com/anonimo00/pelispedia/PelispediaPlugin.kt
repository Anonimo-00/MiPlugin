package com.anonimo00.pelispedia

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class PelispediaPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(PelispediaProvider())
    }
}
