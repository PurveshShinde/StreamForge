package com.purveshshinde.streamforge.moviesync.core

import com.purveshshinde.streamforge.moviesync.MovieSyncPlaybackBridge
import com.purveshshinde.streamforge.moviesync.PlaybackStateKind
import com.purveshshinde.streamforge.moviesync.sync.ChatDeliveryState
import com.purveshshinde.streamforge.moviesync.sync.PlaybackCommandType
import com.purveshshinde.streamforge.moviesync.sync.RoomChatMessage
import com.purveshshinde.streamforge.moviesync.sync.RoomPlayback
import com.purveshshinde.streamforge.moviesync.sync.RoomState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

interface SyncTransport {
    fun isSseHealthy(nowMs: Long): Boolean
    suspend fun updatePlayback(playback: RoomPlayback)
    suspend fun sendChatMessage(
        senderId: String,
        senderName: String,
        text: String,
        system: Boolean,
        messageId: String,
    ): Boolean
    suspend fun refreshRoomSnapshot(): RoomState?
    suspend fun fetchChatSince(sinceTimestampMs: Long): List<RoomChatMessage>
}

interface SyncClock {
    fun nowMs(): Long
}

object SystemSyncClock : SyncClock {
    override fun nowMs(): Long = System.currentTimeMillis()
}

/**
 * Pure-Kotlin synchronization, command-echo suppression, SSE-fallback, and optimistic-chat engine.
 * Free of Android framework dependencies so all playback, SSE, and chat flows are unit-testable on JVM.
 */
class SyncEngine(
    val myClientId: String,
    private val player: MovieSyncPlaybackBridge,
    private val transport: SyncTransport,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val clock: SyncClock = SystemSyncClock,
) {
    companion object {
        const val DRIFT_THRESHOLD_MS = 1000L
        const val PLAY_STATE_DRIFT_THRESHOLD_MS = 350L
        const val SEEK_JUMP_THRESHOLD_MS = 900L
        const val REMOTE_PLAY_ECHO_TTL_MS = 800L
        const val REMOTE_SEEK_ECHO_TTL_MS = 1200L
        const val FALLBACK_ECHO_WINDOW_MS = 250L
        const val SNAPSHOT_RETRY_MS = 5_000L
        private const val MAX_PROCESSED_COMMANDS = 256
        private const val MAX_CHAT_HISTORY = 500
    }

    var canPlayPause: Boolean = true
    var canSeek: Boolean = true
    var canNextEpisode: Boolean = true
    var localNameProvider: () -> String = { "Guest" }
    var pollIntervalMsProvider: () -> Long = { 100L }

    var onChatMessageAdded: ((RoomChatMessage) -> Unit)? = null
    var onChatMessageUpdated: ((RoomChatMessage) -> Unit)? = null
    var onEpisodeHint: ((String) -> Unit)? = null

    private val stateLock = Any()
    private val processedCommandIds = LinkedHashSet<String>()
    private val seenChatIds = LinkedHashSet<String>()
    private val chatHistoryList = mutableListOf<RoomChatMessage>()

    private var lastAppliedSequence: Long = 0L
    private var lastAppliedUpdatedAt: Long = 0L
    private var localSequence: Long = 0L
    private var lastChatTimestampMs: Long = 0L
    private var lastSnapshotAttemptMs: Long = 0L

    private var lastRemoteCommandMs: Long = 0L
    private var lastRemotePlayState: Boolean? = null
    private var expectedRemotePlayState: Boolean? = null
    private var expectedRemotePlayDeadlineMs: Long = 0L
    private var expectedRemoteSeekMs: Long? = null
    private var expectedRemoteSeekDeadlineMs: Long = 0L

    private var lastPolledPlayWhenReady: Boolean? = null
    private var lastPolledPositionMs: Long? = null
    private var lastPolledTitle: String? = null

    private var pollJob: Job? = null
    private val fallbackInFlight = AtomicBoolean(false)
    private val reconnectFetchInFlight = AtomicBoolean(false)

    fun getChatHistory(): List<RoomChatMessage> = synchronized(stateLock) {
        chatHistoryList.sortedWith(compareBy({ it.timestamp }, { it.id }))
    }

    fun seedSequences(sequence: Long) = synchronized(stateLock) {
        lastAppliedSequence = maxOf(lastAppliedSequence, sequence)
        localSequence = maxOf(localSequence, sequence)
    }

    fun nextLocalSequence(): Long = synchronized(stateLock) { ++localSequence }

    fun reset() = synchronized(stateLock) {
        processedCommandIds.clear()
        seenChatIds.clear()
        chatHistoryList.clear()
        lastAppliedSequence = 0L
        lastAppliedUpdatedAt = 0L
        localSequence = 0L
        lastChatTimestampMs = 0L
        lastSnapshotAttemptMs = 0L
        lastRemoteCommandMs = 0L
        lastRemotePlayState = null
        expectedRemotePlayState = null
        expectedRemotePlayDeadlineMs = 0L
        expectedRemoteSeekMs = null
        expectedRemoteSeekDeadlineMs = 0L
        lastPolledPlayWhenReady = null
        lastPolledPositionMs = null
        lastPolledTitle = null
    }

    fun startLoops(isActiveCheck: () -> Boolean) {
        pollJob?.cancel()
        pollJob = scope.launch(mainDispatcher) {
            while (isActive && isActiveCheck()) {
                delay(pollIntervalMsProvider())
                try {
                    tickOnce()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun stopLoops() {
        pollJob?.cancel()
        pollJob = null
    }

    /**
     * Single deterministic tick: checks SSE health for REST fallback, and polls player state
     * as a safety net (never broadcasting pauses during BUFFERING or ENDED).
     */
    fun tickOnce() {
        val now = clock.nowMs()
        if (!transport.isSseHealthy(now) && now - lastSnapshotAttemptMs >= SNAPSHOT_RETRY_MS) {
            if (fallbackInFlight.compareAndSet(false, true)) {
                lastSnapshotAttemptMs = now
                scope.launch(ioDispatcher) {
                    try {
                        transport.refreshRoomSnapshot()?.let { snap ->
                            applyRoomSnapshot(snap, forceSync = false)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                    } finally {
                        fallbackInFlight.set(false)
                    }
                }
            }
        }

        val stateKind = player.getPlaybackStateKind()
        if (stateKind == PlaybackStateKind.BUFFERING || stateKind == PlaybackStateKind.ENDED) {
            // Never treat buffering or completion as an intentional user pause
            player.getPosition()?.let { lastPolledPositionMs = it }
            return
        }

        val playWhenReady = player.getPlayWhenReady()
        val posMs = player.getPosition() ?: return
        val prevPlaying = lastPolledPlayWhenReady
        val prevPos = lastPolledPositionMs

        if (prevPlaying == null || prevPos == null) {
            lastPolledPlayWhenReady = playWhenReady
            lastPolledPositionMs = posMs
            return
        }

        if (playWhenReady != prevPlaying) {
            lastPolledPlayWhenReady = playWhenReady
            lastPolledPositionMs = posMs
            onLocalPlayWhenReadyChanged(playWhenReady)
            return
        }

        val expectedStep = if (prevPlaying) pollIntervalMsProvider() else 0L
        val seeked = abs((posMs - prevPos) - expectedStep) > SEEK_JUMP_THRESHOLD_MS
        lastPolledPositionMs = posMs
        if (seeked) {
            onLocalSeek(posMs)
        }
    }

    /**
     * Event-driven callback when local playWhenReady changes (0ms latency for intentional play/pause).
     */
    fun onLocalPlayWhenReadyChanged(playWhenReady: Boolean) {
        val stateKind = player.getPlaybackStateKind()
        if (stateKind == PlaybackStateKind.ENDED) return

        val now = clock.nowMs()
        val suppressed = synchronized(stateLock) {
            val expected = expectedRemotePlayState
            if (expected != null && now <= expectedRemotePlayDeadlineMs && expected == playWhenReady) {
                expectedRemotePlayState = null
                true
            } else if (now - lastRemoteCommandMs < FALLBACK_ECHO_WINDOW_MS && lastRemotePlayState == playWhenReady) {
                true
            } else {
                false
            }
        }
        lastPolledPlayWhenReady = playWhenReady
        if (suppressed || !canPlayPause) return

        val cmdType = if (playWhenReady) PlaybackCommandType.PLAY else PlaybackCommandType.PAUSE
        broadcastLocalPlayback(cmdType, playWhenReady, player.getPosition() ?: 0L)
    }

    /**
     * Event-driven callback when local seek occurs.
     */
    fun onLocalSeek(positionMs: Long) {
        val now = clock.nowMs()
        val suppressed = synchronized(stateLock) {
            val expected = expectedRemoteSeekMs
            if (expected != null && now <= expectedRemoteSeekDeadlineMs && abs(positionMs - expected) <= 1500L) {
                expectedRemoteSeekMs = null
                true
            } else {
                false
            }
        }
        lastPolledPositionMs = positionMs
        if (suppressed || !canSeek) return

        broadcastLocalPlayback(PlaybackCommandType.SEEK, player.getPlayWhenReady(), positionMs)
    }

    private fun broadcastLocalPlayback(type: PlaybackCommandType, isPlaying: Boolean, positionMs: Long) {
        val seq = nextLocalSequence()
        val pb = RoomPlayback(
            isPlaying = isPlaying,
            positionMs = positionMs.coerceAtLeast(0L),
            updatedAt = clock.nowMs(),
            playbackSpeed = 1.0,
            actionBy = myClientId,
            sequence = seq,
            commandId = UUID.randomUUID().toString(),
            commandType = type.name,
        )
        scope.launch(ioDispatcher) {
            transport.updatePlayback(pb)
        }
    }

    /**
     * Applies a remote [RoomPlayback] if it is newer and not already processed.
     * Returns true if applied to the player, false if ignored (duplicate/stale/self).
     */
    fun applyRemotePlayback(remote: RoomPlayback, force: Boolean = false): Boolean {
        if (remote.sequence <= 0L) return false
        val now = clock.nowMs()

        val accepted = synchronized(stateLock) {
            if (!force) {
                if (remote.actionBy == myClientId) return@synchronized false
                if (remote.commandId.isNotBlank() && processedCommandIds.contains(remote.commandId)) {
                    return@synchronized false
                }
                if (remote.sequence < lastAppliedSequence) return@synchronized false
                if (remote.sequence == lastAppliedSequence && remote.updatedAt <= lastAppliedUpdatedAt) {
                    return@synchronized false
                }
            }
            if (remote.commandId.isNotBlank()) {
                if (processedCommandIds.size >= MAX_PROCESSED_COMMANDS) {
                    val first = processedCommandIds.firstOrNull()
                    if (first != null) processedCommandIds.remove(first)
                }
                processedCommandIds.add(remote.commandId)
            }
            lastAppliedSequence = maxOf(lastAppliedSequence, remote.sequence)
            lastAppliedUpdatedAt = maxOf(lastAppliedUpdatedAt, remote.updatedAt)
            localSequence = maxOf(localSequence, remote.sequence)
            lastRemoteCommandMs = now
            lastRemotePlayState = remote.isPlaying
            true
        }
        if (!accepted) return false

        val expectedPos = if (remote.isPlaying && remote.updatedAt > 0L) {
            remote.positionMs + ((now - remote.updatedAt).coerceAtLeast(0L) * remote.playbackSpeed).toLong()
        } else {
            remote.positionMs
        }

        lastPolledPlayWhenReady = remote.isPlaying
        lastPolledPositionMs = expectedPos

        val executeBlock = {
            val localPlaying = player.getPlayWhenReady()
            val localPos = player.getPosition()
            val playStateChanged = localPlaying != remote.isPlaying
            val drift = if (localPos != null && expectedPos >= 0L) abs(localPos - expectedPos) else 0L
            val threshold = if (playStateChanged) PLAY_STATE_DRIFT_THRESHOLD_MS else DRIFT_THRESHOLD_MS
            val needsSeek = localPos != null && expectedPos >= 0L && (force || drift > threshold)

            synchronized(stateLock) {
                lastRemoteCommandMs = clock.nowMs()
                if (playStateChanged) {
                    expectedRemotePlayState = remote.isPlaying
                    expectedRemotePlayDeadlineMs = clock.nowMs() + REMOTE_PLAY_ECHO_TTL_MS
                }
                if (needsSeek) {
                    expectedRemoteSeekMs = expectedPos
                    expectedRemoteSeekDeadlineMs = clock.nowMs() + REMOTE_SEEK_ECHO_TTL_MS
                }
            }

            if (playStateChanged) {
                if (remote.isPlaying) player.play() else player.pause()
            }
            if (needsSeek) {
                player.seekTo(expectedPos)
            }
            if (remote.mediaTitle.isNotBlank() && remote.mediaTitle != lastPolledTitle) {
                lastPolledTitle = remote.mediaTitle
                onEpisodeHint?.invoke(remote.mediaTitle)
            }
        }

        scope.launch(mainDispatcher) { runCatching { executeBlock() } }
        return true
    }

    fun applyRoomSnapshot(state: RoomState, forceSync: Boolean) {
        applyRemotePlayback(state.playback, force = forceSync)
        ingestChatMessages(state.chat.values.toList())
    }

    fun ingestChatMessages(messages: List<RoomChatMessage>) {
        val sorted = messages.sortedWith(compareBy({ it.timestamp }, { it.id }))
        for (msg in sorted) {
            val isNew = synchronized(stateLock) {
                if (msg.timestamp > lastChatTimestampMs) {
                    lastChatTimestampMs = msg.timestamp
                }
                if (!seenChatIds.add(msg.id)) {
                    // Update PENDING -> SENT if our optimistic local message just echoed from server
                    val idx = chatHistoryList.indexOfFirst { it.id == msg.id }
                    if (idx >= 0 && chatHistoryList[idx].deliveryState != ChatDeliveryState.SENT) {
                        val confirmed = msg.copy(deliveryState = ChatDeliveryState.SENT)
                        chatHistoryList[idx] = confirmed
                        scope.launch(mainDispatcher) { runCatching { onChatMessageUpdated?.invoke(confirmed) } }
                    }
                    false
                } else {
                    if (chatHistoryList.size >= MAX_CHAT_HISTORY) {
                        chatHistoryList.removeAt(0)
                    }
                    chatHistoryList.add(msg.copy(deliveryState = ChatDeliveryState.SENT))
                    true
                }
            }
            if (isNew && msg.senderId != myClientId) {
                scope.launch(mainDispatcher) { runCatching { onChatMessageAdded?.invoke(msg) } }
            }
        }
    }

    /**
     * Optimistically renders a local chat message immediately with [ChatDeliveryState.PENDING],
     * then delivers idempotently via [SyncTransport.sendChatMessage] using the same [msgId].
     */
    fun sendChat(text: String): RoomChatMessage? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val msgId = UUID.randomUUID().toString()
        val optimistic = RoomChatMessage(
            id = msgId,
            senderId = myClientId,
            senderName = localNameProvider(),
            text = clean,
            timestamp = clock.nowMs(),
            system = false,
            deliveryState = ChatDeliveryState.PENDING,
        )
        synchronized(stateLock) {
            seenChatIds.add(msgId)
            chatHistoryList.add(optimistic)
        }
        onChatMessageAdded?.invoke(optimistic)
        deliverChat(optimistic)
        return optimistic
    }

    fun retryChat(messageId: String) {
        val msg = synchronized(stateLock) {
            val idx = chatHistoryList.indexOfFirst { it.id == messageId }
            if (idx < 0) return
            val pending = chatHistoryList[idx].copy(deliveryState = ChatDeliveryState.PENDING)
            chatHistoryList[idx] = pending
            pending
        }
        onChatMessageUpdated?.invoke(msg)
        deliverChat(msg)
    }

    private fun deliverChat(msg: RoomChatMessage) {
        scope.launch(ioDispatcher) {
            val ok = runCatching {
                transport.sendChatMessage(
                    senderId = msg.senderId,
                    senderName = msg.senderName,
                    text = msg.text,
                    system = msg.system,
                    messageId = msg.id,
                )
            }.getOrDefault(false)
            val newState = if (ok) ChatDeliveryState.SENT else ChatDeliveryState.FAILED
            val updated = synchronized(stateLock) {
                val idx = chatHistoryList.indexOfFirst { it.id == msg.id }
                if (idx >= 0) {
                    val u = chatHistoryList[idx].copy(deliveryState = newState)
                    chatHistoryList[idx] = u
                    u
                } else null
            }
            if (updated != null) {
                scope.launch(mainDispatcher) { runCatching { onChatMessageUpdated?.invoke(updated) } }
            }
        }
    }

    fun onSseReconnected() {
        lastSnapshotAttemptMs = 0L
        if (!reconnectFetchInFlight.compareAndSet(false, true)) return
        val since = synchronized(stateLock) { lastChatTimestampMs }
        scope.launch(ioDispatcher) {
            try {
                val missed = transport.fetchChatSince(since)
                if (missed.isNotEmpty()) {
                    ingestChatMessages(missed)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            } finally {
                reconnectFetchInFlight.set(false)
            }
        }
    }
}
