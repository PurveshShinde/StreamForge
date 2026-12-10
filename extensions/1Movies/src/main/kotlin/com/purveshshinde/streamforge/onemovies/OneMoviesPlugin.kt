package com.purveshshinde.streamforge.onemovies

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class OneMoviesPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(OneMoviesProvider())
    }
}
