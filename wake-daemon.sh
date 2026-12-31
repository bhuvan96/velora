#!/bin/bash
# Starts Velora' shell-UID DebloatDaemon on localhost:5556 (e.g. after a Fire OS 8 reboot).
# Usage: ./wake-daemon.sh [tv-ip:port]
set -euo pipefail
. "$(dirname "$0")/tv-address.sh"
DEV="${1:-$(tv_default)}"; need_tv
PKG=com.bhuvan.velora

adb connect "$DEV" >/dev/null || true
adb -s "$DEV" shell -n "(echo PING | toybox nc -w 1 127.0.0.1 5556 2>/dev/null | grep -q PONG) || (CLASSPATH=\$(pm path $PKG | head -n1 | sed 's/^package://') setsid nohup app_process / com.bhuvan.velora.DebloatDaemon </dev/null >/dev/null 2>&1 &)"
RESP=""
for _ in 1 2 3 4 5; do
  RESP="$(adb -s "$DEV" shell -n "(echo PING; sleep 0.2) | toybox nc -w 1 127.0.0.1 5556 2>/dev/null || true" | tr -d '\r\n')"
  [ "$RESP" = "PONG" ] && break
  sleep 0.3
done
echo "DebloatDaemon ($DEV): ${RESP:-not responding}"
