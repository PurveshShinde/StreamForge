package com.purveshshinde.streamforge.goojara

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class GoojaraPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(GoojaraProvider())
    }
}
