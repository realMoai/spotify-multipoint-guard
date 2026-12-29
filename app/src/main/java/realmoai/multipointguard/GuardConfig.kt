package realmoai.multipointguard

import android.content.SharedPreferences

enum class GuardPreset(val label: String) {
    RECOMMENDED("Recommended (Safe)"),
    STRICT_REMOTE("Strict Remote"),
    CUSTOM("Custom"),
}

/**
 * Shared preference keys and immutable configuration snapshot used by both
 * the module settings UI and the hooked Spotify process.
 */
data class GuardConfig(
    val enabled: Boolean = true,
    // Remote playback (Spotify Connect)
    val suppressRemotePlayingState: Boolean = true,
    val blockRemoteMediaButtons: Boolean = true,
    val blockRemoteTransportControls: Boolean = true,
    val blockRemoteSkipKeys: Boolean = false,
    val blockMediaButtonBroadcastsWhenRemote: Boolean = true,
    val blockColdStartBroadcasts: Boolean = false,
    // Local playback (opt-in advanced overrides; safe defaults keep normal focus & disconnect pause)
    val breakOscillationLoops: Boolean = true,
    val guardLocalDedicatedPause: Boolean = false,
    val ignoreTransientAudioFocusLoss: Boolean = false,
    val ignorePermanentAudioFocusLoss: Boolean = false,
    // Diagnostics & app behavior
    val restartSpotifyInBackground: Boolean = false,
    val debugLogging: Boolean = false,
) {
    fun detectPreset(): GuardPreset {
        return when {
            matchesProfile(RECOMMENDED_DEFAULTS) -> GuardPreset.RECOMMENDED
            matchesProfile(STRICT_REMOTE_DEFAULTS) -> GuardPreset.STRICT_REMOTE
            else -> GuardPreset.CUSTOM
        }
    }

    private fun matchesProfile(other: GuardConfig): Boolean {
        return suppressRemotePlayingState == other.suppressRemotePlayingState &&
            blockRemoteMediaButtons == other.blockRemoteMediaButtons &&
            blockRemoteTransportControls == other.blockRemoteTransportControls &&
            blockRemoteSkipKeys == other.blockRemoteSkipKeys &&
            blockMediaButtonBroadcastsWhenRemote == other.blockMediaButtonBroadcastsWhenRemote &&
            blockColdStartBroadcasts == other.blockColdStartBroadcasts &&
            breakOscillationLoops == other.breakOscillationLoops &&
            guardLocalDedicatedPause == other.guardLocalDedicatedPause &&
            ignoreTransientAudioFocusLoss == other.ignoreTransientAudioFocusLoss &&
            ignorePermanentAudioFocusLoss == other.ignorePermanentAudioFocusLoss
    }

    fun writeTo(editor: SharedPreferences.Editor): SharedPreferences.Editor {
        return editor
            .putBoolean(KEY_ENABLED, enabled)
            .putBoolean(KEY_SUPPRESS_REMOTE_PLAYING_STATE, suppressRemotePlayingState)
            .putBoolean(KEY_BLOCK_REMOTE_MEDIA_BUTTONS, blockRemoteMediaButtons)
            .putBoolean(KEY_BLOCK_REMOTE_TRANSPORT, blockRemoteTransportControls)
            .putBoolean(KEY_BLOCK_REMOTE_SKIP, blockRemoteSkipKeys)
            .putBoolean(KEY_BLOCK_REMOTE_BROADCASTS, blockMediaButtonBroadcastsWhenRemote)
            .putBoolean(KEY_BLOCK_COLD_START_BROADCASTS, blockColdStartBroadcasts)
            .putBoolean(KEY_BREAK_OSCILLATION_LOOPS, breakOscillationLoops)
            .putBoolean(KEY_GUARD_LOCAL_DEDICATED_PAUSE, guardLocalDedicatedPause)
            .putBoolean(KEY_IGNORE_TRANSIENT_FOCUS_LOSS, ignoreTransientAudioFocusLoss)
            .putBoolean(KEY_IGNORE_PERMANENT_FOCUS_LOSS, ignorePermanentAudioFocusLoss)
            .putBoolean(KEY_RESTART_SPOTIFY_IN_BACKGROUND, restartSpotifyInBackground)
            .putBoolean(KEY_DEBUG_LOGGING, debugLogging)
    }

    companion object {
        const val PREFS_GROUP = "guard_prefs"
        const val SPOTIFY_PACKAGE = "com.spotify.music"

        const val KEY_ENABLED = "enabled"
        const val KEY_SUPPRESS_REMOTE_PLAYING_STATE = "suppress_remote_playing_state"
        const val KEY_BLOCK_REMOTE_MEDIA_BUTTONS = "block_remote_media_buttons"
        const val KEY_BLOCK_REMOTE_TRANSPORT = "block_remote_transport"
        const val KEY_BLOCK_REMOTE_SKIP = "block_remote_skip"
        const val KEY_BLOCK_REMOTE_BROADCASTS = "block_remote_broadcasts"
        const val KEY_BLOCK_COLD_START_BROADCASTS = "block_cold_start_broadcasts"
        const val KEY_BREAK_OSCILLATION_LOOPS = "break_oscillation_loops"
        const val KEY_GUARD_LOCAL_DEDICATED_PAUSE = "guard_local_dedicated_pause"
        const val KEY_IGNORE_TRANSIENT_FOCUS_LOSS = "ignore_transient_focus_loss"
        const val KEY_IGNORE_PERMANENT_FOCUS_LOSS = "ignore_permanent_focus_loss"
        const val KEY_RESTART_SPOTIFY_IN_BACKGROUND = "restart_spotify_in_background"
        const val KEY_DEBUG_LOGGING = "debug_logging"
        const val KEY_RESTART_NONCE = "restart_nonce"

        val RECOMMENDED_DEFAULTS = GuardConfig()

        val STRICT_REMOTE_DEFAULTS = GuardConfig(
            suppressRemotePlayingState = true,
            blockRemoteMediaButtons = true,
            blockRemoteTransportControls = true,
            blockRemoteSkipKeys = true,
            blockMediaButtonBroadcastsWhenRemote = true,
            blockColdStartBroadcasts = true,
            breakOscillationLoops = true,
            guardLocalDedicatedPause = false,
            ignoreTransientAudioFocusLoss = false,
            ignorePermanentAudioFocusLoss = false,
        )

        fun forPreset(preset: GuardPreset, current: GuardConfig): GuardConfig {
            val base = when (preset) {
                GuardPreset.RECOMMENDED -> RECOMMENDED_DEFAULTS
                GuardPreset.STRICT_REMOTE -> STRICT_REMOTE_DEFAULTS
                GuardPreset.CUSTOM -> current
            }
            return base.copy(
                enabled = current.enabled,
                restartSpotifyInBackground = current.restartSpotifyInBackground,
                debugLogging = current.debugLogging,
            )
        }

        fun fromPreferences(prefs: SharedPreferences): GuardConfig {
            return GuardConfig(
                enabled = prefs.getBoolean(KEY_ENABLED, true),
                suppressRemotePlayingState =
                    prefs.getBoolean(KEY_SUPPRESS_REMOTE_PLAYING_STATE, true),
                blockRemoteMediaButtons = prefs.getBoolean(KEY_BLOCK_REMOTE_MEDIA_BUTTONS, true),
                blockRemoteTransportControls = prefs.getBoolean(KEY_BLOCK_REMOTE_TRANSPORT, true),
                blockRemoteSkipKeys = prefs.getBoolean(KEY_BLOCK_REMOTE_SKIP, false),
                blockMediaButtonBroadcastsWhenRemote =
                    prefs.getBoolean(KEY_BLOCK_REMOTE_BROADCASTS, true),
                blockColdStartBroadcasts =
                    prefs.getBoolean(KEY_BLOCK_COLD_START_BROADCASTS, false),
                breakOscillationLoops =
                    prefs.getBoolean(KEY_BREAK_OSCILLATION_LOOPS, true),
                guardLocalDedicatedPause =
                    prefs.getBoolean(KEY_GUARD_LOCAL_DEDICATED_PAUSE, false),
                ignoreTransientAudioFocusLoss =
                    prefs.getBoolean(KEY_IGNORE_TRANSIENT_FOCUS_LOSS, false),
                ignorePermanentAudioFocusLoss =
                    prefs.getBoolean(KEY_IGNORE_PERMANENT_FOCUS_LOSS, false),
                restartSpotifyInBackground =
                    prefs.getBoolean(KEY_RESTART_SPOTIFY_IN_BACKGROUND, false),
                debugLogging = prefs.getBoolean(KEY_DEBUG_LOGGING, false),
            )
        }
    }
}
