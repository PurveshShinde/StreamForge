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

enum class PlaybackCommandType {
    PLAY,
    PAUSE,
    SEEK,
    SYNC;

    companion object {
        fun fromWire(raw: String?, isPlaying: Boolean): PlaybackCommandType = when (raw?.uppercase()) {
            "PLAY" -> PLAY
            "PAUSE" -> PAUSE
            "SEEK" -> SEEK
            "SYNC" -> SYNC
            else -> if (isPlaying) PLAY else PAUSE
        }
    }
}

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
    val commandId: String = "",
    val commandType: String = "",
)

data class RoomParticipant(
    val id: String,
    val name: String = "Guest",
    val isHost: Boolean = false,
    val joinedAt: Long = 0L,
    val lastSeen: Long = 0L,
)

enum class ChatDeliveryState {
    PENDING,
    SENT,
    FAILED,
}

data class RoomChatMessage(
    val id: String,
    val senderId: String = "",
    val senderName: String = "",
    val text: String = "",
    val timestamp: Long = 0L,
    val system: Boolean = false,
    val deliveryState: ChatDeliveryState = ChatDeliveryState.SENT,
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
        val trimmed = rawUrl
            ?.replace(Regex("""[\u200B-\u200D\uFEFF]"""), "")
            ?.trim()
            .orEmpty()
        if (trimmed.isBlank()) return null
        val withoutFragment = trimmed.substringBefore('#').trim().trimEnd('/')
        val withScheme = when {
            withoutFragment.startsWith("https://", ignoreCase = true) ->
                "https://" + withoutFragment.substring(8)
            withoutFragment.startsWith("http://", ignoreCase = true) ->
                "https://" + withoutFragment.substring(7)
            withoutFragment.contains(".firebaseio.com", ignoreCase = true) ||
                withoutFragment.contains(".firebasedatabase.app", ignoreCase = true) ->
                "https://$withoutFragment"
            else -> return null
        }
        val hostPart = withScheme.removePrefix("https://").substringBefore('/')
        if (hostPart.isBlank() || hostPart.contains(' ') || !hostPart.contains('.')) return null
        return "https://$hostPart"
    }

    /**
     * Parses any of:
     * - Full invite link: `https://<db-host>#ROOM_CODE:KEY` (even if wrapped in share text or URL-encoded)
     * - Scheme-less host link: `<db-host>#ROOM_CODE:KEY`
     * - Fragment or code+key paired with [savedDatabaseUrl]: `#ROOM_CODE:KEY`, `ROOM_CODE:KEY`, `ROOM_CODE KEY`
     */
    fun parseJoinInputWithReason(rawInput: String, savedDatabaseUrl: String?): JoinParseResult {
        val cleaned = rawInput
            .replace(Regex("""[\u200B-\u200D\uFEFF]"""), "")
            .trim()
        if (cleaned.isBlank()) {
            return JoinParseResult.Error("Enter ROOM_CODE:KEY or https://...#ROOM_CODE:KEY")
        }

        val normalized = cleaned
            .replace("%23", "#", ignoreCase = true)
            .replace("%3A", ":", ignoreCase = true)
            .replace("%3D", "=", ignoreCase = true)

        val extracted = Regex("""(?:https?://[^\s]+#[^\s]+|[A-Za-z0-9.-]+\.(?:firebaseio\.com|firebasedatabase\.app)[^\s]*#[^\s]+)""", RegexOption.IGNORE_CASE)
            .find(normalized)?.value
            ?: Regex("""#?[A-Za-z0-9]{6}[:/\s-][A-Za-z0-9_+/=-]{20,}""").find(normalized)?.value
            ?: normalized

        val dbPart: String
        val fragmentPart: String
        if (extracted.contains('#')) {
            val beforeHash = extracted.substringBefore('#').trim()
            fragmentPart = extracted.substringAfter('#').trim()
            dbPart = if (beforeHash.isBlank()) {
                normalizeDatabaseUrl(savedDatabaseUrl)
                    ?: return JoinParseResult.Error("Save your Firebase server URL or paste https://...#ROOM_CODE:KEY")
            } else {
                normalizeDatabaseUrl(beforeHash)
                    ?: return JoinParseResult.Error("Invalid Firebase https:// URL in invite link")
            }
        } else {
            dbPart = normalizeDatabaseUrl(savedDatabaseUrl)
                ?: return JoinParseResult.Error("Save your Firebase server URL or paste https://...#ROOM_CODE:KEY")
            fragmentPart = extracted
        }

        val sepMatch = Regex("""^([A-Za-z0-9]{6})\s*[:/\-\s]\s*([A-Za-z0-9_+/=-]+)$""").find(fragmentPart)
            ?: return JoinParseResult.Error("Encrypted room key missing. Use ROOM_CODE:KEY or https://...#ROOM_CODE:KEY")

        val codePart = sepMatch.groupValues[1].trim().uppercase()
        val keyPart = sepMatch.groupValues[2].trim()
        if (!isValidRoomCode(codePart)) {
            return JoinParseResult.Error("Invalid 6-character room code")
        }
        if (RoomCrypto.decodeKey(keyPart) == null) {
            return JoinParseResult.Error("Invalid encrypted room key")
        }
        return JoinParseResult.Success(RoomConnectionTarget(dbPart, codePart, keyPart))
    }

    fun parseJoinInput(rawInput: String, savedDatabaseUrl: String?): RoomConnectionTarget? {
        return (parseJoinInputWithReason(rawInput, savedDatabaseUrl) as? JoinParseResult.Success)?.target
    }

    fun isValidRoomCode(code: String): Boolean =
        code.length == 6 && code.all { it.isLetterOrDigit() }
}
