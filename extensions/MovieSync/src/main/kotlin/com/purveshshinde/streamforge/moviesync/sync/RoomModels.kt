package com.purveshshinde.streamforge.moviesync.sync

import java.security.SecureRandom

data class RoomMeta(
    val hostId: String = "",
    val locked: Boolean = false,
    val createdAt: Long = 0L,
    val expiresAt: Long = 0L,
)

data class RoomPermissions(
    val allowGuestPlayPause: Boolean = true,
    val allowGuestSeek: Boolean = true,
    val allowGuestEpisodeChange: Boolean = true,
)

data class RoomPlayback(
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val updatedAt: Long = 0L,
    val playbackSpeed: Double = 1.0,
    val mediaTitle: String = "",
    val episodeIndex: Int = 0,
    val seasonIndex: Int = 0,
    val actionBy: String = "",
    val sequence: Long = 0L,
)

data class RoomParticipant(
    val id: String,
    val name: String = "Guest",
    val isHost: Boolean = false,
    val joinedAt: Long = 0L,
    val lastSeen: Long = 0L,
)

data class RoomChatMessage(
    val id: String,
    val senderId: String = "",
    val senderName: String = "",
    val text: String = "",
    val timestamp: Long = 0L,
    val system: Boolean = false,
)

data class RoomState(
    val meta: RoomMeta = RoomMeta(),
    val permissions: RoomPermissions = RoomPermissions(),
    val playback: RoomPlayback = RoomPlayback(),
    val participants: Map<String, RoomParticipant> = emptyMap(),
    val chat: Map<String, RoomChatMessage> = emptyMap(),
)

data class RoomConnectionTarget(
    val databaseUrl: String,
    val roomCode: String,
    val roomKey: String,
)

sealed class JoinParseResult {
    data class Success(val target: RoomConnectionTarget) : JoinParseResult()
    data class Error(val message: String) : JoinParseResult()
}

object RoomUrlHelper {
    private const val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val random = SecureRandom()

    fun generateRoomCode(length: Int = 6): String =
        buildString(length) {
            repeat(length) {
                append(CODE_ALPHABET[random.nextInt(CODE_ALPHABET.length)])
            }
        }

    fun normalizeDatabaseUrl(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        val withoutFragment = trimmed.substringBefore('#').trim().trimEnd('/')
        if (!withoutFragment.startsWith("https://", ignoreCase = true)) return null
        val hostPart = withoutFragment.removePrefix("https://").removePrefix("HTTPS://")
        if (hostPart.isBlank() || hostPart.contains(' ')) return null
        return "https://$hostPart"
    }

    /**
     * Parses either:
     * - Combined `https://<db-host>#ROOM_CODE:KEY`
     * - `ROOM_CODE:KEY` paired with [savedDatabaseUrl]
     */
    fun parseJoinInputWithReason(rawInput: String, savedDatabaseUrl: String?): JoinParseResult {
        val trimmed = rawInput.trim()
        if (trimmed.isBlank()) {
            return JoinParseResult.Error("Enter ROOM_CODE or https://...#ROOM_CODE")
        }

        val dbPart: String
        val fragmentPart: String
        if (trimmed.contains('#')) {
            dbPart = normalizeDatabaseUrl(trimmed.substringBefore('#'))
                ?: return JoinParseResult.Error("Invalid Firebase https:// URL in invite link")
            fragmentPart = trimmed.substringAfter('#').trim()
        } else {
            dbPart = normalizeDatabaseUrl(savedDatabaseUrl)
                ?: return JoinParseResult.Error("Save your Firebase server URL or paste https://...#ROOM_CODE")
            fragmentPart = trimmed
        }

        val codePart: String
        val keyPart: String
        if (fragmentPart.contains(':')) {
            codePart = fragmentPart.substringBefore(':').trim().uppercase()
            keyPart = fragmentPart.substringAfter(':').trim()
            if (!isValidRoomCode(codePart)) {
                return JoinParseResult.Error("Invalid 6-character room code")
            }
            if (RoomCrypto.decodeKey(keyPart) == null) {
                return JoinParseResult.Error("Invalid encrypted room key")
            }
        } else {
            codePart = fragmentPart.trim().uppercase()
            if (!isValidRoomCode(codePart)) {
                return JoinParseResult.Error("Invalid 6-character room code")
            }
            keyPart = RoomCrypto.deriveKeyFromRoomCode(codePart)
        }
        return JoinParseResult.Success(RoomConnectionTarget(dbPart, codePart, keyPart))
    }

    fun parseJoinInput(rawInput: String, savedDatabaseUrl: String?): RoomConnectionTarget? {
        return (parseJoinInputWithReason(rawInput, savedDatabaseUrl) as? JoinParseResult.Success)?.target
    }

    fun isValidRoomCode(code: String): Boolean =
        code.length == 6 && code.all { it.isLetterOrDigit() }
}
