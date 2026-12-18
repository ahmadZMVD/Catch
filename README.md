# Catch

[![Android CI](https://github.com/ahmadZMVD/Catch/actions/workflows/ci.yml/badge.svg)](https://github.com/ahmadZMVD/Catch/actions/workflows/ci.yml)
[![Latest Release](https://img.shields.io/github/v/release/ahmadZMVD/Catch?label=Release&color=D97757)](https://github.com/ahmadZMVD/Catch/releases/latest)
[![Platform](https://img.shields.io/badge/Android-9.0%2B%20(API%2028--36)-141413)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.2-7F52FF)](https://kotlinlang.org)
[![License: MIT](https://img.shields.io/badge/License-MIT-2E7D32.svg)](LICENSE)

<p align="center">
  <img src="docs/assets/preview-light.svg" width="320" alt="Catch Main Screen Light Mode" />
  &nbsp;&nbsp;&nbsp;&nbsp;
  <img src="docs/assets/preview-dark.svg" width="320" alt="Catch Main Screen Dark Mode" />
</p>

**Catch** starts a Google music search from a Quick Settings tile, saves recognized tracks to a local Room library and offers Persian-language browser searches, local saving and optional Telegram delivery. Recognition depends on the Google app, device support and your Accessibility settings.

---

## Why Catch Exists

Identifying background music playing inside short-form video apps (Instagram Reels, Telegram video channels, TikTok, YouTube Shorts) typically breaks media playback:
1. Switching to an external recognition app pauses the foreground video player.
2. Microphone-based recognition degrades in noisy environments or when listening over Bluetooth headphones.
3. Manually invoking Circle to Search, tapping the Music note button, copying the recognized title, and pasting it into a browser takes 5–6 manual interactions per track.

Tap the **Catch** Quick Settings tile to start recognition. Media playback behavior varies by device and app.

---

## Architecture & Recognition Pipeline

```text
app/src/main/java/io/github/ahmadzmvd/catchapp/
|-- CatchApplication.kt                      # Application graph wiring Room, DataStore, and state listeners
|-- MainActivity.kt                          # Edge-to-edge Compose host activity
|-- data/
|   |-- local/
|   |   |-- AppDatabase.kt                   # Room SQLite database with WAL concurrency
|   |   |-- CapturedSongDao.kt               # Reactive Flow queries, search filtering, and deduplication
|   |   `-- CapturedSongEntity.kt            # Normalized track entity (title, artist, source package, timestamp)
|   |-- preferences/
|   |   `-- UserPreferencesRepository.kt     # Jetpack DataStore for theme mode and capture settings
|   `-- repository/
|       `-- SongRepository.kt                # Repository layer + JSON / CSV / Markdown export & restore
|-- domain/
|   `-- interception/
|       |-- GoogleMusicNodeParser.kt         # Multi-locale AccessibilityNodeInfo parser & geometric heuristics
|       |-- InterceptionModels.kt            # Immutable state snapshots & window layer summaries
|       `-- InterceptionStateMachine.kt      # Deterministic state machine with 250ms result stabilization
|-- notification/
|   |-- NotificationActionReceiver.kt        # BroadcastReceiver for 1-tap notification download search
|   `-- SongNotificationDispatcher.kt        # Heads-up confirmation notification builder
|-- service/
|   |-- CircleToSearchInternalAudioEngine.kt # Recognition and fallback orchestration
|   |-- GoogleMusicAccessibilityService.kt   # Event-gated AccessibilityService bridge
|   |-- OverlayDismissal.kt                 # Dismissal guards for the search overlay
|   |-- SongCatchTileService.kt              # Quick Settings TileService entry point
|   `-- TileTriggerTrampolineActivity.kt     # Transparent fallback trampoline when Accessibility is inactive
|-- ui/
|   |-- CatchViewModel.kt                    # Unidirectional StateFlow ViewModel
|   |-- SettingsBottomSheet.kt               # Theme switcher, JSON/CSV backup, and diagnostics sheet
|   |-- SongHistoryScreen.kt                 # Warm Bone / Obsidian library UI & 56.dp circular Catch button
|   |-- components/                          # Restricted Settings 2A->2B->2C wizard, legacy detector, and sheets
|   `-- theme/                               # Color tokens, typography, and Material 3 theme
|-- util/
    |-- PersianDownloadBrowserLauncher.kt    # UTF-8 URL encoder appending Persian download suffix
    |-- PlatformCompat.kt                    # Central SDK-version compatibility dispatcher (API 28-36)
    |-- SystemPermissionHelper.kt            # Permission and setup helpers
`-- work/CatchWorkerFactory.kt              # Upgrade compatibility for queued delivery
```

### Recognition sequence

```mermaid
sequenceDiagram
    participant User
    participant Tile as SongCatchTileService
    participant A11y as GoogleMusicAccessibilityService
    participant CTS as Google Circle to Search Overlay
    participant DB as Room Database & Notification

    User->>Tile: Tap "Catch" Quick Settings Tile
    Tile->>A11y: requestStartFromTile() (Zero Activity launch)
    A11y->>A11y: Stage 1: Collapse QS Shade (GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
    A11y->>A11y: Stage 2: Poll getWindows() until Notification Shade is gone + 380ms settle
    A11y->>CTS: Stage 3: Invoke Contextual Search (navigation handle long press)
    A11y->>CTS: Stage 4: Locate & click Music Search button (Resource ID -> Text -> Bounds)
    CTS-->>A11y: Stage 5: Wait for a stable song result
    A11y->>CTS: Stage 6: Check the overlay before dismissing it
    A11y->>DB: Persist track in Room & post "Song Saved to Library" notification
```

---

## Multi-API & Multi-Architecture Compatibility

Android 12–16 use the Accessibility action to dismiss the notification shade. Android 9–11 use the legacy system-dialog broadcast. Catch attempts a navigation gesture and can fall back to a music search intent if the overlay does not appear.

### Download APK by Device Architecture

| APK Variant | Target CPU Architecture | Recommended Devices | Download |
| :--- | :--- | :--- | :--- |
| **`Catch-v2.0.0-arm64-v8a.apk`** | 64-bit ARM (`arm64-v8a`) | All modern phones & tablets (2018–present) | [Latest Release](https://github.com/ahmadZMVD/Catch/releases/latest) |
| **`Catch-v2.0.0-armeabi-v7a.apk`** | 32-bit ARM (`armeabi-v7a`) | Legacy 32-bit ARM devices & Android Go | [Latest Release](https://github.com/ahmadZMVD/Catch/releases/latest) |
| **`Catch-v2.0.0-x86_64.apk`** | 64-bit x86 (`x86_64`) | ChromeOS, Android Studio Emulators, PC/WSA | [Latest Release](https://github.com/ahmadZMVD/Catch/releases/latest) |
| **`Catch-v2.0.0-x86.apk`** | 32-bit x86 (`x86`) | Legacy x86 tablets & emulators | [Latest Release](https://github.com/ahmadZMVD/Catch/releases/latest) |
| **`Catch-v2.0.0-universal.apk`** | All ABIs (`universal`) | Universal installer supporting every architecture | [Latest Release](https://github.com/ahmadZMVD/Catch/releases/latest) |

---

## Setup Guide (Android 9 – 16)

1. **Add the Quick Settings Tile**: Open **Catch** and tap **Add Tile** in the setup card (or pull down your Quick Settings panel, tap the Edit pencil icon, and drag **Catch** into your active tiles).
2. Enable the Google app. Review how Catch uses Accessibility to read Google results and perform taps and Back during capture. Enable the service in Android Settings only if you agree.
3. If Android blocks access, open restriction help in Catch. Review the confirmation in App Info if offered. See [OEM instructions](docs/OEM_ANDROID_15_16.md). Background activity changes are optional.
4. Tap a song to search in the browser or hold it for its actions. The arrow opens Telegram and device saving. Open the running ring to cancel one destination or start the other. Only save music you have permission to download.
5. Android 10 and later publish to `Music/Catch/`. Android 9 saves in app-specific external Music storage, which is removed on uninstall. **Saved** requires a verified file. **Marked** preserves manual and historical marks. Browser searches and Telegram delivery never create a local mark.

See the [release and recovery runbook](docs/PLAY_PROTECT_AND_RELEASE_RUNBOOK.md).

---

## Building from Source

See [CONTRIBUTING.md](CONTRIBUTING.md) for the JDK 21, Gradle 9.3.1, Android SDK 36/36.1, Python and Node 22 setup, including the prerequisite for Matrix A. Use `python scripts/verify_phase3.py` on a clean commit for all 14 gates. Use [the owner checklist](docs/GITHUB_SETUP_CHECKLIST.md) before publishing.

Debug builds use standard Android debug signing. Release builds require a production
keystore at `KEYSTORE_PATH` or `my-upload-key.jks` and the environment variables
`STORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`. Compare the certificate with the
installed release before upgrading. Never commit keys or their exports.

After upgrading, check Settings > Accessibility > Catch. Enable the service again
and remove and re-add the Quick Settings tile if Android lost the old component.
The application ID remains `io.github.ahmadzmvd.catchapp` and the Room v2 schema is unchanged.

Compiled APKs are written to `app/build/outputs/apk/release/` and staged in `dist/`.

---

## Privacy & Security

- Catch requests Internet and network state access for metadata, audio and optional delivery. Google handles recognition. Catch has no analytics service.
- Accessibility can inspect Google app results, tap controls and dismiss the overlay during a capture. Optional diagnostic snapshots can include private text and stay in memory.
- See the [security policy](SECURITY.md) for data handling, private reporting and signature verification. [Obtainium configuration](obtainium/obtainium_catch_config.json) tracks the five GitHub release variants.

---

## License

Released under the [MIT License](LICENSE).
