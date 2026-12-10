package com.purveshshinde.streamforge.moviesmod

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MoviesModPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(MoviesModProvider())
    }
}
