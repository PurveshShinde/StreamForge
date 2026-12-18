package com.purveshshinde.streamforge.moviesync

import android.view.View
import android.view.ViewGroup
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import com.lagradost.cloudstream3.CommonActivity
import java.lang.ref.WeakReference

/**
 * Shared non-destructive Media3 [Player.Listener] observer attached to the visible [PlayerView].
 * Uses [Player.getPlayWhenReady] and [Player.getPlaybackState] so temporary [Player.STATE_BUFFERING]
 * never appears as an intentional pause, and cleans up automatically when the view/player changes.
 */
object PlayerViewObserver {

    private var cachedViewRef: WeakReference<PlayerView>? = null
    private var attachedPlayerRef: WeakReference<Player>? = null
    private var attachedListener: Player.Listener? = null
    private var attachStateListener: View.OnAttachStateChangeListener? = null

    private fun findPlayerView(): PlayerView? {
        cachedViewRef?.get()?.let { cached ->
            if (cached.isAttachedToWindow && cached.isShown && cached.player != null) return cached
        }
        val activity = CommonActivity.activity ?: return null
        val decor = activity.window?.decorView as? ViewGroup ?: return null
        val found = runCatching { searchPlayerView(decor) }.getOrNull()
        cachedViewRef = found?.let { WeakReference(it) }
        return found
    }

    fun findPlayer(): Player? = findPlayerView()?.player

    private fun searchPlayerView(view: View): PlayerView? {
        if (view is PlayerView && view.player != null && view.isShown && view.isAttachedToWindow) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                searchPlayerView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    fun getPlayWhenReady(): Boolean? = runCatching { findPlayer()?.playWhenReady }.getOrNull()

    fun getPlaybackStateKind(): PlaybackStateKind? = runCatching {
        when (findPlayer()?.playbackState) {
            Player.STATE_BUFFERING -> PlaybackStateKind.BUFFERING
            Player.STATE_READY -> PlaybackStateKind.READY
            Player.STATE_ENDED -> PlaybackStateKind.ENDED
            Player.STATE_IDLE -> PlaybackStateKind.IDLE
            else -> null
        }
    }.getOrNull()

    fun attach(
        onPlayWhenReadyChanged: (Boolean) -> Unit,
        onSeek: (Long) -> Unit,
        onStateChanged: (PlaybackStateKind) -> Unit,
    ): Boolean {
        val view = runCatching { findPlayerView() }.getOrNull() ?: return false
        val player = view.player ?: return false
        if (attachedPlayerRef?.get() === player && attachedListener != null) {
            return true
        }
        detach()
        val listener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                runCatching { onPlayWhenReadyChanged(playWhenReady) }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                runCatching {
                    val kind = when (playbackState) {
                        Player.STATE_BUFFERING -> PlaybackStateKind.BUFFERING
                        Player.STATE_READY -> PlaybackStateKind.READY
                        Player.STATE_ENDED -> PlaybackStateKind.ENDED
                        else -> PlaybackStateKind.IDLE
                    }
                    onStateChanged(kind)
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                runCatching {
                    if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                        onSeek(newPosition.positionMs)
                    }
                }
            }
        }
        val detachWatcher = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                runCatching { detach() }
            }
        }
        return runCatching {
            player.addListener(listener)
            view.addOnAttachStateChangeListener(detachWatcher)
            attachedPlayerRef = WeakReference(player)
            attachedListener = listener
            attachStateListener = detachWatcher
            true
        }.getOrDefault(false)
    }

    fun detach() {
        val prevView = cachedViewRef?.get()
        val prevAttachWatcher = attachStateListener
        if (prevView != null && prevAttachWatcher != null) {
            runCatching { prevView.removeOnAttachStateChangeListener(prevAttachWatcher) }
        }
        val prevPlayer = attachedPlayerRef?.get()
        val prevListener = attachedListener
        if (prevPlayer != null && prevListener != null) {
            runCatching { prevPlayer.removeListener(prevListener) }
        }
        attachedPlayerRef = null
        attachedListener = null
        attachStateListener = null
        cachedViewRef = null
    }
}
