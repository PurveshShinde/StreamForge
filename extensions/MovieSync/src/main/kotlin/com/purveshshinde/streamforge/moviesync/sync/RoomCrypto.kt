package com.purveshshinde.streamforge.moviesync.sync

import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object RoomCrypto {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val KEY_BYTES = 32
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    private val secureRandom = SecureRandom()

    fun generateKeyBase64(): String {
        val bytes = ByteArray(KEY_BYTES)
        secureRandom.nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    fun deriveKeyFromRoomCode(roomCode: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("StreamForge:MovieSync:${roomCode.trim().uppercase()}".toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    fun decodeKey(encodedKey: String?): SecretKey? {
        val trimmed = encodedKey?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        return runCatching {
            val bytes = Base64.decode(trimmed, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            if (bytes.size != KEY_BYTES) return null
            SecretKeySpec(bytes, "AES")
        }.getOrNull()
    }

    fun encrypt(key: SecretKey, plaintext: String): String {
        val iv = ByteArray(IV_BYTES)
        secureRandom.nextBytes(iv)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    fun decrypt(key: SecretKey, encoded: String?): String? {
        val trimmed = encoded?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        return runCatching {
            val combined = Base64.decode(trimmed, Base64.NO_WRAP)
            if (combined.size <= IV_BYTES) return null
            val iv = combined.copyOfRange(0, IV_BYTES)
            val ciphertext = combined.copyOfRange(IV_BYTES, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrNull()
    }
}
