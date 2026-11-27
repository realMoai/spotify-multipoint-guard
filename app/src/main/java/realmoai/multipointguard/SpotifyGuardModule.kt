package realmoai.multipointguard

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioTrack
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Vector / libxposed entry point scoped to com.spotify.music.
 *
 * Hooks Android framework media, audio, and broadcast APIs inside Spotify's process
 * so behavior remains resilient across Spotify app updates without depending on
 * obfuscated Spotify class names.
 */
class SpotifyGuardModule : XposedModule() {

    private val policy = MultipointGuardPolicy()

    @Volatile
    private var config = GuardConfig()

    @Volatile
    private var lastRestartNonce: Long = 0L

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var audioManager: AudioManager? = null

    private val trackedTracks = Collections.synchronizedMap(WeakHashMap<AudioTrack, Boolean>())
    private val hookedMethods = ConcurrentHashMap.newKeySet<Method>()

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == GuardConfig.KEY_RESTART_NONCE) {
            val nonce = prefs.getLong(GuardConfig.KEY_RESTART_NONCE, 0L)
            if (nonce != 0L && nonce != lastRestartNonce) {
                lastRestartNonce = nonce
                log(Log.INFO, TAG, "Received zero-root restart request (nonce=$nonce), exiting process")
                Process.killProcess(Process.myPid())
                return@OnSharedPreferenceChangeListener
            }
        }
        config = GuardConfig.fromPreferences(prefs)
        debugLog("Preferences updated: $config")
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(Log.INFO, TAG, "Loaded in ${param.processName} ($frameworkName API $apiVersion)")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName != GuardConfig.SPOTIFY_PACKAGE || !param.isFirstPackage) {
            return
        }

        loadRemoteConfig()
        hookApplicationCreate(param.classLoader)
        hookDynamicBecomingNoisyReceivers()
        hookMediaSession()
        hookAudioTrack()
        hookAudioManager()
        log(Log.INFO, TAG, "Hooks installed for ${param.packageName}")
    }

    private fun loadRemoteConfig() {
        try {
            val prefs = getRemotePreferences(GuardConfig.PREFS_GROUP)
            lastRestartNonce = prefs.getLong(GuardConfig.KEY_RESTART_NONCE, 0L)
            config = GuardConfig.fromPreferences(prefs)
            prefs.registerOnSharedPreferenceChangeListener(prefsListener)
            debugLog("Initial remote config loaded: $config")
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "Remote preferences unavailable, using defaults", t)
        }
    }

    private fun hookApplicationCreate(classLoader: ClassLoader) {
        runCatching {
            val method = Application::class.java.getDeclaredMethod("onCreate")
            hookOnce(method) { chain ->
                val result = chain.proceed()
                val app = chain.thisObject as? Application
                if (app != null && appContext == null) {
                    appContext = app.applicationContext
                    audioManager = app.getSystemService(AudioManager::class.java)
                    hookManifestMediaButtonReceivers(app, classLoader)
                }
                result
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking Application.onCreate", it) }
    }

    private fun hookDynamicBecomingNoisyReceivers() {
        val registerMethods = ContextWrapper::class.java.declaredMethods.filter { m ->
            m.name == "registerReceiver" &&
                m.parameterTypes.size >= 2 &&
                BroadcastReceiver::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                IntentFilter::class.java.isAssignableFrom(m.parameterTypes[1])
        }
        for (method in registerMethods) {
            runCatching {
                hookOnce(method) { chain ->
                    val receiver = chain.getArg(0) as? BroadcastReceiver
                    val filter = chain.getArg(1) as? IntentFilter
                    if (receiver != null && filter != null &&
                        filter.hasAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                    ) {
                        hookBecomingNoisyReceiverClass(receiver.javaClass)
                    }
                    chain.proceed()
                }
            }.onFailure { log(Log.WARN, TAG, "Failed hooking ContextWrapper.registerReceiver", it) }
        }
    }

    private fun hookBecomingNoisyReceiverClass(receiverClass: Class<*>) {
        if (!BroadcastReceiver::class.java.isAssignableFrom(receiverClass)) return
        runCatching {
            val onReceive = receiverClass.getMethod(
                "onReceive",
                Context::class.java,
                Intent::class.java,
            )
            hookOnce(onReceive) { chain ->
                val intent = chain.getArg(1) as? Intent
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                    val btConnected = isBluetoothAudioConnected()
                    val decision = policy.shouldBlockBecomingNoisy(btConnected, config)
                    if (decision.shouldBlock) {
                        debugLog("Blocked ACTION_AUDIO_BECOMING_NOISY(${receiverClass.simpleName}): ${decision.reason}")
                        return@hookOnce null
                    }
                }
                chain.proceed()
            }
            debugLog("Hooked BecomingNoisy receiver: ${receiverClass.name}")
        }.onFailure { log(Log.WARN, TAG, "Failed hooking BecomingNoisy receiver ${receiverClass.name}", it) }
    }

    @Suppress("DEPRECATION")
    private fun hookManifestMediaButtonReceivers(context: Context, classLoader: ClassLoader) {
        runCatching {
            val intent = Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(GuardConfig.SPOTIFY_PACKAGE)
            val pm = context.packageManager
            val receivers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryBroadcastReceivers(
                    intent,
                    PackageManager.ResolveInfoFlags.of(0L),
                )
            } else {
                pm.queryBroadcastReceivers(intent, 0)
            }
            for (resolveInfo in receivers) {
                val receiverName = resolveInfo.activityInfo?.name ?: continue
                runCatching {
                    val receiverClass = Class.forName(receiverName, false, classLoader)
                    hookMediaButtonReceiverClass(receiverClass)
                }.onFailure {
                    log(Log.WARN, TAG, "Could not hook receiver $receiverName", it)
                }
            }
        }.onFailure { log(Log.WARN, TAG, "Failed querying MediaButton receivers", it) }
    }

    private fun hookMediaButtonReceiverClass(receiverClass: Class<*>) {
        if (!BroadcastReceiver::class.java.isAssignableFrom(receiverClass)) return
        val onReceive = receiverClass.getMethod(
            "onReceive",
            Context::class.java,
            Intent::class.java,
        )
        hookOnce(onReceive) { chain ->
            val intent = chain.getArg(1) as? Intent
            if (intent?.action == Intent.ACTION_MEDIA_BUTTON) {
                refreshLocalAudioSnapshot()
                val keyEvent = extractKeyEvent(intent)
                val broadcastDecision = policy.shouldBlockMediaButtonBroadcast(config, nowMs())
                val keyDecision = if (!broadcastDecision.shouldBlock && keyEvent != null) {
                    policy.shouldBlockMediaKey(keyEvent.keyCode, config, nowMs())
                } else {
                    broadcastDecision
                }
                if (keyDecision.shouldBlock) {
                    debugLog(
                        "Blocked MediaButtonReceiver(${receiverClass.simpleName}, " +
                            "key=${keyEvent?.let { KeyEvent.keyCodeToString(it.keyCode) }}): ${keyDecision.reason}",
                    )
                    val receiver = chain.thisObject as? BroadcastReceiver
                    runCatching {
                        if (receiver?.isOrderedBroadcast == true) {
                            receiver.abortBroadcast()
                        }
                    }
                    return@hookOnce null
                }
            }
            chain.proceed()
        }
        debugLog("Hooked MediaButtonReceiver: ${receiverClass.name}")
    }

    private fun hookMediaSession() {
        runCatching {
            val setCallback = MediaSession::class.java.getDeclaredMethod(
                "setCallback",
                MediaSession.Callback::class.java,
                Handler::class.java,
            )
            hookOnce(setCallback) { chain ->
                val cb = chain.getArg(0) as? MediaSession.Callback
                if (cb != null) {
                    hookMediaSessionCallbackClass(cb.javaClass)
                }
                chain.proceed()
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking MediaSession.setCallback", it) }

        runCatching {
            val setPlaybackToRemote = MediaSession::class.java.getDeclaredMethod(
                "setPlaybackToRemote",
                VolumeProvider::class.java,
            )
            hookOnce(setPlaybackToRemote) { chain ->
                policy.onPlaybackToRemote()
                debugLog("MediaSession -> REMOTE (setPlaybackToRemote)")
                chain.proceed()
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking setPlaybackToRemote", it) }

        runCatching {
            val setPlaybackToLocal = MediaSession::class.java.getDeclaredMethod(
                "setPlaybackToLocal",
                AudioAttributes::class.java,
            )
            hookOnce(setPlaybackToLocal) { chain ->
                policy.onPlaybackToLocal()
                debugLog("MediaSession -> LOCAL (setPlaybackToLocal)")
                chain.proceed()
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking setPlaybackToLocal", it) }

        runCatching {
            val setPlaybackState = MediaSession::class.java.getDeclaredMethod(
                "setPlaybackState",
                PlaybackState::class.java,
            )
            hookOnce(setPlaybackState) { chain ->
                val state = chain.getArg(0) as? PlaybackState
                val rawState = state?.state ?: PlaybackState.STATE_NONE
                policy.onPlaybackStateChanged(rawState)
                refreshLocalAudioSnapshot()
                if (state != null) {
                    val clamp = policy.shouldClampPlaybackStateToPaused(rawState, config, nowMs())
                    if (clamp.shouldBlock) {
                        debugLog("Clamped MediaSession PlaybackState($rawState -> PAUSED): ${clamp.reason}")
                        val clamped = PlaybackState.Builder(state)
                            .setState(
                                PlaybackState.STATE_PAUSED,
                                state.position,
                                0f,
                                state.lastPositionUpdateTime,
                            )
                            .build()
                        return@hookOnce chain.proceed(arrayOf<Any?>(clamped))
                    }
                }
                chain.proceed()
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking setPlaybackState", it) }

        runCatching {
            val setActive = MediaSession::class.java.getDeclaredMethod(
                "setActive",
                Boolean::class.javaPrimitiveType,
            )
            hookOnce(setActive) { chain ->
                val active = chain.getArg(0) as? Boolean ?: true
                if (!active) {
                    policy.onSessionDeactivated()
                }
                chain.proceed()
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking setActive", it) }

        runCatching {
            val release = MediaSession::class.java.getDeclaredMethod("release")
            hookOnce(release) { chain ->
                policy.onSessionDeactivated()
                chain.proceed()
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking MediaSession.release", it) }
    }

    private fun hookMediaSessionCallbackClass(callbackClass: Class<*>) {
        runCatching {
            val onMediaButton = callbackClass.getMethod("onMediaButtonEvent", Intent::class.java)
            hookOnce(onMediaButton) { chain ->
                val intent = chain.getArg(0) as? Intent
                val keyEvent = intent?.let(::extractKeyEvent)
                if (keyEvent != null) {
                    refreshLocalAudioSnapshot()
                    val decision = policy.shouldBlockMediaKey(keyEvent.keyCode, config, nowMs())
                    if (decision.shouldBlock) {
                        debugLog(
                            "Dropped onMediaButtonEvent(key=${KeyEvent.keyCodeToString(keyEvent.keyCode)}, " +
                                "action=${keyEvent.action}): ${decision.reason}",
                        )
                        return@hookOnce true
                    }
                }
                chain.proceed()
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking onMediaButtonEvent on ${callbackClass.name}", it) }

        hookTransportMethod(callbackClass, "onPause", MultipointGuardPolicy.TransportCommand.PAUSE)
        hookTransportMethod(callbackClass, "onPlay", MultipointGuardPolicy.TransportCommand.PLAY)
        hookTransportMethod(callbackClass, "onStop", MultipointGuardPolicy.TransportCommand.STOP)
        hookTransportMethod(callbackClass, "onSkipToNext", MultipointGuardPolicy.TransportCommand.SKIP_NEXT)
        hookTransportMethod(
            callbackClass,
            "onSkipToPrevious",
            MultipointGuardPolicy.TransportCommand.SKIP_PREVIOUS,
        )
    }

    private fun hookTransportMethod(
        callbackClass: Class<*>,
        methodName: String,
        command: MultipointGuardPolicy.TransportCommand,
    ) {
        runCatching {
            val method = callbackClass.getMethod(methodName)
            hookOnce(method) { chain ->
                refreshLocalAudioSnapshot()
                val decision = policy.shouldBlockTransportCommand(command, config, nowMs())
                if (decision.shouldBlock) {
                    debugLog("Dropped $methodName(): ${decision.reason}")
                    return@hookOnce null
                }
                chain.proceed()
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed hooking $methodName on ${callbackClass.name}", it)
        }
    }

    private fun hookAudioTrack() {
        runCatching {
            val play = AudioTrack::class.java.getDeclaredMethod("play")
            hookOnce(play) { chain ->
                val result = chain.proceed()
                (chain.thisObject as? AudioTrack)?.let { track ->
                    trackedTracks[track] = true
                    refreshLocalAudioSnapshot()
                }
                result
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking AudioTrack.play", it) }

        for (methodName in listOf("pause", "stop", "release")) {
            runCatching {
                val method = AudioTrack::class.java.getDeclaredMethod(methodName)
                hookOnce(method) { chain ->
                    val result = chain.proceed()
                    (chain.thisObject as? AudioTrack)?.let { track ->
                        if (methodName == "release") {
                            trackedTracks.remove(track)
                        }
                        refreshLocalAudioSnapshot()
                    }
                    result
                }
            }.onFailure { log(Log.WARN, TAG, "Failed hooking AudioTrack.$methodName", it) }
        }
    }

    @Suppress("DEPRECATION")
    private fun hookAudioManager() {
        runCatching {
            val setListener1 = AudioFocusRequest.Builder::class.java.getDeclaredMethod(
                "setOnAudioFocusChangeListener",
                AudioManager.OnAudioFocusChangeListener::class.java,
            )
            hookOnce(setListener1) { chain ->
                val listener = chain.getArg(0) as? AudioManager.OnAudioFocusChangeListener
                listener?.let { hookAudioFocusListenerClass(it.javaClass) }
                chain.proceed()
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking Builder.setOnAudioFocusChangeListener(1)", it) }

        runCatching {
            val setListener2 = AudioFocusRequest.Builder::class.java.getDeclaredMethod(
                "setOnAudioFocusChangeListener",
                AudioManager.OnAudioFocusChangeListener::class.java,
                Handler::class.java,
            )
            hookOnce(setListener2) { chain ->
                val listener = chain.getArg(0) as? AudioManager.OnAudioFocusChangeListener
                listener?.let { hookAudioFocusListenerClass(it.javaClass) }
                chain.proceed()
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking Builder.setOnAudioFocusChangeListener(2)", it) }

        runCatching {
            val requestFocusV26 = AudioManager::class.java.getDeclaredMethod(
                "requestAudioFocus",
                AudioFocusRequest::class.java,
            )
            hookOnce(requestFocusV26) { chain ->
                val res = chain.proceed() as? Int ?: AudioManager.AUDIOFOCUS_REQUEST_FAILED
                if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    policy.onAudioFocusGranted()
                }
                res
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking requestAudioFocus(AudioFocusRequest)", it) }

        runCatching {
            val requestFocusLegacy = AudioManager::class.java.getDeclaredMethod(
                "requestAudioFocus",
                AudioManager.OnAudioFocusChangeListener::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            hookOnce(requestFocusLegacy) { chain ->
                val listener = chain.getArg(0) as? AudioManager.OnAudioFocusChangeListener
                listener?.let { hookAudioFocusListenerClass(it.javaClass) }
                val res = chain.proceed() as? Int ?: AudioManager.AUDIOFOCUS_REQUEST_FAILED
                if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    policy.onAudioFocusGranted()
                }
                res
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking legacy requestAudioFocus", it) }

        runCatching {
            val abandonV26 = AudioManager::class.java.getDeclaredMethod(
                "abandonAudioFocusRequest",
                AudioFocusRequest::class.java,
            )
            hookOnce(abandonV26) { chain ->
                policy.onAudioFocusAbandoned()
                chain.proceed()
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking abandonAudioFocusRequest", it) }

        runCatching {
            val abandonLegacy = AudioManager::class.java.getDeclaredMethod(
                "abandonAudioFocus",
                AudioManager.OnAudioFocusChangeListener::class.java,
            )
            hookOnce(abandonLegacy) { chain ->
                policy.onAudioFocusAbandoned()
                chain.proceed()
            }
        }.onFailure { log(Log.WARN, TAG, "Failed hooking abandonAudioFocus", it) }
    }

    private fun hookAudioFocusListenerClass(listenerClass: Class<*>) {
        runCatching {
            val method = listenerClass.getMethod("onAudioFocusChange", Int::class.javaPrimitiveType)
            hookOnce(method) { chain ->
                val focusChange = chain.getArg(0) as? Int ?: return@hookOnce chain.proceed()
                val decision = policy.shouldIgnoreAudioFocusChange(focusChange, config)
                if (decision.shouldBlock) {
                    debugLog("Swallowed onAudioFocusChange($focusChange): ${decision.reason}")
                    return@hookOnce null
                }
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                    policy.onAudioFocusAbandoned()
                }
                chain.proceed()
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed hooking onAudioFocusChange on ${listenerClass.name}", it)
        }
    }

    private fun isBluetoothAudioConnected(): Boolean {
        val am = audioManager ?: return false
        return runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    device.type == AudioDeviceInfo.TYPE_HEARING_AID ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                            device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
            }
        }.getOrDefault(false)
    }

    private fun refreshLocalAudioSnapshot() {
        val activeCount = synchronized(trackedTracks) {
            trackedTracks.keys.count { track ->
                runCatching { track.playState == AudioTrack.PLAYSTATE_PLAYING }.getOrDefault(false)
            }
        }
        val musicActive = runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
        policy.updateLocalAudioSnapshot(activeCount, musicActive, nowMs())
    }

    private fun hookOnce(method: Method, block: (io.github.libxposed.api.XposedInterface.Chain) -> Any?) {
        if (!hookedMethods.add(method)) return
        hook(method).intercept { chain -> block(chain) }
    }

    @Suppress("DEPRECATION")
    private fun extractKeyEvent(intent: Intent): KeyEvent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        }
    }

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

    private fun debugLog(message: String) {
        if (config.debugLogging) {
            log(Log.INFO, TAG, message)
        }
    }

    companion object {
        private const val TAG = "SpotifyMultipointGuard"
    }
}
