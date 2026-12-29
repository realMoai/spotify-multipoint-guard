package realmoai.multipointguard

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.libxposed.service.XposedService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.RefreshState
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.basic.rememberTopAppBarState
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.icon.extended.Refresh
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
import top.yukonga.miuix.kmp.utils.LocalOverScrollState
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.utils.overScrollVertical

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            MiuixTheme(colors = if (dark) darkColorScheme() else lightColorScheme()) {
                MultipointGuardScreen()
            }
        }
    }
}

private enum class ModuleHealth {
    INACTIVE,
    UNSCOPED,
    NEEDS_RESTART,
    HOOKED,
}

@Composable
private fun MultipointGuardScreen() {
    val context = LocalContext.current
    val view = LocalView.current
    val haptic = LocalHapticFeedback.current
    val coroutineScope = rememberCoroutineScope()

    var currentService by remember { mutableStateOf(GuardApp.currentService) }
    var prefs by remember { mutableStateOf<SharedPreferences?>(null) }
    var config by remember { mutableStateOf(GuardConfig()) }
    var hookedProcessInfo by remember { mutableStateOf<String?>(null) }
    var isScoped by remember { mutableStateOf(false) }

    var showRestartFallbackDialog by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }
    var showGithubDialog by remember { mutableStateOf(false) }
    var showMoaiDialog by remember { mutableStateOf(false) }
    var isRestarting by remember { mutableStateOf(false) }
    var isRefreshing by remember { mutableStateOf(false) }

    fun refreshServiceState(s: XposedService?) {
        if (s == null) {
            prefs = null
            isScoped = false
            hookedProcessInfo = null
            return
        }
        isScoped = s.scope.contains(GuardConfig.SPOTIFY_PACKAGE)
        val remotePrefs = runCatching { s.getRemotePreferences(GuardConfig.PREFS_GROUP) }.getOrNull()
        prefs = remotePrefs
        if (remotePrefs != null) {
            config = GuardConfig.fromPreferences(remotePrefs)
        }
        hookedProcessInfo = if (s.apiVersion >= 102) {
            val target = runCatching {
                s.runningTargets.firstOrNull { it.processName == GuardConfig.SPOTIFY_PACKAGE }
            }.getOrNull()
            target?.processName
        } else {
            null
        }
    }

    DisposableEffect(Unit) {
        val listener = object : GuardApp.ServiceStateListener {
            override fun onServiceStateChanged(service: XposedService?) {
                currentService = service
                refreshServiceState(service)
            }
        }
        GuardApp.addServiceStateListener(listener)
        onDispose { GuardApp.removeServiceStateListener(listener) }
    }

    // Periodically refresh runningTargets while screen is open
    LaunchedEffect(currentService, isScoped) {
        while (currentService != null && isScoped) {
            refreshServiceState(currentService)
            delay(2500L)
        }
    }

    val health = when {
        currentService == null -> ModuleHealth.INACTIVE
        !isScoped -> ModuleHealth.UNSCOPED
        hookedProcessInfo != null -> ModuleHealth.HOOKED
        else -> ModuleHealth.NEEDS_RESTART
    }

    fun updateConfig(transform: (GuardConfig) -> GuardConfig) {
        val targetPrefs = prefs ?: return
        val next = transform(config)
        config = next
        next.writeTo(targetPrefs.edit()).apply()
    }

    fun triggerSmartRestart() {
        if (isRestarting) return
        triggerThudHaptic(context, view)
        isRestarting = true
        val openInBackground = config.restartSpotifyInBackground
        coroutineScope.launch {
            val result = performSpotifyRestart(
                context = context,
                isHookedInProcess = hookedProcessInfo != null,
                remotePrefs = prefs,
                openInBackground = openInBackground,
            )
            delay(500L)
            refreshServiceState(currentService)
            isRestarting = false
            when (result) {
                RestartResult.FOREGROUND -> {
                    Toast.makeText(context, "Spotify restarted", Toast.LENGTH_SHORT).show()
                }
                RestartResult.ROOT_SILENT, RestartResult.IN_PROCESS_SILENT -> {
                    Toast.makeText(context, "Spotify restarted in background", Toast.LENGTH_SHORT).show()
                }
                RestartResult.IN_PROCESS_STOPPED -> {
                    Toast.makeText(
                        context,
                        "Spotify stopped. Open Spotify once or grant root in KernelSU for background auto-wake.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                RestartResult.NEEDS_MANUAL -> {
                    showRestartFallbackDialog = true
                }
            }
        }
    }

    val scrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())
    val pullToRefreshState = rememberPullToRefreshState()

    // Heavy thud when pull-to-refresh crosses trigger threshold
    LaunchedEffect(pullToRefreshState.refreshState) {
        if (pullToRefreshState.refreshState == RefreshState.ThresholdReached) {
            triggerThudHaptic(context, view)
        }
    }

    val scopeCallback = remember {
        object : XposedService.OnScopeEventListener {
            override fun onScopeRequestApproved(approved: List<String>) {
                refreshServiceState(currentService)
                Toast.makeText(context, "Spotify added to scope", Toast.LENGTH_SHORT).show()
            }

            override fun onScopeRequestFailed(message: String) {
                Toast.makeText(context, "Scope request failed: $message", Toast.LENGTH_LONG).show()
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = "Multipoint Guard",
                scrollBehavior = scrollBehavior,
                actions = {
                    if (health == ModuleHealth.HOOKED || health == ModuleHealth.NEEDS_RESTART) {
                        IconButton(
                            onClick = { triggerSmartRestart() },
                            enabled = !isRestarting,
                        ) {
                            Icon(
                                imageVector = MiuixIcons.Refresh,
                                contentDescription = "Restart Spotify",
                                tint = MiuixTheme.colorScheme.onBackground,
                            )
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        val controlsEnabled = prefs != null
        val presets = remember { GuardPreset.entries }
        val currentPresetIndex = presets.indexOf(config.detectPreset()).coerceAtLeast(0)
        val overScrollState = LocalOverScrollState.current

        val edgeHapticConnection = remember(context, view, pullToRefreshState) {
            object : NestedScrollConnection {
                private var lastThudMs = 0L
                private var armedTop = true
                private var armedBottom = true

                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    if (consumed.y != 0f) {
                        if (consumed.y > 0f) armedBottom = true
                        if (consumed.y < 0f) armedTop = true
                    }
                    if (available.y > 2f && armedTop && pullToRefreshState.refreshState == RefreshState.Idle) {
                        armedTop = false
                        fireDebouncedThud()
                    } else if (available.y < -2f && armedBottom) {
                        armedBottom = false
                        fireDebouncedThud()
                    }
                    return Offset.Zero
                }

                override suspend fun onPostFling(
                    consumed: androidx.compose.ui.unit.Velocity,
                    available: androidx.compose.ui.unit.Velocity,
                ): androidx.compose.ui.unit.Velocity {
                    armedTop = true
                    armedBottom = true
                    return androidx.compose.ui.unit.Velocity.Zero
                }

                private fun fireDebouncedThud() {
                    val now = System.currentTimeMillis()
                    if (now - lastThudMs > 280L) {
                        lastThudMs = now
                        triggerThudHaptic(context, view)
                    }
                }
            }
        }

        // Also fire thud when Miuix overscroll state flips active (catches rubber-band bounce)
        LaunchedEffect(overScrollState) {
            var prevActive = false
            snapshotFlow { overScrollState.isOverScrollActive }
                .collect { active ->
                    if (active && !prevActive && pullToRefreshState.refreshState == RefreshState.Idle) {
                        triggerThudHaptic(context, view)
                    }
                    prevActive = active
                }
        }

        PullToRefresh(
            isRefreshing = isRefreshing,
            onRefresh = {
                isRefreshing = true
                coroutineScope.launch {
                    refreshServiceState(currentService)
                    delay(450L)
                    isRefreshing = false
                }
            },
            pullToRefreshState = pullToRefreshState,
            topAppBarScrollBehavior = scrollBehavior,
            contentPadding = innerPadding,
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .overScrollVertical()
                    .nestedScroll(edgeHapticConnection)
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
                contentPadding = PaddingValues(
                    top = innerPadding.calculateTopPadding() + 8.dp,
                    bottom = innerPadding.calculateBottomPadding() + 28.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // 1. Live Status Hero Card
                item {
                    StatusHeroCard(
                        health = health,
                        service = currentService,
                        hookedProcess = hookedProcessInfo,
                        isRestarting = isRestarting,
                        onRequestScope = {
                            triggerThudHaptic(context, view)
                            currentService?.requestScope(listOf(GuardConfig.SPOTIFY_PACKAGE), scopeCallback)
                        },
                        onRestartSpotify = { triggerSmartRestart() },
                    )
                }

                // 2. General & Quick Preset
                item {
                    SmallTitle(text = "General")
                    Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                        SwitchPreference(
                            title = "Enable Multipoint Guard",
                            summary = if (controlsEnabled) {
                                "Changes sync live to Spotify with no restart required"
                            } else {
                                "Enable this module in Vector Manager to unlock settings"
                            },
                            checked = config.enabled,
                            enabled = controlsEnabled,
                            onCheckedChange = { checked ->
                                haptic.performHapticFeedback(
                                    if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                )
                                updateConfig { it.copy(enabled = checked) }
                            },
                        )
                        OverlayDropdownPreference(
                            title = "Protection Preset",
                            summary = "Quickly switch between safe defaults and strict remote blocking",
                            items = presets.map { it.label },
                            selectedIndex = currentPresetIndex,
                            enabled = controlsEnabled && config.enabled,
                            onSelectedIndexChange = { idx ->
                                val chosen = presets.getOrNull(idx) ?: return@OverlayDropdownPreference
                                if (chosen != GuardPreset.CUSTOM) {
                                    updateConfig { GuardConfig.forPreset(chosen, it) }
                                }
                            },
                        )
                    }
                }

                // 3. Remote Playback (Spotify Connect)
                item {
                    AnimatedVisibility(
                        visible = config.enabled,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically(),
                    ) {
                        Column {
                            SmallTitle(text = "Remote Playback (Spotify Connect)")
                            Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                                SwitchPreference(
                                    title = "Hide Remote 'Playing' State from Bluetooth",
                                    summary = "Clamp MediaSession STATE_PLAYING to PAUSED while playing on your laptop so Bluetooth AVRCP never tricks multipoint headphones into pausing your laptop",
                                    checked = config.suppressRemotePlayingState,
                                    enabled = controlsEnabled,
                                    onCheckedChange = { checked ->
                                        haptic.performHapticFeedback(
                                            if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                        )
                                        updateConfig { it.copy(suppressRemotePlayingState = checked) }
                                    },
                                )
                                SwitchPreference(
                                    title = "Block Bluetooth Play/Pause Keys",
                                    summary = "Drop PLAY, PAUSE, PLAY_PAUSE, STOP, and HEADSETHOOK keys on your phone while playing on another device",
                                    checked = config.blockRemoteMediaButtons,
                                    enabled = controlsEnabled,
                                    onCheckedChange = { checked ->
                                        haptic.performHapticFeedback(
                                            if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                        )
                                        updateConfig { it.copy(blockRemoteMediaButtons = checked) }
                                    },
                                )
                                SwitchPreference(
                                    title = "Block Transport Play/Pause Callbacks",
                                    summary = "Also drop MediaSession onPause/onPlay/onStop during remote playback (in-app Spotify controls still work)",
                                    checked = config.blockRemoteTransportControls,
                                    enabled = controlsEnabled,
                                    onCheckedChange = { checked ->
                                        haptic.performHapticFeedback(
                                            if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                        )
                                        updateConfig { it.copy(blockRemoteTransportControls = checked) }
                                    },
                                )
                                SwitchPreference(
                                    title = "Block Next / Previous Keys",
                                    summary = "Also swallow track skip controls on your phone while playing remotely",
                                    checked = config.blockRemoteSkipKeys,
                                    enabled = controlsEnabled,
                                    onCheckedChange = { checked ->
                                        haptic.performHapticFeedback(
                                            if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                        )
                                        updateConfig { it.copy(blockRemoteSkipKeys = checked) }
                                    },
                                )
                                SwitchPreference(
                                    title = "Block Remote MediaButton Broadcasts",
                                    summary = "Drop manifest MediaButtonReceiver broadcasts while Spotify Connect is active on another device",
                                    checked = config.blockMediaButtonBroadcastsWhenRemote,
                                    enabled = controlsEnabled,
                                    onCheckedChange = { checked ->
                                        haptic.performHapticFeedback(
                                            if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                        )
                                        updateConfig { it.copy(blockMediaButtonBroadcastsWhenRemote = checked) }
                                    },
                                )
                                SwitchPreference(
                                    title = "Block Cold-Start Media Wakeups",
                                    summary = "Stop Bluetooth buttons from waking Spotify when completely stopped or idle",
                                    checked = config.blockColdStartBroadcasts,
                                    enabled = controlsEnabled,
                                    onCheckedChange = { checked ->
                                        haptic.performHapticFeedback(
                                            if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                        )
                                        updateConfig { it.copy(blockColdStartBroadcasts = checked) }
                                    },
                                )
                            }
                        }
                    }
                }

                // 4. Local Playback (Advanced / Opt-In)
                item {
                    AnimatedVisibility(
                        visible = config.enabled,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically(),
                    ) {
                        Column {
                            SmallTitle(text = "Local Playback (Advanced / Opt-In)")
                            Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                                SwitchPreference(
                                    title = "Break Pause/Resume Oscillation Loops",
                                    summary = "Detect rapid opposing Play/Pause ping-ponging (<2.5s) and dampen commands for 3s without blocking normal single pauses",
                                    checked = config.breakOscillationLoops,
                                    enabled = controlsEnabled,
                                    onCheckedChange = { checked ->
                                        haptic.performHapticFeedback(
                                            if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                        )
                                        updateConfig { it.copy(breakOscillationLoops = checked) }
                                    },
                                )
                                SwitchPreference(
                                    title = "Ignore Dedicated PAUSE Key",
                                    summary = "Warning: drops KEYCODE_MEDIA_PAUSE locally \u2014 may prevent in-ear detection or putting earbuds in the case from pausing Spotify",
                                    checked = config.guardLocalDedicatedPause,
                                    enabled = controlsEnabled,
                                    onCheckedChange = { checked ->
                                        haptic.performHapticFeedback(
                                            if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                        )
                                        updateConfig { it.copy(guardLocalDedicatedPause = checked) }
                                    },
                                )
                                SwitchPreference(
                                    title = "Ignore Transient Audio Focus Loss",
                                    summary = "Warning: Spotify will keep playing over Instagram Reels, YouTube Shorts, and voice notes",
                                    checked = config.ignoreTransientAudioFocusLoss,
                                    enabled = controlsEnabled,
                                    onCheckedChange = { checked ->
                                        haptic.performHapticFeedback(
                                            if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                        )
                                        updateConfig { it.copy(ignoreTransientAudioFocusLoss = checked) }
                                    },
                                )
                                SwitchPreference(
                                    title = "Ignore Permanent Audio Focus Loss",
                                    summary = "Warning: Spotify will play simultaneously over YouTube and other media apps",
                                    checked = config.ignorePermanentAudioFocusLoss,
                                    enabled = controlsEnabled,
                                    onCheckedChange = { checked ->
                                        haptic.performHapticFeedback(
                                            if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                        )
                                        updateConfig { it.copy(ignorePermanentAudioFocusLoss = checked) }
                                    },
                                )
                            }
                        }
                    }
                }

                // 5. Diagnostics
                item {
                    SmallTitle(text = "Diagnostics")
                    Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                        SwitchPreference(
                            title = "Restart Spotify in Background",
                            summary = "Keep Multipoint Guard open instead of launching Spotify to the foreground when restarting",
                            checked = config.restartSpotifyInBackground,
                            enabled = controlsEnabled,
                            onCheckedChange = { checked ->
                                haptic.performHapticFeedback(
                                    if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                )
                                updateConfig { it.copy(restartSpotifyInBackground = checked) }
                            },
                        )
                        SwitchPreference(
                            title = "Verbose Xposed Logs",
                            summary = "Log intercepted commands and remote/local state changes to Vector Manager logs",
                            checked = config.debugLogging,
                            enabled = controlsEnabled,
                            onCheckedChange = { checked ->
                                haptic.performHapticFeedback(
                                    if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                )
                                updateConfig { it.copy(debugLogging = checked) }
                            },
                        )
                        ArrowPreference(
                            title = "Reset to Recommended Defaults",
                            summary = "Restore all protection switches to their default multipoint configuration",
                            enabled = controlsEnabled,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                                showResetDialog = true
                            },
                        )
                    }
                }

                // 6. About (clickable + long-pressable Miuix Card)
                item {
                    SmallTitle(text = "About")
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp),
                        pressFeedbackType = PressFeedbackType.Sink,
                        showIndication = true,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                            showGithubDialog = true
                        },
                        onLongPress = {
                            triggerThudHaptic(context, view)
                            showMoaiDialog = true
                        },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Spotify Multipoint Guard",
                                    fontSize = 17.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MiuixTheme.colorScheme.onSurface,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "v${BuildConfig.VERSION_NAME} \u2022 libxposed API 101/102 \u2022 Open Source",
                                    fontSize = 14.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Icon(
                                imageVector = MiuixIcons.Basic.ArrowRight,
                                contentDescription = null,
                                tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }

        // All OverlayDialogs MUST live inside Scaffold so they connect to MiuixPopupHost!
        OverlayDialog(
            show = showRestartFallbackDialog,
            title = "Restart Spotify Manually",
            summary = "Spotify isn't hooked yet, and Multipoint Guard doesn't have root (su) access. Grant root in KernelSU/Magisk for 1-tap background restarts, or force-stop Spotify once in App Info.",
            onDismissRequest = { showRestartFallbackDialog = false },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(
                    text = "Cancel",
                    onClick = { showRestartFallbackDialog = false },
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = "Open App Info",
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                        showRestartFallbackDialog = false
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", GuardConfig.SPOTIFY_PACKAGE, null)
                        }
                        context.startActivity(intent)
                    },
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.weight(1f),
                )
            }
        }

        OverlayDialog(
            show = showGithubDialog,
            title = "Open GitHub Repository?",
            summary = "Visit realMoai/spotify-multipoint-guard on GitHub to view the source code, report issues, or check for new releases.",
            onDismissRequest = { showGithubDialog = false },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(
                    text = "Cancel",
                    onClick = { showGithubDialog = false },
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = "Open GitHub",
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                        showGithubDialog = false
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_REPO_URL)),
                            )
                        }
                    },
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.weight(1f),
                )
            }
        }

        OverlayDialog(
            show = showMoaiDialog,
            title = "\uD83D\uDDFF Certified Moai Moment",
            summary = "Your earbuds tried to pause Spotify 420 times while you read this.\n\nNo headphones were harmed. Only AVRCP packets.",
            onDismissRequest = { showMoaiDialog = false },
        ) {
            TextButton(
                text = "\uD83D\uDDFF Respect",
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                    showMoaiDialog = false
                },
                colors = ButtonDefaults.textButtonColorsPrimary(),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        OverlayDialog(
            show = showResetDialog,
            title = "Reset Settings?",
            summary = "Restore all remote and local multipoint guard switches to the Recommended defaults?",
            onDismissRequest = { showResetDialog = false },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(
                    text = "Cancel",
                    onClick = { showResetDialog = false },
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = "Reset",
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                        showResetDialog = false
                        updateConfig { GuardConfig.RECOMMENDED_DEFAULTS }
                        Toast.makeText(context, "Restored recommended defaults", Toast.LENGTH_SHORT).show()
                    },
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun StatusHeroCard(
    health: ModuleHealth,
    service: XposedService?,
    hookedProcess: String?,
    isRestarting: Boolean,
    onRequestScope: () -> Unit,
    onRestartSpotify: () -> Unit,
) {
    val dotColor = when (health) {
        ModuleHealth.HOOKED -> Color(0xFF1DB954)
        ModuleHealth.NEEDS_RESTART -> Color(0xFFF59E0B)
        ModuleHealth.UNSCOPED, ModuleHealth.INACTIVE -> Color(0xFFEF4444)
    }
    val title = when (health) {
        ModuleHealth.HOOKED -> "Active & Protecting Spotify"
        ModuleHealth.NEEDS_RESTART -> "Restart Spotify to Activate"
        ModuleHealth.UNSCOPED -> "Spotify Not in Module Scope"
        ModuleHealth.INACTIVE -> "Waiting for Vector Service"
    }
    val subtitle = when (health) {
        ModuleHealth.HOOKED ->
            "${service?.frameworkName ?: "Vector"} (API ${service?.apiVersion ?: "?"}) \u2022 Hooked $hookedProcess"
        ModuleHealth.NEEDS_RESTART ->
            "${service?.frameworkName ?: "Vector"} scoped to com.spotify.music, waiting for Spotify process"
        ModuleHealth.UNSCOPED ->
            "Module is enabled in ${service?.frameworkName ?: "Vector"}, but com.spotify.music is not scoped yet"
        ModuleHealth.INACTIVE ->
            "Enable Spotify Multipoint Guard in Vector Manager and scope com.spotify.music"
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = title,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = subtitle,
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )

            if (health == ModuleHealth.UNSCOPED) {
                Spacer(modifier = Modifier.height(14.dp))
                TextButton(
                    text = "Request Spotify Scope",
                    onClick = onRequestScope,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (health == ModuleHealth.NEEDS_RESTART) {
                Spacer(modifier = Modifier.height(14.dp))
                TextButton(
                    text = if (isRestarting) "Restarting Spotify\u2026" else "Restart Spotify",
                    onClick = onRestartSpotify,
                    enabled = !isRestarting,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private const val GITHUB_REPO_URL = "https://github.com/realMoai/spotify-multipoint-guard"

private enum class RestartResult {
    FOREGROUND,
    ROOT_SILENT,
    IN_PROCESS_SILENT,
    IN_PROCESS_STOPPED,
    NEEDS_MANUAL,
}

private suspend fun performSpotifyRestart(
    context: Context,
    isHookedInProcess: Boolean,
    remotePrefs: SharedPreferences?,
    openInBackground: Boolean,
): RestartResult {
    // Tier 1: Root force-stop
    val suStopped = withContext(Dispatchers.IO) {
        runCatching {
            val stopProc = ProcessBuilder("su", "-c", "am force-stop ${GuardConfig.SPOTIFY_PACKAGE}")
                .redirectErrorStream(true)
                .start()
            stopProc.waitFor() == 0
        }.getOrDefault(false)
    }

    if (suStopped) {
        delay(350L)
        if (!openInBackground) {
            if (launchSpotifyForeground(context)) {
                return RestartResult.FOREGROUND
            }
        }
        val woke = wakeSpotifySilentlyViaBind(context)
        if (!woke) {
            withContext(Dispatchers.IO) {
                runCatching {
                    ProcessBuilder(
                        "su",
                        "-c",
                        "am broadcast -a android.intent.action.MEDIA_BUTTON -p ${GuardConfig.SPOTIFY_PACKAGE}",
                    )
                        .redirectErrorStream(true)
                        .start()
                        .waitFor()
                }
            }
        }
        return RestartResult.ROOT_SILENT
    }

    // Tier 2: Zero-root in-process self-kill
    if (isHookedInProcess && remotePrefs != null) {
        remotePrefs.edit()
            .putLong(GuardConfig.KEY_RESTART_NONCE, System.currentTimeMillis())
            .apply()
        delay(500L)
        if (!openInBackground) {
            if (launchSpotifyForeground(context)) {
                return RestartResult.FOREGROUND
            }
        }
        val boundSilently = wakeSpotifySilentlyViaBind(context)
        return if (boundSilently) {
            RestartResult.IN_PROCESS_SILENT
        } else {
            RestartResult.IN_PROCESS_STOPPED
        }
    }

    return RestartResult.NEEDS_MANUAL
}

private fun launchSpotifyForeground(context: Context): Boolean {
    val launchIntent = context.packageManager
        .getLaunchIntentForPackage(GuardConfig.SPOTIFY_PACKAGE)
        ?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        } ?: return false
    return runCatching {
        context.startActivity(launchIntent)
        true
    }.getOrDefault(false)
}

private suspend fun wakeSpotifySilentlyViaBind(context: Context): Boolean {
    val browseIntent = Intent("android.media.browse.MediaBrowserService").apply {
        setPackage(GuardConfig.SPOTIFY_PACKAGE)
    }
    val resolvedService = runCatching {
        val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.queryIntentServices(
                browseIntent,
                android.content.pm.PackageManager.ResolveInfoFlags.of(0L),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.queryIntentServices(browseIntent, 0)
        }
        matches.firstOrNull { it.serviceInfo?.exported == true }?.serviceInfo?.let {
            ComponentName(it.packageName, it.name)
        }
    }.getOrNull() ?: ComponentName(
        GuardConfig.SPOTIFY_PACKAGE,
        "com.spotify.mediabrowserservice.mediabrowserservice.SpotifyMediaBrowserService",
    )

    val bindIntent = Intent("android.media.browse.MediaBrowserService").apply {
        component = resolvedService
    }

    val connected = kotlinx.coroutines.CompletableDeferred<Boolean>()
    val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            connected.complete(true)
        }

        override fun onServiceDisconnected(name: ComponentName?) {}
    }

    val bound = runCatching {
        context.bindService(bindIntent, conn, Context.BIND_AUTO_CREATE)
    }.getOrDefault(false)

    if (!bound) return false

    val didConnect = kotlinx.coroutines.withTimeoutOrNull(2000L) {
        connected.await()
    } ?: false
    delay(400L)
    runCatching { context.unbindService(conn) }
    return didConnect
}

@Suppress("DEPRECATION")
private fun triggerThudHaptic(context: Context, view: View) {
    val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }
    if (vibrator?.hasVibrator() == true) {
        val effect = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && vibrator.hasAmplitudeControl() ->
                VibrationEffect.createOneShot(14L, 120)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
            else ->
                VibrationEffect.createOneShot(16L, 140)
        }
        runCatching { vibrator.vibrate(effect) }
    } else {
        view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
    }
}
