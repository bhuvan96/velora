# Velora

**Velora** is a fast, ad-free, zero-dependency launcher for **Android TV**, **Google TV**, and **Fire TV** (Android 8.0 / API 26+), written in pure Java 17. The signed release APK is under **400 KB** (`~379 KB`), R8-minified with an ART baseline profile for smooth 60fps 10-foot navigation on low-RAM streaming sticks.

**[Download the latest release (`velora.apk`) →](https://github.com/bhuvan96/velora/releases/latest)**  ·  **Downloader code:** `1385897`

---

## Features

- **Home & Continue Watching** — Chronological Continue Watching across Android TV Watch Next, app preview channels, and passive playback session tracking (`WatchService`). Routes dual artwork intelligently between expanded 16:9 hero cards (`440×186 dp`) and 2:3 portrait posters (`134×186 dp`), with remaining playback time, finish-time clock, and 720p YouTube artwork resolution.
- **Trending, New Releases & Universal Watchlist** — Subscription-filtered Trending and *New in your country* picks using your own free TMDB key, or keyless Indian OTT discovery via StreamRadar India and the Telugu catalog. Includes a cross-app Watchlist that automatically clears finished movies at 93% playback.
- **Built-In Live TV EPG & Player** — Isolated zero-idle-RAM Live TV guide (`Control Center → Live TV` or pinnable tile) with a 3-day EPG, HLS playback up to 1080p, favourites, translucent overlay guide, and automatic English translation for non-Latin program guides (`EpgTranslator`).
- **Unified Search** — Search across Live TV channels and EPG, movies/shows (JustWatch + TMDB fallback), YouTube videos, Watchlist, and installed TV/phone apps using a custom 7×10 D-pad remote keyboard or Phone QR typing.
- **Live Sports, Floating ScoreCard & Smart Alerts** — ESPN Cricket (ICC Full Members plus IPL, WPL, BBL, WBBL), Football, NBA, and NFL rows, full in-app match scorecards, a pinnable non-focusable corner score overlay over other apps, and zero-idle-overhead Smart Moments alerts.
- **App-Wide Phone Web Remote & Keyboard** — On-demand Wi-Fi LAN remote and keyboard (`Control Center → Phone remote`) that controls Home, Live TV, Search, and Scorecards with inline screen state updates and zero idle background footprint.
- **Static Frosted Glass & Wallpapers** — Dark-mode adaptive scrim presets (`Vivid`, `Balanced`, `Cinema`), configurable `Dock glass` and `Menu glass` blur levels, Bing picture of the day, local/USB folder rotation, and one-tap Clean View.
- **Fire TV & Android TV System Tools** — Fast Home return (`SleepService`), reversible Safe Debloat and Deep RAM Cleaner (`DebloatDaemon` with allowlisted commands and no shell execution), live Memory & Boost sheet, validated QR/browser JSON Backup & Restore, and signed in-app self-updates (`Velora settings → Updates`).

---

## Install

**Requirements:** Android TV, Google TV, or Fire TV running **Android 8.0 or newer** (API 26+).

### Direct APK (Downloader app or USB)

1. On your TV, install **Downloader** (by AFTVnews) and enter code **`1385897`** (short URL: `aftv.news/1385897`, or full URL `https://github.com/bhuvan96/velora/releases/latest/download/velora.apk`). It always fetches the latest release APK (`velora.apk`).
   *(You can also copy `velora.apk` from the [latest release](https://github.com/bhuvan96/velora/releases/latest) onto a USB drive and open it with a file manager.)*
2. Allow **Install unknown apps** when prompted, then install.
3. Open **Velora** and continue to [First-time setup](#first-time-setup).

### Via ADB

Enable developer options and debugging on the TV, note its LAN IP address (for example `192.168.1.20`), and run:

```bash
adb connect 192.168.1.20:5555
adb -s 192.168.1.20:5555 install -r velora.apk
adb -s 192.168.1.20:5555 shell pm grant com.bhuvan.velora android.permission.WRITE_SECURE_SETTINGS
adb -s 192.168.1.20:5555 shell cmd package compile -m speed-profile com.bhuvan.velora
```

Accept **Allow debugging?** on the TV if prompted. `WRITE_SECURE_SETTINGS` is optional (allows self-repair of accessibility/notification listeners and animation speed tweaks).

### Build from source

See [docs/building.md](docs/building.md) for SDK setup, helper scripts, and customization options.

---

## First-time setup

Open **Control Center → Velora settings → Finish setup** to enable optional integrations:

| Step | Location | Purpose |
|---|---|---|
| **Home button** | Settings → Accessibility → **Velora** → On | Keeps the Home button on Velora, enables remote button remapping, Sleep timer, Floating ScoreCard, Smart Alerts, and Phone Remote global keys |
| **Notification access** | Settings → Special app access → Notification access → **Velora** → On | Tracks playback sessions passively for Continue Watching and Watchlist auto-complete |
| **Keys and location** | Control Center → Velora settings → **Keys and location** | Scan the QR code with your phone to set your weather location and optional free TMDB API key |

> **Fire OS 8 note:** Safe Debloat and Deep RAM Cleaner use the optional shell-UID helper daemon (`DebloatDaemon`) on loopback port `5556`. Because Fire OS 8 blocks same-device ADB loopback connections, run `./wake-daemon.sh <tv-ip:port>` from a computer over ADB after a TV reboot when you want to use those tools.

---

## Architecture & Build

- **Zero runtime dependencies** — Android framework + Java 17 only (`junit:junit:4.13.2` for JVM unit tests only).
- **Compact & fast** — R8 minification + resource shrinking + wildcard ART baseline profile (`app/src/main/baseline-prof.txt`) keep the signed release APK under `400 KB`.
- **Shared HTTP caching & security** — Conditional `ETag`/`If-Modified-Since` 304 disk caching (`Http.java`), per-device generated ADB keys (`AdbClient.java`), private internal API key storage (`Keys.java`), strict backup allowlist validation (`Backup.java`), and allowlisted non-shell execution in `DebloatDaemon.java`.
- **CI & signed releases** — GitHub Actions runs `./gradlew testDebugUnitTest assembleRelease` on every push/PR ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) and builds, verifies `apksigner` SHA-256 against `SelfUpdate.RELEASE_CERT`, and publishes `velora.apk` on `v*` tags ([`.github/workflows/release.yml`](.github/workflows/release.yml)).

```bash
./gradlew testDebugUnitTest assembleRelease
```

---

## Questions and fixes

- **No Trending / New picks:** In India, StreamRadar picks work out of the box without a key. Outside India (or to switch to TMDB), add a free TMDB key via **Velora settings → Keys and location**.
- **No weather line:** Set a city name or `lat,lon` in **Velora settings → Keys and location** (or run `./set-location.sh`).
- **Greyed-out Accessibility or Notification switch:** On TVs that hide or restrict the settings screen, grant permissions over ADB or see [docs/building.md](docs/building.md).
- **"App not installed" / update won't install:** Android refuses in-place upgrades when an installed APK is signed with a different key (for example, switching from a local debug build to an official GitHub Release APK). Back up settings via **System & Tools → Backup & restore**, uninstall the old build once, and install `velora.apk` from the latest release. Future updates install directly from **Velora settings → Updates**.
- **Debloat daemon stopped after Fire OS 8 reboot:** Disabled (`pm disable-user`) and restricted (`appops`) packages stay applied across reboots; run `./wake-daemon.sh <tv-ip:port>` whenever you want to re-run **Safe debloat**, **Deep RAM cleaner**, or **Live bloat status**.

---

## Documentation & License

- [User guide](docs/guide.md)
- [Building & scripts](docs/building.md)
- [Changelog](CHANGELOG.md)
- [Third-party notices](THIRD_PARTY_NOTICES.md)
- [MIT License](LICENSE)
