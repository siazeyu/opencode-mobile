#!/usr/bin/env bash
# One-shot build: proot libraries (if missing) -> guest runtime -> checks -> APK.
#
# Usage: scripts/build-all.sh [--keep-rootfs]
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_DIR"

if ! ls app/src/main/jniLibs/arm64-v8a/libproot.so >/dev/null 2>&1; then
  ./scripts/fetch-proot.sh
fi

./scripts/build-runtime.sh "$@"
./scripts/check-runtime.sh
./scripts/build-apk.sh

echo
echo "APK: $PROJECT_DIR/build/opencode-mobile-debug.apk"
