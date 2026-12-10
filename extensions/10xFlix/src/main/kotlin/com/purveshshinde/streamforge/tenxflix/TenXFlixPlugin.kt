package com.purveshshinde.streamforge.tenxflix

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class TenXFlixPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(TenXFlixProvider())
    }
}
