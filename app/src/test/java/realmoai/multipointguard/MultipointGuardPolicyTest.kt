package realmoai.multipointguard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultipointGuardPolicyTest {

    private val defaultConfig = GuardConfig()

    @Test
    fun `blocks play pause stop media keys when remote volume provider is active`() {
        val policy = MultipointGuardPolicy()
        policy.onPlaybackToRemote()
        policy.onPlaybackStateChanged(MultipointGuardPolicy.STATE_PLAYING)

        assertTrue(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PAUSE, defaultConfig, 5_000L).shouldBlock)
        assertTrue(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PLAY_PAUSE, defaultConfig, 5_000L).shouldBlock)
        assertTrue(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PLAY, defaultConfig, 5_000L).shouldBlock)
        assertTrue(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_STOP, defaultConfig, 5_000L).shouldBlock)
        assertTrue(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_HEADSETHOOK, defaultConfig, 5_000L).shouldBlock)

        assertFalse(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_NEXT, defaultConfig, 5_000L).shouldBlock)
        assertTrue(
            policy.shouldBlockMediaKey(
                MultipointGuardPolicy.KEYCODE_MEDIA_NEXT,
                defaultConfig.copy(blockRemoteSkipKeys = true),
                5_000L,
            ).shouldBlock,
        )
    }

    @Test
    fun `fallback detects remote playback when playing without local audio past grace window`() {
        val policy = MultipointGuardPolicy(localAudioGraceMs = 1200L)
        val noLocalPauseGuard = defaultConfig.copy(guardLocalDedicatedPause = false)
        policy.updateLocalAudioSnapshot(activeTrackCount = 1, systemMusicActive = true, nowMs = 1_000L)
        policy.onPlaybackStateChanged(MultipointGuardPolicy.STATE_PLAYING)
        policy.updateLocalAudioSnapshot(activeTrackCount = 0, systemMusicActive = false, nowMs = 1_500L)

        // Within grace window -> treated as local track transition
        assertFalse(policy.isRemotePlaybackActive(2_000L))
        assertFalse(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PAUSE, noLocalPauseGuard, 2_000L).shouldBlock)

        // Past grace window with no audio focus and no active AudioTrack -> treated as remote
        assertTrue(policy.isRemotePlaybackActive(3_000L))
        assertTrue(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PAUSE, noLocalPauseGuard, 3_000L).shouldBlock)
    }

    @Test
    fun `allows play_pause and local resume while blocking dedicated KEYCODE_MEDIA_PAUSE locally`() {
        val policy = MultipointGuardPolicy()
        policy.onPlaybackToLocal()
        policy.onAudioFocusGranted()
        policy.updateLocalAudioSnapshot(activeTrackCount = 1, systemMusicActive = true, nowMs = 10_000L)
        policy.onPlaybackStateChanged(MultipointGuardPolicy.STATE_PLAYING)

        assertFalse(policy.isRemotePlaybackActive(10_500L))
        // Default config blocks dedicated KEYCODE_MEDIA_PAUSE (sent by BT multipoint)
        assertTrue(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PAUSE, defaultConfig, 10_500L).shouldBlock)
        // Physical headset PLAY_PAUSE toggle still works
        assertFalse(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PLAY_PAUSE, defaultConfig, 10_500L).shouldBlock)

        // Paused locally: pressing Play on headphones must still work
        policy.onAudioFocusAbandoned()
        policy.updateLocalAudioSnapshot(activeTrackCount = 0, systemMusicActive = false, nowMs = 11_000L)
        policy.onPlaybackStateChanged(MultipointGuardPolicy.STATE_PAUSED)

        assertFalse(policy.isRemotePlaybackActive(20_000L))
        assertFalse(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PLAY, defaultConfig, 20_000L).shouldBlock)
        assertFalse(policy.shouldBlockTransportCommand(MultipointGuardPolicy.TransportCommand.PLAY, defaultConfig, 20_000L).shouldBlock)
    }

    @Test
    fun `oscillation breaker trips on rapid pause play ping pong and recovers after cooldown`() {
        val policy = MultipointGuardPolicy(
            oscillationWindowMs = 2500L,
            oscillationCooldownMs = 3000L,
        )
        policy.onPlaybackToLocal()
        policy.onAudioFocusGranted()
        policy.updateLocalAudioSnapshot(activeTrackCount = 1, systemMusicActive = true, nowMs = 1_000L)
        policy.onPlaybackStateChanged(MultipointGuardPolicy.STATE_PLAYING)

        // First pause allowed
        assertFalse(policy.shouldBlockTransportCommand(MultipointGuardPolicy.TransportCommand.PAUSE, defaultConfig, 1_100L).shouldBlock)
        // Rapid opposing play within 2500ms trips oscillation breaker
        assertTrue(policy.shouldBlockTransportCommand(MultipointGuardPolicy.TransportCommand.PLAY, defaultConfig, 1_800L).shouldBlock)
        // Subsequent pause during 3000ms cooldown is also swallowed
        assertTrue(policy.shouldBlockTransportCommand(MultipointGuardPolicy.TransportCommand.PAUSE, defaultConfig, 2_500L).shouldBlock)
        // After cooldown expires (1800 + 3000 = 4800), normal control works again
        assertFalse(policy.shouldBlockTransportCommand(MultipointGuardPolicy.TransportCommand.PAUSE, defaultConfig, 5_000L).shouldBlock)
    }

    @Test
    fun `becoming noisy is blocked only while bluetooth audio remains connected`() {
        val policy = MultipointGuardPolicy()
        assertTrue(policy.shouldBlockBecomingNoisy(bluetoothAudioConnected = true, defaultConfig).shouldBlock)
        assertFalse(policy.shouldBlockBecomingNoisy(bluetoothAudioConnected = false, defaultConfig).shouldBlock)
    }

    @Test
    fun `audio focus loss filtering respects transient and permanent flags`() {
        val policy = MultipointGuardPolicy()
        val transientOnly = defaultConfig.copy(ignoreTransientAudioFocusLoss = true)

        assertTrue(policy.shouldIgnoreAudioFocusChange(MultipointGuardPolicy.AUDIOFOCUS_LOSS_TRANSIENT, transientOnly).shouldBlock)
        assertTrue(policy.shouldIgnoreAudioFocusChange(MultipointGuardPolicy.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, transientOnly).shouldBlock)
        assertFalse(policy.shouldIgnoreAudioFocusChange(MultipointGuardPolicy.AUDIOFOCUS_LOSS, transientOnly).shouldBlock)

        val allLoss = transientOnly.copy(ignorePermanentAudioFocusLoss = true)
        assertTrue(policy.shouldIgnoreAudioFocusChange(MultipointGuardPolicy.AUDIOFOCUS_LOSS, allLoss).shouldBlock)
    }

    @Test
    fun `presets detect correctly`() {
        assertEquals(GuardPreset.RECOMMENDED, GuardConfig.RECOMMENDED_DEFAULTS.detectPreset())
        assertEquals(GuardPreset.STRICT, GuardConfig.STRICT_DEFAULTS.detectPreset())
        assertEquals(
            GuardPreset.CUSTOM,
            GuardConfig.RECOMMENDED_DEFAULTS.copy(blockRemoteSkipKeys = true).detectPreset(),
        )
    }

    @Test
    fun `clamps MediaSession STATE_PLAYING to PAUSED when playing remotely without local audio`() {
        val policy = MultipointGuardPolicy(localAudioGraceMs = 1200L)
        // Playing on laptop: no local AudioTrack and no local AudioFocus
        assertTrue(
            policy.shouldClampPlaybackStateToPaused(
                MultipointGuardPolicy.STATE_PLAYING,
                defaultConfig,
                5_000L,
            ).shouldBlock,
        )

        // Playing locally on phone: holds AudioFocus -> must NOT clamp
        policy.onAudioFocusGranted()
        assertFalse(
            policy.shouldClampPlaybackStateToPaused(
                MultipointGuardPolicy.STATE_PLAYING,
                defaultConfig,
                5_100L,
            ).shouldBlock,
        )

        // Even if Spotify sends PAUSED, never clamp
        policy.onAudioFocusAbandoned()
        assertFalse(
            policy.shouldClampPlaybackStateToPaused(
                MultipointGuardPolicy.STATE_PAUSED,
                defaultConfig,
                10_000L,
            ).shouldBlock,
        )
    }

    @Test
    fun `master switch disables all blocking`() {
        val policy = MultipointGuardPolicy()
        policy.onPlaybackToRemote()
        policy.onPlaybackStateChanged(MultipointGuardPolicy.STATE_PLAYING)

        val disabled = defaultConfig.copy(enabled = false)
        assertFalse(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PAUSE, disabled, 5_000L).shouldBlock)
        assertFalse(policy.shouldBlockTransportCommand(MultipointGuardPolicy.TransportCommand.PAUSE, disabled, 5_000L).shouldBlock)
        assertFalse(policy.shouldBlockMediaButtonBroadcast(disabled, 5_000L).shouldBlock)
        assertFalse(policy.shouldBlockBecomingNoisy(bluetoothAudioConnected = true, disabled).shouldBlock)
        assertFalse(policy.shouldIgnoreAudioFocusChange(MultipointGuardPolicy.AUDIOFOCUS_LOSS_TRANSIENT, disabled).shouldBlock)
    }
}
