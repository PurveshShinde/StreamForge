package com.purveshshinde.streamforge.movies4u

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class Movies4uPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Movies4uProvider())
    }
}
