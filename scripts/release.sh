#!/usr/bin/env bash
# Publishes a release: clean build, checksums, GitHub release with the release
# APK only (never the debuggable support build).
#
# Usage:
#   scripts/release.sh --dry-run [--notes-file FILE]
#   scripts/release.sh --yes     [--notes-file FILE]
#
# Publishing is irreversible: it creates the tag, uploads the APK and moves the
# "latest" pointer. Run --dry-run first.
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_DIR"

DRY_RUN=0
CONFIRMED=0
NOTES_FILE=""
while [ $# -gt 0 ]; do
  case "$1" in
    --dry-run) DRY_RUN=1 ;;
    --yes)     CONFIRMED=1 ;;
    --notes-file)
      [ $# -ge 2 ] || { echo "--notes-file needs a path" >&2; exit 2; }
      NOTES_FILE="$2"; shift ;;
    -h|--help)
      sed -n '2,10p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

if [ "$DRY_RUN" -eq 0 ] && [ "$CONFIRMED" -eq 0 ]; then
  echo "Refusing to publish without --yes (use --dry-run to build and inspect)." >&2
  exit 2
fi
if [ "$DRY_RUN" -eq 1 ] && [ "$CONFIRMED" -eq 1 ]; then
  echo "Choose either --dry-run or --yes, not both." >&2
  exit 2
fi
[ -n "$NOTES_FILE" ] && [ ! -f "$NOTES_FILE" ] && {
  echo "notes file not found: $NOTES_FILE" >&2
  exit 1
}

log() { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }

VERSION_NAME="$(sed -n 's/^versionName=//p' version.properties | head -1 | tr -d '[:space:]')"
VERSION_CODE="$(sed -n 's/^versionCode=//p' version.properties | head -1 | tr -d '[:space:]')"
[ -n "$VERSION_NAME" ] && [ -n "$VERSION_CODE" ] || {
  echo "version.properties must define versionName and versionCode" >&2
  exit 1
}
TAG="v$VERSION_NAME"
APK="$PROJECT_DIR/build/opencode-mobile-release.apk"
SUMS="$PROJECT_DIR/build/SHA256SUMS"

[ -f signing/debug.keystore ] || {
  echo "missing signing/debug.keystore: restore the key before publishing." >&2
  exit 1
}
[ -z "$(git status --porcelain)" ] || {
  echo "working tree is not clean; commit or stash first." >&2
  exit 1
}
BRANCH="$(git rev-parse --abbrev-ref HEAD)"
[ "$BRANCH" = "main" ] || {
  echo "release from main, not $BRANCH." >&2
  exit 1
}
git rev-parse -q --verify "refs/tags/$TAG" >/dev/null && {
  echo "tag $TAG already exists; bump version.properties first." >&2
  exit 1
}
if git ls-remote --exit-code --tags origin "refs/tags/$TAG" >/dev/null 2>&1; then
  echo "tag $TAG already exists on origin; bump version.properties first." >&2
  exit 1
fi

if [ "$DRY_RUN" -eq 0 ]; then
  command -v gh >/dev/null || { echo "missing: gh (install the GitHub CLI)." >&2; exit 1; }
  gh auth status >/dev/null 2>&1 || { echo "gh is not authenticated." >&2; exit 1; }
fi

log "version checks"
./scripts/check-release-version.sh

log "static checks"
./scripts/check-static.sh

log "build runtime + APK"
./scripts/build-all.sh --release

[ -f "$APK" ] || { echo "missing $APK" >&2; exit 1; }
grep -q 'application-debuggable' <(aapt dump badging "$APK" 2>/dev/null) && {
  echo "refusing to publish a debuggable APK" >&2
  exit 1
}
./scripts/check-release-version.sh --apk "$APK"

( cd "$PROJECT_DIR/build" && sha256sum opencode-mobile-release.apk > SHA256SUMS )
log "checksums"
cat "$SUMS"

NOTES_ARGS=(--generate-notes)
[ -n "$NOTES_FILE" ] && NOTES_ARGS=(--notes-file "$NOTES_FILE")

if [ "$DRY_RUN" -eq 1 ]; then
  log "dry run: nothing published"
  printf 'gh release create %q %q %q --target %q --title %q %s\n' \
    "$TAG" "$APK" "$SUMS" "$(git rev-parse HEAD)" "$TAG" "${NOTES_ARGS[*]}"
  exit 0
fi

log "create GitHub release $TAG"
gh release create "$TAG" "$APK" "$SUMS" \
  --target "$(git rev-parse HEAD)" \
  --title "$TAG" \
  --latest \
  "${NOTES_ARGS[@]}"

log "done"
gh release view "$TAG" --json url,tagName,assets --jq '.url, (.assets[]?.name)'
