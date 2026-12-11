package com.purveshshinde.streamforge.vegamovies

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VegaMoviesPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(VegaMoviesProvider())
        this.openSettings = { ctx: Context ->
            VegaMoviesSettings.show(ctx)
        }
    }
}
