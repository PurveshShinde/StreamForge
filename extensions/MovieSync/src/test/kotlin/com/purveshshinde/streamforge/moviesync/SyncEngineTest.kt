package com.purveshshinde.streamforge.moviesync

import com.purveshshinde.streamforge.moviesync.core.SyncClock
import com.purveshshinde.streamforge.moviesync.core.SyncEngine
import com.purveshshinde.streamforge.moviesync.core.SyncTransport
import com.purveshshinde.streamforge.moviesync.sync.ChatDeliveryState
import com.purveshshinde.streamforge.moviesync.sync.RoomChatMessage
import com.purveshshinde.streamforge.moviesync.sync.RoomPlayback
import com.purveshshinde.streamforge.moviesync.sync.RoomState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncEngineTest {

    private class FakeClock(var now: Long = 10_000L) : SyncClock {
        override fun nowMs(): Long = now
    }

    private class FakePlayer : MovieSyncPlaybackBridge {
        var active = true
        var playing = true
        var stateKind = PlaybackStateKind.READY
        var posMs = 5_000L
        var playCalls = 0
        var pauseCalls = 0
        val seekCalls = mutableListOf<Long>()

        var onPlayChanged: ((Boolean) -> Unit)? = null
        var onSeekCb: ((Long) -> Unit)? = null

        override fun isPlayerScreenActive(): Boolean = active
        override fun getIsPlaying(): Boolean = playing && stateKind != PlaybackStateKind.BUFFERING
        override fun getPlayWhenReady(): Boolean = playing
        override fun getPlaybackStateKind(): PlaybackStateKind = stateKind
        override fun getPosition(): Long = posMs

        override fun play() {
            playCalls++
            playing = true
            onPlayChanged?.invoke(true)
        }

        override fun pause() {
            pauseCalls++
            playing = false
            onPlayChanged?.invoke(false)
        }

        override fun seekTo(positionMs: Long) {
            seekCalls.add(positionMs)
            posMs = positionMs
            onSeekCb?.invoke(positionMs)
        }

        override fun nextEpisode(localUserAction: Boolean): Boolean = false
        override fun debugSnapshot(): String = "fake"
    }

    private class FakeTransport : SyncTransport {
        var sseHealthy = true
        val sentPlaybacks = mutableListOf<RoomPlayback>()
        val sentChats = mutableListOf<Pair<String, String>>() // messageId to text
        var chatSendShouldSucceed = true
        var snapshotRefreshCount = 0
        var snapshotToReturn: RoomState? = null
        val missedChatsToReturn = mutableListOf<RoomChatMessage>()

        override fun isSseHealthy(nowMs: Long): Boolean = sseHealthy

        override suspend fun updatePlayback(playback: RoomPlayback) {
            sentPlaybacks.add(playback)
        }

        override suspend fun sendChatMessage(
            senderId: String,
            senderName: String,
            text: String,
            system: Boolean,
            messageId: String,
        ): Boolean {
            sentChats.add(messageId to text)
            return chatSendShouldSucceed
        }

        override suspend fun refreshRoomSnapshot(): RoomState? {
            snapshotRefreshCount++
            return snapshotToReturn
        }

        override suspend fun fetchChatSince(sinceTimestampMs: Long): List<RoomChatMessage> =
            missedChatsToReturn.filter { it.timestamp >= sinceTimestampMs }
    }

    private fun createHarness(
        clientId: String,
        scope: TestScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        clock: FakeClock,
        player: FakePlayer,
        transport: FakeTransport,
    ): SyncEngine {
        val engine = SyncEngine(
            myClientId = clientId,
            player = player,
            transport = transport,
            scope = scope,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            clock = clock,
        )
        player.onPlayChanged = { engine.onLocalPlayWhenReadyChanged(it) }
        player.onSeekCb = { engine.onLocalSeek(it) }
        return engine
    }

    // --- Playback tests ---

    @Test
    fun userAPauses_userBPausesImmediately() = runTest {
        val disp = StandardTestDispatcher(testScheduler)
        val clock = FakeClock()
        val playerA = FakePlayer().apply { playing = true; posMs = 12_000L }
        val transportA = FakeTransport()
        val engineA = createHarness("A", this, disp, clock, playerA, transportA)

        val playerB = FakePlayer().apply { playing = true; posMs = 12_000L }
        val transportB = FakeTransport()
        val engineB = createHarness("B", this, disp, clock, playerB, transportB)

        // User A pauses intentionally
        playerA.playing = false
        engineA.onLocalPlayWhenReadyChanged(false)
        advanceUntilIdle()

        assertEquals(1, transportA.sentPlaybacks.size)
        val cmd = transportA.sentPlaybacks.first()
        assertFalse(cmd.isPlaying)
        assertEquals("PAUSE", cmd.commandType)

        // User B receives pause command
        assertTrue(engineB.applyRemotePlayback(cmd))
        advanceUntilIdle()
        assertFalse(playerB.playing)
        assertEquals(1, playerB.pauseCalls)
        assertEquals(0, transportB.sentPlaybacks.size)
    }

    @Test
    fun userAPlays_userBResumesImmediately() = runTest {
        val disp = StandardTestDispatcher(testScheduler)
        val clock = FakeClock()
        val playerA = FakePlayer().apply { playing = false; posMs = 20_000L }
        val transportA = FakeTransport()
        val engineA = createHarness("A", this, disp, clock, playerA, transportA)

        val playerB = FakePlayer().apply { playing = false; posMs = 20_000L }
        val transportB = FakeTransport()
        val engineB = createHarness("B", this, disp, clock, playerB, transportB)

        playerA.playing = true
        engineA.onLocalPlayWhenReadyChanged(true)
        advanceUntilIdle()

        val cmd = transportA.sentPlaybacks.single()
        assertTrue(cmd.isPlaying)
        assertEquals("PLAY", cmd.commandType)

        assertTrue(engineB.applyRemotePlayback(cmd))
        advanceUntilIdle()
        assertTrue(playerB.playing)
        assertEquals(1, playerB.playCalls)
    }

    @Test
    fun userASeeks_userBReceivesCorrectPosition() = runTest {
        val disp = StandardTestDispatcher(testScheduler)
        val clock = FakeClock()
        val playerA = FakePlayer().apply { playing = true; posMs = 5_000L }
        val transportA = FakeTransport()
        val engineA = createHarness("A", this, disp, clock, playerA, transportA)

        val playerB = FakePlayer().apply { playing = true; posMs = 5_000L }
        val transportB = FakeTransport()
        val engineB = createHarness("B", this, disp, clock, playerB, transportB)

        playerA.posMs = 45_000L
        engineA.onLocalSeek(45_000L)
        advanceUntilIdle()

        val cmd = transportA.sentPlaybacks.single()
        assertEquals(45_000L, cmd.positionMs)
        assertEquals("SEEK", cmd.commandType)

        engineB.applyRemotePlayback(cmd)
        advanceUntilIdle()
        assertEquals(45_000L, playerB.posMs)
        assertEquals(listOf(45_000L), playerB.seekCalls)
        assertEquals(0, transportB.sentPlaybacks.size)
    }

    @Test
    fun rapidPlayPausePlay_preservesMonotonicSequenceAndFinalPlay() = runTest {
        val disp = StandardTestDispatcher(testScheduler)
        val clock = FakeClock()
        val playerA = FakePlayer().apply { playing = false }
        val transportA = FakeTransport()
        val engineA = createHarness("A", this, disp, clock, playerA, transportA)

        val playerB = FakePlayer().apply { playing = false }
        val engineB = createHarness("B", this, disp, clock, playerB, FakeTransport())

        playerA.playing = true; engineA.onLocalPlayWhenReadyChanged(true)
        clock.now += 20
        playerA.playing = false; engineA.onLocalPlayWhenReadyChanged(false)
        clock.now += 20
        playerA.playing = true; engineA.onLocalPlayWhenReadyChanged(true)
        advanceUntilIdle()

        assertEquals(3, transportA.sentPlaybacks.size)
        assertTrue(transportA.sentPlaybacks[0].sequence < transportA.sentPlaybacks[1].sequence)
        assertTrue(transportA.sentPlaybacks[1].sequence < transportA.sentPlaybacks[2].sequence)

        transportA.sentPlaybacks.forEach { engineB.applyRemotePlayback(it) }
        advanceUntilIdle()
        assertTrue(playerB.playing)
    }

    @Test
    fun temporaryBuffering_andRecovery_doNotPauseOrDuplicate() = runTest {
        val disp = StandardTestDispatcher(testScheduler)
        val clock = FakeClock()
        val playerA = FakePlayer().apply { playing = true; stateKind = PlaybackStateKind.READY }
        val transportA = FakeTransport()
        val engineA = createHarness("A", this, disp, clock, playerA, transportA)

        engineA.tickOnce()
        clock.now += 100
        playerA.stateKind = PlaybackStateKind.BUFFERING
        engineA.tickOnce()
        clock.now += 100
        playerA.stateKind = PlaybackStateKind.READY
        engineA.tickOnce()
        advanceUntilIdle()

        assertEquals(0, transportA.sentPlaybacks.size)
    }

    @Test
    fun remotePause_doesNotEchoBack_andDuplicateAndStaleCommandsIgnored() = runTest {
        val disp = StandardTestDispatcher(testScheduler)
        val clock = FakeClock()
        val playerB = FakePlayer().apply { playing = true; posMs = 10_000L }
        val transportB = FakeTransport()
        val engineB = createHarness("B", this, disp, clock, playerB, transportB)

        val cmd2 = RoomPlayback(
            isPlaying = false,
            positionMs = 10_000L,
            updatedAt = clock.now,
            actionBy = "A",
            sequence = 2L,
            commandId = "cmd-2",
            commandType = "PAUSE",
        )
        assertTrue(engineB.applyRemotePlayback(cmd2))
        advanceUntilIdle()
        assertEquals(1, playerB.pauseCalls)
        assertEquals(0, transportB.sentPlaybacks.size)

        // Duplicate commandId ignored
        assertFalse(engineB.applyRemotePlayback(cmd2))
        // Stale sequence ignored
        val stale = cmd2.copy(sequence = 1L, commandId = "cmd-1", isPlaying = true)
        assertFalse(engineB.applyRemotePlayback(stale))
        advanceUntilIdle()
        assertFalse(playerB.playing)
    }

    @Test
    fun threeParticipants_staySynchronized() = runTest {
        val disp = StandardTestDispatcher(testScheduler)
        val clock = FakeClock()
        val pA = FakePlayer(); val tA = FakeTransport(); val eA = createHarness("A", this, disp, clock, pA, tA)
        val pB = FakePlayer(); val tB = FakeTransport(); val eB = createHarness("B", this, disp, clock, pB, tB)
        val pC = FakePlayer(); val tC = FakeTransport(); val eC = createHarness("C", this, disp, clock, pC, tC)

        pA.playing = false
        eA.onLocalPlayWhenReadyChanged(false)
        advanceUntilIdle()

        val cmd = tA.sentPlaybacks.single()
        eB.applyRemotePlayback(cmd)
        eC.applyRemotePlayback(cmd)
        advanceUntilIdle()

        assertFalse(pB.playing)
        assertFalse(pC.playing)
        assertEquals(0, tB.sentPlaybacks.size)
        assertEquals(0, tC.sentPlaybacks.size)
    }

    // --- SSE & REST fallback tests ---

    @Test
    fun healthySseAndKeepAlive_doNotTriggerRestFallback_unhealthyTriggersAndRecovers() = runTest {
        val disp = StandardTestDispatcher(testScheduler)
        val clock = FakeClock(now = 50_000L)
        val player = FakePlayer()
        val transport = FakeTransport().apply {
            sseHealthy = true
            snapshotToReturn = RoomState(
                playback = RoomPlayback(isPlaying = false, positionMs = 30_000L, updatedAt = 40_000L, actionBy = "A", sequence = 5L)
            )
        }
        val engine = createHarness("B", this, disp, clock, player, transport)

        // Healthy SSE -> zero REST snapshot calls
        engine.tickOnce()
        clock.now += 10_000L
        engine.tickOnce()
        advanceUntilIdle()
        assertEquals(0, transport.snapshotRefreshCount)

        // Silent socket drop -> unhealthy SSE activates fallback
        transport.sseHealthy = false
        engine.tickOnce()
        advanceUntilIdle()
        assertEquals(1, transport.snapshotRefreshCount)
        assertFalse(player.playing)

        // SSE recovers -> stops fallback immediately
        transport.sseHealthy = true
        clock.now += 10_000L
        engine.tickOnce()
        advanceUntilIdle()
        assertEquals(1, transport.snapshotRefreshCount)

        // Stale snapshot does not overwrite newer sequence 5
        val staleSnap = RoomState(
            playback = RoomPlayback(isPlaying = true, positionMs = 1_000L, updatedAt = 10_000L, actionBy = "A", sequence = 3L)
        )
        engine.applyRoomSnapshot(staleSnap, forceSync = false)
        advanceUntilIdle()
        assertFalse(player.playing)
    }

    // --- Chat tests ---

    @Test
    fun optimisticChat_deliverySuccessAndFailureRetryAndDeduplicationAndReconnect() = runTest {
        val disp = StandardTestDispatcher(testScheduler)
        val clock = FakeClock(now = 1_000L)
        val player = FakePlayer()
        val transport = FakeTransport().apply { chatSendShouldSucceed = false }
        val engine = createHarness("A", this, disp, clock, player, transport)

        val added = mutableListOf<RoomChatMessage>()
        val updated = mutableListOf<RoomChatMessage>()
        engine.onChatMessageAdded = { added.add(it) }
        engine.onChatMessageUpdated = { updated.add(it) }

        // 1. Optimistic immediate PENDING
        val msg = engine.sendChat("Hello!")
        assertNotNull(msg)
        assertEquals(ChatDeliveryState.PENDING, added.single().deliveryState)

        // 2. Failed delivery
        advanceUntilIdle()
        assertEquals(ChatDeliveryState.FAILED, updated.last().deliveryState)

        // 3. Retry reuses exact same messageId and marks SENT
        transport.chatSendShouldSucceed = true
        engine.retryChat(msg!!.id)
        advanceUntilIdle()
        assertEquals(2, transport.sentChats.size)
        assertEquals(msg.id, transport.sentChats[0].first)
        assertEquals(msg.id, transport.sentChats[1].first)
        assertEquals(ChatDeliveryState.SENT, updated.last().deliveryState)

        // 4. Duplicate incoming message prevention
        val incoming = RoomChatMessage(id = "m-ext-1", senderId = "B", senderName = "Bob", text = "Hi", timestamp = 2_000L)
        engine.ingestChatMessages(listOf(incoming, incoming))
        advanceUntilIdle()
        assertEquals(2, added.size) // 1 optimistic + 1 incoming (duplicate skipped)

        // 5. History restoration & reconnect recovery
        transport.missedChatsToReturn.add(
            RoomChatMessage(id = "m-ext-2", senderId = "B", senderName = "Bob", text = "Missed", timestamp = 3_000L)
        )
        engine.onSseReconnected()
        advanceUntilIdle()
        assertEquals(3, engine.getChatHistory().size)
        assertEquals(listOf("Hello!", "Hi", "Missed"), engine.getChatHistory().map { it.text })
    }

    @Test
    fun identicalTimestampChatMessages_preserveDeterministicOrderAndDeduplicateOnReconnect() = runTest {
        val disp = StandardTestDispatcher(testScheduler)
        val clock = FakeClock(now = 5_000L)
        val player = FakePlayer()
        val transport = FakeTransport()
        val engine = createHarness("A", this, disp, clock, player, transport)

        val mB = RoomChatMessage(id = "msg-b", senderId = "B", senderName = "Bob", text = "Second-ID", timestamp = 5_000L)
        val mA = RoomChatMessage(id = "msg-a", senderId = "C", senderName = "Cara", text = "First-ID", timestamp = 5_000L)
        engine.ingestChatMessages(listOf(mB, mA))
        advanceUntilIdle()

        assertEquals(listOf("First-ID", "Second-ID"), engine.getChatHistory().map { it.text })

        // Reconnect returns overlapping identical-timestamp messages + one new message
        val mC = RoomChatMessage(id = "msg-c", senderId = "B", senderName = "Bob", text = "After", timestamp = 5_000L)
        transport.missedChatsToReturn.addAll(listOf(mB, mA, mC))
        engine.onSseReconnected()
        advanceUntilIdle()

        assertEquals(listOf("First-ID", "Second-ID", "After"), engine.getChatHistory().map { it.text })
    }
}
