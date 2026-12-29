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
        policy.updateLocalAudioSnapshot(activeTrackCount = 1, systemMusicActive = true, nowMs = 1_000L)
        policy.onPlaybackStateChanged(MultipointGuardPolicy.STATE_PLAYING)
        policy.updateLocalAudioSnapshot(activeTrackCount = 0, systemMusicActive = false, nowMs = 1_500L)

        // Within grace window -> treated as local track transition
        assertFalse(policy.isRemotePlaybackActive(2_000L))
        assertFalse(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PAUSE, defaultConfig, 2_000L).shouldBlock)

        // Past grace window with no audio focus and no active AudioTrack -> treated as remote
        assertTrue(policy.isRemotePlaybackActive(3_000L))
        assertTrue(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PAUSE, defaultConfig, 3_000L).shouldBlock)
    }

    @Test
    fun `default safe config allows local pause and resume normally`() {
        val policy = MultipointGuardPolicy()
        policy.onPlaybackToLocal()
        policy.onAudioFocusGranted()
        policy.updateLocalAudioSnapshot(activeTrackCount = 1, systemMusicActive = true, nowMs = 10_000L)
        policy.onPlaybackStateChanged(MultipointGuardPolicy.STATE_PLAYING)

        assertFalse(policy.isRemotePlaybackActive(10_500L))
        // Safe defaults do NOT block dedicated local PAUSE (so putting earbuds in case still pauses)
        assertFalse(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PAUSE, defaultConfig, 10_500L).shouldBlock)
        assertFalse(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PLAY_PAUSE, defaultConfig, 10_500L).shouldBlock)

        // Opt-in dedicated pause guard still works when explicitly enabled
        val optInConfig = defaultConfig.copy(guardLocalDedicatedPause = true)
        assertTrue(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PAUSE, optInConfig, 10_600L).shouldBlock)

        // Paused locally: pressing Play on headphones must still work
        policy.onAudioFocusAbandoned()
        policy.updateLocalAudioSnapshot(activeTrackCount = 0, systemMusicActive = false, nowMs = 11_000L)
        policy.onPlaybackStateChanged(MultipointGuardPolicy.STATE_PAUSED)

        assertFalse(policy.isRemotePlaybackActive(20_000L))
        assertFalse(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PLAY, defaultConfig, 20_000L).shouldBlock)
        assertFalse(policy.shouldBlockTransportCommand(MultipointGuardPolicy.TransportCommand.PLAY, defaultConfig, 20_000L).shouldBlock)
    }

    @Test
    fun `oscillation breaker allows pause-play auto-resume and trips on third flip`() {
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
        // Auto-resume play 660ms later MUST be allowed (earbuds recovering from brief multipoint blip)
        assertFalse(policy.shouldBlockTransportCommand(MultipointGuardPolicy.TransportCommand.PLAY, defaultConfig, 1_760L).shouldBlock)
        // Third rapid opposing flip (pause again) trips oscillation breaker so playback stays playing
        assertTrue(policy.shouldBlockTransportCommand(MultipointGuardPolicy.TransportCommand.PAUSE, defaultConfig, 2_300L).shouldBlock)
        // Subsequent command during 3000ms cooldown is also swallowed
        assertTrue(policy.shouldBlockTransportCommand(MultipointGuardPolicy.TransportCommand.PAUSE, defaultConfig, 3_000L).shouldBlock)
        // After cooldown expires (2300 + 3000 = 5300), normal control works again
        assertFalse(policy.shouldBlockTransportCommand(MultipointGuardPolicy.TransportCommand.PAUSE, defaultConfig, 5_500L).shouldBlock)
    }

    @Test
    fun `post-play pause shield blocks stale AVRCP pause right after local play starts`() {
        val policy = MultipointGuardPolicy(localPlayResumeGraceMs = 1500L)
        policy.onPlaybackToLocal()
        policy.onAudioFocusGranted(nowMs = 10_000L)
        policy.onPlaybackStateChanged(MultipointGuardPolicy.STATE_PLAYING, nowMs = 10_000L)
        policy.updateLocalAudioSnapshot(activeTrackCount = 1, systemMusicActive = true, nowMs = 10_050L)

        // 420ms after user taps Play, earbuds send stale AVRCP KEYCODE_MEDIA_PAUSE (DOWN + UP) -> blocked!
        val down = policy.shouldBlockMediaKey(
            MultipointGuardPolicy.KEYCODE_MEDIA_PAUSE,
            defaultConfig,
            10_420L,
            MultipointGuardPolicy.ACTION_DOWN,
        )
        assertTrue(down.shouldBlock)
        assertTrue(down.reason.startsWith("post_play_pause_shield"))

        val up = policy.shouldBlockMediaKey(
            MultipointGuardPolicy.KEYCODE_MEDIA_PAUSE,
            defaultConfig,
            10_510L,
            MultipointGuardPolicy.ACTION_UP,
        )
        assertTrue(up.shouldBlock)

        // After 1500ms grace expires, manual pause works normally again
        assertFalse(
            policy.shouldBlockMediaKey(
                MultipointGuardPolicy.KEYCODE_MEDIA_PAUSE,
                defaultConfig,
                12_000L,
                MultipointGuardPolicy.ACTION_DOWN,
            ).shouldBlock,
        )
    }

    @Test
    fun `audio focus loss filtering is off by default and respects opt-in flags`() {
        val policy = MultipointGuardPolicy()
        assertFalse(policy.shouldIgnoreAudioFocusChange(MultipointGuardPolicy.AUDIOFOCUS_LOSS_TRANSIENT, defaultConfig).shouldBlock)
        assertFalse(policy.shouldIgnoreAudioFocusChange(MultipointGuardPolicy.AUDIOFOCUS_LOSS, defaultConfig).shouldBlock)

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
        assertEquals(GuardPreset.STRICT_REMOTE, GuardConfig.STRICT_REMOTE_DEFAULTS.detectPreset())
        assertEquals(
            GuardPreset.CUSTOM,
            GuardConfig.RECOMMENDED_DEFAULTS.copy(guardLocalDedicatedPause = true).detectPreset(),
        )
    }

    @Test
    fun `clamps MediaSession STATE_PLAYING only on explicit remote signals and never on local playback`() {
        val policy = MultipointGuardPolicy(localAudioGraceMs = 1200L)

        // Startup race when starting local playback after pause (no active track yet, no remote signal):
        // must NOT clamp STATE_PLAYING to PAUSED
        assertFalse(
            policy.shouldClampPlaybackStateToPaused(
                MultipointGuardPolicy.STATE_PLAYING,
                defaultConfig,
                5_000L,
            ).shouldBlock,
        )

        // Remote notification subText ("Listening on LAPTOP") with no local audio MUST clamp immediately
        policy.onRemoteNotificationState(true)
        policy.updateLocalAudioSnapshot(activeTrackCount = 0, systemMusicActive = false, nowMs = 5_050L)
        assertTrue(
            policy.shouldClampPlaybackStateToPaused(
                MultipointGuardPolicy.STATE_PLAYING,
                defaultConfig,
                5_050L,
            ).shouldBlock,
        )
        assertTrue(policy.shouldBlockMediaKey(MultipointGuardPolicy.KEYCODE_MEDIA_PAUSE, defaultConfig, 5_050L).shouldBlock)

        // When local AAudio/AudioTrack starts, active local audio MUST clear remote notification and unclamp
        policy.updateLocalAudioSnapshot(activeTrackCount = 1, systemMusicActive = true, nowMs = 5_100L)
        assertFalse(policy.isRemotePlaybackActive(5_100L))
        assertTrue(policy.isLocallyPlaying(5_100L))
        assertFalse(
            policy.shouldClampPlaybackStateToPaused(
                MultipointGuardPolicy.STATE_PLAYING,
                defaultConfig,
                5_100L,
            ).shouldBlock,
        )

        // Explicit remote volume provider clamps immediately
        policy.onPlaybackToRemote()
        assertTrue(
            policy.shouldClampPlaybackStateToPaused(
                MultipointGuardPolicy.STATE_PLAYING,
                defaultConfig,
                6_000L,
            ).shouldBlock,
        )

        // Even if Spotify sends PAUSED, never clamp
        policy.onPlaybackToLocal()
        policy.onRemoteNotificationState(false)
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
    fun `distinguishes local playlist subText from remote Spotify Connect subText`() {
        assertFalse(MultipointGuardPolicy.isRemoteNotificationSubText(null))
        assertFalse(MultipointGuardPolicy.isRemoteNotificationSubText(""))
        assertFalse(MultipointGuardPolicy.isRemoteNotificationSubText("SOLO STEPPIN CRETE BOY Radio"))
        assertFalse(MultipointGuardPolicy.isRemoteNotificationSubText("Daily Mix 1"))
        assertTrue(MultipointGuardPolicy.isRemoteNotificationSubText("Listening on LAPTOP"))
        assertTrue(MultipointGuardPolicy.isRemoteNotificationSubText("Listening on Living Room Speaker"))
        assertTrue(MultipointGuardPolicy.isRemoteNotificationSubText("Wiedergabe auf DESKTOP"))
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
        assertFalse(policy.shouldIgnoreAudioFocusChange(MultipointGuardPolicy.AUDIOFOCUS_LOSS_TRANSIENT, disabled).shouldBlock)
    }
}
