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
import com.purveshshinde.streamforge.moviesync.sync.JoinParseResult
import com.purveshshinde.streamforge.moviesync.sync.RoomChatMessage
import com.purveshshinde.streamforge.moviesync.sync.RoomCrypto
import com.purveshshinde.streamforge.moviesync.sync.RoomParticipant
import com.purveshshinde.streamforge.moviesync.sync.RoomPermissions
import com.purveshshinde.streamforge.moviesync.sync.RoomPlayback
import com.purveshshinde.streamforge.moviesync.sync.RoomRepository
import com.purveshshinde.streamforge.moviesync.sync.RoomState
import com.purveshshinde.streamforge.moviesync.sync.RoomUrlHelper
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

        private const val ECHO_WINDOW_MS = 450L
        private const val DRIFT_THRESHOLD_MS = 1000L
        private const val PLAY_STATE_DRIFT_THRESHOLD_MS = 350L
        private const val SEEK_JUMP_THRESHOLD_MS = 900L
        private const val SEEK_SEND_DEBOUNCE_MS = 80L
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
    private val seenChatIds = mutableSetOf<String>()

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
    var onSystemMessage: ((text: String) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val repo = RoomRepository()

    private var pollJob: Job? = null
    private var seekDebounceJob: Job? = null

    private var lastAppliedSequence: Long = 0L
    private var localSequence: Long = 0L
    private var lastRemoteCommandMs: Long = 0L
    private var forceNextSync: Boolean = false
    private var hasSeenSelfInRoster: Boolean = false

    private var lastPolledPlaying: Boolean? = null
    private var lastPolledPositionMs: Long? = null
    private var lastPolledTitle: String? = null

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

        val initialPlayback = captureLocalPlayback(seq = 1L)
        localSequence = 1L
        lastAppliedSequence = 1L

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
                hasSeenSelfInRoster = true
                connectionState = ConnectionState.CONNESSO
                applyRoomState(initialState, forceSync = true)
                scope.launch(Dispatchers.IO) {
                    repo.sendChatMessage(myClientId, localDisplayName(), "${localDisplayName()} joined the room", system = true)
                }
                startFirebaseStream()
                startPollingLoop()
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
            val pb = captureLocalPlayback(seq = ++localSequence)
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
                    applyRemotePlayback(res, force = true)
                }
            }
        }
    }

    fun sendChatMessage(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || role == Role.IDLE) return
        scope.launch(Dispatchers.IO) {
            repo.sendChatMessage(myClientId, localDisplayName(), clean, system = false)
        }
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
        val pb = captureLocalPlayback(seq = ++localSequence).copy(mediaTitle = title)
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
                connectionState = ConnectionState.CONNESSO
            },
            onReconnecting = {
                connectionState = ConnectionState.RICONNESSIONE_IN_CORSO
            },
            onStateChanged = { state ->
                applyRoomState(state, forceSync = forceNextSync)
                forceNextSync = false
            },
            onRoomDeleted = {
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
                mainHandler.post {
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

        // 5. Playback sync
        applyRemotePlayback(state.playback, force = forceSync)

        // 6. Chat messages (sorted by timestamp, deduplicated)
        state.chat.values.sortedBy { it.timestamp }.forEach { msg ->
            if (seenChatIds.add(msg.id) && msg.senderId != myClientId) {
                mainHandler.post {
                    if (msg.system) {
                        onSystemMessage?.invoke(msg.text)
                    } else {
                        onChatMessage?.invoke(msg.senderName.ifBlank { "Guest" }, msg.text)
                    }
                }
            }
        }
    }

    private fun applyRemotePlayback(remote: RoomPlayback, force: Boolean) {
        if (remote.sequence <= 0L) return
        if (!force) {
            if (remote.actionBy == myClientId) return
            if (remote.sequence <= lastAppliedSequence) return
        }

        lastAppliedSequence = maxOf(lastAppliedSequence, remote.sequence)
        localSequence = maxOf(localSequence, remote.sequence)
        lastRemoteCommandMs = System.currentTimeMillis()

        val now = System.currentTimeMillis()
        val expectedPos = if (remote.isPlaying && remote.updatedAt > 0L) {
            (remote.positionMs + ((now - remote.updatedAt).coerceAtLeast(0L) * remote.playbackSpeed).toLong())
        } else {
            remote.positionMs
        }

        lastPolledPlaying = remote.isPlaying
        lastPolledPositionMs = expectedPos

        mainHandler.post {
            val localPlaying = MovieSyncPlayback.getIsPlaying()
            val localPos = MovieSyncPlayback.getPosition()
            val playStateChanged = localPlaying != remote.isPlaying

            if (playStateChanged) {
                if (remote.isPlaying) MovieSyncPlayback.play() else MovieSyncPlayback.pause()
            }

            if (localPos != null && expectedPos >= 0L) {
                val drift = abs(localPos - expectedPos)
                val threshold = if (playStateChanged) PLAY_STATE_DRIFT_THRESHOLD_MS else DRIFT_THRESHOLD_MS
                if (force || drift > threshold) {
                    MovieSyncPlayback.seekTo(expectedPos)
                }
            }

            if (remote.mediaTitle.isNotBlank() && remote.mediaTitle != lastPolledTitle) {
                onEpisodeHint?.invoke(remote.mediaTitle)
            }
        }
    }

    private fun startPollingLoop() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && role != Role.IDLE) {
                delay(pollIntervalMs())
                val now = System.currentTimeMillis()
                if (now - lastRemoteCommandMs < ECHO_WINDOW_MS) continue

                val isPlaying = MovieSyncPlayback.getIsPlaying()
                val posMs = MovieSyncPlayback.getPosition() ?: continue
                val title = ""

                val prevPlaying = lastPolledPlaying
                val prevPos = lastPolledPositionMs
                val prevTitle = lastPolledTitle

                lastPolledPlaying = isPlaying
                lastPolledPositionMs = posMs
                lastPolledTitle = title

                if (prevPlaying == null || prevPos == null) continue

                val playChanged = isPlaying != prevPlaying
                val expectedStep = if (prevPlaying) pollIntervalMs() else 0L
                val seeked = abs((posMs - prevPos) - expectedStep) > SEEK_JUMP_THRESHOLD_MS
                val titleChanged = title.isNotBlank() && prevTitle != null && title != prevTitle

                if (!playChanged && !seeked && !titleChanged) continue

                if (role == Role.GUEST) {
                    if (playChanged && !myPermissions.canPlayPause) continue
                    if (seeked && !myPermissions.canSeek) continue
                    if (titleChanged && !myPermissions.canNextEpisode) continue
                }

                if (seeked) {
                    seekDebounceJob?.cancel()
                    seekDebounceJob = scope.launch {
                        delay(SEEK_SEND_DEBOUNCE_MS)
                        val pb = captureLocalPlayback(seq = ++localSequence)
                        withContext(Dispatchers.IO) { repo.updatePlayback(pb) }
                    }
                } else {
                    val pb = captureLocalPlayback(seq = ++localSequence)
                    launch(Dispatchers.IO) { repo.updatePlayback(pb) }
                }
            }
        }
    }

    private fun captureLocalPlayback(seq: Long): RoomPlayback {
        return RoomPlayback(
            isPlaying = MovieSyncPlayback.getIsPlaying(),
            positionMs = MovieSyncPlayback.getPosition() ?: 0L,
            updatedAt = System.currentTimeMillis(),
            playbackSpeed = 1.0,
            mediaTitle = "",
            episodeIndex = 0,
            seasonIndex = 0,
            actionBy = myClientId,
            sequence = seq,
        )
    }

    private fun stopRoomJobs() {
        pollJob?.cancel()
        pollJob = null
        seekDebounceJob?.cancel()
        seekDebounceJob = null
    }

    private fun resetRoomTracking() {
        lastAppliedSequence = 0L
        localSequence = 0L
        lastRemoteCommandMs = 0L
        forceNextSync = false
        hasSeenSelfInRoster = false
        knownParticipantIds.clear()
        seenChatIds.clear()
        lastPolledPlaying = null
        lastPolledPositionMs = null
        lastPolledTitle = null
    }

    private fun postStatus(text: String) {
        mainHandler.post { onStatusText?.invoke(text) }
    }
}
