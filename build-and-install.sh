#!/bin/bash
# Builds Velora, installs it on the TV and makes it the home screen.
# Usage: ./build-and-install.sh [tv-ip:port]
set -euo pipefail
. "$(dirname "$0")/tv-address.sh"
DEV="${1:-$(tv_default)}"; need_tv
PKG=com.bhuvan.velora
HERE="$(cd "$(dirname "$0")" && pwd)"

if [ -z "${JAVA_HOME:-}" ]; then
  for d in /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
           /usr/lib/jvm/java-17-openjdk-amd64 \
           /usr/lib/jvm/java-21-openjdk-amd64; do
    [ -d "$d" ] && export JAVA_HOME="$d" && break
  done
fi
if [ -z "${ANDROID_HOME:-}" ]; then
  for d in /opt/homebrew/share/android-commandlinetools \
           /opt/android-sdk \
           "$HOME/Android/Sdk"; do
    [ -d "$d" ] && export ANDROID_HOME="$d" && break
  done
fi

adb connect "$DEV" >/dev/null || true
# Velora needs Android 8.0 (API 26) or newer; say so before building rather than failing at install.
SDK="$(adb -s "$DEV" shell -n getprop ro.build.version.sdk | tr -d '\r')"
if [ -n "$SDK" ] && [ "$SDK" -lt 26 ]; then
  echo "!! This TV runs Android API $SDK; Velora needs API 26 (Android 8.0) or newer." >&2
  exit 1
fi

echo "== Building"
(cd "$HERE" && ./gradlew -q assembleRelease)
APK="$HERE/app/build/outputs/apk/release/app-release.apk"

echo "== Installing on $DEV"
adb -s "$DEV" install -r "$APK"
# Pre-compile hot launcher paths with ART speed-profile (sideloaded APKs do not receive Play .dm profiles).
adb -s "$DEV" shell -n cmd package compile -m speed-profile $PKG >/dev/null 2>&1 || true

# Lets the Wi-Fi pill show the network name (Android hides SSIDs from apps without location).
adb -s "$DEV" shell -n pm grant $PKG android.permission.ACCESS_FINE_LOCATION || true
# Lets Recently watched read Android TV's Watch Next list (Netflix, Prime Video…).
adb -s "$DEV" shell -n pm grant $PKG android.permission.READ_TV_LISTINGS || true
# Start Velora' shell-UID DebloatDaemon on localhost:5556 (needed on Fire OS 8 for on-TV debloating/RAM clean).
adb -s "$DEV" shell -n "(echo PING | toybox nc -w 1 127.0.0.1 5556 2>/dev/null | grep -q PONG) || (CLASSPATH=\$(pm path $PKG | head -n1 | sed 's/^package://') setsid nohup app_process / com.bhuvan.velora.DebloatDaemon </dev/null >/dev/null 2>&1 &)" || true


# Trending picks: put back the TMDB key saved by set-tmdb-key.sh (e.g. after a fresh install).
if [ -f "$HERE/tmdb_key.txt" ]; then
  adb -s "$DEV" shell -n mkdir -p /sdcard/Android/data/$PKG/files
  adb -s "$DEV" push "$HERE/tmdb_key.txt" /sdcard/Android/data/$PKG/files/tmdb_key.txt >/dev/null
fi

echo "== Setting as home"
adb -s "$DEV" shell -n cmd package set-home-activity --user 0 $PKG/.HomeActivity || true
# Google TV's launcher and setup wizard stay on, though both claim HOME: Velora' accessibility service (Settings →
# Accessibility → Velora) sends the Home button and the Google TV home screen back to Velora. The Assistant opens
# its results there, and the Ambient mode screensaver needs the wizard for your Google Photos (without it, it shows
# Google's art). Earlier versions of this script turned the wizard off: put it back.
WIZARD=com.google.android.tungsten.setupwraith
if adb -s "$DEV" shell -n pm list packages -d $WIZARD | grep -q $WIZARD; then
  adb -s "$DEV" shell -n pm enable $WIZARD >/dev/null 2>&1 && echo "Turned Google's setup wizard back on (your screensaver's photos need it)"
fi
adb -s "$DEV" shell -n pm enable com.google.android.apps.tv.launcherx >/dev/null 2>&1 || true
if ! adb -s "$DEV" shell -n settings get secure enabled_accessibility_services | grep -q "$PKG"; then
  echo "!! Switch on Settings → Device Preferences → Accessibility → Velora, or Home will open Google TV."
fi
echo "Home apps on the TV:"
adb -s "$DEV" shell -n cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.HOME | grep / || true
echo "Default home now: $(adb -s "$DEV" shell -n cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME | tail -1)"
# After an install Android takes a few seconds to reconnect the accessibility service; until then Home would land on
# Google TV. Wait for it (up to 20 s) before pressing Home.
for _ in $(seq 1 20); do
  adb -s "$DEV" shell -n dumpsys accessibility 2>/dev/null | grep -q "Bound services:.*Velora" && break
  sleep 1
done
adb -s "$DEV" shell -n input keyevent KEYCODE_HOME
