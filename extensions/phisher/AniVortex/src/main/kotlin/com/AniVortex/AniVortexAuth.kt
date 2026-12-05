/*
 * Reconstructed Kotlin module derived from AniVortex.cs3 (v17, GPLv3-or-later).
 * Original author attribution: Phisher98.
 */
package com.AniVortex

import android.util.Base64
import com.lagradost.cloudstream3.CloudStreamApp
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Locale
import java.util.UUID

object AniVortexAuth {

    private const val EMPTY_BODY_SHA256 =
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    private val revokedInstallIds = mutableSetOf(
        "bb318836-f481-4ff9-89ff-8e6f980263b1",
        "b0e13a35-06d9-48ea-a5f2-d86477c79514"
    )

    @Volatile
    private var cachedKeyB64: String? = null

    @Volatile
    private var cachedPrivateKey: PrivateKey? = null

    private fun stored(key: String): String? =
        runCatching { CloudStreamApp.getKey<String>(key)?.takeIf { it.isNotBlank() } }.getOrNull()

    val installationId: String
        get() = stored("ANIVORTEX_INSTALL_ID")?.takeUnless { revokedInstallIds.contains(it) }.orEmpty()

    val keyId: String
        get() = stored("ANIVORTEX_KEY_ID").orEmpty()

    private val privateKeyB64: String
        get() = stored("ANIVORTEX_PRIVATE_KEY").orEmpty()

    fun hasValidCredentials(): Boolean =
        installationId.isNotBlank() &&
            keyId.isNotBlank() &&
            (AniVortexRegistration.getKeystorePrivateKey() != null || privateKeyB64.isNotBlank())

    fun markCurrentCredentialsInvalid() {
        stored("ANIVORTEX_INSTALL_ID")?.let { revokedInstallIds.add(it) }
        runCatching {
            CloudStreamApp.setKey("ANIVORTEX_INSTALL_ID", "")
            CloudStreamApp.setKey("ANIVORTEX_KEY_ID", "")
            CloudStreamApp.setKey("ANIVORTEX_PRIVATE_KEY", "")
            CloudStreamApp.setKey("ANIVORTEX_USE_KEYSTORE", false)
        }
        invalidateCache()
    }

    fun invalidateCache() {
        cachedKeyB64 = null
        cachedPrivateKey = null
    }

    private fun getPrivateKey(): PrivateKey {
        AniVortexRegistration.getKeystorePrivateKey()?.let { return it }

        val currentB64 = privateKeyB64
        if (currentB64.isBlank()) {
            val reason = AniVortexRegistration.lastFailure
                ?: "no credentials stored, call AniVortexRegistration.ensureRegistered() first"
            throw IllegalStateException("AniVortex registration failed — $reason")
        }

        if (cachedKeyB64 == currentB64 && cachedPrivateKey != null) {
            return cachedPrivateKey!!
        }

        val keyBytes = Base64.decode(currentB64, Base64.DEFAULT)
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
        cachedKeyB64 = currentB64
        cachedPrivateKey = key
        return key
    }

    fun buildHeaders(
        method: String = "GET",
        path: String,
        queryParams: Map<String, String> = emptyMap(),
        body: ByteArray? = null
    ): Pair<String, Map<String, String>> {
        val sortedQuery = if (queryParams.isEmpty()) {
            ""
        } else {
            queryParams.entries
                .sortedBy { it.key }
                .joinToString("&") { (k, v) ->
                    val encodedVal = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
                    "$k=$encodedVal"
                }
        }

        val currentInstallId = installationId
        val currentKeyId = keyId
        if (currentInstallId.isBlank() || currentKeyId.isBlank()) {
            val reason = AniVortexRegistration.lastFailure
                ?: "no credentials stored, call AniVortexRegistration.ensureRegistered() first"
            throw IllegalStateException("AniVortex registration failed — $reason")
        }

        val requestId = UUID.randomUUID().toString()
        val timestamp = (System.currentTimeMillis() / 1000L).toString()
        val bodySha256 = if (body != null && body.isNotEmpty()) sha256Hex(body) else EMPTY_BODY_SHA256
        val canonicalMessage = listOf(
            "ANIVORTEX-SIGNED-REQUEST-V1",
            currentInstallId,
            currentKeyId,
            timestamp,
            requestId,
            method.uppercase(Locale.ROOT),
            path,
            sortedQuery,
            bodySha256
        ).joinToString("\n")

        val signature = sign(canonicalMessage)
        val headers = mapOf(
            "user-agent" to "Dart/3.10 (dart:io)",
            "x-anivortex-installation-id" to currentInstallId,
            "x-anivortex-key-id" to currentKeyId,
            "x-anivortex-request-id" to requestId,
            "x-anivortex-timestamp" to timestamp,
            "x-anivortex-signature" to signature
        )
        return sortedQuery to headers
    }

    private fun sign(message: String): String {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(getPrivateKey())
        signer.update(message.toByteArray(Charsets.UTF_8))
        val derSig = signer.sign()
        return Base64.encodeToString(derSig, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            .trimEnd('=')
    }

    private fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
