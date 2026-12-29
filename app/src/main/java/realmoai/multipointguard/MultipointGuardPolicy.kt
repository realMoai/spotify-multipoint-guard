package realmoai.multipointguard

/**
 * Pure decision engine that tracks Spotify's local vs. remote (Spotify Connect)
 * playback state and decides whether incoming media commands, broadcasts,
 * becoming-noisy events, or audio-focus losses should be swallowed to prevent
 * Bluetooth multipoint pause/resume loops.
 */
class MultipointGuardPolicy(
    private val localAudioGraceMs: Long = DEFAULT_LOCAL_AUDIO_GRACE_MS,
    private val localPlayResumeGraceMs: Long = DEFAULT_LOCAL_PLAY_RESUME_GRACE_MS,
    private val oscillationWindowMs: Long = DEFAULT_OSCILLATION_WINDOW_MS,
    private val oscillationCooldownMs: Long = DEFAULT_OSCILLATION_COOLDOWN_MS,
) {
    enum class TransportCommand {
        PLAY,
        PAUSE,
        STOP,
        SKIP_NEXT,
        SKIP_PREVIOUS,
    }

    data class Decision(
        val shouldBlock: Boolean,
        val reason: String,
    )

    private val lock = Any()

    @Volatile
    private var hasRemoteVolumeProvider: Boolean = false

    @Volatile
    private var hasRemoteNotification: Boolean = false

    @Volatile
    private var playbackState: Int = STATE_NONE

    @Volatile
    private var hasAudioFocus: Boolean = false

    @Volatile
    private var activeLocalTracks: Int = 0

    @Volatile
    private var systemMusicActive: Boolean = false

    @Volatile
    private var lastLocalAudioActiveMs: Long = 0L

    @Volatile
    private var lastLocalPlayStartMs: Long = -1L

    private var lastPlaybackFlipMs: Long = -1L
    private var lastPlaybackFlipWasPlay: Boolean = false
    private var rapidFlipCount: Int = 0
    private var oscillationCooldownUntilMs: Long = 0L
    private var lastBlockedKeyDownCode: Int = -1
    private var lastBlockedKeyDownMs: Long = -1L

    fun onPlaybackToRemote() {
        hasRemoteVolumeProvider = true
    }

    fun onPlaybackToLocal() {
        hasRemoteVolumeProvider = false
    }

    fun onRemoteNotificationState(isRemote: Boolean) {
        hasRemoteNotification = isRemote
    }

    fun onPlaybackStateChanged(state: Int, nowMs: Long = -1L) {
        val prev = playbackState
        playbackState = state
        if (nowMs >= 0L && state == STATE_PLAYING && prev != STATE_PLAYING && !hasRemoteVolumeProvider && !hasRemoteNotification) {
            lastLocalPlayStartMs = nowMs
        }
    }

    fun onSessionDeactivated() {
        hasRemoteVolumeProvider = false
        hasRemoteNotification = false
        playbackState = STATE_NONE
    }

    fun onAudioFocusGranted(nowMs: Long = -1L) {
        hasAudioFocus = true
        if (nowMs >= 0L && !hasRemoteVolumeProvider && !hasRemoteNotification) {
            lastLocalPlayStartMs = nowMs
        }
    }

    fun onAudioFocusAbandoned() {
        hasAudioFocus = false
    }

    fun updateLocalAudioSnapshot(
        activeTrackCount: Int,
        systemMusicActive: Boolean,
        nowMs: Long,
    ) {
        activeLocalTracks = activeTrackCount.coerceAtLeast(0)
        this.systemMusicActive = systemMusicActive
        if (activeLocalTracks > 0) {
            hasRemoteNotification = false
            lastLocalAudioActiveMs = nowMs
        } else if (systemMusicActive && !hasRemoteVolumeProvider && !hasRemoteNotification) {
            lastLocalAudioActiveMs = nowMs
        }
    }

    fun isRemotePlaybackActive(nowMs: Long): Boolean {
        if (hasRemoteVolumeProvider) {
            return true
        }
        if (activeLocalTracks > 0) {
            return false
        }
        if (hasRemoteNotification) {
            return true
        }
        val sessionLooksPlaying =
            playbackState == STATE_PLAYING || playbackState == STATE_BUFFERING
        if (!sessionLooksPlaying) {
            return false
        }
        if (systemMusicActive) {
            return false
        }
        return (nowMs - lastLocalAudioActiveMs) > localAudioGraceMs
    }

    fun isLocallyPlaying(nowMs: Long): Boolean {
        if (hasRemoteVolumeProvider) return false
        if (activeLocalTracks > 0) return true
        if (hasRemoteNotification) return false
        return playbackState == STATE_PLAYING &&
            (systemMusicActive || (nowMs - lastLocalAudioActiveMs) <= localAudioGraceMs)
    }

    fun shouldClampPlaybackStateToPaused(
        reportedState: Int,
        config: GuardConfig,
        nowMs: Long,
    ): Decision {
        if (!config.enabled || !config.suppressRemotePlayingState) {
            return Decision(false, "clamp_disabled")
        }
        val reportingActive = reportedState == STATE_PLAYING || reportedState == STATE_BUFFERING
        if (!reportingActive) {
            return Decision(false, "state_not_playing($reportedState)")
        }
        if (hasRemoteVolumeProvider) {
            return Decision(true, "clamp_remote_volume_provider")
        }
        if (activeLocalTracks > 0) {
            return Decision(false, "local_audio_active")
        }
        if (hasRemoteNotification) {
            return Decision(true, "clamp_remote_notification")
        }
        return Decision(false, "no_explicit_remote_signal")
    }

    fun shouldBlockMediaKey(
        keyCode: Int,
        config: GuardConfig,
        nowMs: Long,
        keyAction: Int = ACTION_DOWN,
    ): Decision {
        if (!config.enabled) {
            return Decision(false, "guard_disabled")
        }

        if (keyAction == ACTION_UP) {
            val pairedDownBlocked = synchronized(lock) {
                lastBlockedKeyDownCode == keyCode &&
                    lastBlockedKeyDownMs >= 0L &&
                    (nowMs - lastBlockedKeyDownMs) <= KEY_UP_PAIR_WINDOW_MS
            }
            return if (pairedDownBlocked) {
                Decision(true, "paired_blocked_key_up($keyCode)")
            } else {
                Decision(false, "allowed_key_up($keyCode)")
            }
        }

        val decision = evaluateMediaKeyDown(keyCode, config, nowMs)
        if (decision.shouldBlock) {
            synchronized(lock) {
                lastBlockedKeyDownCode = keyCode
                lastBlockedKeyDownMs = nowMs
            }
        }
        return decision
    }

    private fun evaluateMediaKeyDown(
        keyCode: Int,
        config: GuardConfig,
        nowMs: Long,
    ): Decision {
        val remote = isRemotePlaybackActive(nowMs)
        if (remote && config.blockRemoteMediaButtons) {
            if (isPlayPauseStopKey(keyCode)) {
                return Decision(true, "remote_media_key($keyCode)")
            }
            if (config.blockRemoteSkipKeys && isSkipKey(keyCode)) {
                return Decision(true, "remote_skip_key($keyCode)")
            }
        }

        if (!remote && config.guardLocalDedicatedPause && keyCode == KEYCODE_MEDIA_PAUSE) {
            if (isLocallyPlaying(nowMs)) {
                return Decision(true, "local_dedicated_pause_key($keyCode)")
            }
        }

        if (!remote && config.breakOscillationLoops && keyCode == KEYCODE_MEDIA_PAUSE) {
            val recentlyStartedLocalPlay = lastLocalPlayStartMs >= 0L &&
                (nowMs - lastLocalPlayStartMs) <= localPlayResumeGraceMs
            if (recentlyStartedLocalPlay) {
                return Decision(true, "post_play_pause_shield($keyCode)")
            }
        }

        if (!remote && config.breakOscillationLoops && isPlayPauseStopKey(keyCode)) {
            val isPlayCommand = keyCode == KEYCODE_MEDIA_PLAY ||
                (keyCode == KEYCODE_MEDIA_PLAY_PAUSE && !isLocallyPlaying(nowMs))
            val oscillation = checkOscillation(isPlayCommand, nowMs)
            if (oscillation != null) {
                return oscillation
            }
        }

        return Decision(false, "allowed_key($keyCode, remote=$remote)")
    }

    fun shouldBlockTransportCommand(
        command: TransportCommand,
        config: GuardConfig,
        nowMs: Long,
    ): Decision {
        if (!config.enabled) {
            return Decision(false, "guard_disabled")
        }

        val remote = isRemotePlaybackActive(nowMs)
        if (remote && config.blockRemoteTransportControls) {
            return when (command) {
                TransportCommand.PLAY,
                TransportCommand.PAUSE,
                TransportCommand.STOP -> Decision(true, "remote_transport($command)")
                TransportCommand.SKIP_NEXT,
                TransportCommand.SKIP_PREVIOUS -> {
                    if (config.blockRemoteSkipKeys) {
                        Decision(true, "remote_transport($command)")
                    } else {
                        Decision(false, "allowed_remote_skip($command)")
                    }
                }
            }
        }

        if (!remote && config.breakOscillationLoops &&
            (command == TransportCommand.PLAY || command == TransportCommand.PAUSE || command == TransportCommand.STOP)
        ) {
            val oscillation = checkOscillation(command == TransportCommand.PLAY, nowMs)
            if (oscillation != null) {
                return oscillation
            }
        }

        return Decision(false, "allowed_transport($command, remote=$remote)")
    }

    fun shouldBlockMediaButtonBroadcast(
        config: GuardConfig,
        nowMs: Long,
    ): Decision {
        if (!config.enabled) {
            return Decision(false, "guard_disabled")
        }

        val remote = isRemotePlaybackActive(nowMs)
        if (remote && config.blockMediaButtonBroadcastsWhenRemote) {
            return Decision(true, "remote_media_button_broadcast")
        }

        if (config.blockColdStartBroadcasts && !isLocallyPlaying(nowMs) && playbackState != STATE_PAUSED) {
            return Decision(true, "cold_start_media_button_broadcast")
        }

        return Decision(false, "allowed_broadcast(remote=$remote)")
    }

    fun shouldIgnoreAudioFocusChange(
        focusChange: Int,
        config: GuardConfig,
    ): Decision {
        if (!config.enabled) {
            return Decision(false, "guard_disabled")
        }

        return when (focusChange) {
            AUDIOFOCUS_LOSS_TRANSIENT,
            AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (config.ignoreTransientAudioFocusLoss) {
                    Decision(true, "ignore_transient_focus_loss($focusChange)")
                } else {
                    Decision(false, "allowed_focus_change($focusChange)")
                }
            }
            AUDIOFOCUS_LOSS -> {
                if (config.ignorePermanentAudioFocusLoss) {
                    Decision(true, "ignore_permanent_focus_loss($focusChange)")
                } else {
                    Decision(false, "allowed_focus_change($focusChange)")
                }
            }
            else -> Decision(false, "allowed_focus_change($focusChange)")
        }
    }

    /**
     * Detects rapid opposing Play/Pause oscillations (such as multipoint A2DP ping-ponging
     * every ~700-1500ms) and engages a short cooldown to break the loop cleanly.
     */
    private fun checkOscillation(isPlayCommand: Boolean, nowMs: Long): Decision? = synchronized(lock) {
        if (nowMs < oscillationCooldownUntilMs) {
            return Decision(true, "oscillation_cooldown")
        }

        val withinWindow = lastPlaybackFlipMs >= 0L && (nowMs - lastPlaybackFlipMs) <= oscillationWindowMs
        if (withinWindow && lastPlaybackFlipWasPlay != isPlayCommand) {
            rapidFlipCount++
            lastPlaybackFlipMs = nowMs
            lastPlaybackFlipWasPlay = isPlayCommand
            if (rapidFlipCount >= OSCILLATION_TRIP_THRESHOLD) {
                oscillationCooldownUntilMs = nowMs + oscillationCooldownMs
                rapidFlipCount = 0
                return Decision(true, "oscillation_loop_tripped")
            }
        } else {
            rapidFlipCount = 1
            lastPlaybackFlipMs = nowMs
            lastPlaybackFlipWasPlay = isPlayCommand
        }
        return null
    }

    companion object {
        const val DEFAULT_LOCAL_AUDIO_GRACE_MS = 1200L
        const val DEFAULT_LOCAL_PLAY_RESUME_GRACE_MS = 1500L
        const val DEFAULT_OSCILLATION_WINDOW_MS = 2500L
        const val DEFAULT_OSCILLATION_COOLDOWN_MS = 3000L
        private const val OSCILLATION_TRIP_THRESHOLD = 3
        private const val KEY_UP_PAIR_WINDOW_MS = 1000L

        const val ACTION_DOWN = 0
        const val ACTION_UP = 1

        const val STATE_NONE = 0
        const val STATE_STOPPED = 1
        const val STATE_PAUSED = 2
        const val STATE_PLAYING = 3
        const val STATE_BUFFERING = 6

        const val KEYCODE_HEADSETHOOK = 79
        const val KEYCODE_MEDIA_PLAY_PAUSE = 85
        const val KEYCODE_MEDIA_STOP = 86
        const val KEYCODE_MEDIA_NEXT = 87
        const val KEYCODE_MEDIA_PREVIOUS = 88
        const val KEYCODE_MEDIA_PLAY = 126
        const val KEYCODE_MEDIA_PAUSE = 127

        const val AUDIOFOCUS_LOSS = -1
        const val AUDIOFOCUS_LOSS_TRANSIENT = -2
        const val AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK = -3

        fun isPlayPauseStopKey(keyCode: Int): Boolean {
            return keyCode == KEYCODE_MEDIA_PLAY ||
                keyCode == KEYCODE_MEDIA_PAUSE ||
                keyCode == KEYCODE_MEDIA_PLAY_PAUSE ||
                keyCode == KEYCODE_MEDIA_STOP ||
                keyCode == KEYCODE_HEADSETHOOK
        }

        fun isSkipKey(keyCode: Int): Boolean {
            return keyCode == KEYCODE_MEDIA_NEXT || keyCode == KEYCODE_MEDIA_PREVIOUS
        }

        private val REMOTE_SUBTEXT_MARKERS = listOf(
            "listening on ",
            "playing on ",
            "connected to ",
            "wiedergabe auf ",
            "écoute sur ",
            "lecture sur ",
            "escuchando en ",
            "reproduciendo en ",
            "ascolto su ",
            "riproduzione su ",
            "ouvindo em ",
            "tocando em ",
            "luisteren op ",
            "afspelen op ",
            "słuchanie na ",
            "odtwarzanie na ",
            "слушаете на ",
            "воспроизведение на ",
            "で再生中",
            "で聴いています",
            "에서 재생 중",
            "에서 듣는 중",
        )

        /**
         * Spotify puts the playlist/radio name in Notification.EXTRA_SUB_TEXT during local playback
         * (e.g. "Daily Mix 1"), and a device indicator during Spotify Connect (e.g. "Listening on LAPTOP").
         * Only treat subText as remote when it matches a remote-device indicator.
         */
        fun isRemoteNotificationSubText(subText: String?): Boolean {
            val normalized = subText?.trim()?.lowercase() ?: return false
            if (normalized.isEmpty()) return false
            if (REMOTE_SUBTEXT_MARKERS.any { normalized.contains(it) }) {
                return true
            }
            return normalized.contains("正在") && normalized.contains("播放")
        }
    }
}
