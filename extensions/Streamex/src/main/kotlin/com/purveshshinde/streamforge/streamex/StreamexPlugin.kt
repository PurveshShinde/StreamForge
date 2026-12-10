package com.purveshshinde.streamforge.streamex

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class StreamexPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(StreamexProvider())
    }
}
