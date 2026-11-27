package realmoai.multipointguard

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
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
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.rememberTopAppBarState
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Refresh
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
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
    val haptic = LocalHapticFeedback.current
    val coroutineScope = rememberCoroutineScope()

    var currentService by remember { mutableStateOf(GuardApp.currentService) }
    var prefs by remember { mutableStateOf<SharedPreferences?>(null) }
    var config by remember { mutableStateOf(GuardConfig()) }
    var hookedProcessInfo by remember { mutableStateOf<String?>(null) }
    var isScoped by remember { mutableStateOf(false) }

    var showRestartFallbackDialog by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }
    var isRestarting by remember { mutableStateOf(false) }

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

    // Periodically refresh runningTargets while screen is open so Hero Card updates after Spotify restarts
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
        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
        isRestarting = true
        coroutineScope.launch {
            val result = performSmartSpotifyRestart(
                context = context,
                isHookedInProcess = hookedProcessInfo != null,
                remotePrefs = prefs,
            )
            isRestarting = false
            when (result) {
                RestartResult.IN_PROCESS -> {
                    Toast.makeText(context, "Spotify restarted seamlessly", Toast.LENGTH_SHORT).show()
                }
                RestartResult.ROOT_SU -> {
                    Toast.makeText(context, "Spotify force-stopped and relaunched", Toast.LENGTH_SHORT).show()
                }
                RestartResult.NEEDS_MANUAL -> {
                    showRestartFallbackDialog = true
                }
            }
            delay(800L)
            refreshServiceState(currentService)
        }
    }

    val scrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())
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

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .overScrollVertical()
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
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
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
                        summary = "Quickly switch between balanced and aggressive multipoint protection",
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
                                summary = "Drop PLAY, PAUSE, PLAY_PAUSE, STOP, and HEADSETHOOK keys on your phone while playing on your laptop",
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

            // 4. Local Playback (On Phone)
            item {
                AnimatedVisibility(
                    visible = config.enabled,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    Column {
                        SmallTitle(text = "Local Playback (Listening on Phone)")
                        Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                            SwitchPreference(
                                title = "Ignore Dedicated PAUSE Key",
                                summary = "Drop KEYCODE_MEDIA_PAUSE (sent automatically by multipoint headphones during switches) while keeping PLAY_PAUSE toggles",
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
                                title = "Break Pause/Resume Oscillation Loops",
                                summary = "Detect rapid opposing Play/Pause ping-ponging (e.g. triggered by Telegram/app sounds) and dampen commands for 3s",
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
                                title = "Ignore Becoming-Noisy While BT Connected",
                                summary = "Drop ACTION_AUDIO_BECOMING_NOISY hiccups during multipoint A2DP handoffs if Bluetooth audio is still connected",
                                checked = config.ignoreBecomingNoisyWhileBtConnected,
                                enabled = controlsEnabled,
                                onCheckedChange = { checked ->
                                    haptic.performHapticFeedback(
                                        if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                    )
                                    updateConfig { it.copy(ignoreBecomingNoisyWhileBtConnected = checked) }
                                },
                            )
                            SwitchPreference(
                                title = "Ignore Transient Audio Focus Loss",
                                summary = "Prevent brief messaging sounds (Telegram, WhatsApp) from ducking or pausing Spotify",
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
                                summary = "Keep Spotify playing even when another media app requests exclusive audio focus",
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

            // 5. Diagnostics & About
            item {
                SmallTitle(text = "Diagnostics & About")
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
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
                    ArrowPreference(
                        title = "Spotify Multipoint Guard",
                        summary = "v${BuildConfig.VERSION_NAME} â€¢ libxposed API 101/102 â€¢ Open Source",
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                            Toast.makeText(
                                context,
                                "Spotify Multipoint Guard v${BuildConfig.VERSION_NAME}",
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                    )
                }
            }
        }
    }

    // Tier-3 Restart Fallback Dialog (never unexpectedly yanks user into App Info)
    OverlayDialog(
        show = showRestartFallbackDialog,
        title = "Force-Stop Spotify Once",
        summary = "Spotify isn't hooked yet, and this app doesn't have root (su) permission to force-stop it. Force-stop Spotify once from App Infoâ€”after that, restarts work automatically with zero root.",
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

    // Reset Defaults Confirmation Dialog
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
            "${service?.frameworkName ?: "Vector"} (API ${service?.apiVersion ?: "?"}) â€¢ Hooked $hookedProcess"
        ModuleHealth.NEEDS_RESTART ->
            "${service?.frameworkName ?: "Vector"} scoped to com.spotify.music, waiting for Spotify process"
        ModuleHealth.UNSCOPED ->
            "Module is enabled in ${service?.frameworkName ?: "Vector"}, but com.spotify.music is not scoped yet"
        ModuleHealth.INACTIVE ->
            "Enable Spotify Multipoint Guard in Vector Manager and scope com.spotify.music"
    }

    Card(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
        Column(modifier = Modifier.padding(16.dp)) {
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
                    text = if (isRestarting) "Restarting Spotifyâ€¦" else "Restart Spotify",
                    onClick = onRestartSpotify,
                    enabled = !isRestarting,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private enum class RestartResult {
    IN_PROCESS,
    ROOT_SU,
    NEEDS_MANUAL,
}

private suspend fun performSmartSpotifyRestart(
    context: Context,
    isHookedInProcess: Boolean,
    remotePrefs: SharedPreferences?,
): RestartResult {
    // Tier 1: Zero-root in-process self-restart via remotePreferences nonce
    if (isHookedInProcess && remotePrefs != null) {
        remotePrefs.edit()
            .putLong(GuardConfig.KEY_RESTART_NONCE, System.currentTimeMillis())
            .apply()
        delay(350L)
        launchSpotify(context)
        return RestartResult.IN_PROCESS
    }

    // Tier 2: Try root force-stop (works immediately on Magisk or whitelisted KernelSU/APatch)
    val suOk = withContext(Dispatchers.IO) {
        runCatching {
            val proc = ProcessBuilder("su", "-c", "am force-stop ${GuardConfig.SPOTIFY_PACKAGE}")
                .redirectErrorStream(true)
                .start()
            proc.waitFor() == 0
        }.getOrDefault(false)
    }

    if (suOk) {
        delay(250L)
        launchSpotify(context)
        return RestartResult.ROOT_SU
    }

    // Tier 3: Show clean Miuix dialog instead of yanking user into App Info
    return RestartResult.NEEDS_MANUAL
}

private fun launchSpotify(context: Context) {
    val launch = context.packageManager.getLaunchIntentForPackage(GuardConfig.SPOTIFY_PACKAGE)
    if (launch != null) {
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
    }
}
