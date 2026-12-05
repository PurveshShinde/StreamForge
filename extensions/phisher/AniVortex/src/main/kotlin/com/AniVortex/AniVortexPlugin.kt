/*
 * Reconstructed Kotlin module derived from AniVortex.cs3 (v17, GPLv3-or-later).
 * Original author attribution: Phisher98.
 */
package com.AniVortex

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.phisher98.net.TmdbFallback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@CloudstreamPlugin
class AniVortexPlugin : Plugin() {

    override fun load(context: Context) {
        TmdbFallback.install()
        registerMainAPI(AniVortexProvider())

        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                if (AniVortexRegistration.hasCredentials()) {
                    AniVortexRegistration.syncInstallationPush(force = true)
                }
            }.onFailure { e ->
                Log.w("AniVortexReg", "Launch heartbeat failed: ${e.message}")
            }
        }

        openSettings = { ctx ->
            runCatching {
                AniVortexSettingsDialog.show(ctx)
            }.onFailure { it.printStackTrace() }
        }
    }
}
