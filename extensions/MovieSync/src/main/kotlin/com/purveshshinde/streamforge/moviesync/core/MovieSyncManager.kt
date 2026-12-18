/*
 * Copyright (C) 2026 PurveshShinde (StreamForge)
 * Adapted from MovieSync UI/Manager baseline (GPLv3-or-later).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.purveshshinde.streamforge.moviesync

import android.os.Handler
import android.os.Looper
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.purveshshinde.streamforge.moviesync.core.SyncEngine
import com.purveshshinde.streamforge.moviesync.core.SyncTransport
import com.purveshshinde.streamforge.moviesync.sync.ChatDeliveryState
import com.purveshshinde.streamforge.moviesync.sync.JoinParseResult
import com.purveshshinde.streamforge.moviesync.sync.PlaybackCommandType
import com.purveshshinde.streamforge.moviesync.sync.RoomChatMessage
import com.purveshshinde.streamforge.moviesync.sync.RoomCrypto
import com.purveshshinde.streamforge.moviesync.sync.RoomParticipant
import com.purveshshinde.streamforge.moviesync.sync.RoomPermissions
import com.purveshshinde.streamforge.moviesync.sync.RoomPlayback
import com.purveshshinde.streamforge.moviesync.sync.RoomRepository
import com.purveshshinde.streamforge.moviesync.sync.RoomState
import com.purveshshinde.streamforge.moviesync.sync.RoomUrlHelper
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.math.abs

data class ParticipantPermissions(
    val canPlayPause: Boolean = true,
    val canSeek: Boolean = true,
    val canNextEpisode: Boolean = true,
)

data class MovieSyncParticipant(
    val cid: String,
    val name: String,
    val seq: Int,
)

class MovieSyncManager {

    enum class Role { IDLE, HOST, GUEST }
    enum class ConnectionState { DISCONNESSO, CONNESSIONE_IN_CORSO, CONNESSO, RICONNESSIONE_IN_CORSO }

    companion object {
        const val MAX_PARTICIPANTS = RoomRepository.MAX_PARTICIPANTS
        const val PREF_FIREBASE_DB_URL = "wp_firebase_db_url"

        fun pollIntervalMs(): Long =
            CloudStreamApp.getKey<String>("wp_poll_interval_ms")?.toLongOrNull()?.coerceIn(50L, 400L) ?: 100L

        fun savedDisplayName(): String? =
            CloudStreamApp.getKey<String>("wp_display_name")?.trim()?.takeIf { it.isNotEmpty() }

        fun saveDisplayName(name: String) {
            CloudStreamApp.setKey("wp_display_name", name.trim())
        }

        fun savedDatabaseUrl(): String? =
            RoomUrlHelper.normalizeDatabaseUrl(CloudStreamApp.getKey<String>(PREF_FIREBASE_DB_URL))

        fun saveDatabaseUrl(rawUrl: String): String? {
            val normalized = RoomUrlHelper.normalizeDatabaseUrl(rawUrl) ?: return null
            CloudStreamApp.setKey(PREF_FIREBASE_DB_URL, normalized)
            return normalized
        }
    }

    val myClientId: String = UUID.randomUUID().toString()

    var role: Role = Role.IDLE
        private set
    var currentPin: String? = null
        private set
    var currentRoomKey: String? = null
        private set
    var currentDatabaseUrl: String? = null
        private set
    var connectionState: ConnectionState = ConnectionState.DISCONNESSO
        private set(value) {
            field = value
            mainHandler.post { onConnectionStateChanged?.invoke(value) }
        }

    var peerPresent: Boolean = false
        private set
    var roomLocked: Boolean = false
        private set
    var currentHostCid: String? = null
        private set

    val participants: List<MovieSyncParticipant>
        get() = participantsList.toList()

    private var participantsList: List<MovieSyncParticipant> = emptyList()
    private val knownParticipantIds = mutableSetOf<String>()

    fun getChatHistory(): List<RoomChatMessage> = engine.getChatHistory()

    var myPermissions: ParticipantPermissions = ParticipantPermissions()
        private set
    var guestPermissions: ParticipantPermissions = ParticipantPermissions()
        private set

    var onStatusText: ((String) -> Unit)? = null
    var onPeerConnected: ((Boolean) -> Unit)? = null
    var onConnectionStateChanged: ((ConnectionState) -> Unit)? = null
    var onEpisodeHint: ((String) -> Unit)? = null
    var onParticipantsChanged: (() -> Unit)? = null
    var onBufferingGateChanged: ((Boolean) -> Unit)? = null
    var onChatMessage: ((sender: String, text: String) -> Unit)? = null
    var onChatMessageStateChanged: ((RoomChatMessage) -> Unit)? = null
    var onSystemMessage: ((text: String) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scopeExceptionHandler = CoroutineExceptionHandler { _, err ->
        val msg = err.message ?: "MovieSync sync error"
        postStatus(msg)
        mainHandler.post { runCatching { showToast(msg) } }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + scopeExceptionHandler)
    private val repo = RoomRepository()

    private val syncTransport = object : SyncTransport {
        override fun isSseHealthy(nowMs: Long): Boolean = repo.isSseHealthy(nowMs)
        override suspend fun updatePlayback(playback: RoomPlayback) = repo.updatePlayback(playback)
        override suspend fun sendChatMessage(
            senderId: String,
            senderName: String,
            text: String,
            system: Boolean,
            messageId: String,
        ): Boolean = repo.sendChatMessage(senderId, senderName, text, system, messageId)
        override suspend fun refreshRoomSnapshot(): RoomState? = repo.refreshRoomSnapshot()
        override suspend fun fetchChatSince(sinceTimestampMs: Long): List<RoomChatMessage> =
            repo.fetchChatSince(sinceTimestampMs)
    }

    private val engine = SyncEngine(
        myClientId = myClientId,
        player = MovieSyncPlayback,
        transport = syncTransport,
        scope = scope,
    ).apply {
        localNameProvider = { localDisplayName() }
        pollIntervalMsProvider = { pollIntervalMs() }
        onEpisodeHint = { hint -> this@MovieSyncManager.onEpisodeHint?.invoke(hint) }
        onChatMessageAdded = { msg ->
            if (msg.senderId != myClientId) {
                if (msg.system) {
                    this@MovieSyncManager.onSystemMessage?.invoke(msg.text)
                } else {
                    this@MovieSyncManager.onChatMessage?.invoke(msg.senderName.ifBlank { "Guest" }, msg.text)
                }
            }
        }
        onChatMessageUpdated = { msg ->
            this@MovieSyncManager.onChatMessageStateChanged?.invoke(msg)
            if (msg.deliveryState == ChatDeliveryState.FAILED && msg.senderId == myClientId) {
                showToast("Failed to send chat message")
            }
        }
    }

    private var forceNextSync: Boolean = false
    private var hasSeenSelfInRoster: Boolean = false
    private var hasCompletedInitialSseConnect: Boolean = false

    fun localDisplayName(): String {
        val custom = CloudStreamApp.getKey<String>("wp_display_name")?.trim()
        if (!custom.isNullOrEmpty()) return custom
        return if (role == Role.HOST) "Host" else "Guest"
    }

    fun buildShareString(): String? {
        val code = currentPin ?: return null
        val key = currentRoomKey
        val fragment = if (!key.isNullOrBlank()) "$code:$key" else code
        val db = currentDatabaseUrl ?: return fragment
        return "$db#$fragment"
    }

    fun createRoom(): String? {
        val dbUrl = savedDatabaseUrl()
        if (dbUrl == null) {
            postStatus("Set your Firebase Database URL first.")
            mainHandler.post { showToast("Set your Firebase Database URL in Settings first") }
            return null
        }

        stopRoomJobs()
        resetRoomTracking()
        val code = RoomUrlHelper.generateRoomCode()
        val roomKey = RoomCrypto.generateKeyBase64()
        role = Role.HOST
        currentHostCid = myClientId
        currentDatabaseUrl = dbUrl
        currentPin = code
        currentRoomKey = roomKey
        connectionState = ConnectionState.CONNESSIONE_IN_CORSO
        postStatus("Creating room $code...")

        val initialPlayback = captureLocalPlayback(seq = 1L, commandType = PlaybackCommandType.SYNC)
        engine.seedSequences(1L)

        scope.launch {
            val res = withContext(Dispatchers.IO) {
                repo.createRoom(
                    dbUrl,
                    myClientId,
                    localDisplayName(),
                    initialPlayback,
                    roomCode = code,
                    roomKeyBase64 = roomKey,
                )
            }
            res.onSuccess { createdCode ->
                currentPin = createdCode
                hasSeenSelfInRoster = true
                knownParticipantIds.add(myClientId)
                connectionState = ConnectionState.CONNESSO
                postStatus("Encrypted room $createdCode active. Copy invite link to share.")
                mainHandler.post { onParticipantsChanged?.invoke() }
                startFirebaseStream()
                startPollingLoop()
            }.onFailure { err ->
                role = Role.IDLE
                currentPin = null
                currentRoomKey = null
                connectionState = ConnectionState.DISCONNESSO
                val msg = err.message ?: "Failed to create room"
                postStatus(msg)
                mainHandler.post {
                    onParticipantsChanged?.invoke()
                    showToast(msg)
                }
            }
        }
        return code
    }

    fun joinRoom(pinOrUrl: String) {
        val parsed = RoomUrlHelper.parseJoinInputWithReason(pinOrUrl, savedDatabaseUrl())
        val target = when (parsed) {
            is JoinParseResult.Success -> parsed.target
            is JoinParseResult.Error -> {
                postStatus(parsed.message)
                mainHandler.post { showToast(parsed.message) }
                return
            }
        }

        if (savedDatabaseUrl().isNullOrBlank()) {
            saveDatabaseUrl(target.databaseUrl)
        }
        stopRoomJobs()
        resetRoomTracking()
        role = Role.GUEST
        currentPin = target.roomCode
        currentRoomKey = target.roomKey
        currentDatabaseUrl = target.databaseUrl
        connectionState = ConnectionState.CONNESSIONE_IN_CORSO
        postStatus("Joining room ${target.roomCode}...")

        scope.launch {
            val res = withContext(Dispatchers.IO) {
                repo.joinRoom(target.databaseUrl, target.roomCode, target.roomKey, myClientId, localDisplayName())
            }
            res.onSuccess { initialState ->
                runCatching {
                    hasSeenSelfInRoster = true
                    connectionState = ConnectionState.CONNESSO
                    applyRoomState(initialState, forceSync = true)
                    scope.launch(Dispatchers.IO) {
                        runCatching {
                            repo.sendChatMessage(myClientId, localDisplayName(), "${localDisplayName()} joined the room", system = true)
                        }
                    }
                    startFirebaseStream()
                    startPollingLoop()
                }.onFailure { err ->
                    stopRoomJobs()
                    resetRoomTracking()
                    role = Role.IDLE
                    currentPin = null
                    currentRoomKey = null
                    currentDatabaseUrl = null
                    connectionState = ConnectionState.DISCONNESSO
                    val msg = err.message ?: "Failed to initialize room session"
                    postStatus(msg)
                    mainHandler.post { showToast(msg) }
                }
            }.onFailure { err ->
                role = Role.IDLE
                currentPin = null
                currentRoomKey = null
                currentDatabaseUrl = null
                connectionState = ConnectionState.DISCONNESSO
                val msg = err.message ?: "Failed to join room"
                postStatus(msg)
                mainHandler.post { showToast(msg) }
            }
        }
    }

    fun leaveRoom() {
        val wasInRoom = role != Role.IDLE
        val myName = localDisplayName()
        stopRoomJobs()
        role = Role.IDLE
        currentPin = null
        currentRoomKey = null
        currentDatabaseUrl = null
        currentHostCid = null
        peerPresent = false
        roomLocked = false
        participantsList = emptyList()
        connectionState = ConnectionState.DISCONNESSO
        resetRoomTracking()

        if (wasInRoom) {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { repo.sendChatMessage(myClientId, myName, "$myName left the room", system = true) }
                repo.leaveRoom(myClientId)
            }
        } else {
            repo.stopLocalOnly()
        }

        postStatus("Ready to start or join a party.")
        mainHandler.post {
            onPeerConnected?.invoke(false)
            onParticipantsChanged?.invoke()
        }
    }

    fun endRoom() {
        if (role != Role.HOST) {
            leaveRoom()
            return
        }
        stopRoomJobs()
        role = Role.IDLE
        currentPin = null
        currentRoomKey = null
        currentDatabaseUrl = null
        currentHostCid = null
        peerPresent = false
        roomLocked = false
        participantsList = emptyList()
        connectionState = ConnectionState.DISCONNESSO
        resetRoomTracking()

        CoroutineScope(Dispatchers.IO).launch {
            repo.endRoom()
        }

        postStatus("Room ended.")
        mainHandler.post {
            showToast("Room ended")
            onPeerConnected?.invoke(false)
            onParticipantsChanged?.invoke()
        }
    }

    fun release() {
        stopRoomJobs()
        repo.stopLocalOnly()
        scope.cancel()
    }

    fun requestResyncNow() {
        if (role == Role.IDLE) return
        if (role == Role.HOST) {
            val pb = captureLocalPlayback(seq = engine.nextLocalSequence(), commandType = PlaybackCommandType.SYNC)
            scope.launch(Dispatchers.IO) { repo.updatePlayback(pb) }
            mainHandler.post { showToast("Synced room to your playback position") }
        } else {
            forceNextSync = true
            scope.launch(Dispatchers.IO) {
                val db = currentDatabaseUrl ?: return@launch
                val code = currentPin ?: return@launch
                val res = RoomRepository().run {
                    // Fetch fresh snapshot via REST client
                    val client = com.purveshshinde.streamforge.moviesync.sync.FirebaseSyncClient()
                    val (status, body) = client.getJson("$db/rooms/$code/playback.json")
                    if (status in 200..299 && body.isNotBlank() && body != "null") {
                        val obj = org.json.JSONObject(body)
                        RoomPlayback(
                            isPlaying = obj.optBoolean("isPlaying", false),
                            positionMs = obj.optLong("positionMs", 0L),
                            updatedAt = obj.optLong("updatedAt", 0L),
                            playbackSpeed = obj.optDouble("playbackSpeed", 1.0),
                            mediaTitle = obj.optString("mediaTitle"),
                            episodeIndex = obj.optInt("episodeIndex", 0),
                            seasonIndex = obj.optInt("seasonIndex", 0),
                            actionBy = obj.optString("actionBy"),
                            sequence = obj.optLong("sequence", 0L),
                        )
                    } else null
                }
                if (res != null) {
                    engine.applyRemotePlayback(res, force = true)
                }
            }
        }
    }

    fun sendChatMessage(text: String) {
        engine.sendChat(text)
    }

    fun sendChatMessageOptimistic(text: String): RoomChatMessage? = engine.sendChat(text)

    fun retryChatMessage(messageId: String) {
        engine.retryChat(messageId)
    }

    fun sendPermissionsToGuest(permissions: ParticipantPermissions) {
        sendPermissionsToGuest(permissions.canPlayPause, permissions.canSeek, permissions.canNextEpisode)
    }

    fun sendPermissionsToGuest(canPlayPause: Boolean, canSeek: Boolean, canNextEpisode: Boolean) {
        if (role != Role.HOST) return
        val updated = ParticipantPermissions(canPlayPause, canSeek, canNextEpisode)
        guestPermissions = updated
        scope.launch(Dispatchers.IO) {
            repo.updatePermissions(
                RoomPermissions(
                    allowGuestPlayPause = canPlayPause,
                    allowGuestSeek = canSeek,
                    allowGuestEpisodeChange = canNextEpisode,
                )
            )
        }
    }

    fun setRoomLock(locked: Boolean) {
        if (role != Role.HOST) return
        roomLocked = locked
        scope.launch(Dispatchers.IO) { repo.setLocked(locked) }
        mainHandler.post { onParticipantsChanged?.invoke() }
    }

    fun kickParticipant(cid: String) {
        if (role != Role.HOST || cid == myClientId) return
        scope.launch(Dispatchers.IO) { repo.kickParticipant(cid) }
    }

    fun promoteParticipant(cid: String) {
        if (role != Role.HOST || cid == myClientId) return
        scope.launch(Dispatchers.IO) { repo.promoteHost(myClientId, cid) }
    }

    fun goToNextEpisode() {
        if (role == Role.IDLE) return
        if (role == Role.GUEST && !myPermissions.canNextEpisode) {
            mainHandler.post { showToast("Host disabled episode changes for guests") }
            return
        }
        MovieSyncPlayback.nextEpisode(localUserAction = true)
        val title = "Next Episode"
        val pb = captureLocalPlayback(seq = engine.nextLocalSequence(), commandType = PlaybackCommandType.SYNC).copy(mediaTitle = title)
        scope.launch(Dispatchers.IO) {
            repo.updatePlayback(pb)
            repo.sendChatMessage(myClientId, localDisplayName(), "${localDisplayName()} switched episode: $title", system = true)
        }
    }

    private fun startFirebaseStream() {
        repo.startListening(
            scope = scope,
            deviceId = myClientId,
            onConnected = {
                mainHandler.post {
                    if (role == Role.IDLE) return@post
                    connectionState = ConnectionState.CONNESSO
                    if (hasCompletedInitialSseConnect) {
                        engine.onSseReconnected()
                    }
                    hasCompletedInitialSseConnect = true
                }
            },
            onReconnecting = {
                mainHandler.post {
                    if (role != Role.IDLE) {
                        connectionState = ConnectionState.RICONNESSIONE_IN_CORSO
                    }
                }
            },
            onStateChanged = { state ->
                mainHandler.post {
                    if (role == Role.IDLE) return@post
                    runCatching {
                        applyRoomState(state, forceSync = forceNextSync)
                        forceNextSync = false
                    }
                }
            },
            onRoomDeleted = {
                mainHandler.post {
                    stopRoomJobs()
                    role = Role.IDLE
                    currentPin = null
                    currentRoomKey = null
                    currentDatabaseUrl = null
                    currentHostCid = null
                    peerPresent = false
                    roomLocked = false
                    participantsList = emptyList()
                    connectionState = ConnectionState.DISCONNESSO
                    resetRoomTracking()
                    postStatus("Host ended the Movie Sync")
                    showToast("Host ended the Movie Sync")
                    onPeerConnected?.invoke(false)
                    onParticipantsChanged?.invoke()
                }
            },
            onError = { err ->
                postStatus(err)
                mainHandler.post { showToast(err) }
            }
        )
    }

    private fun applyRoomState(state: RoomState, forceSync: Boolean) {
        // 1. Check if kicked
        val selfInRoster = state.participants.containsKey(myClientId)
        if (hasSeenSelfInRoster && !selfInRoster && role != Role.IDLE) {
            mainHandler.post { showToast("You were removed from the room") }
            leaveRoom()
            return
        }

        // 2. Meta & Host migration
        roomLocked = state.meta.locked
        if (state.meta.hostId.isNotBlank()) {
            currentHostCid = state.meta.hostId
            role = if (state.meta.hostId == myClientId) Role.HOST else Role.GUEST
        }

        // 3. Permissions
        val perms = ParticipantPermissions(
            canPlayPause = state.permissions.allowGuestPlayPause,
            canSeek = state.permissions.allowGuestSeek,
            canNextEpisode = state.permissions.allowGuestEpisodeChange,
        )
        guestPermissions = perms
        myPermissions = if (role == Role.HOST) ParticipantPermissions(true, true, true) else perms
        engine.canPlayPause = myPermissions.canPlayPause
        engine.canSeek = myPermissions.canSeek
        engine.canNextEpisode = myPermissions.canNextEpisode

        // 4. Participants roster
        val sorted = state.participants.values.sortedBy { it.joinedAt }
        val others = sorted.filter { it.id != myClientId }
            .mapIndexed { idx, p -> MovieSyncParticipant(p.id, p.name, idx + 1) }
        participantsList = others

        val newPeerPresent = others.isNotEmpty()
        if (newPeerPresent != peerPresent) {
            peerPresent = newPeerPresent
            mainHandler.post { onPeerConnected?.invoke(newPeerPresent) }
        }

        val currentIds = state.participants.keys
        if (knownParticipantIds.isNotEmpty()) {
            for (p in sorted) {
                if (p.id != myClientId && !knownParticipantIds.contains(p.id)) {
                    mainHandler.post { onSystemMessage?.invoke("${p.name} joined") }
                }
            }
        }
        knownParticipantIds.clear()
        knownParticipantIds.addAll(currentIds)

        val label = if (role == Role.HOST) {
            "Hosting room ${currentPin.orEmpty()} (${state.participants.size}/$MAX_PARTICIPANTS)"
        } else {
            "Connected to room ${currentPin.orEmpty()} (${state.participants.size}/$MAX_PARTICIPANTS)"
        }
        postStatus(label)
        mainHandler.post { onParticipantsChanged?.invoke() }

        // 5. Playback sync & 6. Chat messages via SyncEngine
        engine.applyRoomSnapshot(state, forceSync = forceSync)
    }

    private fun startPollingLoop() {
        MovieSyncPlayback.attachPlayerListener(
            onPlayWhenReadyChanged = { playWhenReady ->
                if (role != Role.IDLE) {
                    engine.onLocalPlayWhenReadyChanged(playWhenReady)
                }
            },
            onSeek = { positionMs ->
                if (role != Role.IDLE) {
                    engine.onLocalSeek(positionMs)
                }
            },
            onStateChanged = { kind ->
                mainHandler.post {
                    onBufferingGateChanged?.invoke(kind == PlaybackStateKind.BUFFERING)
                }
            },
        )
        engine.startLoops { role != Role.IDLE }
    }

    private fun captureLocalPlayback(
        seq: Long,
        commandType: PlaybackCommandType = PlaybackCommandType.SYNC,
    ): RoomPlayback {
        return RoomPlayback(
            isPlaying = MovieSyncPlayback.getPlayWhenReady(),
            positionMs = MovieSyncPlayback.getPosition() ?: 0L,
            updatedAt = System.currentTimeMillis(),
            playbackSpeed = 1.0,
            mediaTitle = "",
            episodeIndex = 0,
            seasonIndex = 0,
            actionBy = myClientId,
            sequence = seq,
            commandId = UUID.randomUUID().toString(),
            commandType = commandType.name,
        )
    }

    private fun stopRoomJobs() {
        MovieSyncPlayback.detachPlayerListener()
        engine.stopLoops()
    }

    private fun resetRoomTracking() {
        engine.reset()
        forceNextSync = false
        hasSeenSelfInRoster = false
        hasCompletedInitialSseConnect = false
        knownParticipantIds.clear()
    }

    private fun postStatus(text: String) {
        mainHandler.post { onStatusText?.invoke(text) }
    }
}
