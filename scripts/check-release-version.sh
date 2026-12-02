#!/usr/bin/env bash
# Checks that version.properties is safe to publish: the versionCode must
# increase over the previous release, and (with --apk) the built APK must carry
# the same version as version.properties. Mirrors the checks in
# .github/workflows/release.yml so a local release cannot drift from CI.
#
# Usage:
#   scripts/check-release-version.sh
#   scripts/check-release-version.sh --apk build/opencode-mobile-release.apk
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_DIR"

APK=""
while [ $# -gt 0 ]; do
  case "$1" in
    --apk)
      [ $# -ge 2 ] || { echo "--apk needs a path" >&2; exit 2; }
      APK="$2"; shift ;;
    -h|--help)
      sed -n '2,9p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

NAME="$(sed -n 's/^versionName=//p' version.properties | head -1 | tr -d '[:space:]')"
CODE="$(sed -n 's/^versionCode=//p' version.properties | head -1 | tr -d '[:space:]')"
[ -n "$NAME" ] && [ -n "$CODE" ] || {
  echo "version.properties must define versionName and versionCode" >&2
  exit 1
}
case "$CODE" in
  ''|*[!0-9]*) echo "versionCode must be numeric (got '$CODE')" >&2; exit 1 ;;
esac
TAG="v$NAME"

if [ -n "$APK" ]; then
  [ -f "$APK" ] || { echo "missing APK: $APK" >&2; exit 1; }
  command -v aapt >/dev/null || { echo "missing: aapt" >&2; exit 1; }
  BADGING="$(aapt dump badging "$APK" 2>/dev/null)"
  ACTUAL_CODE="$(echo "$BADGING" | sed -n "s/^package:.* versionCode='\([0-9]*\)'.*/\1/p")"
  ACTUAL_NAME="$(echo "$BADGING" | sed -n "s/^package:.* versionName='\([^']*\)'.*/\1/p")"
  if [ "$ACTUAL_CODE" != "$CODE" ] || [ "$ACTUAL_NAME" != "$NAME" ]; then
    echo "APK is $ACTUAL_NAME ($ACTUAL_CODE), version.properties is $NAME ($CODE)" >&2
    exit 1
  fi
  echo "APK version: $ACTUAL_NAME ($ACTUAL_CODE)"
  exit 0
fi

# GitHub is authoritative for "the previous release"; fall back to local tags
# when gh is missing or not authenticated (offline / --dry-run).
PREV_TAG=""
if command -v gh >/dev/null 2>&1 && gh auth status >/dev/null 2>&1; then
  PREV_TAG="$(gh release view --json tagName -q .tagName 2>/dev/null || true)"
fi
if [ -z "$PREV_TAG" ]; then
  PREV_TAG="$(git tag --list 'v*' --sort=-v:refname | head -1 || true)"
fi
if [ -z "$PREV_TAG" ] && command -v curl >/dev/null 2>&1; then
  # Public API, no token needed; keeps the check useful on a fresh clone
  # where release tags were never fetched.
  PREV_TAG="$(curl -fsSL --max-time 10 \
    https://api.github.com/repos/siazeyu/opencode-mobile/releases/latest 2>/dev/null \
    | sed -n 's/.*"tag_name": *"\([^"]*\)".*/\1/p' | head -1 || true)"
fi
if [ -z "$PREV_TAG" ]; then
  echo "No previous release; versionCode $CODE is the first."
  exit 0
fi
if [ "$PREV_TAG" = "$TAG" ]; then
  echo "$TAG is already the latest release; skipping the versionCode check."
  exit 0
fi
PREV_CODE="$(git show "$PREV_TAG:version.properties" 2>/dev/null \
  | sed -n 's/^versionCode=//p' | tr -d '[:space:]' || true)"
if [ -z "$PREV_CODE" ] && command -v curl >/dev/null 2>&1; then
  # The tag was not fetched locally; read the file straight from GitHub.
  PREV_CODE="$(curl -fsSL --max-time 10 \
    "https://raw.githubusercontent.com/siazeyu/opencode-mobile/$PREV_TAG/version.properties" \
    2>/dev/null | sed -n 's/^versionCode=//p' | tr -d '[:space:]' || true)"
fi
case "$PREV_CODE" in
  ''|*[!0-9]*)
    echo "warning: could not read versionCode from $PREV_TAG; skipping the check." >&2
    exit 0 ;;
esac
if [ "$CODE" -le "$PREV_CODE" ]; then
  echo "versionCode must increase: got $CODE, previous release $PREV_TAG has $PREV_CODE." >&2
  exit 1
fi
echo "versionCode $CODE > $PREV_CODE ($PREV_TAG)"
