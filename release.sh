#!/bin/bash
# Builds a signed release APK, verifies its signing certificate matches SelfUpdate.RELEASE_CERT,
# and publishes it as velora.apk to GitHub Releases on bhuvan96/velora.
# Usage: ./release.sh [--force]
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE"

FORCE=0
if [ "${1:-}" = "--force" ]; then
  FORCE=1
fi

RELEASES_REPO="${RELEASES_REPO:-bhuvan96/velora}"
ASSET_NAME="velora.apk"

if [ -z "${JAVA_HOME:-}" ]; then
  for d in /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
           /usr/lib/jvm/java-17-openjdk-amd64 \
           /usr/lib/jvm/java-21-openjdk-amd64; do
    [ -d "$d" ] && export JAVA_HOME="$d" && break
  done
fi
if [ -z "${ANDROID_HOME:-}" ]; then
  for d in /opt/homebrew/share/android-commandlinetools \
           /usr/local/lib/android/sdk \
           /opt/android-sdk \
           "$HOME/Android/Sdk"; do
    [ -d "$d" ] && export ANDROID_HOME="$d" && break
  done
fi

if [ ! -f "$HERE/release.properties" ]; then
  echo "!! Missing release.properties. Create/restore your Velora release keystore first." >&2
  exit 1
fi

if ! command -v gh >/dev/null 2>&1; then
  echo "!! GitHub CLI (gh) is required." >&2
  exit 1
fi

VERSION_NAME="$(awk -F"'" '/^[[:space:]]*versionName[[:space:]]+/{print $2; exit}' "$HERE/app/build.gradle")"
VERSION_CODE="$(awk '/^[[:space:]]*versionCode[[:space:]]+[0-9]+/{print $2; exit}' "$HERE/app/build.gradle")"
TAG="v${VERSION_NAME}"

if [ -z "$VERSION_NAME" ] || [ -z "$VERSION_CODE" ]; then
  echo "!! Could not parse versionName/versionCode from app/build.gradle" >&2
  exit 1
fi

EXPECTED_CERT="$(awk -F'"' '/static final String RELEASE_CERT/{print $2; exit}' "$HERE/app/src/main/java/com/bhuvan/velora/SelfUpdate.java")"
if [ -z "$EXPECTED_CERT" ]; then
  echo "!! Could not parse RELEASE_CERT from SelfUpdate.java" >&2
  exit 1
fi

echo "== Building & testing Velora ${TAG} (versionCode ${VERSION_CODE})"
./gradlew testDebugUnitTest assembleRelease

APK="$HERE/app/build/outputs/apk/release/app-release.apk"
if [ ! -f "$APK" ]; then
  echo "!! Release APK not found at $APK" >&2
  exit 1
fi

APKSIGNER="$(ls -1 "$ANDROID_HOME"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -n 1 || true)"
if [ -z "$APKSIGNER" ] || [ ! -x "$APKSIGNER" ]; then
  echo "!! apksigner not found under $ANDROID_HOME/build-tools" >&2
  exit 1
fi

echo "== Verifying APK signature with $(basename "$(dirname "$APKSIGNER")")/apksigner"
CERT_OUT="$("$APKSIGNER" verify --print-certs "$APK")"
ACTUAL_CERT="$(printf '%s\n' "$CERT_OUT" | sed -n 's/.*certificate SHA-256 digest:[[:space:]]*//p' | head -n 1 | tr -d '[:space:]' | tr '[:upper:]' '[:lower:]')"
if [ "$ACTUAL_CERT" != "$EXPECTED_CERT" ]; then
  echo "!! Signing certificate mismatch!" >&2
  echo "   Expected (SelfUpdate.RELEASE_CERT): $EXPECTED_CERT" >&2
  echo "   Actual (apksigner):                 $ACTUAL_CERT" >&2
  exit 1
fi
echo "   Certificate SHA-256 OK: $ACTUAL_CERT"

TMPDIR_REL="$(mktemp -d)"
trap 'rm -rf "$TMPDIR_REL"' EXIT
cp "$APK" "$TMPDIR_REL/$ASSET_NAME"

NOTES_ARGS=()
if [ -f "$HERE/app/src/main/assets/whats_new.md" ]; then
  NOTES_ARGS=(--notes-file "$HERE/app/src/main/assets/whats_new.md")
fi

if gh release view "$TAG" --repo "$RELEASES_REPO" >/dev/null 2>&1; then
  if [ "$FORCE" -ne 1 ]; then
    echo "!! Release $TAG already exists on $RELEASES_REPO. Re-run with --force to replace $ASSET_NAME." >&2
    exit 1
  fi
  echo "== Updating existing release $TAG on $RELEASES_REPO"
  gh release upload "$TAG" "$TMPDIR_REL/$ASSET_NAME" --repo "$RELEASES_REPO" --clobber
  if [ "${#NOTES_ARGS[@]}" -gt 0 ]; then
    gh release edit "$TAG" --repo "$RELEASES_REPO" "${NOTES_ARGS[@]}" --title "Velora ${TAG}"
  fi
else
  TARGET_ARGS=()
  if [ -n "${GITHUB_SHA:-}" ] && [ "${GITHUB_REF_TYPE:-}" != "tag" ]; then
    TARGET_ARGS=(--target "$GITHUB_SHA")
  fi
  echo "== Publishing release $TAG to $RELEASES_REPO"
  gh release create "$TAG" "$TMPDIR_REL/$ASSET_NAME" \
    --repo "$RELEASES_REPO" \
    --title "Velora ${TAG}" \
    "${TARGET_ARGS[@]}" \
    "${NOTES_ARGS[@]}"
fi

echo "== Published: https://github.com/${RELEASES_REPO}/releases/tag/${TAG}"
