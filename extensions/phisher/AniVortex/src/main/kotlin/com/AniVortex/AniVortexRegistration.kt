/*
 * Reconstructed Kotlin module derived from AniVortex.cs3 (v17, GPLv3-or-later).
 * Original author attribution: Phisher98.
 */
package com.AniVortex

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object AniVortexRegistration {

    private const val TAG = "AniVortexReg"
    private const val BASE_URL = "https://api.anivortex.in"
    private const val KEYSTORE_ALIAS = "anivortex_install_signing_v1"
    private const val KEY_ALIAS_DER_CN = "Android Keystore Key"
    private const val REGISTER_PREFIX = "ANIVORTEX-INSTALL-REGISTER-V1"

    private val regHeaders = mapOf(
        "user-agent" to "Dart/3.10 (dart:io)",
        "content-type" to "application/json",
        "accept" to "application/json"
    )

    private val mutex = Mutex()
    private val pushSyncMutex = Mutex()

    @Volatile
    var lastFailure: String? = null
        private set

    @Volatile
    private var lastAttemptMs: Long = 0L

    @Volatile
    private var rateLimitUntilMs: Long = 0L

    private enum class RegOutcome {
        SUCCESS,
        RATE_LIMITED,
        SERVER_REJECTED,
        FAILED
    }

    private data class ChallengeResponse(
        @JsonProperty("challenge_id") val challengeId: String? = null,
        @JsonProperty("challenge") val challenge: String? = null,
        @JsonProperty("expires_at") val expiresAt: String? = null,
        @JsonProperty("server_time") val serverTime: String? = null
    )

    private data class RegisterResponse(
        @JsonProperty("installation_id") val installationId: String? = null,
        @JsonProperty("key_id") val keyId: String? = null,
        @JsonProperty("registered_at") val registeredAt: String? = null,
        @JsonProperty("server_time") val serverTime: String? = null
    )

    fun hasCredentials(): Boolean = AniVortexAuth.hasValidCredentials()

    fun clearKeystoreKey() {
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore")
            ks.load(null)
            if (ks.containsAlias(KEYSTORE_ALIAS)) {
                ks.deleteEntry(KEYSTORE_ALIAS)
            }
        }.onFailure {
            Log.w(TAG, "Failed to clear keystore key: ${it.message}")
        }
    }

    fun getKeystorePrivateKey(): PrivateKey? {
        val useKeystore = runCatching {
            CloudStreamApp.getKey<Boolean>("ANIVORTEX_USE_KEYSTORE") == true
        }.getOrDefault(false)
        if (!useKeystore) return null

        return runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore")
            ks.load(null)
            ks.getKey(KEYSTORE_ALIAS, null) as? PrivateKey
        }.getOrNull()
    }

    suspend fun ensureRegistered(): Boolean {
        if (hasCredentials()) return true
        return mutex.withLock {
            if (hasCredentials()) return@withLock true
            resolveCredentials()
        }
    }

    suspend fun reRegister(): Boolean = mutex.withLock {
        AniVortexAuth.markCurrentCredentialsInvalid()
        clearKeystoreKey()
        rateLimitUntilMs = 0L
        lastAttemptMs = 0L
        resolveCredentials()
    }

    private suspend fun resolveCredentials(): Boolean {
        val now = System.currentTimeMillis()
        if (now < rateLimitUntilMs) {
            val waitSec = ((rateLimitUntilMs - now) / 1000L).coerceAtLeast(1L)
            lastFailure = "Server rate-limited (HTTP 429: too many requests). Please wait $waitSec seconds before retrying."
            return false
        }
        lastAttemptMs = now

        val soft = performRegistration(attested = false, includeDeviceProps = false)
        if (soft == RegOutcome.SUCCESS) return true
        if (soft == RegOutcome.RATE_LIMITED) return false

        Log.i(TAG, "Software registration failed ($soft), attempting hardware attestation fallback...")
        val hw = performRegistration(attested = true, includeDeviceProps = true)
        return hw == RegOutcome.SUCCESS
    }

    private suspend fun performRegistration(attested: Boolean, includeDeviceProps: Boolean): RegOutcome {
        return try {
            Log.i(TAG, "Attempting registration flow (attested=$attested, deviceProps=$includeDeviceProps)...")

            val challengeBody = JSONObject().apply {
                put("platform", "android")
                put("package_name", "app.anivortex.mobile")
                put("version_name", "5.0.1")
                put("version_code", 503)
                if (includeDeviceProps) {
                    put("device_model", Build.MODEL ?: "Android")
                    put("device_brand", Build.BRAND ?: "Android")
                    put("android_sdk", Build.VERSION.SDK_INT)
                }
            }.toString()

            val jsonMedia = "application/json; charset=utf-8".toMediaType()
            val challengeRes = app.post(
                "$BASE_URL/api/v1/install/challenge",
                headers = regHeaders,
                requestBody = challengeBody.toRequestBody(jsonMedia)
            )
            if (challengeRes.code == 429) {
                val retryAfter = challengeRes.headers["retry-after"]?.toLongOrNull() ?: 60L
                rateLimitUntilMs = System.currentTimeMillis() + retryAfter * 1000L
                lastFailure = "Challenge rate-limited (HTTP 429: too many requests). Please wait $retryAfter seconds."
                return RegOutcome.RATE_LIMITED
            }
            if (challengeRes.code !in 200..299) {
                lastFailure = "Challenge failed (HTTP ${challengeRes.code}): ${challengeRes.text.take(200)}"
                return if (challengeRes.code in 400..499) RegOutcome.SERVER_REJECTED else RegOutcome.FAILED
            }

            val parsedChallenge = parseJson<ChallengeResponse>(challengeRes.text)
            val challengeId = parsedChallenge.challengeId
            val challenge = parsedChallenge.challenge
            if (challengeId.isNullOrBlank() || challenge.isNullOrBlank()) {
                lastFailure = "Invalid challenge response: ${challengeRes.text.take(200)}"
                return RegOutcome.FAILED
            }

            val privateKey: PrivateKey
            val publicKeyEncoded: ByteArray
            val certChainB64: List<String>
            var privateKeyB64 = ""

            if (attested && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                clearKeystoreKey()
                val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
                val builder = KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
                )
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setAttestationChallenge(challenge.toByteArray(Charsets.UTF_8))

                val kp = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        builder.setIsStrongBoxBacked(true)
                    }
                    kpg.initialize(builder.build())
                    kpg.generateKeyPair()
                } catch (e: Throwable) {
                    Log.w(TAG, "StrongBox unavailable (${e.message}), falling back to standard TEE KeyStore...")
                    val teeBuilder = KeyGenParameterSpec.Builder(
                        KEYSTORE_ALIAS,
                        KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
                    )
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setAttestationChallenge(challenge.toByteArray(Charsets.UTF_8))
                    kpg.initialize(teeBuilder.build())
                    kpg.generateKeyPair()
                }

                val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                val chain = ks.getCertificateChain(KEYSTORE_ALIAS)
                    ?: throw IllegalStateException("AndroidKeyStore returned no attestation chain")
                privateKey = kp.private
                publicKeyEncoded = kp.public.encoded
                certChainB64 = chain.map { Base64.encodeToString(it.encoded, Base64.NO_WRAP) }
            } else {
                val kpg = KeyPairGenerator.getInstance("EC")
                kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
                val kp = kpg.generateKeyPair()
                val ecPub = kp.public as? ECPublicKey
                    ?: throw IllegalStateException("Generated software key is not EC")
                privateKey = kp.private
                privateKeyB64 = Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP)
                publicKeyEncoded = kp.public.encoded
                val leafCert = buildLeafCertificate(kp.private, ecPub)
                val leafB64 = Base64.encodeToString(leafCert, Base64.NO_WRAP)
                certChainB64 = listOf(leafB64, leafB64)
            }

            val spkiHashB64 = Base64.encodeToString(
                sha256(publicKeyEncoded),
                Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
            ).trimEnd('=')
            val proofMessage = "$REGISTER_PREFIX\n$challengeId\n$spkiHashB64"
            val signer = Signature.getInstance("SHA256withECDSA")
            signer.initSign(privateKey)
            signer.update(proofMessage.toByteArray(Charsets.UTF_8))
            val proofSignature = Base64.encodeToString(
                signer.sign(),
                Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
            ).trimEnd('=')

            val registerPayload = JSONObject().apply {
                put("challenge_id", challengeId)
                put("certificate_chain", JSONArray(certChainB64))
                put("proof_signature", proofSignature)
            }.toString()

            val regRes = app.post(
                "$BASE_URL/api/v1/install/register",
                headers = regHeaders,
                requestBody = registerPayload.toRequestBody(jsonMedia)
            )
            if (regRes.code == 429) {
                val retryAfter = regRes.headers["retry-after"]?.toLongOrNull() ?: 60L
                rateLimitUntilMs = System.currentTimeMillis() + retryAfter * 1000L
                lastFailure = "Registration rate-limited (HTTP 429: too many requests). Please wait $retryAfter seconds."
                return RegOutcome.RATE_LIMITED
            }
            if (regRes.code !in 200..299) {
                lastFailure = "Register rejected (HTTP ${regRes.code}): ${regRes.text.take(200)}"
                return if (regRes.code in 400..499) RegOutcome.SERVER_REJECTED else RegOutcome.FAILED
            }

            val parsedReg = parseJson<RegisterResponse>(regRes.text)
            val installId = parsedReg.installationId
            val keyId = parsedReg.keyId
            if (installId.isNullOrBlank() || keyId.isNullOrBlank()) {
                lastFailure = "Register response missing fields: ${regRes.text.take(200)}"
                return RegOutcome.FAILED
            }

            CloudStreamApp.setKey("ANIVORTEX_INSTALL_ID", installId)
            CloudStreamApp.setKey("ANIVORTEX_KEY_ID", keyId)
            CloudStreamApp.setKey("ANIVORTEX_PRIVATE_KEY", privateKeyB64)
            CloudStreamApp.setKey("ANIVORTEX_USE_KEYSTORE", attested)
            AniVortexAuth.invalidateCache()
            lastFailure = null

            Log.i(TAG, "Registration complete! installation_id=$installId key_id=$keyId attested=$attested")
            RegOutcome.SUCCESS
        } catch (t: Throwable) {
            lastFailure = "Registration error: ${t.message}"
            Log.e(TAG, "Registration failed stacktrace", t)
            RegOutcome.FAILED
        }
    }

    suspend fun syncInstallationPush(force: Boolean = false): Boolean = pushSyncMutex.withLock {
        if (!hasCredentials()) return@withLock false
        val now = System.currentTimeMillis()
        val lastSync = runCatching { CloudStreamApp.getKey<Long>("ANIVORTEX_LAST_PUSH_SYNC") ?: 0L }.getOrDefault(0L)
        if (!force && now - lastSync < 21_600_000L) return@withLock true

        return@withLock try {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val payload = JSONObject().apply {
                put("platform", "android")
                put("version_code", 503)
                put("notification_status", "authorized")
                put("movie_series_subscribed", true)
                put("anime_subscribed", false)
                put("synchronized_at", fmt.format(Date(now)))
            }.toString()
            val bodyBytes = payload.toByteArray(Charsets.UTF_8)
            val (_, signedHeaders) = AniVortexAuth.buildHeaders(
                method = "PUT",
                path = "/api/v1/push/installation",
                body = bodyBytes
            )
            val headers = signedHeaders + mapOf(
                "content-type" to "application/json",
                "accept" to "application/json"
            )
            val res = app.put(
                "$BASE_URL/api/v1/push/installation",
                headers = headers,
                requestBody = bodyBytes.toRequestBody("application/json; charset=utf-8".toMediaType())
            )
            if (res.code in 200..299) {
                CloudStreamApp.setKey("ANIVORTEX_LAST_PUSH_SYNC", now)
                Log.i(TAG, "Push installation sync succeeded (HTTP ${res.code})")
                true
            } else {
                Log.w(TAG, "Push installation sync responded with HTTP ${res.code}: ${res.text.take(160)}")
                false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Push installation sync error: ${t.message}")
            false
        }
    }

    suspend fun testApiConnection(): Pair<Boolean, String> {
        if (!ensureRegistered()) {
            return false to (lastFailure ?: "Registration failed")
        }
        return try {
            val path = "/api/v1/catalog/ott-platforms/netflix/titles"
            val query = mapOf("sort" to "popular", "include_adult" to "false", "limit" to "1")
            val (sortedQuery, headers) = AniVortexAuth.buildHeaders("GET", path, query)
            val res = app.get("$BASE_URL$path?$sortedQuery", headers = headers)
            (res.code in 200..299) to "HTTP ${res.code}"
        } catch (t: Throwable) {
            false to (t.message ?: "Request failed")
        }
    }

    // Minimal X.509 self-signed leaf certificate builder for software EC P-256 registration
    private val ECDSA_WITH_SHA256 = byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)

    private fun buildLeafCertificate(privateKey: PrivateKey, publicKey: ECPublicKey): ByteArray {
        val tbs = buildTbsCertificate(publicKey)
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(privateKey)
        signer.update(tbs)
        val sig = signer.sign()
        val sigAlg = derSequence(derOid(ECDSA_WITH_SHA256))
        return derSequence(tbs, sigAlg, derBitString(sig))
    }

    private fun buildTbsCertificate(publicKey: ECPublicKey): ByteArray {
        val now = System.currentTimeMillis()
        val version = derTagged(0xA0, derInteger(BigInteger.valueOf(2)))
        val serial = derInteger(BigInteger(64, SecureRandom()).abs().max(BigInteger.ONE))
        val sigAlg = derSequence(derOid(ECDSA_WITH_SHA256))
        val cnOid = byteArrayOf(0x55, 0x04, 0x03)
        val name = derSequence(derSet(derSequence(derOid(cnOid), derUtf8String(KEY_ALIAS_DER_CN))))
        val validity = derSequence(derUtcTime(now - 60_000L), derUtcTime(now + 315_360_000_000L))
        val spki = publicKey.encoded
        return derSequence(version, serial, sigAlg, name, validity, name, spki)
    }

    private fun derLength(len: Int): ByteArray = when {
        len < 128 -> byteArrayOf(len.toByte())
        len < 256 -> byteArrayOf(0x81.toByte(), len.toByte())
        else -> byteArrayOf(0x82.toByte(), (len shr 8).toByte(), (len and 0xFF).toByte())
    }

    private fun derTagged(tag: Int, content: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + derLength(content.size) + content

    private fun derSequence(vararg parts: ByteArray): ByteArray =
        derTagged(0x30, parts.fold(ByteArray(0)) { acc, b -> acc + b })

    private fun derSet(content: ByteArray): ByteArray = derTagged(0x31, content)
    private fun derInteger(value: BigInteger): ByteArray = derTagged(0x02, value.toByteArray())
    private fun derOid(oidBytes: ByteArray): ByteArray = derTagged(0x06, oidBytes)
    private fun derUtf8String(value: String): ByteArray = derTagged(0x0C, value.toByteArray(Charsets.UTF_8))
    private fun derBitString(content: ByteArray): ByteArray = derTagged(0x03, byteArrayOf(0x00) + content)

    private fun derUtcTime(epochMs: Long): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTagged(0x17, fmt.format(Date(epochMs)).toByteArray(Charsets.US_ASCII))
    }

    private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
}
