package com.purveshshinde.streamforge.moviesync

/**
 * Astrazione del player usata da MovieSyncManager/Overlay/SettingsFragment.
 *
 * Esiste per non legare il resto del plugin al tipo IPlayer di CloudStream
 * (che su un host diverso da CloudStream potrebbe non esistere a runtime,
 * es. Nuvio Enhanced): tutti i metodi usano solo tipi primitivi.
 *
 * NON è API ufficiale/garantita in nessuno dei due host. Ogni implementazione
 * deve restare tollerante: in caso di dubbio ritornare null/false invece di
 * lanciare eccezioni, così il resto del plugin degrada invece di crashare.
 */
enum class PlaybackStateKind {
    IDLE,
    BUFFERING,
    READY,
    ENDED,
}

interface MovieSyncPlaybackBridge {
    /** True se in questo momento l'utente ha una schermata di riproduzione aperta. */
    fun isPlayerScreenActive(): Boolean

    /** Stato play/pausa corrente. Default false se sconosciuto. */
    fun getIsPlaying(): Boolean

    /** Intended play/pause state (ignores temporary buffering when available). */
    fun getPlayWhenReady(): Boolean = getIsPlaying()

    /** Current player lifecycle state (BUFFERING/READY/ENDED/IDLE). */
    fun getPlaybackStateKind(): PlaybackStateKind =
        if (getIsPlaying()) PlaybackStateKind.READY else PlaybackStateKind.IDLE

    /** Attach event-driven listener when supported by the host player. */
    fun attachPlayerListener(
        onPlayWhenReadyChanged: (Boolean) -> Unit,
        onSeek: (Long) -> Unit,
        onStateChanged: (PlaybackStateKind) -> Unit,
    ): Boolean = false

    fun detachPlayerListener() {}

    /** Posizione corrente in ms, o null se non disponibile. */
    fun getPosition(): Long?

    fun seekTo(positionMs: Long)
    fun play()
    fun pause()

    /**
     * Cambia episodio sul player locale. [localUserAction] distingue un tap
     * dell'utente da un comando arrivato dalla stanza. Ritorna false se
     * l'host non supporta il comando (es. Nuvio, che non espone un
     * "prossimo episodio" sull'unico canale pubblico disponibile): il
     * chiamante deve degradare senza errori visibili.
     */
    fun nextEpisode(localUserAction: Boolean): Boolean

    /** Diagnostica breve del perché isPlayerScreenActive() ritorna true/false,
     *  per un Toast quando non si ha accesso al logcat. Solo per debug. */
    fun debugSnapshot(): String
}

/**
 * Punto di ingresso unico usato dal resto del plugin. Rileva l'host UNA
 * SOLA VOLTA al primo utilizzo e da quel momento delega sempre alla stessa
 * implementazione (evita di rifare il rilevamento ad ogni chiamata).
 */
object MovieSyncPlayback : MovieSyncPlaybackBridge {

    private val delegate: MovieSyncPlaybackBridge by lazy { detectHostBridge() }

    /** True se l'host rilevato è CloudStream (o un fork con le sue classi
     *  ui.player.*), false altrimenti (presumibilmente Nuvio Enhanced).
     *  Usata da MovieSyncPlugin per decidere se registrare il provider
     *  "finto" richiesto solo dal loader di Nuvio. */
    val isCloudStreamHost: Boolean get() = delegate is CloudStreamPlaybackBridge

    /**
     * Se le classi UI-player di CloudStream sono risolvibili a runtime,
     * siamo dentro CloudStream vero (o un fork che le porta con sé) e
     * usiamo il bridge originale via PlayerAccess/IPlayer. Altrimenti
     * (es. Nuvio Enhanced, che non le include) usiamo il bridge basato
     * su MediaSession/notifica.
     */
    private fun detectHostBridge(): MovieSyncPlaybackBridge {
        val isRealCloudStreamPlayer = runCatching {
            Class.forName("com.lagradost.cloudstream3.ui.player.IPlayer")
            true
        }.getOrDefault(false)

        return if (isRealCloudStreamPlayer) {
            CloudStreamPlaybackBridge()
        } else {
            NuvioPlaybackBridge()
        }
    }

    override fun isPlayerScreenActive(): Boolean = runCatching { delegate.isPlayerScreenActive() }.getOrDefault(false)
    override fun getIsPlaying(): Boolean = runCatching { delegate.getIsPlaying() }.getOrDefault(false)
    override fun getPlayWhenReady(): Boolean = runCatching { delegate.getPlayWhenReady() }.getOrDefault(false)
    override fun getPlaybackStateKind(): PlaybackStateKind =
        runCatching { delegate.getPlaybackStateKind() }.getOrDefault(PlaybackStateKind.IDLE)
    override fun attachPlayerListener(
        onPlayWhenReadyChanged: (Boolean) -> Unit,
        onSeek: (Long) -> Unit,
        onStateChanged: (PlaybackStateKind) -> Unit,
    ): Boolean = runCatching {
        delegate.attachPlayerListener(onPlayWhenReadyChanged, onSeek, onStateChanged)
    }.getOrDefault(false)
    override fun detachPlayerListener() { runCatching { delegate.detachPlayerListener() } }
    override fun getPosition(): Long? = runCatching { delegate.getPosition() }.getOrNull()
    override fun seekTo(positionMs: Long) { runCatching { delegate.seekTo(positionMs) } }
    override fun play() { runCatching { delegate.play() } }
    override fun pause() { runCatching { delegate.pause() } }
    override fun nextEpisode(localUserAction: Boolean): Boolean =
        runCatching { delegate.nextEpisode(localUserAction) }.getOrDefault(false)
    override fun debugSnapshot(): String =
        runCatching { delegate.debugSnapshot() }.getOrDefault("errore lettura snapshot")
}
