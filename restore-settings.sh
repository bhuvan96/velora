#!/bin/bash
# Puts back the settings backup-settings.sh saved (velora-backup.json here, and wallpaper-backup.* if there is one).
# Velora must be installed and opened once first, so its folder exists. It applies the backup as it starts again,
# then deletes it from the TV.
#   ./restore-settings.sh [tv-ip:port]   (default: VELORA_TV or the .tv file, see tv-address.sh)
set -euo pipefail
cd "$(dirname "$0")"
[ -s velora-backup.json ] || { echo "No velora-backup.json here: run ./backup-settings.sh first."; exit 1; }
. ./tv-address.sh
DEV="${1:-$(tv_default)}"; need_tv
DIR=/sdcard/Android/data/com.bhuvan.velora/files
adb connect "$DEV" >/dev/null 2>&1 || true
adb -s "$DEV" shell -n "test -d $DIR" \
  || { echo "Velora' folder isn't on the TV yet: open Velora once (press Home), then run this again."; exit 1; }
for ext in jpg png webp; do
  if [ -f "wallpaper-backup.$ext" ]; then adb -s "$DEV" push -q "wallpaper-backup.$ext" "$DIR/wallpaper.$ext" >/dev/null; fi
done
adb -s "$DEV" push -q velora-backup.json "$DIR/velora-backup.json" >/dev/null
adb -s "$DEV" shell -n am start -n com.bhuvan.velora/.HomeActivity --ez velora_restore true >/dev/null 2>&1
for _ in 1 2 3 4 5 6 7 8 9 10; do
  sleep 1
  adb -s "$DEV" shell -n "test -f $DIR/velora-backup.json" || { echo "Restored. Velora has your settings back."; exit 0; }
done
echo "The backup is on the TV but Velora hasn't applied it yet: press Home on the remote."
