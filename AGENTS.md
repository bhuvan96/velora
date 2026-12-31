# Agent Guidelines for Velora

## Core Constraints

- **Package**: `com.bhuvan.velora`
- **Language & Dependencies**: Pure Java 17 with **zero runtime dependencies** (`junit:junit:4.13.2` for JVM unit tests only).
- **APK Budget**: Signed release APK must remain under **400 KB** (`<409,600` bytes).
- **SDK Targets**: Android 8.0+ (`minSdk 26`, `compileSdk 35`, `targetSdk 35`).
- **Hardware Target**: Fire TV Stick 4K (Fire OS 7 / 8) and Android TV / Google TV devices.

## 10-Foot Leanback & Fire OS Rules

- **Card Geometry**:
  - Hero card: `440×186 dp` (16:9 landscape backdrop `p.image`).
  - Small cards: `134×186 dp` (2:3 portrait poster `p.poster`).
- **Fire OS 8 Loopback Daemon**:
  - Fire OS 8 blocks same-device loopback ADB connections on port `5555`.
  - `DebloatDaemon` listens on `127.0.0.1:5556` (UID 2000) and **must** execute only allowlisted commands and package targets via `ProcessBuilder` (never `sh -c`).
- **Zero Idle Overhead**:
  - Keep optional overlays and secondary activities (`ScoreCard`, `SportsAlerts`, `PhoneRemote`, `LiveTvActivity`, `SearchActivity`, `ScorecardActivity`) at zero idle CPU/RAM when inactive.

## Architectural Map

- **Core UI & Controllers**: `HomeActivity` coordinates 4 package-private controllers (`WallpaperController`, `ChannelsController`, `SettingsMenus`, `SystemMenus`) plus shared utilities (`TvUi`, `Http`, `ImageStore`, `Work`, `FrostedGlass`, `Backdrop`, `Legibility`, `PicksRow`, `HighlightView`, `Spring`, `Tiles`).
- **Services & Daemon**:
  - `SleepService` (`AccessibilityService`): Home intercept, power-on overrides, and `TYPE_ACCESSIBILITY_OVERLAY` host for `ScoreCard` and `SportsAlerts`.
  - `WatchService` (`NotificationListenerService`): passive media session tracking into `RecentStore`.
  - `DebloatDaemon` (shell-UID `:5556`): allowlisted package/RAM helper called by `AdbClient` and `Debloat`.
- **Secondary Activities**: `LiveTvActivity` (+ `EpgTranslator`), `SearchActivity` (+ `SearchEngine`, `SearchMatch`), and `ScorecardActivity`.
- **Content, Companion & System**: `Trending`, `StreamRadar`, `Cricket`, `Football`, `Weather`, `Bing`, `Channels`, `WatchNext`, `YouTubeArt`, `WatchlistStore`, `PhonePage`, `PhoneRemote`, `Backup`, `Keys`, and `SelfUpdate`.

## Documentation, Privacy & Verification

- **Releases & Changelog**: Update `CHANGELOG.md` and `app/src/main/assets/whats_new.md` when preparing a release; `.github/workflows/release.yml` builds, verifies `apksigner` SHA-256 against `SelfUpdate.RELEASE_CERT`, and publishes `velora.apk` on `v*` tag pushes.
- **Public Repo Hygiene**: Never commit personal or device details (device names, hardware MACs, home LAN IPs, debug screenshots, `.jks`, `release.properties`, or API keys/secrets).
- **Verification**: Always run `./gradlew testDebugUnitTest assembleRelease` and verify all unit tests pass and the release APK stays under `400 KB`.
