/*
 * Reconstructed Kotlin module derived from AniVortex.cs3 (v17, GPLv3-or-later).
 * Original author attribution: Phisher98.
 */
package com.AniVortex

import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object AniVortexSettingsDialog {

    fun show(context: Context) {
        val registered = AniVortexRegistration.hasCredentials()
        val statusText = buildString {
            appendLine("Registration status: ${if (registered) "Registered" else "Not registered"}")
            if (registered) {
                appendLine("Installation ID: ${AniVortexAuth.installationId}")
                appendLine("Key ID: ${AniVortexAuth.keyId}")
            }
            AniVortexRegistration.lastFailure?.let {
                appendLine("Last error: $it")
            }
        }

        AlertDialog.Builder(context)
            .setTitle("AniVortex Settings")
            .setMessage(statusText)
            .setPositiveButton("Re-register") { _, _ ->
                CoroutineScope(Dispatchers.IO).launch {
                    val ok = AniVortexRegistration.reRegister()
                    withContext(Dispatchers.Main) {
                        val msg = if (ok) "AniVortex registered successfully" else (AniVortexRegistration.lastFailure ?: "Registration failed")
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNeutralButton("Clear Credentials") { _, _ ->
                AniVortexAuth.markCurrentCredentialsInvalid()
                AniVortexRegistration.clearKeystoreKey()
                Toast.makeText(context, "AniVortex credentials cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
