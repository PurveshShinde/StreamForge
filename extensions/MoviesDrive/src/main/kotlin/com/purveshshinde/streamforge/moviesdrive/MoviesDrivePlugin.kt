package com.purveshshinde.streamforge.moviesdrive

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MoviesDrivePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(MoviesDriveProvider())
    }
}
