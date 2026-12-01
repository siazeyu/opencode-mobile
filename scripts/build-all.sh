#!/usr/bin/env bash
# One-shot build: proot libraries (if missing) -> guest runtime -> checks -> APK.
#
# Usage: scripts/build-all.sh [--keep-rootfs] [--debug|--release]
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_DIR"

KEEP_ROOTFS=""
APK_ARGS=()
for arg in "$@"; do
  case "$arg" in
    --keep-rootfs) KEEP_ROOTFS="--keep-rootfs" ;;
    --debug|--release) APK_ARGS+=("$arg") ;;
    -h|--help) sed -n '2,5p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown argument: $arg" >&2; exit 2 ;;
  esac
done

if ! ls app/src/main/jniLibs/arm64-v8a/libproot.so >/dev/null 2>&1; then
  ./scripts/fetch-proot.sh
fi

./scripts/build-runtime.sh $KEEP_ROOTFS
./scripts/check-runtime.sh
./scripts/build-apk.sh "${APK_ARGS[@]}"

BUILD_TYPE="release"
for arg in "${APK_ARGS[@]:-}"; do
  [ "$arg" = "--debug" ] && BUILD_TYPE="debug"
done

echo
echo "APK: $PROJECT_DIR/build/opencode-mobile-$BUILD_TYPE.apk"
