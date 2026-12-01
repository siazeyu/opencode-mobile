#!/usr/bin/env bash
# Fetches the Termux proot build (GPLv2) and prepares it for jniLibs.
#
# Android only lets an app exec binaries that ship in the APK's native library
# directory, so proot, its loader and its shared libraries are packaged as
# lib*.so files. Their NEEDED/RUNPATH entries are rewritten so the dynamic
# linker resolves the libs next to the binary ($ORIGIN).
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ABI_DIR="$PROJECT_DIR/app/src/main/jniLibs/arm64-v8a"
CACHE="${CACHE:-/tmp/opencode/proot-deb}"
BASE="https://packages.termux.dev/apt/termux-main/pool/main"

PROOT_VER="5.1.107.102"
TALLOC_VER="2.5.0"
SHMEM_VER="0.7"

PROOT_SHA="10a394b585c2fc2b2c8502544f4e5f1be581dc8bfff79e8ba62f16207423e030"
TALLOC_SHA="556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7"
SHMEM_SHA="0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6"

log() { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }

for tool in curl sha256sum dpkg-deb patchelf readelf; do
  command -v "$tool" >/dev/null || { echo "missing: $tool (apt install patchelf)" >&2; exit 1; }
done

mkdir -p "$CACHE" "$ABI_DIR"
cd "$CACHE"

fetch() { # url sha name
  local url="$1" sha="$2" name="$3"
  if [ ! -f "$name" ] || ! echo "$sha  $name" | sha256sum -c --status -; then
    log "download $name"
    curl -fsSL --retry 3 -o "$name.part" "$url"
    echo "$sha  $name.part" | sha256sum -c -
    mv "$name.part" "$name"
  fi
}

fetch "$BASE/p/proot/proot_${PROOT_VER}_aarch64.deb" "$PROOT_SHA" "proot.deb"
fetch "$BASE/libt/libtalloc/libtalloc_${TALLOC_VER}_aarch64.deb" "$TALLOC_SHA" "libtalloc.deb"
fetch "$BASE/liba/libandroid-shmem/libandroid-shmem_${SHMEM_VER}_aarch64.deb" "$SHMEM_SHA" "libandroid-shmem.deb"

rm -rf extract
mkdir -p extract
for deb in proot.deb libtalloc.deb libandroid-shmem.deb; do
  dpkg-deb -x "$deb" extract
done

TERMUX="extract/data/data/com.termux/files/usr"

log "prepare proot"
cp "$TERMUX/bin/proot" "$ABI_DIR/libproot.so"
chmod 755 "$ABI_DIR/libproot.so"
patchelf --replace-needed libtalloc.so.2 libtalloc.so "$ABI_DIR/libproot.so"
patchelf --set-rpath '$ORIGIN' "$ABI_DIR/libproot.so"

log "prepare loader"
cp "$TERMUX/libexec/proot/loader" "$ABI_DIR/libproot-loader.so"
chmod 755 "$ABI_DIR/libproot-loader.so"

log "prepare shared libraries"
cp "$TERMUX/lib/libtalloc.so.2.5.0" "$ABI_DIR/libtalloc.so"
patchelf --set-soname libtalloc.so "$ABI_DIR/libtalloc.so"
cp "$TERMUX/lib/libandroid-shmem.so" "$ABI_DIR/libandroid-shmem.so"
chmod 644 "$ABI_DIR/libtalloc.so" "$ABI_DIR/libandroid-shmem.so"

log "verify"
readelf -d "$ABI_DIR/libproot.so" | grep -E 'NEEDED|RUNPATH|RPATH'
ls -lh "$ABI_DIR"
