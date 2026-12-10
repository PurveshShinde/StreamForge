package com.purveshshinde.streamforge.movibox

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MoviBoxPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(MoviBoxProvider())
    }
}
