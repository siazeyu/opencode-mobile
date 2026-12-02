#!/usr/bin/env bash
# Builds the self-contained runtime that ships inside the APK:
#   Ubuntu 24.04 base + Node + OpenCode CLI + OpenChamber web UI + entrypoint.
#
# Output: app/src/main/assets/runtime-arm64.tar.xz
#
# Everything is pinned and hash-verified. Requires a linux/arm64 host with root,
# curl, xz, npm, apt and dpkg. No chroot is needed: apt runs with its state
# pointed at the rootfs and every .deb is unpacked with dpkg-deb.
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BUILD_DIR="${BUILD_DIR:-/tmp/opencode/build}"
DL_DIR="$BUILD_DIR/dl"
ROOTFS="$BUILD_DIR/rootfs"
NPM_DIR="$BUILD_DIR/npmroot"
OUT="$PROJECT_DIR/app/src/main/assets/runtime-arm64.tar.xz"

UBUNTU_URL="https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.4-base-arm64.tar.gz"
UBUNTU_SHA="04207713ece899c3740823d33690441ad3a7f0ded1101aca744e2b0f37ac7ff2"
# Resolve guest packages from a dated archive snapshot instead of the live
# mirrors. Without this, two builds of the same commit can install different
# .deb versions (and therefore produce a different runtime sha, forcing every
# user to re-extract ~856 MiB on an app-only update). Bump this date together
# with a deliberate dependency refresh; override only for local testing.
UBUNTU_SNAPSHOT="${UBUNTU_SNAPSHOT:-20261115T000000Z}"
NODE_VERSION="v24.23.0"
NODE_URL="https://nodejs.org/dist/$NODE_VERSION/node-$NODE_VERSION-linux-arm64.tar.xz"
NODE_SHA="2887a787e600588c0bac69748f8544b5627aff1e6957634225e6f59940297d7b"
OPENCODE_VERSION="2.4.3"
OPENCHAMBER_VERSION="2.8.2"
# Platform tarball for the glibc arm64 CLI. npm's extraction is not reliable on
# every filesystem (it can leave a dangling `.l2s.*` symlink instead of the
# binary), so the build can restore it from this pinned archive.
OPENCODE_ARM64_TGZ="https://registry.npmjs.org/@opencode/cli-linux-arm64/-/cli-linux-arm64-$OPENCODE_VERSION.tgz"
OPENCODE_ARM64_SHA="b6310e052c3403902f637f4a56890afe4e7d570fe131f153b198006d711741a3"

log() { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }

# Some FUSE-backed filesystems (Android app storage) intermittently report a
# directory as non-empty during a recursive delete; a second pass always wins.
wipe() { # dir
  rm -rf "$1" 2>/dev/null || true
  if [ -e "$1" ]; then rm -rf "$1" 2>/dev/null || true; fi
  if [ -e "$1" ]; then echo "could not remove $1" >&2; exit 1; fi
}

need() { command -v "$1" >/dev/null || { echo "missing: $1" >&2; exit 1; }; }
for tool in curl tar xz sha256sum npm apt-get dpkg-deb ldconfig; do
  need "$tool"
done

mkdir -p "$DL_DIR"

fetch() { # url sha out
  local url="$1" sha="$2" out="$3"
  if [ ! -f "$out" ] || ! echo "$sha  $out" | sha256sum -c --status -; then
    log "download $(basename "$out")"
    curl -fsSL --retry 3 --max-time 900 -o "$out.part" "$url"
    echo "$sha  $out.part" | sha256sum -c -
    mv "$out.part" "$out"
  fi
}

fetch "$UBUNTU_URL" "$UBUNTU_SHA" "$DL_DIR/ubuntu-base.tar.gz"
fetch "$NODE_URL" "$NODE_SHA" "$DL_DIR/node.tar.xz"

if [ "${1:-}" != "--keep-rootfs" ] || [ ! -d "$ROOTFS" ]; then
  log "extract Ubuntu base"
  wipe "$ROOTFS"
  mkdir -p "$ROOTFS"
  tar -xzmf "$DL_DIR/ubuntu-base.tar.gz" -C "$ROOTFS" --numeric-owner
fi

log "install Node $NODE_VERSION"
wipe "$ROOTFS/opt/node"
mkdir -p "$ROOTFS/opt/node"
tar -xJf "$DL_DIR/node.tar.xz" -C "$ROOTFS/opt/node" --strip-components=1 --numeric-owner
ln -sfn /opt/node/bin/node "$ROOTFS/usr/local/bin/node"
ln -sfn /opt/node/bin/node "$ROOTFS/usr/local/bin/nodejs"
ln -sfn /opt/node/bin/npm  "$ROOTFS/usr/local/bin/npm"
ln -sfn /opt/node/bin/npx  "$ROOTFS/usr/local/bin/npx"

log "install guest packages (apt pointed at the rootfs, no chroot needed)"
# This environment cannot chroot (it returns success but stays on the host), so
# apt is run with its state redirected at the guest filesystem. --download-only
# resolves dependencies against the guest's dpkg status, then every .deb is
# unpacked with dpkg-deb. The maintainer-script side effects that matter are
# reproduced below (ld.so.cache, CA bundle).
APT_DIR="$BUILD_DIR/apt"
APT_LISTS="$APT_DIR/lists"
APT_CACHE="$APT_DIR/cache"
APT_SOURCES="$APT_DIR/sources.list"
mkdir -p "$APT_LISTS/partial" "$APT_CACHE/archives/partial"
cat > "$APT_SOURCES" <<EOF
deb [arch=arm64] https://snapshot.ubuntu.com/ubuntu/$UBUNTU_SNAPSHOT noble main restricted universe multiverse
deb [arch=arm64] https://snapshot.ubuntu.com/ubuntu/$UBUNTU_SNAPSHOT noble-updates main restricted universe multiverse
deb [arch=arm64] https://snapshot.ubuntu.com/ubuntu/$UBUNTU_SNAPSHOT noble-security main restricted universe multiverse
EOF

apt_guest() {
  apt-get \
    -o Dir::State::status="$ROOTFS/var/lib/dpkg/status" \
    -o Dir::State::extended_states="$ROOTFS/var/lib/apt/extended_states" \
    -o Dir::State::lists="$APT_LISTS" \
    -o Dir::Cache="$APT_CACHE" \
    -o Dir::Etc::sourcelist="$APT_SOURCES" \
    -o Dir::Etc::sourceparts=/dev/null \
    -o Dir::Etc::trusted="$ROOTFS/etc/apt/trusted.gpg" \
    -o Dir::Etc::trustedparts="$ROOTFS/etc/apt/trusted.gpg.d" \
    -o APT::Architecture=arm64 \
    -o APT::Install-Recommends=false \
    -o APT::Get::List-Cleanup=0 \
    -o Debug::NoLocking=1 \
    -o Acquire::Retries=5 \
    -o Acquire::http::Timeout=60 \
    -o Acquire::https::Timeout=60 \
    "$@"
}

# snapshot.ubuntu.com can return transient 503s; retry the whole apt step,
# which then reuses whatever was already fetched into the cache.
retry() {
  local attempt=1
  until "$@"; do
    if [ "$attempt" -ge 5 ]; then
      echo "retry: giving up after $attempt attempts: $*" >&2
      return 1
    fi
    echo "retry $attempt: $*" >&2
    sleep 5
    attempt=$((attempt + 1))
  done
}

mkdir -p "$ROOTFS/proc" "$ROOTFS/dev" "$ROOTFS/dev/pts" "$ROOTFS/sys"
cp /etc/resolv.conf "$ROOTFS/etc/resolv.conf" 2>/dev/null || true

retry apt_guest update -qq
retry apt_guest install -y -qq --download-only --no-install-recommends \
  ca-certificates curl git openssh-client \
  python3 python3-venv make \
  less nano procps psmisc file \
  unzip zip xz-utils jq ripgrep \
  tzdata

# proot runs the guest with --link2symlink (the Android app needs it), so every
# link(2) — including the one tar uses for hardlink entries — is emulated
# through `.l2s.*` temp entries, and lstat hides that the public name is really
# a symlink. Reading the public name still returns the content, so copying each
# multiply-linked file and renaming it over itself turns the emulated link into
# real data; only then can the staging names be deleted without breaking the
# file. Doing this after extraction keeps every binary intact.
materialize_hardlinks() { # root
  # Fast path for normal filesystems, where link(2) works and no staging
  # entries appear: leave real hardlinks (and their shared blocks) alone.
  find "$1" -name '.l2s.*' -print -quit 2>/dev/null | grep -q . || return 0
  local f mode
  while IFS= read -r -d '' f; do
    case "${f##*/}" in .l2s.*) continue ;; esac # staging names are deleted below
    mode="$(stat -c '%a' "$f" 2>/dev/null || echo 644)"
    cp -f "$f" "$f.oc-copy" || { echo "copy failed: $f" >&2; exit 1; }
    chmod "$mode" "$f.oc-copy" 2>/dev/null || true
    mv -f "$f.oc-copy" "$f"
  done < <(find "$1" -type f -links +1 -print0 2>/dev/null)
  find "$1" -name '.l2s.*' -delete 2>/dev/null || true
  if find "$1" -name '.l2s.*' -print -quit 2>/dev/null | grep -q .; then
    echo "ERROR: link2symlink artifacts remain under $1" >&2
    exit 1
  fi
}

log "unpack guest .deb files"
for deb in "$APT_CACHE"/archives/*.deb; do
  dpkg-deb --extract "$deb" "$ROOTFS"
done
# Base, Node and .deb extraction have all created their links by now.
materialize_hardlinks "$ROOTFS"

# ldconfig(8) can regenerate the cache for a different root.
ldconfig -r "$ROOTFS"
# update-ca-certificates cannot run without chroot; its output is just the
# concatenation of the enabled certificates.
mkdir -p "$ROOTFS/etc/ssl/certs"
find "$ROOTFS/usr/share/ca-certificates" -name '*.crt' -print0 | sort -z | xargs -0 cat \
  > "$ROOTFS/etc/ssl/certs/ca-certificates.crt"
ln -sfn /etc/ssl/certs/ca-certificates.crt "$ROOTFS/etc/ssl/certs/cert.pem"

log "install OpenCode $OPENCODE_VERSION + OpenChamber $OPENCHAMBER_VERSION"
wipe "$NPM_DIR"
mkdir -p "$NPM_DIR"
# The committed lockfile pins the whole transitive tree. Without it npm resolved
# fresh versions on every build, so the APK contents drifted between releases.
cp "$PROJECT_DIR/scripts/runtime/package.json" "$NPM_DIR/package.json"
cp "$PROJECT_DIR/scripts/runtime/package-lock.json" "$NPM_DIR/package-lock.json"
if ! grep -q "\"@opencode/cli\": \"$OPENCODE_VERSION\"" "$NPM_DIR/package.json" \
   || ! grep -q "\"@openchamber/web\": \"$OPENCHAMBER_VERSION\"" "$NPM_DIR/package.json"; then
  echo "scripts/runtime/package.json does not match OPENCODE_VERSION/OPENCHAMBER_VERSION" >&2
  exit 1
fi
# npm silently turns a failed extraction of the huge platform tarballs into
# "failed optional dependency" and then the @opencode/cli postinstall has
# nothing to copy. Retry a few times, then verify instead of trusting npm.
installed=0
for attempt in 1 2 3; do
  # --ignore-scripts: the build never runs dependency lifecycle scripts. Besides
  # being safer, it avoids @opencode/cli's hardlink-based postinstall, which
  # proot's --link2symlink would corrupt (it turns the 270 MB binary into a
  # `.l2s.*` symlink chain).
  if ( cd "$NPM_DIR" && npm ci --omit=dev --ignore-scripts --no-audit --no-fund --loglevel=error ); then
    installed=1
    break
  fi
  echo "npm ci failed (attempt $attempt/3), retrying" >&2
  sleep 5
done
[ "$installed" = 1 ] || { echo "npm ci failed after 3 attempts" >&2; exit 1; }

PLATFORM_BIN="$NPM_DIR/node_modules/@opencode/cli-linux-arm64/bin"
if [ -L "$PLATFORM_BIN/opencode" ] || [ ! -s "$PLATFORM_BIN/opencode" ]; then
  log "restore the opencode arm64 binary from its tarball"
  fetch "$OPENCODE_ARM64_TGZ" "$OPENCODE_ARM64_SHA" "$DL_DIR/opencode-cli-linux-arm64.tgz"
  rm -f "$PLATFORM_BIN/opencode"
  tar -xzf "$DL_DIR/opencode-cli-linux-arm64.tgz" \
    -C "$PLATFORM_BIN" --strip-components=2 package/bin/opencode
  chmod 755 "$PLATFORM_BIN/opencode"
fi
if find "$NPM_DIR/node_modules" -name '.l2s.*' -print -quit 2>/dev/null | grep -q .; then
  echo "ERROR: link2symlink artifacts under node_modules; keep --ignore-scripts" >&2
  exit 1
fi

CLI_ARM64="$NPM_DIR/node_modules/@opencode/cli-linux-arm64/bin/opencode"
if [ ! -x "$CLI_ARM64" ]; then
  echo "missing platform binary: $CLI_ARM64" >&2
  echo "npm dropped it as an optional dependency; check network/cache and retry" >&2
  exit 1
fi
"$CLI_ARM64" --version

log "prune foreign platform binaries"
rm -rf "$NPM_DIR/node_modules/@opencode/cli-linux-arm64-musl" || true
rm -rf "$NPM_DIR/node_modules/@types" || true
# @opencode/cli's postinstall (skipped above) normally copies the platform
# build to bin/opencode.exe. Point the launcher at the single arm64 binary
# instead of storing a second 270 MB copy.
CLI_BIN="$NPM_DIR/node_modules/@opencode/cli/bin/opencode.exe"
CLI_ARM64="$NPM_DIR/node_modules/@opencode/cli-linux-arm64/bin/opencode"
rm -f "$CLI_BIN"
ln -s ../../cli-linux-arm64/bin/opencode "$CLI_BIN"
find "$NPM_DIR/node_modules" -maxdepth 3 -type d \( -name darwin-arm64 -o -name darwin-x64 -o -name win32-arm64 -o -name win32-x64 -o -name linux-x64 \) -prune -exec rm -rf {} + 2>/dev/null || true
# npm installs the musl builds next to the glibc ones (the platform packages do
# not declare libc), and the guest is Ubuntu/glibc: drop the duplicates.
find "$NPM_DIR/node_modules" -maxdepth 3 -type d -name '*-musl*' -prune -exec rm -rf {} + 2>/dev/null || true

# TypeScript declarations are build-time only. Keep ordinary .ts files: a few
# packages point their "exports" at src/*.ts when the runtime executes them.
find "$NPM_DIR/node_modules" -type f \
  \( -name '*.d.ts' -o -name '*.d.mts' -o -name '*.d.cts' \) -delete 2>/dev/null || true
# 7zip-bin ships one binary per platform; the guest only runs linux/arm64.
find "$NPM_DIR/node_modules" -type d -name '7zip-bin' 2>/dev/null | while IFS= read -r dir; do
  rm -rf "$dir/mac" "$dir/win" 2>/dev/null || true
  find "$dir/linux" -mindepth 1 -maxdepth 1 ! -name 'arm64' \
    -exec rm -rf {} + 2>/dev/null || true
done

wipe "$ROOTFS/opt/opencode"
mkdir -p "$ROOTFS/opt/opencode"
cp -a "$NPM_DIR/node_modules" "$ROOTFS/opt/opencode/node_modules"
cp "$NPM_DIR/package.json" "$ROOTFS/opt/opencode/package.json"

log "write entrypoints"
mkdir -p "$ROOTFS/usr/local/bin"
ln -sfn /opt/opencode/node_modules/.bin/opencode "$ROOTFS/usr/local/bin/opencode"
ln -sfn /opt/opencode/node_modules/.bin/openchamber "$ROOTFS/usr/local/bin/openchamber"

cat > "$ROOTFS/usr/local/bin/oc-runtime" <<'SH'
#!/bin/bash
# Entrypoint used by the Android app. Serves the OpenChamber UI on loopback only.
set -euo pipefail

export HOME=/root
export PATH=/opt/node/bin:/opt/opencode/node_modules/.bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
export LANG=C.UTF-8
export LC_ALL=C.UTF-8
export TERM=xterm-256color
export OPENCODE_CONFIG_HOME=/root/.config/opencode
export OPENCODE_DATA_HOME=/root/.local/share/opencode
export OPENCODE_BINARY=/opt/opencode/node_modules/@opencode/cli-linux-arm64/bin/opencode
export XDG_CONFIG_HOME=/root/.config
export XDG_DATA_HOME=/root/.local/share
export XDG_CACHE_HOME=/root/.cache
export NODE_OPTIONS="${NODE_OPTIONS:-}"

# Android gives the app process a few extra supplementary groups (inet,
# everybody, <uid>_cache, all_<uid>, u999_everybody). proot passes them into the
# guest unchanged, so interactive bash (Ubuntu's /etc/bash.bashrc runs
# `$(groups)`) would warn "cannot find name for group ID ...". Name them here;
# the app passes its real uid in OPENCODE_MOBILE_APP_UID.
add_group() { # gid name
  awk -F: -v g="$1" '$3 == g { found = 1 } END { exit found ? 0 : 1 }' /etc/group 2>/dev/null \
    || printf '%s:x:%s:\n' "$2" "$1" >> /etc/group
}
APP_UID="${OPENCODE_MOBILE_APP_UID:-}"
if [ -n "$APP_UID" ] && [ "$APP_UID" -gt 0 ] 2>/dev/null; then
  APP_NAME="u0_a$((APP_UID % 100000))"
  add_group "$APP_UID" "$APP_NAME"
  add_group "$((APP_UID + 10000))" "${APP_NAME}_cache"
  add_group "$((APP_UID + 40000))" "all_a$((APP_UID % 100000))"
fi
add_group 3003 inet
add_group 9997 everybody
add_group 99909997 u999_everybody

PORT="${OPENCODE_MOBILE_PORT:-9119}"
PASSWORD="${OPENCODE_MOBILE_PASSWORD:-}"
WORKSPACE="${OPENCODE_MOBILE_WORKSPACE:-/root/workspace}"

# Make the agent open the shared workspace, not $HOME.
export OPENCHAMBER_OPENCODE_CWD="$WORKSPACE"
export OPENCODE_DIRECTORY="$WORKSPACE"

mkdir -p "$WORKSPACE" /root/.config/opencode /root/.local/share/opencode /root/.cache

# OpenChamber's settings/walkthrough routes run `git rev-parse --show-toplevel`
# in the workspace. A fresh mobile workspace is not a repository, and that
# failure surfaces in the UI as a stuck settings page. Initialise it once;
# projects cloned into subdirectories keep their own repository root.
if ! git -C "$WORKSPACE" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  git init -q "$WORKSPACE" >/dev/null 2>&1 || \
    echo "warning: could not initialise $WORKSPACE as a git repository" >&2
fi

# Shared storage is bind-mounted at /root/storage when the user granted the
# permission; expose it under the Android paths tools expect. The app only
# creates that mount point when the bind is real, so its presence is enough.
if [ -d /root/storage ]; then
  ln -sfn /root/storage /sdcard
  mkdir -p /storage/emulated
  ln -sfn /root/storage /storage/emulated/0
fi

cd "$WORKSPACE"
# Pass the UI password through the environment instead of argv: a command line
# is visible to every process in the guest, while /proc/<pid>/environ is only
# readable by the same uid (still not a sandbox, but a smaller surface).
exec env OPENCHAMBER_UI_PASSWORD="$PASSWORD" openchamber serve \
  --foreground \
  --host 127.0.0.1 \
  --port "$PORT"
SH
chmod 755 "$ROOTFS/usr/local/bin/oc-runtime"

cat > "$ROOTFS/etc/profile.d/10-opencode.sh" <<'SH'
export PATH=/opt/node/bin:/opt/opencode/node_modules/.bin:$PATH
SH

log "finalise guest configuration"
mkdir -p "$ROOTFS"/{tmp,proc,sys,dev,run} "$ROOTFS/root/workspace" "$ROOTFS/root/storage"
mkdir -p "$ROOTFS/root"/{.config/opencode,.local/share/opencode,.cache}
chmod 1777 "$ROOTFS/tmp"
cat > "$ROOTFS/etc/hosts" <<'EOF'
127.0.0.1 localhost
::1 localhost
EOF
printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > "$ROOTFS/etc/resolv.conf"
cat > "$ROOTFS/etc/passwd" <<'EOF'
root:x:0:0:root:/root:/bin/bash
nobody:x:65534:65534:nobody:/nonexistent:/usr/sbin/nologin
EOF
cat > "$ROOTFS/etc/group" <<'EOF'
root:x:0:
nogroup:x:65534:
inet:x:3003:
everybody:x:9997:
u999_everybody:x:99909997:
EOF
cat > "$ROOTFS/etc/hostname" <<'EOF'
opencode
EOF

log "strip docs and caches"
# Keep each package's copyright file: GPL/LGPL require the notices to travel
# with the binaries, and they are tiny compared to the archive.
if [ -d "$ROOTFS/usr/share/doc" ]; then
  find "$ROOTFS/usr/share/doc" -type f ! -name 'copyright' -delete 2>/dev/null || true
  find "$ROOTFS/usr/share/doc" -type l -delete 2>/dev/null || true
  find "$ROOTFS/usr/share/doc" -depth -type d -empty -delete 2>/dev/null || true
fi
rm -rf "$ROOTFS/usr/share/man" "$ROOTFS/usr/share/info" || true
rm -rf "$ROOTFS/var/lib/apt/lists" "$ROOTFS/var/cache/apt" || true
# dpkg keeps a file list per package that only apt/dpkg ever read.
rm -f "$ROOTFS"/var/lib/dpkg/info/*.list "$ROOTFS"/var/lib/dpkg/info/*.md5sums || true
# Node ships headers and docs that the guest never needs.
rm -rf "$ROOTFS/opt/node/include" "$ROOTFS/opt/node/share/doc" "$ROOTFS/opt/node/share/man" \
       "$ROOTFS/opt/node/share/systemtap" "$ROOTFS/opt/node/lib/node_modules/npm/docs" \
       "$ROOTFS/opt/node/lib/node_modules/npm/man" || true
# Never drop LICENSE/COPYING/NOTICE just because they end in .md.
find "$ROOTFS/opt/opencode/node_modules" -type f -name '*.md' \
  ! -iname 'LICENSE*' ! -iname 'LICENCE*' ! -iname 'COPYING*' ! -iname 'NOTICE*' \
  -delete 2>/dev/null || true
find "$ROOTFS/opt/opencode/node_modules" -name '*.map' -delete 2>/dev/null || true
find "$ROOTFS/opt/opencode/node_modules" -type d -name test -prune -exec rm -rf {} + 2>/dev/null || true
find "$ROOTFS/opt/opencode/node_modules" -type d -name tests -prune -exec rm -rf {} + 2>/dev/null || true
find "$ROOTFS/opt/opencode/node_modules" -type d -name __tests__ -prune -exec rm -rf {} + 2>/dev/null || true
# Python ships its full regression suite (~15 MiB uncompressed) under
# /usr/lib/python3.x/test; nothing in the guest imports it.
rm -rf "$ROOTFS"/usr/lib/python3*/test || true

# Node's official build keeps symbols and debug sections that no guest uses;
# they are ~19 MB of the uncompressed rootfs.
if command -v strip >/dev/null 2>&1; then
  log "strip Node debug symbols"
  strip --strip-debug --strip-unneeded "$ROOTFS/opt/node/bin/node" 2>/dev/null || true
fi

log "size before compression"
du -sh "$ROOTFS"
du -sh "$ROOTFS/opt/opencode/node_modules" "$ROOTFS/opt/node" 2>/dev/null

log "pack runtime-arm64.tar.xz"
mkdir -p "$(dirname "$OUT")"
rm -f "$OUT"
# Normalise the archive metadata and keep xz single-threaded so the same
# rootfs produces the same sha256 on every build: tar's ordering, mtimes and
# ownership are fixed, and xz -T1 avoids thread-count-dependent block sizes.
# (A different xz/ldconfig version still changes the bytes; build inside the
# same Ubuntu 24.04 arm64 environment when comparing shas.)
tar -C "$ROOTFS" -cf - \
  --sort=name --mtime='@0' --owner=0 --group=0 --numeric-owner \
  --exclude=./proc/* --exclude=./sys/* --exclude=./dev/* \
  --exclude=./tmp/* \
  . | xz -T1 -3 -c > "$OUT"

log "done"
ls -lh "$OUT"
SHA="$(sha256sum "$OUT" | cut -d' ' -f1)"
echo "sha256: $SHA"
# The app compares this marker with the value it stored after extraction, so a
# new APK replaces the runtime instead of silently keeping the old one.
printf '%s\n' "$SHA" > "$PROJECT_DIR/app/src/main/assets/runtime-version.txt"
