package com.purveshshinde.streamforge.moviesync.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.SecretKey

class RoomRepository(
    private val client: FirebaseSyncClient = FirebaseSyncClient(),
) {
    companion object {
        const val ROOM_TTL_MS = 24L * 60L * 60L * 1000L
        const val HEARTBEAT_INTERVAL_MS = 15_000L
        const val MAX_PARTICIPANTS = 5
    }

    private val stateLock = Any()
    private var currentDatabaseUrl: String? = null
    private var currentRoomCode: String? = null
    private var currentRoomKey: SecretKey? = null
    private var rootJson: JSONObject = JSONObject()
    private var heartbeatJob: Job? = null
    private val snapshotInFlight = AtomicBoolean(false)
    private val playbackWriteMutex = Mutex()

    @Volatile
    private var lastPlaybackEtag: String? = null

    fun isSseHealthy(nowMs: Long = System.currentTimeMillis()): Boolean = client.isHealthy(nowMs)

    val lastSseNetworkActivityMs: Long
        get() = client.lastNetworkActivityMs

    private fun roomUrl(suffix: String = ""): String {
        val db = currentDatabaseUrl ?: error("No active Firebase database URL")
        val code = currentRoomCode ?: error("No active room code")
        val cleanSuffix = if (suffix.isBlank()) "" else "/${suffix.trimStart('/')}"
        return "$db/rooms/$code$cleanSuffix.json"
    }

    suspend fun createRoom(
        databaseUrl: String,
        hostId: String,
        hostName: String,
        initialPlayback: RoomPlayback,
        roomCode: String = RoomUrlHelper.generateRoomCode(),
        roomKeyBase64: String = RoomCrypto.generateKeyBase64(),
    ): Result<String> = runCatching {
        val normalizedDb = RoomUrlHelper.normalizeDatabaseUrl(databaseUrl)
            ?: throw IllegalArgumentException("Invalid Firebase Database URL")
        val secretKey = RoomCrypto.decodeKey(roomKeyBase64)
            ?: throw IllegalArgumentException("Invalid room encryption key")

        var code = roomCode
        val now = System.currentTimeMillis()
        // Check if a room already exists at this code; overwrite cleanly if expired, otherwise pick a fresh code.
        for (attempt in 0 until 3) {
            val (metaStatus, metaBody) = client.getJson("$normalizedDb/rooms/$code/meta.json")
            if (metaStatus in 200..299 && metaBody.isNotBlank() && metaBody.trim() != "null") {
                val existingMeta = runCatching { JSONObject(metaBody) }.getOrNull()
                val existingExpires = existingMeta?.optLong("expiresAt", 0L) ?: 0L
                if (existingExpires > 0L && existingExpires < now) {
                    break // expired: overwrite cleanly
                }
                if (attempt < 2) {
                    code = RoomUrlHelper.generateRoomCode()
                    continue
                }
            }
            break
        }

        val payload = JSONObject().apply {
            put("meta", JSONObject().apply {
                put("hostId", hostId)
                put("locked", false)
                put("createdAt", now)
                put("expiresAt", now + ROOM_TTL_MS)
            })
            put("permissions", JSONObject().apply {
                put("allowGuestPlayPause", true)
                put("allowGuestSeek", true)
                put("allowGuestEpisodeChange", true)
            })
            put(
                "playback",
                playbackToJson(
                    initialPlayback.copy(actionBy = hostId, updatedAt = now, sequence = 1L),
                    secretKey,
                )
            )
            put("participants", JSONObject().apply {
                put(
                    hostId,
                    participantToJson(
                        RoomParticipant(hostId, hostName, isHost = true, joinedAt = now, lastSeen = now),
                        secretKey,
                    )
                )
            })
        }

        val (status, body) = client.putJson("$normalizedDb/rooms/$code.json", payload.toString())
        if (status !in 200..299) {
            throw IllegalStateException("Firebase create failed (HTTP $status): ${body.take(160)}")
        }

        synchronized(stateLock) {
            currentDatabaseUrl = normalizedDb
            currentRoomCode = code
            currentRoomKey = secretKey
            rootJson = payload
            lastPlaybackEtag = null
        }
        code
    }

    suspend fun joinRoom(
        databaseUrl: String,
        roomCode: String,
        roomKeyBase64: String,
        deviceId: String,
        displayName: String,
    ): Result<RoomState> = runCatching {
        val normalizedDb = RoomUrlHelper.normalizeDatabaseUrl(databaseUrl)
            ?: throw IllegalArgumentException("Invalid Firebase Database URL")
        val secretKey = RoomCrypto.decodeKey(roomKeyBase64)
            ?: throw IllegalArgumentException("Invalid encrypted room key")
        val code = roomCode.trim().uppercase()

        val (status, body) = client.getJson("$normalizedDb/rooms/$code.json")
        if (status !in 200..299) {
            throw IllegalStateException("Firebase read failed (HTTP $status)")
        }
        if (body.isBlank() || body.trim() == "null") {
            throw IllegalStateException("Room $code does not exist")
        }

        val roomObj = JSONObject(body)
        val metaObj = roomObj.optJSONObject("meta") ?: JSONObject()
        val expiresAt = metaObj.optLong("expiresAt", 0L)
        if (expiresAt > 0L && System.currentTimeMillis() > expiresAt) {
            runCatching { client.delete("$normalizedDb/rooms/$code.json") }
            throw IllegalStateException("Room $code has expired")
        }
        if (metaObj.optBoolean("locked", false)) {
            throw IllegalStateException("Room $code is locked by the host")
        }

        val participantsObj = roomObj.optJSONObject("participants") ?: JSONObject()
        val activeCount = participantsObj.length() - if (participantsObj.has(deviceId)) 1 else 0
        if (activeCount >= MAX_PARTICIPANTS) {
            throw IllegalStateException("Room $code is full (max $MAX_PARTICIPANTS participants)")
        }

        val now = System.currentTimeMillis()
        val isHost = metaObj.optString("hostId") == deviceId
        val participant = RoomParticipant(deviceId, displayName, isHost = isHost, joinedAt = now, lastSeen = now)
        val participantJson = participantToJson(participant, secretKey)
        val (putStatus, putBody) = client.putJson(
            "$normalizedDb/rooms/$code/participants/$deviceId.json",
            participantJson.toString()
        )
        if (putStatus !in 200..299) {
            throw IllegalStateException("Failed to join room (HTTP $putStatus): ${putBody.take(120)}")
        }

        participantsObj.put(deviceId, participantJson)
        roomObj.put("participants", participantsObj)

        synchronized(stateLock) {
            currentDatabaseUrl = normalizedDb
            currentRoomCode = code
            currentRoomKey = secretKey
            rootJson = roomObj
            lastPlaybackEtag = null
        }
        parseRoomState(roomObj, secretKey)
    }

    fun startListening(
        scope: CoroutineScope,
        deviceId: String,
        onConnected: () -> Unit,
        onReconnecting: () -> Unit,
        onStateChanged: (RoomState) -> Unit,
        onRoomDeleted: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val url = runCatching { roomUrl() }.getOrNull() ?: return
        client.startStream(
            scope = scope,
            streamUrl = url,
            onConnected = onConnected,
            onReconnecting = onReconnecting,
            onEvent = { event ->
                var roomDeleted = false
                val updated = synchronized(stateLock) {
                    val key = currentRoomKey
                    when (event) {
                        is FirebaseSyncClient.SseEvent.Put -> {
                            val isRootDelete = event.path.trim('/') .isEmpty() &&
                                (event.rawJson == null || event.rawJson == JSONObject.NULL)
                            if (isRootDelete) {
                                roomDeleted = true
                                null
                            } else {
                                applyPutLocked(event.path, event.rawJson)
                                parseRoomState(rootJson, key)
                            }
                        }
                        is FirebaseSyncClient.SseEvent.Patch -> {
                            applyPatchLocked(event.path, event.data)
                            parseRoomState(rootJson, key)
                        }
                        is FirebaseSyncClient.SseEvent.KeepAlive -> null
                        is FirebaseSyncClient.SseEvent.Cancelled -> {
                            onError(event.reason)
                            null
                        }
                        is FirebaseSyncClient.SseEvent.AuthRevoked -> {
                            onError(event.reason)
                            null
                        }
                    }
                }
                if (roomDeleted) {
                    stopLocalOnly()
                    onRoomDeleted()
                } else if (updated != null) {
                    onStateChanged(updated)
                }
            },
            onFatalError = onError,
        )

        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MS)
                val target = runCatching { roomUrl("participants/$deviceId") }.getOrNull() ?: break
                runCatching {
                    client.patchJson(target, JSONObject().put("lastSeen", System.currentTimeMillis()).toString())
                }
            }
        }
    }

    /**
     * Explicit leave: removes the local participant, checks if any participants remain,
     * and deletes the entire room if empty.
     */
    suspend fun leaveRoom(deviceId: String) {
        heartbeatJob?.cancel()
        heartbeatJob = null
        client.stopStream()
        val participantUrl = runCatching { roomUrl("participants/$deviceId") }.getOrNull()
        val participantsUrl = runCatching { roomUrl("participants") }.getOrNull()
        val fullRoomUrl = runCatching { roomUrl() }.getOrNull()

        if (participantUrl != null) {
            runCatching { client.delete(participantUrl) }
        }
        if (participantsUrl != null && fullRoomUrl != null) {
            runCatching {
                val (status, body) = client.getJson(participantsUrl)
                if (status in 200..299) {
                    val trimmed = body.trim()
                    val isEmpty = trimmed.isBlank() || trimmed == "null" ||
                        (runCatching { JSONObject(trimmed).length() == 0 }.getOrDefault(false))
                    if (isEmpty) {
                        client.delete(fullRoomUrl)
                    }
                }
            }
        }
        synchronized(stateLock) {
            currentDatabaseUrl = null
            currentRoomCode = null
            currentRoomKey = null
            rootJson = JSONObject()
            lastPlaybackEtag = null
        }
    }

    /**
     * Host action: deletes the entire room node immediately.
     */
    suspend fun endRoom() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        client.stopStream()
        val fullRoomUrl = runCatching { roomUrl() }.getOrNull()
        if (fullRoomUrl != null) {
            runCatching { client.delete(fullRoomUrl) }
        }
        synchronized(stateLock) {
            currentDatabaseUrl = null
            currentRoomCode = null
            currentRoomKey = null
            rootJson = JSONObject()
            lastPlaybackEtag = null
        }
    }

    fun stopLocalOnly() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        client.stopStream()
        synchronized(stateLock) {
            currentDatabaseUrl = null
            currentRoomCode = null
            currentRoomKey = null
            rootJson = JSONObject()
            lastPlaybackEtag = null
        }
    }

    suspend fun updatePlayback(playback: RoomPlayback) {
        playbackWriteMutex.withLock {
            val url = runCatching { roomUrl("playback") }.getOrNull() ?: return
            val key = synchronized(stateLock) { currentRoomKey } ?: return
            var candidate = playback
            var etag = lastPlaybackEtag

            for (attempt in 0 until 3) {
                if (etag == null) {
                    val (getCode, getBody, fetchedEtag) = runCatching { client.getJsonWithEtag(url) }
                        .getOrDefault(Triple(0, "", null))
                    if (getCode in 200..299) {
                        etag = fetchedEtag
                        val serverSeq = runCatching { JSONObject(getBody).optLong("sequence", 0L) }.getOrDefault(0L)
                        if (serverSeq >= candidate.sequence) {
                            candidate = candidate.copy(sequence = serverSeq + 1L)
                        }
                    }
                }

                val (putCode, _, newEtag) = runCatching {
                    client.putJsonWithEtag(url, playbackToJson(candidate, key).toString(), etag)
                }.getOrDefault(Triple(0, "", null))

                if (putCode in 200..299) {
                    lastPlaybackEtag = newEtag ?: etag
                    return
                }
                if (putCode == 412 && attempt < 2) {
                    // Concurrent write collision: re-read latest server sequence & ETag and retry
                    etag = null
                    val (getCode, getBody, fetchedEtag) = runCatching { client.getJsonWithEtag(url) }
                        .getOrDefault(Triple(0, "", null))
                    if (getCode in 200..299) {
                        etag = fetchedEtag
                        val serverSeq = runCatching { JSONObject(getBody).optLong("sequence", 0L) }.getOrDefault(0L)
                        candidate = candidate.copy(sequence = maxOf(candidate.sequence + 1L, serverSeq + 1L))
                    } else {
                        candidate = candidate.copy(sequence = candidate.sequence + 1L)
                    }
                    continue
                }
                lastPlaybackEtag = null
                return
            }
        }
    }

    suspend fun updatePermissions(permissions: RoomPermissions) {
        val url = runCatching { roomUrl("permissions") }.getOrNull() ?: return
        client.putJson(url, JSONObject().apply {
            put("allowGuestPlayPause", permissions.allowGuestPlayPause)
            put("allowGuestSeek", permissions.allowGuestSeek)
            put("allowGuestEpisodeChange", permissions.allowGuestEpisodeChange)
        }.toString())
    }

    suspend fun setLocked(locked: Boolean) {
        val url = runCatching { roomUrl("meta") }.getOrNull() ?: return
        client.patchJson(url, JSONObject().put("locked", locked).toString())
    }

    suspend fun kickParticipant(targetId: String) {
        val url = runCatching { roomUrl("participants/$targetId") }.getOrNull() ?: return
        client.delete(url)
    }

    suspend fun promoteHost(currentHostId: String, targetId: String) {
        val metaUrl = runCatching { roomUrl("meta") }.getOrNull() ?: return
        val oldHostUrl = runCatching { roomUrl("participants/$currentHostId") }.getOrNull() ?: return
        val newHostUrl = runCatching { roomUrl("participants/$targetId") }.getOrNull() ?: return
        client.patchJson(metaUrl, JSONObject().put("hostId", targetId).toString())
        client.patchJson(oldHostUrl, JSONObject().put("isHost", false).toString())
        client.patchJson(newHostUrl, JSONObject().put("isHost", true).toString())
    }

    suspend fun sendChatMessage(
        senderId: String,
        senderName: String,
        text: String,
        system: Boolean = false,
        messageId: String = java.util.UUID.randomUUID().toString(),
    ): Boolean {
        val url = runCatching { roomUrl("chat/$messageId") }.getOrNull() ?: return false
        val key = synchronized(stateLock) { currentRoomKey } ?: return false
        val sensitive = JSONObject().apply {
            put("senderName", senderName)
            put("text", text)
            put("system", system)
        }.toString()
        val body = JSONObject().apply {
            put("senderId", senderId)
            put("timestamp", JSONObject().put(".sv", "timestamp"))
            put("payload", RoomCrypto.encrypt(key, sensitive))
        }.toString()
        val (status, _) = runCatching { client.putJson(url, body) }.getOrDefault(0 to "")
        return status in 200..299
    }

    suspend fun fetchChatSince(sinceTimestampMs: Long): List<RoomChatMessage> {
        val baseChatUrl = runCatching { roomUrl("chat") }.getOrNull() ?: return emptyList()
        val key = synchronized(stateLock) { currentRoomKey } ?: return emptyList()
        val queryUrl = if (sinceTimestampMs > 0L) {
            "$baseChatUrl?orderBy=%22timestamp%22&startAt=$sinceTimestampMs"
        } else {
            "$baseChatUrl?orderBy=%22timestamp%22&limitToLast=200"
        }
        var (status, body) = runCatching { client.getJson(queryUrl) }.getOrDefault(0 to "")
        // Fallback to full /chat.json if RTDB rules lack .indexOn: ["timestamp"]
        if (status !in 200..299) {
            val fallback = runCatching { client.getJson(baseChatUrl) }.getOrDefault(0 to "")
            status = fallback.first
            body = fallback.second
        }
        if (status !in 200..299 || body.isBlank() || body.trim() == "null") return emptyList()
        val chatObj = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<RoomChatMessage>()
        val keys = chatObj.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val c = chatObj.optJSONObject(id) ?: continue
            val plain = RoomCrypto.decrypt(key, c.optString("payload")) ?: continue
            val payloadJson = runCatching { JSONObject(plain) }.getOrNull() ?: continue
            out.add(
                RoomChatMessage(
                    id = id,
                    senderId = c.optString("senderId"),
                    senderName = payloadJson.optString("senderName"),
                    text = payloadJson.optString("text"),
                    timestamp = c.optLong("timestamp", 0L),
                    system = payloadJson.optBoolean("system", false),
                )
            )
        }
        return out.sortedWith(compareBy({ it.timestamp }, { it.id }))
    }

    suspend fun refreshRoomSnapshot(): RoomState? {
        if (!snapshotInFlight.compareAndSet(false, true)) return null
        return try {
            val url = runCatching { roomUrl() }.getOrNull() ?: return null
            val (status, body) = runCatching { client.getJson(url) }.getOrDefault(0 to "")
            if (status !in 200..299 || body.isBlank() || body.trim() == "null") return null
            val obj = runCatching { JSONObject(body) }.getOrNull() ?: return null
            synchronized(stateLock) {
                // Only replace rootJson if snapshot is not stale relative to current playback sequence
                val currentSeq = rootJson.optJSONObject("playback")?.optLong("sequence", 0L) ?: 0L
                val snapSeq = obj.optJSONObject("playback")?.optLong("sequence", 0L) ?: 0L
                if (snapSeq >= currentSeq) {
                    rootJson = obj
                } else {
                    // Merge chat & participants even if playback is older
                    obj.optJSONObject("chat")?.let { rootJson.put("chat", it) }
                }
                parseRoomState(rootJson, currentRoomKey)
            }
        } finally {
            snapshotInFlight.set(false)
        }
    }

    private fun applyPutLocked(path: String, rawData: Any?) {
        val segments = path.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) {
            rootJson = (rawData as? JSONObject) ?: JSONObject()
            return
        }
        var current = rootJson
        for (i in 0 until segments.lastIndex) {
            val seg = segments[i]
            val child = current.optJSONObject(seg) ?: JSONObject().also { current.put(seg, it) }
            current = child
        }
        val leaf = segments.last()
        if (rawData == null || rawData == JSONObject.NULL) {
            current.remove(leaf)
        } else {
            current.put(leaf, rawData)
        }
    }

    private fun applyPatchLocked(path: String, patchObj: JSONObject) {
        val segments = path.split('/').filter { it.isNotBlank() }
        var target = rootJson
        for (seg in segments) {
            val child = target.optJSONObject(seg) ?: JSONObject().also { target.put(seg, it) }
            target = child
        }
        val keys = patchObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = patchObj.get(k)
            if (v == JSONObject.NULL) target.remove(k) else target.put(k, v)
        }
    }

    private fun parseRoomState(root: JSONObject, key: SecretKey?): RoomState {
        val metaObj = root.optJSONObject("meta")
        val meta = RoomMeta(
            hostId = metaObj?.optString("hostId").orEmpty(),
            locked = metaObj?.optBoolean("locked", false) ?: false,
            createdAt = metaObj?.optLong("createdAt", 0L) ?: 0L,
            expiresAt = metaObj?.optLong("expiresAt", 0L) ?: 0L,
        )

        val permObj = root.optJSONObject("permissions")
        val permissions = RoomPermissions(
            allowGuestPlayPause = permObj?.optBoolean("allowGuestPlayPause", true) ?: true,
            allowGuestSeek = permObj?.optBoolean("allowGuestSeek", true) ?: true,
            allowGuestEpisodeChange = permObj?.optBoolean("allowGuestEpisodeChange", true) ?: true,
        )

        val pbObj = root.optJSONObject("playback")
        val decryptedPb = if (pbObj != null && key != null) {
            val plain = RoomCrypto.decrypt(key, pbObj.optString("payload"))
            plain?.let { runCatching { JSONObject(it) }.getOrNull() }
        } else null
        val playback = if (pbObj != null && decryptedPb != null) {
            RoomPlayback(
                isPlaying = decryptedPb.optBoolean("isPlaying", false),
                positionMs = decryptedPb.optLong("positionMs", 0L),
                updatedAt = decryptedPb.optLong("updatedAt", 0L),
                playbackSpeed = decryptedPb.optDouble("playbackSpeed", 1.0),
                mediaTitle = decryptedPb.optString("mediaTitle"),
                episodeIndex = decryptedPb.optInt("episodeIndex", 0),
                seasonIndex = decryptedPb.optInt("seasonIndex", 0),
                actionBy = pbObj.optString("actionBy"),
                sequence = pbObj.optLong("sequence", 0L),
                commandId = pbObj.optString("commandId"),
                commandType = pbObj.optString("commandType"),
            )
        } else {
            RoomPlayback()
        }

        val participants = linkedMapOf<String, RoomParticipant>()
        val partObj = root.optJSONObject("participants")
        if (partObj != null) {
            val keys = partObj.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val p = partObj.optJSONObject(id) ?: continue
                val decryptedName = if (key != null) {
                    val plain = RoomCrypto.decrypt(key, p.optString("payload"))
                    plain?.let { runCatching { JSONObject(it).optString("name") }.getOrNull() }
                        ?.takeIf { it.isNotBlank() }
                } else null
                participants[id] = RoomParticipant(
                    id = id,
                    name = decryptedName ?: "Guest",
                    isHost = p.optBoolean("isHost", false),
                    joinedAt = p.optLong("joinedAt", 0L),
                    lastSeen = p.optLong("lastSeen", 0L),
                )
            }
        }

        val chat = linkedMapOf<String, RoomChatMessage>()
        val chatObj = root.optJSONObject("chat")
        if (chatObj != null && key != null) {
            val keys = chatObj.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val c = chatObj.optJSONObject(id) ?: continue
                val plain = RoomCrypto.decrypt(key, c.optString("payload")) ?: continue
                val payloadJson = runCatching { JSONObject(plain) }.getOrNull() ?: continue
                chat[id] = RoomChatMessage(
                    id = id,
                    senderId = c.optString("senderId"),
                    senderName = payloadJson.optString("senderName"),
                    text = payloadJson.optString("text"),
                    timestamp = c.optLong("timestamp", 0L),
                    system = payloadJson.optBoolean("system", false),
                )
            }
        }

        return RoomState(meta, permissions, playback, participants, chat)
    }

    private fun playbackToJson(p: RoomPlayback, key: SecretKey): JSONObject {
        val sensitive = JSONObject().apply {
            put("isPlaying", p.isPlaying)
            put("positionMs", p.positionMs)
            put("updatedAt", p.updatedAt)
            put("playbackSpeed", p.playbackSpeed)
            put("mediaTitle", p.mediaTitle)
            put("episodeIndex", p.episodeIndex)
            put("seasonIndex", p.seasonIndex)
        }.toString()
        return JSONObject().apply {
            put("actionBy", p.actionBy)
            put("sequence", p.sequence)
            if (p.commandId.isNotBlank()) put("commandId", p.commandId)
            if (p.commandType.isNotBlank()) put("commandType", p.commandType)
            put("payload", RoomCrypto.encrypt(key, sensitive))
        }
    }

    private fun participantToJson(p: RoomParticipant, key: SecretKey): JSONObject {
        val sensitive = JSONObject().apply {
            put("name", p.name)
        }.toString()
        return JSONObject().apply {
            put("isHost", p.isHost)
            put("joinedAt", p.joinedAt)
            put("lastSeen", p.lastSeen)
            put("payload", RoomCrypto.encrypt(key, sensitive))
        }
    }
}
