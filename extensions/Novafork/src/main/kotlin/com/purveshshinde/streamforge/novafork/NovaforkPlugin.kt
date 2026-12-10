package com.purveshshinde.streamforge.novafork

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NovaforkPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(NovaforkProvider())
    }
}
