# ClipDitto (共享剪贴-卢)

> ## ⚠️ Open-Source Notice
>
> **This is a personal open-source project, free forever, with all source code public.**
>
> **If you paid for this software through any channel, please request a refund immediately.**
>
> If you find it useful, please give it a ⭐ Star on the [GitHub repository](https://github.com/duangdangding/android-copy)!

An Android local clipboard history tool inspired by Ditto on Windows: floating bubble + automatic clipboard recording + one-tap paste via accessibility + LAN / cloud-relay multi-device sync + LAN file sharing.

Companion PC project: [pc-lscopy (copy-pc)](https://github.com/duangdangding/pc-lscopy) — syncs clips and exchanges files with this app.

## Features

1. **Floating bubble**: after starting the service, a draggable bubble sits at the screen edge; tap to expand/collapse the clipboard panel. The panel never steals focus, can be moved and resized (position and size are remembered), and includes fuzzy search plus pause/resume recording.
2. **Auto recording**: copied text, images, videos, audio and files (including screenshots and screen recordings) are saved automatically; media is copied into the app's private directory for long-term storage. Optional Shizuku-based distraction-free reading (see "Technical notes").
3. **Tap to paste**: with the cursor in an input field, tapping a text entry in the floating panel pastes it directly (requires the accessibility service); multiple entries can be pasted in a row. Images/files/videos are put back on the system clipboard for manual pasting.
4. **Entry management**: fuzzy search (subsequence matching — "剪板" matches "剪贴板"), favorites pinned to top (★), detail view, per-entry deletion; per-entry checkboxes support batch pin/unpin and deletion, plus newline-joining multiple text entries in selection order — paste directly from the floating panel or copy the merged text from the home screen; configurable entry cap (100/300/500/1000/custom) that auto-purges the oldest non-favorite entries.
5. **Share-token recognition**: detects e-commerce / short-video share tokens (Douyin, Kuaishou, Pinduoduo, JD, Taobao, …) and offers an "Open in app" button; entries containing links get a browser shortcut.
6. **Time-range deletion**: last hour / today / last 7 days / last 30 days / custom date range / clear all, with media files cleaned up together; a second confirmation is shown when favorites are included.
7. **Backup & restore**: export to a zip (`clips.json` + media files); importing merges entries and restores media without overwriting existing data.
8. **LAN multi-device sync**: pair devices with a pairing code and sync clipboard history between them; manual sync with selectable range (latest N / a given day / all) or automatic incremental sync (every 30 s by default). Configurable content types (text/image/media/other), size cap (20 MB default), storage directory (`Download/ClipDitto` by default) and encrypted transfer (ECDH ephemeral keys + AES/GCM, off by default). Offline devices can be removed manually; synced entries from a specific device can be deleted separately.
9. **Cloud relay sync**: a self-hosted relay server (WebSocket over TLS long connection) acts as a second sync channel alongside LAN — both channels run independently, so syncing with the PC keeps working off-LAN (e.g. on cellular). Challenge-response HMAC authentication (keys never transmitted), offline entries are queued server-side and pulled by cursor after reconnect; an optional group key enables end-to-end encryption (HKDF + AES-256-GCM, the server only sees ciphertext). Images stay LAN-only by default, with an opt-in toggle (≤4 MB). See `docs/android-relay-sync-design.md` (Chinese).
10. **File sharing**: send any files to devices on the LAN without pairing — independent from clipboard sync. Online devices are discovered automatically (including the PC copy-pc client), or enter an IP manually; when multiple files are selected they are first proposed as a batch manifest — the send dialog lists every file with live per-file status, and the receiver sees the whole manifest in the pending list and picks files via checkboxes before accepting (manifests auto-reject after 120 s; older peers fall back to per-file sending with per-file approval); single-file requests queue in the pending list for individual or batch approval (auto-rejected after 30 s), "accept this batch" auto-accepts follow-up files from the same device for 10 minutes (sliding window), or transfers can be auto-accepted entirely; while receiving, the page shows a live progress bar under each file, a summary dialog auto-closing after 10 s appears once the whole batch finishes, and files interrupted by the sender cancelling or a network drop are marked as interrupted and counted in the summary; transfer history supports search, opening files and batch deletion.
11. **UI & theming**: Material 3 design — card-based history list, rounded dialogs, edge-to-edge immersive status bar; dark mode follows the system or can be set manually, and on Android 12+ an optional "follow system theme color" switch enables Material You dynamic color (the theme follows your wallpaper); the floating bubble has a press-and-bounce animation and long-press haptic feedback (can be disabled in settings).
12. **In-app updates**: the About page shows the current version and can check GitHub Releases for new versions. No confirmation dialog and no changelog — tap "立即更新" to download directly (with progress, cancellable); after the SHA-256 check passes, the system installer is launched. The main screen only shows a lightweight toast when a new version is found.

## Build

Open this directory in Android Studio (Hedgehog or newer) and run after Gradle Sync finishes.

- AGP 8.5.0 / Kotlin 1.9.24 / Gradle 8.7 / JDK 17
- compileSdk 34, minSdk 26, targetSdk 34
- Database: Room 2.6.1 (KSP)

## Release

```powershell
.\release.ps1 -Version 4.5 -Message "what changed"
```

The script bumps versionCode, verifies a local build (`-SkipBuild` to skip), commits, tags and pushes. Pushing a tag triggers GitHub Actions to build a signed release APK, producing `lscopy_v<tag>.apk` plus a SHA-256 checksum file uploaded to Releases.

## Usage

1. Open the app and tap "开启监听+悬浮球" (start listening + floating bubble); grant the **overlay permission** when prompted.
2. Tap "开启无障碍粘贴" and enable "共享剪贴-卢" in system accessibility settings — required for tap-to-paste.
3. (Optional) Authorize Shizuku for real-time clipboard monitoring.
4. With Shizuku authorized, copying anything in any app is recorded in real time; without Shizuku the app deliberately never touches the clipboard in the background (to avoid focus stealing) — copied content is captured when you open the floating panel or the home page. Tap the bubble → tap an entry → the content is pasted into the current input field.

## Technical notes & known limitations

- **Android 10+ background clipboard restriction**: background apps may not read the clipboard. Reading requires window focus (a temporary 1 px transparent, focusable overlay window grabs focus, reads, then is removed), and every focus switch makes the current app hitch briefly. So without Shizuku the app performs no background reads at all and only catches up when the floating panel or home page is opened — the overlay permission must stay granted.
- **Shizuku distraction-free reading**: with Shizuku authorized, reads are forwarded to a shell process, never grabbing focus and with no UI side effects (no IME flicker, no biometric interruptions); it is also the only channel that monitors the clipboard in real time. It falls back to focus-grabbing automatically after repeated failures. Shizuku must be reactivated after every reboot.
- **Text pasting**: content is written to the system clipboard first, then the accessibility service performs `ACTION_PASTE` on the focused editable node. Without accessibility it degrades to "copied — long-press to paste manually".
- **Media pasting**: files in the private directory are exposed as URIs via `FileProvider` on the system clipboard; whether the target app accepts the paste is up to that app.
- **Screenshots / screen recordings**: these are image/video files at the system level — copying them (or copying in a file manager) stores them as media entries.
- Boot auto-start: with the boot permission granted, listening resumes after reboot (`BootReceiver`).

## Project layout

```
app/src/main/java/com/clipditto/app/
├── App.kt                        # Application + notification channels
├── data/                         # Room entity / DAO / database / repository (media on disk)
├── service/
│   ├── ClipboardService.kt       # Core: clipboard listener + bubble + panel + paste
│   ├── PasteAccessibilityService.kt  # Accessibility pasting
│   ├── ShizukuClipboard.kt       # Shizuku bridge reading (distraction-free)
│   ├── ClipboardShellService.kt  # Shizuku user service (shell privileges)
│   └── BootReceiver.kt           # Boot auto-start
├── sync/                         # LAN sync: discovery / server / client / crypto / settings
│   └── relay/                    # Cloud relay sync: WSS connection / E2E crypto / manager
├── share/                        # File sharing: discovery / transfer / storage (independent)
├── backup/BackupManager.kt       # Zip backup / import
├── ui/
│   ├── MainActivity.kt           # History list, search, time-range deletion, backup, permission guide
│   ├── DevicesActivity.kt        # Device sync page (LAN + cloud device list, pairing, batch ops)
│   ├── LanSyncSettingsActivity.kt # Sync settings page (LAN switches/options + cloud relay entry)
│   ├── RelaySettingsActivity.kt  # Cloud relay settings (server/group/encryption/status)
│   ├── FileShareActivity.kt      # File sharing send/receive
│   ├── AboutActivity.kt          # About page and in-app update
│   └── HistoryAdapter.kt         # Shared list adapter for main UI and floating panel
└── util/                         # Fuzzy search / storage stats / token recognition / update checker / edge-to-edge
```
