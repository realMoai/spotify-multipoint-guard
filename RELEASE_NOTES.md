## What's New in v1.0.2

### Remote Playback Detection
- Hooked NotificationManager.notify and Service.startForeground to detect Spotify Connect remote playback directly from Notification.MediaStyle subtext (e.g. "Listening on LAPTOP"), independent of language or MediaSession volumeType.
- Added AudioManager.AudioPlaybackCallback and activePlaybackConfigurations monitoring to detect native AAudio playback used by Spotify.
- Fixed an issue where stale audio focus held after switching playback to another device prevented remote state clamping and media key blocking.

### UI and Behavior
- Moved all Miuix OverlayDialog instances inside Scaffold so About, Reset, and Restart dialogs display properly.
- Replaced the About item with a clickable and long-pressable Miuix Card featuring a GitHub repository prompt.
- Added native Miuix PullToRefresh to refresh module scope, hook status, and remote preferences.
- Added debounced overscroll boundary haptic feedback on both top and bottom edges with calibrated intensity.
- Changed Spotify restart to force-stop and warm up Spotify's background service silently without opening Spotify over the app.
- Fixed hero status card width alignment and UTF-8 character encoding in strings.
- Updated applicationId to io.github.realmoai.multipointguard and added persistent release keystore signing support.
