# Velora — Implemented Features & Architecture Reference (`WHATS_BEEN_DONE.md`)

> **MANDATORY DIRECTIVE FOR ALL AI AGENTS & CONTRIBUTORS:**
> 1. **Read This Document First**: Before searching through the codebase for existing features, read this document to understand the active feature set, architectural decisions, and known platform quirks.
> 2. **Log Immediately After Implementation**: As soon as you implement, modify, or fix any feature or behavior, you **MUST immediately log it** in the [Chronological Implementation Log](#chronological-implementation-log) section of this document with:
>    - Feature title & purpose
>    - Modified/added files (with full paths)
>    - Key methods and architecture
>    - Associated commit hash
>    - Verification steps performed (device tests, ADB screencaps)

---

## Table of Contents
1. [Project Overview & Hardware Context](#project-overview--hardware-context)
2. [Architectural Map & Key Services](#architectural-map--key-services)
3. [Implemented Features Catalog](#implemented-features-catalog)
   - [1. Dual-Artwork Orientation Routing (Continue & Channels)](#1-dual-artwork-orientation-routing-continue--channels)
   - [2. Safe Debloat Engine & Fire OS 8 ADB Loopback Daemon](#2-safe-debloat-engine--fire-os-8-adb-loopback-daemon)
   - [3. Floating Live ScoreCard Overlay](#3-floating-live-scorecard-overlay)
   - [4. Curated Cricket Ranking & Domestic League Filtering](#4-curated-cricket-ranking--domestic-league-filtering)
   - [5. StreamRadar India & Custom Telugu OTT Catalog](#5-streamradar-india--custom-telugu-ott-catalog)
   - [6. Netflix Continue Watching & Live Preview Channel Observer](#6-netflix-continue-watching--live-preview-channel-observer)
   - [7. Viewport Edge Fading & TV Focus Polish](#7-viewport-edge-fading--tv-focus-polish)
   - [8. High-Resolution YouTube Artwork Resolution](#8-high-resolution-youtube-artwork-resolution)
   - [9. Background Media Session Tracker (WatchService & RecentStore)](#9-background-media-session-tracker-watchservice--recentstore)
   - [10. TV Developer Tooling & Automation Scripts](#10-tv-developer-tooling--automation-scripts)
   - [11. Universal Watchlist (Zero-ADB, Cross-App Save & Backup)](#11-universal-watchlist-zero-adb-cross-app-save--backup)
   - [12. On-Demand Phone Web Remote & Keyboard (Zero-ADB, 0 Idle Overhead)](#12-on-demand-phone-web-remote--keyboard-zero-adb-0-idle-overhead)
   - [13. Smart Moments Sports Alerts (Zero-Idle-RAM & Adaptive Corner Pills)](#13-smart-moments-sports-alerts-zero-idle-ram--adaptive-corner-pills)
4. [Platform Compatibility Notes (Fire OS vs Android TV)](#platform-compatibility-notes-fire-os-vs-android-tv)
5. [Chronological Implementation Log](#chronological-implementation-log)

---

## Project Overview & Hardware Context

- **App Name**: Velora
- **Package**: `com.bhuvan.velora`
- **Application ID / Target**: Android TV / Google TV / Fire OS (Fire TV Stick 4K, Max, Cube)
- **Design Paradigm**: Leanback TV launcher (10-foot UI, D-pad navigation, 16:9 hero card focus `440x186 dp`, 2:3 vertical poster cards `134x186 dp`).
- **Core Philosophy**: Zero ads, zero sponsored junk, ultra-lightweight, blazing-fast cold start, high-density useful data (weather, live sports, curated OTT recommendations, continue watching).

---

## Architectural Map & Key Services

```
                                    +-----------------------+
                                    |     HomeActivity      |
                                    |   (Main TV Launcher)  |
                                    +-----------+-----------+
                                                |
                 +------------------------------+-------------------------------+
                 |                              |                               |
                 v                              v                               v
     +-----------------------+      +-----------------------+       +-----------------------+
     |     SleepService      |      |     WatchService      |       |     DebloatDaemon     |
     | (AccessibilityService)|      |(NotificationListener) |       |   (Shell UID 2000)    |
     +-----------+-----------+      +-----------+-----------+       +-----------+-----------+
                 |                              |                               |
                 v                              v                               v
         ScoreCard Overlay             RecentStore & YouTubeArt              AdbClient
   (Pins live score over TV apps)    (Tracks video playback sessions)   (Disables OEM bloatware)
```

1. **[`HomeActivity.java`](app/src/main/java/com/bhuvan/velora/HomeActivity.java)** (orchestrated with 4 package-private controllers and shared [`TvUi.java`](app/src/main/java/com/bhuvan/velora/TvUi.java) utilities):
   - Core launcher UI, top bar, tabbed picks hero/poster rail, dock & grid, spring focus/scroll loop, lifecycle, and menu engine; delegates to [`WallpaperController.java`](app/src/main/java/com/bhuvan/velora/WallpaperController.java) (Bing/local/folder wallpapers & custom tile art), [`ChannelsController.java`](app/src/main/java/com/bhuvan/velora/ChannelsController.java) (dynamic channel rows & score cards), [`SettingsMenus.java`](app/src/main/java/com/bhuvan/velora/SettingsMenus.java) (Control Center, Velora settings, dock/channel editors, context menus), and [`SystemMenus.java`](app/src/main/java/com/bhuvan/velora/SystemMenus.java) (Debloat TV, Bluetooth, keys/location QR setup, remote keys, Finish setup, updates, About).
2. **[`SleepService.java`](app/src/main/java/com/bhuvan/velora/SleepService.java)**:
   - System Accessibility Service. Intercepts Home key events to ensure Velora remains primary launcher, handles power-on launch overrides, and hosts the floating `ScoreCard` window overlay.
3. **[`WatchService.java`](app/src/main/java/com/bhuvan/velora/WatchService.java)**:
   - Notification Listener Service. Monitors active media sessions across third-party video apps without polling, recording watched video titles and timestamps.
4. **[`DebloatDaemon.java`](app/src/main/java/com/bhuvan/velora/DebloatDaemon.java)**:
   - Standalone daemon running as UID 2000 (shell) listening on localhost port 5556, executing commands that bypass Fire OS 8 loopback connection blocks.

---

## Implemented Features Catalog

### 1. Dual-Artwork Orientation Routing (Continue & Channels)
- **Primary Files**:
  - [`app/src/main/java/com/bhuvan/velora/WatchNext.java`](app/src/main/java/com/bhuvan/velora/WatchNext.java)
  - [`app/src/main/java/com/bhuvan/velora/Channels.java`](app/src/main/java/com/bhuvan/velora/Channels.java)
  - [`app/src/main/java/com/bhuvan/velora/HomeActivity.java`](app/src/main/java/com/bhuvan/velora/HomeActivity.java)
- **Description**:
  Velora displays items in a Leanback row as small portrait cards (`134x186 dp`) when unfocused, but dynamically expands the focused item into an expanded 16:9 hero card (`440x186 dp`).
- **Implementation**:
  - `Channels.readItems()` extracts both `COLUMN_POSTER_ART_URI` (col 2) and `COLUMN_THUMBNAIL_URI` (col 3) from Android TV provider content URIs.
  - Passes both URIs to `WatchNext.resolveArtwork()`.
  - Analyzes image dimensions via `landscape()` bitmap bounds decoding:
    - **Dual Orientations**: Landscape backdrop -> `p.image` (for 440dp hero card); Portrait poster -> `p.poster` (for 134dp small row cards).
    - **Both Landscape**: Sets `p.image = thumb`, leaves `p.poster = null` (open for TMDB poster backfilling).
    - **Both Portrait or Single Portrait** (e.g., Nuvio/Hotstar): Sets `p.poster = postFile` and generates a dedicated 16:9 (640x360) blurred backdrop (`blurred()`) for `p.image`, preventing ugly letterboxing or harsh center-crops on hero focus.
    - **Single Landscape** (e.g., YouTube): Sets `p.image = thumb`, leaves `p.poster = null`.
  - In `HomeActivity.enrichPosters()`, missing artwork is backfilled from TMDB/StreamRadar catalog by checking `hasRealPoster` and `hasRealBackdrop` independently without treating `_blur` files as real backdrops.

---

### 2. Safe Debloat Engine & Fire OS 8 ADB Loopback Daemon
- **Primary Files**:
  - [`app/src/main/java/com/bhuvan/velora/Debloat.java`](app/src/main/java/com/bhuvan/velora/Debloat.java)
  - [`app/src/main/java/com/bhuvan/velora/DebloatDaemon.java`](app/src/main/java/com/bhuvan/velora/DebloatDaemon.java)
  - [`app/src/main/java/com/bhuvan/velora/AdbClient.java`](app/src/main/java/com/bhuvan/velora/AdbClient.java)
- **Description**:
  Built-in debloater specifically tailored for Fire TV (OS 7 and OS 8) and Android TV devices to disable telemetry, aggressive ad services, background sponsor downloaders, and preloaded carrier/OEM bloat without bricking core functionality.
- **Implementation**:
  - **Curated Safe List (`SAFE_PACKAGES`)**: Amazon metrics/telemetry, ACR/ad targeting, promo/early-access notices, and dummy stubs (including `com.amazon.tv.acr`, `com.amazon.hybridadidservice`, `com.amazon.privacypassservice`, `com.amazon.kso.blackbird`, `com.amazon.media.recommendations`, `com.amazon.neo.minerva`, `com.amazon.tv.earlyaccess`, `com.amazon.uxnotification`, `com.amazon.device.metrics`, `com.amazon.dummy.settings`), plus background restriction targets (`BACKGROUND_RESTRICTED`) and heavy RAM daemons (`DEEP_RAM_PACKAGES`, plus conditional `STOCK_LAUNCHER_PKG` when `SleepService.isRunning()`).
  - **Pure Java ADB Client & Health Probes (`AdbClient.java`)**: Implements standard ADB protocol with RSA key-pair handshake and stage tracking (`connect`, `CNXN`, `AUTH_SIG`, `AUTH_PUBKEY`, `OPEN`, `READ`), plus `canPingDaemon()` (`PING`->`PONG` on port `5556`), `canHandshakeAdb(host)` (verifies `A_CNXN` rather than bare TCP connect), LAN IP fallback (`getLocalIpv4()`), and concise UI diagnostics (`diagnoseUnavailable(Context)`).
  - **Fire OS 8 Bypass (`DebloatDaemon.java`), Reboot Recovery (`AdbClient`, `ServiceRepair`, `SleepService`) & Helper Scripts (`build-and-install.sh`, `wake-daemon.sh`)**: On platforms permitting local ADB TCP `5555` (Android TV / older Fire OS), `AdbClient.ensureDaemon(Context)` revives `DebloatDaemon` on `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `SleepService.onServiceConnected()`, `HomeActivity.onStart()` / network change, and `Debloat` actions, and `Debloat.reapplyAfterBootIfNeeded()` re-runs force-stops once per reboot. On Fire OS 8, `adbd` resets same-device TCP connections to `5555` at `CNXN` (`Broken pipe` / `Connection reset` on both `127.0.0.1` and LAN IP), so `AdbClient.isLocalAdbBlocked()` surfaces accurate status in `openDebloatMenu()` (`Background daemon` row) while `./wake-daemon.sh` or `./build-and-install.sh` starts `DebloatDaemon` over remote ADB. Disabled (`pm disable-user`) and restricted (`appops`) packages already persist natively across reboots.
  - **Throttle Fallback, Cache Trim & Deep RAM Cleaner**: Replaces unsupported Android 11 `pm clear --cache-only` with `pm trim-caches 4G`, force-stops processes (`am force-stop`), applies `appops set <pkg> RUN_ANY_IN_BACKGROUND ignore` + `am set-standby-bucket <pkg> rare`, automatically throttles Fire OS-protected `SAFE_PACKAGES` that refuse `pm disable-user`, and provides `runDeepRamClean(Context)` + `scanLiveStatus(Context)` (parsing `dumpsys meminfo` live process PSS).
  - **Reversibility & UI Exposure**: `Velora settings -> System & Tools -> Debloat TV` opens `openDebloatMenu()` (`Safe debloat`, `Deep RAM cleaner`, `Live bloat status`, and conditional `Restore all` restoring both `KEY_DISABLED_PACKAGES` and `KEY_THROTTLED_PACKAGES`).

---

### 3. Floating Live ScoreCard Overlay
- **Primary Files**:
  - [`app/src/main/java/com/bhuvan/velora/ScoreCard.java`](app/src/main/java/com/bhuvan/velora/ScoreCard.java)
  - [`app/src/main/java/com/bhuvan/velora/SleepService.java`](app/src/main/java/com/bhuvan/velora/SleepService.java)
- **Description**:
  Allows pinning any ongoing live cricket or football match as a compact, floating score badge in any screen corner while watching video in other apps (e.g. Netflix, Prime Video, YouTube, TV inputs).
- **Implementation**:
  - Drawn directly through the `SleepService` Accessibility Service WindowManager (`TYPE_ACCESSIBILITY_OVERLAY`).
  - Window flags: `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN`, meaning it never intercepts D-pad key events, mouse clicks, or remote controls.
  - **Corner Selection**: Supports 4 corners ("Top right", "Top left", "Bottom right", "Bottom left").
  - **Smart Visibility**:
    - Automatically hides itself when Velora Home is visible (`homeShowing = true`) since the main home screen already shows the match ticker.
    - Automatically hides during screensaver playback.
    - Reappears automatically when switching to third-party apps.
  - **Tick Rate**: Refreshes scores every 30 seconds while screen is interactive (`PowerManager.isInteractive()`).
  - **Controls**: Hold OK on any match card -> "Pin over TV" / "Corner", or Control Center -> "Unpin score".

---

### 4. Curated Cricket Ranking & Domestic League Filtering
- **Primary Files**:
  - [`app/src/main/java/com/bhuvan/velora/Cricket.java`](app/src/main/java/com/bhuvan/velora/Cricket.java)
- **Description**:
  Parses ESPN's public cricket score panel (`site.web.api.espn.com`) with an elite, intelligent filtering and ranking engine so the TV home screen is not cluttered with obscure domestic or youth matches.
- **Implementation**:
  - **Strict ICC Full Members Ranking**: Matches are ranked strictly among the 12 ICC Full Members:
    `India > Australia > England > New Zealand > South Africa > West Indies > Afghanistan > Pakistan > Sri Lanka > Bangladesh > Ireland > Zimbabwe`.
  - **Excluded Categories**: Automatically filters out Associate nations, development squads, 'A' sides, Lions, Under-19 (`u-19`), and academy matches.
  - **Curated Franchise Leagues**:
    - Tier 0: IPL (Indian Premier League), WPL (Women's Premier League)
    - Tier 1: BBL (Big Bash League), WBBL (Women's Big Bash League)
    - Excludes lower-tier domestic competitions (Ranji Trophy, Sheffield Shield, etc.).
  - **Priority Rules**:
    - Men's international and approved franchise matches appear first.
    - Women's matches (`isWomenMatch()`) are deprioritized below men's matches.
    - India matches always receive top priority in the ticker.

---

### 5. StreamRadar India & Custom Telugu OTT Catalog
- **Primary Files**:
  - [`app/src/main/java/com/bhuvan/velora/StreamRadar.java`](app/src/main/java/com/bhuvan/velora/StreamRadar.java)
  - [`app/src/main/java/com/bhuvan/velora/Trending.java`](app/src/main/java/com/bhuvan/velora/Trending.java)
- **Description**:
  Enables instant OTT content discovery in India without requiring a TMDB API key, and provides custom regional Telugu content integration.
- **Implementation**:
  - **StreamRadar Integration**: Queries `https://streamradar.bricksgenius.com` to fetch Top 10 movies and series across Indian streaming platforms (JioHotstar, Netflix, Prime Video, ZEE5, SonyLIV, Apple TV).
  - **Custom Telugu Catalog**: Integrates `https://telugu-catalog-bhuvan-d4c6.vercel.app` via `teluguLatest()` to surface latest Indian and Telugu releases.
  - **Deep Linking**: Directly opens content in installed streaming apps or targets Nuvio (`com.nuvio.tv.MainActivity` with `contentId`, `contentType`, `name`, `backdrop`).
  - **User Preference**: Velora Settings -> "Picks from" lets Indian users switch between TMDB and StreamRadar at will.

---

### 6. Netflix Continue Watching & Live Preview Channel Observer
- **Primary Files**:
  - [`app/src/main/java/com/bhuvan/velora/Channels.java`](app/src/main/java/com/bhuvan/velora/Channels.java)
  - [`app/src/main/java/com/bhuvan/velora/HomeActivity.java`](app/src/main/java/com/bhuvan/velora/HomeActivity.java)
- **Description**:
  Integrates Continue Watching rows from third-party streaming apps (such as Netflix and Stremio) and monitors changes in real-time.
- **Implementation**:
  - Scans `TvContract.PreviewPrograms` for Netflix continue watching rows, calculating playback progress (`position / duration`).
  - Employs a `ContentObserver` on `TvContract.PreviewPrograms.CONTENT_URI` to trigger instant row refreshes when streaming apps update their continue cards in the background.

---

### 7. Viewport Edge Fading & TV Focus Polish
- **Primary Files**:
  - [`app/src/main/java/com/bhuvan/velora/HomeActivity.java`](app/src/main/java/com/bhuvan/velora/HomeActivity.java)
  - [`app/src/main/java/com/bhuvan/velora/HighlightView.java`](app/src/main/java/com/bhuvan/velora/HighlightView.java)
  - [`app/src/main/res/layout/activity_home.xml`](app/src/main/res/layout/activity_home.xml)
- **Description**:
  Maintains clean TV UI aesthetics when scrolling deeply down into app channel rows.
- **Implementation**:
  - `fadeCutOff()` monitors screen boundaries via layout change listeners.
  - Alpha-fades the dock band, header elements, and out-of-viewport cards when navigating down into channel rows.
  - Preserves leanback navigation responsiveness with zero lag on low-RAM streaming sticks.

---

### 8. High-Resolution YouTube Artwork Resolution
- **Primary Files**:
  - [`app/src/main/java/com/bhuvan/velora/YouTubeArt.java`](app/src/main/java/com/bhuvan/velora/YouTubeArt.java)
- **Description**:
  Standard YouTube TV media sessions only expose low-res 640x360 artwork. This engine resolves sharp 1280x720 artwork for YouTube hero cards.
- **Implementation**:
  - Extracts YouTube video IDs from session metadata URIs.
  - If no ID is exposed, queries YouTube's public oEmbed service with video title and channel name.
  - Downloads and caches crisp 720p thumbnails without requiring YouTube Data API credentials.

---

### 9. Background Media Session Tracker (WatchService & RecentStore)
- **Primary Files**:
  - [`app/src/main/java/com/bhuvan/velora/WatchService.java`](app/src/main/java/com/bhuvan/velora/WatchService.java)
  - [`app/src/main/java/com/bhuvan/velora/RecentStore.java`](app/src/main/java/com/bhuvan/velora/RecentStore.java)
- **Description**:
  Tracks video playback sessions to populate the "Recently watched" row across apps.
- **Implementation**:
  - Non-polling, callback-driven `MediaController.Callback` inside `NotificationListenerService`.
  - Filters out audio apps (`com.spotify.tv.android`, YouTube Music, Katniss) and short previews (<2 min).
  - Checkpoints playback progress every 15 seconds, committing to `files/recent/` with thread-safe file locking.

---

### 10. TV Developer Tooling & Automation Scripts
- **Primary Files**:
  - [`build-and-install.sh`](build-and-install.sh): Automates building APK with Java 17 and pushing to connected TV via ADB.
  - [`switch-home.sh`](switch-home.sh): Sets Velora as default launcher across Android TV and Fire TV.
  - [`tv-address.sh`](tv-address.sh): Configures target TV IP address.
  - [`backup-settings.sh`](backup-settings.sh) & [`restore-settings.sh`](restore-settings.sh): Backs up and restores launcher shared preferences (`Velora settings -> System & Tools -> Backup & restore` also exposes the same v1 JSON format via QR/browser).
  - [`wake-daemon.sh`](wake-daemon.sh): Starts `DebloatDaemon` on `127.0.0.1:5556` over ADB (e.g., after a Fire OS 8 reboot) without rebuilding.
  - [`set-location.sh`](set-location.sh) & [`set-region.sh`](set-region.sh): Configures weather coordinates and country defaults.

---

## Platform Compatibility Notes (Fire OS vs Android TV)

1. **Fire OS 8 ADB Loopback Block**:
   - Amazon restricts loopback connections to `127.0.0.1:5555` on Fire OS 8.
   - Solved via `DebloatDaemon` listening on `127.0.0.1:5556`.
2. **Android 11+ Scoped Storage**:
   - Direct shell inspection of `/sdcard/Android/data/com.bhuvan.velora/files/` is blocked.
   - Use Velora logcat (`GlassWatchNext`, `GlassChannels`, `GlassHome`, `GlassDebloat`) or UI screencaps to verify file operations.
3. **Accessibility Window Overlay (`SleepService`)**:
   - `TYPE_ACCESSIBILITY_OVERLAY` does not require `SYSTEM_ALERT_WINDOW` permission, functioning seamlessly out-of-the-box once Accessibility is granted.

---

## Chronological Implementation Log

| Date | Version / Area | Component | Summary |
|---|---|---|---|
| 2026-11 | Core Launcher & TV Integration | `HomeActivity`, `SleepService`, `WatchService`, `RecentStore`, `Channels`, `WatchNext`, `Debloat`, `DebloatDaemon`, `AdbClient`, `ScoreCard`, `Cricket`, `Football`, `StreamRadar`, `YouTubeArt` | Established Velora's zero-dependency Leanback launcher architecture: dual-artwork orientation routing (`440x186 dp` hero / `134x186 dp` portrait posters), Fire OS 8 shell-UID `DebloatDaemon` on loopback port `5556`, floating `TYPE_ACCESSIBILITY_OVERLAY` `ScoreCard`, curated ESPN Cricket/Football rankings, keyless StreamRadar India & Telugu OTT catalog, passive `WatchService`/`RecentStore` playback tracking, and 720p YouTube artwork resolution. |
| 2026-11 | Performance & Modularization | `HomeActivity`, `WallpaperController`, `ChannelsController`, `SettingsMenus`, `SystemMenus`, `FrostedGlass`, `Legibility`, `Backdrop`, `AppEntry`, `Work` | Achieved sub-500ms Home return on low-RAM TVs with `RGB_565` banners/wallpapers, static `192x108` `FrostedGlass` blur with luminance-adaptive veils and live `Dock glass`/`Menu glass` presets, dark-only scrim presets (`Vivid`/`Balanced`/`Cinema`), concentric dock geometry, 24-bin HSV accent extraction, `Clean view`, `Memory & boost` sheet, auto-reaping `Work` pools, and modularized controllers. |
| 2026-11 | Live TV, Search, Scorecards & Companion | `LiveTvActivity`, `EpgTranslator`, `SearchActivity`, `SearchEngine`, `SearchMatch`, `ScorecardActivity`, `WatchlistStore`, `PhonePage`, `PhoneRemote`, `SportsAlerts`, `Backup` | Added isolated Live TV 3-day EPG & HLS player with hybrid auto-English translation, unified phonetic/fuzzy Search with D-pad & Phone QR keyboard, full in-app match scorecards, cross-app Universal Watchlist (auto-completing movies at 93%), on-demand Wi-Fi Phone Web Remote & Keyboard, zero-idle-RAM Smart Moments Sports Alerts, and QR/browser v1 JSON Backup & Restore. |
| 2026-12 | Hardening, HTTP Caching & Test Suite | `TvUi`, `DebloatDaemon`, `Debloat`, `AdbClient`, `Backup`, `Keys`, `Http`, `ImageStore`, `SelfUpdate`, `PhonePage`, `PhoneRemote`, `LiveTvActivity`, `SearchEngine`, `WatchNext`, `baseline-prof.txt`, `.github/workflows/ci.yml`, `app/src/test/*` | Completed 15-point hardening pass: removed shell execution from `DebloatDaemon` in favor of allowlisted commands + package checks, replaced static ADB seed key with per-device RSA-2048 keys, moved API keys to internal `files/`, added strict `Backup` allowlist/type validation, gated CLI backup/restore intents, extracted shared `TvUi` utilities, unified conditional HTTP 304 caching & atomic writes, expanded `PhoneRemote` app-wide, added wildcard ART baseline profile + `speed-profile` compilation, removed dead UI/code, and added CI + 39 JVM unit tests. |
| 2026-12-30 | `v1.2.7` (`versionCode 22`) | `app/build.gradle`, `SelfUpdate.java`, `release.sh`, `.github/workflows/release.yml`, `README.md`, `CHANGELOG.md`, `whats_new.md`, `.github/ISSUE_TEMPLATE/bug_report.yml`, `WHATS_BEEN_DONE.md` | Released `v1.2.7` (`versionCode 22`, `<400 KB` signed APK) with automated zero-intervention GitHub Actions signing & publishing directly on `bhuvan96/velora` (public cert SHA-256 `99b61b4ca3fa32b4b173ff2d3b0b4e7ad930b7b8bb48c76e3e2943c8e58e029d`), added public `README.md`, updated bug report template, and performed a full working-tree and git-history privacy scrub. |
