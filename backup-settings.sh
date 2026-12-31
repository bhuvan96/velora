#!/bin/bash
# Copies Velora' settings from the TV to velora-backup.json here: Velora settings, the dock and app order, hidden
# apps, remote keys, channels, football leagues, the keys and the weather area (and your wallpaper.jpg, if you have
# one, to wallpaper-backup.*). Run it before uninstalling Velora or moving to another TV; restore-settings.sh puts
# it back. The file holds your keys: it stays here, git ignores it.
#   ./backup-settings.sh [tv-ip:port]   (default: VELORA_TV or the .tv file, see tv-address.sh)
set -euo pipefail
cd "$(dirname "$0")"
. ./tv-address.sh
DEV="${1:-$(tv_default)}"; need_tv
DIR=/sdcard/Android/data/com.bhuvan.velora/files
adb connect "$DEV" >/dev/null 2>&1 || true
adb -s "$DEV" shell -n rm -f "$DIR/velora-backup.json"
adb -s "$DEV" shell -n am start -n com.bhuvan.velora/.HomeActivity --ez velora_backup true >/dev/null 2>&1
for _ in 1 2 3 4 5 6 7 8 9 10; do
  sleep 1
  adb -s "$DEV" shell -n "test -s $DIR/velora-backup.json" && break
done
adb -s "$DEV" pull -q "$DIR/velora-backup.json" velora-backup.json 2>/dev/null \
  || { echo "Velora didn't write a backup. Is it installed, and is it version 0.4.1 or later?"; exit 1; }
adb -s "$DEV" shell -n rm -f "$DIR/velora-backup.json"
chmod 600 velora-backup.json
for ext in jpg png webp; do
  if adb -s "$DEV" shell -n "test -f $DIR/wallpaper.$ext"; then adb -s "$DEV" pull -q "$DIR/wallpaper.$ext" "wallpaper-backup.$ext"; fi
done
echo "Saved velora-backup.json ($(wc -c < velora-backup.json | tr -d ' ') bytes). It holds your keys: keep it private."
