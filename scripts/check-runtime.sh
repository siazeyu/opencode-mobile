#!/usr/bin/env bash
# Sanity-checks a built guest rootfs. Runs on the host: every ELF binary in the
# guest must have all of its DT_NEEDED libraries present inside the rootfs, and
# the entrypoint/config files the Android app relies on must exist.
#
# Usage: scripts/check-runtime.sh [rootfs-dir]
set -euo pipefail

ROOTFS="${1:-${BUILD_DIR:-/tmp/opencode/build}/rootfs}"
[ -d "$ROOTFS" ] || { echo "no rootfs at $ROOTFS" >&2; exit 1; }

fail=0
note() { printf '  %-58s %s\n' "$1" "$2"; }

echo "== required files"
for f in usr/local/bin/oc-runtime usr/local/bin/systemd-run usr/local/bin/systemctl \
         usr/bin/bash usr/bin/git usr/bin/rg usr/bin/curl usr/bin/python3 \
         etc/ssl/certs/ca-certificates.crt etc/ld.so.cache etc/passwd etc/group \
         opt/node/bin/node opt/node/etc/npmrc \
         opt/opencode/bin/npm \
         opt/opencode/bin/opencode opt/opencode/bin/openchamber \
         opt/opencode/lib/node_modules/@opencode/cli/bin/opencode.exe \
         opt/opencode/lib/node_modules/@opencode/cli-linux-arm64/bin/opencode \
         opt/opencode/lib/node_modules/@openchamber/web/bin/cli.js; do
  if [ -e "$ROOTFS/$f" ]; then note "$f" OK; else note "$f" MISSING; fail=1; fi
done

echo "== entrypoint symlinks"
link_target() { # relative path inside the rootfs
  local path="$1" target
  target="$(readlink "$ROOTFS/$path" 2>/dev/null || true)"
  [ -n "$target" ] || { echo ""; return; }
  case "$target" in
    /*) echo "$ROOTFS$target" ;;
    *)  echo "$(dirname "$ROOTFS/$path")/$target" ;;
  esac
}
for l in opt/opencode/bin/opencode \
         opt/opencode/bin/openchamber \
         usr/local/bin/opencode \
         usr/local/bin/openchamber; do
  t="$(readlink "$ROOTFS/$l" 2>/dev/null || true)"
  resolved="$(link_target "$l")"
  if [ -n "$t" ] && [ -e "$resolved" ]; then note "$l -> $t" OK
  else note "$l -> ${t:-<not a symlink>}" BROKEN; fail=1; fi
done
# opencode upgrade only detects npm when its executable is a real file inside
# .../@opencode/cli/bin; a symlink into the platform package breaks detection.
if [ -f "$ROOTFS/opt/opencode/lib/node_modules/@opencode/cli/bin/opencode.exe" ] &&
   [ ! -L "$ROOTFS/opt/opencode/lib/node_modules/@opencode/cli/bin/opencode.exe" ] &&
   [ "$ROOTFS/opt/opencode/lib/node_modules/@opencode/cli/bin/opencode.exe" \
     -ef "$ROOTFS/opt/opencode/lib/node_modules/@opencode/cli-linux-arm64/bin/opencode" ]; then
  note "@opencode/cli/bin/opencode.exe" "real file (platform links here)"
else
  note "@opencode/cli/bin/opencode.exe" "NOT A HARDLINKED FILE"; fail=1
fi
if [ -f "$ROOTFS/opt/opencode/bin/npm" ] && [ ! -L "$ROOTFS/opt/opencode/bin/npm" ] &&
   sh -n "$ROOTFS/opt/opencode/bin/npm" 2>/dev/null; then
  note "opt/opencode/bin/npm" "wrapper OK"
else
  note "opt/opencode/bin/npm" "WRAPPER INVALID"; fail=1
fi

echo "== ELF dependencies"
command -v readelf >/dev/null 2>&1 || {
  echo "  missing: readelf (apt install binutils)" >&2
  exit 1
}
missing=0
checked=0
while IFS= read -r -d '' bin; do
  # Only static headers are cheap to read; skip symlinks and non-ELF files.
  [ -L "$bin" ] && continue
  head -c 4 "$bin" | grep -q $'\x7fELF' || continue
  checked=$((checked + 1))
  dir="$(dirname "$bin")"
  # Besides the default system paths, the loader searches the object's own
  # directory through RUNPATH/RPATH. npm native addons ship their .so files
  # next to the .node (with $ORIGIN), so resolve both before declaring a
  # library missing.
  extra=("$dir")
  while IFS= read -r rp; do
    [ -n "$rp" ] || continue
    IFS=':' read -r -a parts <<<"$rp"
    for p in "${parts[@]}"; do
      p="${p//\$\{ORIGIN\}/$dir}"
      p="${p//\$ORIGIN/$dir}"
      case "$p" in
        "$ROOTFS"/*) extra+=("$p") ;;
        /*)          extra+=("$ROOTFS$p") ;;
        *)           extra+=("$dir/$p") ;;
      esac
    done
  done < <(readelf -d "$bin" 2>/dev/null | sed -n 's/.*(\(RUNPATH\|RPATH\)).*\[\(.*\)\]/\2/p')
  while read -r lib; do
    [ -z "$lib" ] && continue
    found=0
    for d in "${extra[@]}"; do
      if [ -n "$d" ] && [ -e "$d/$lib" ]; then found=1; break; fi
    done
    if [ "$found" -eq 0 ] &&
       ! find "$ROOTFS/lib" "$ROOTFS/usr/lib" -name "$lib" -print -quit | grep -q .; then
      echo "  MISSING $lib  (needed by ${bin#$ROOTFS/})"
      missing=$((missing + 1))
    fi
  done < <(readelf -d "$bin" 2>/dev/null | sed -n 's/.*Shared library: \[\(.*\)\]/\1/p')
done < <(
  find "$ROOTFS/usr/bin" "$ROOTFS/usr/sbin" "$ROOTFS/usr/lib" \
       "$ROOTFS/opt/node/bin" \
       "$ROOTFS/opt/opencode/lib/node_modules/@opencode/cli/bin" \
       "$ROOTFS/opt/opencode/lib/node_modules/@opencode/cli-linux-arm64/bin" \
       -type f -print0 2>/dev/null
  # Native npm addons load shared libraries too; the bins/ directory scan
  # above never sees .node files under node_modules.
  find "$ROOTFS/opt/opencode/lib/node_modules" -type f -name '*.node' -print0 2>/dev/null
)

note "ELF files checked" "$checked"
if [ "$missing" -ne 0 ]; then echo "  $missing unresolved libraries"; fail=1; fi

echo "== pruning and licences"
if find "$ROOTFS/opt/opencode/lib/node_modules" -name '*.d.ts' -print -quit 2>/dev/null | grep -q .; then
  note "node_modules/*.d.ts" PRESENT; fail=1
else
  note "node_modules/*.d.ts" ABSENT
fi
if find "$ROOTFS/opt/opencode/lib/node_modules" -type d \
    \( -name test -o -name tests -o -name __tests__ \) \
    -print -quit 2>/dev/null | grep -q .; then
  note "node_modules test dirs" PRESENT; fail=1
else
  note "node_modules test dirs" ABSENT
fi
if find "$ROOTFS/usr/lib" -maxdepth 3 -type d -path '*/python3.*/test' \
    -print -quit 2>/dev/null | grep -q .; then
  note "python test suite" PRESENT; fail=1
else
  note "python test suite" ABSENT
fi
if find "$ROOTFS/opt/opencode/lib/node_modules" -type f \
    \( -path '*/7zip-bin/mac/*' -o -path '*/7zip-bin/win/*' -o \
       \( -path '*/7zip-bin/linux/*' ! -path '*/7zip-bin/linux/arm64/*' \) \) \
    -print -quit 2>/dev/null | grep -q .; then
  note "7zip-bin foreign platforms" PRESENT; fail=1
else
  note "7zip-bin foreign platforms" ABSENT
fi
for f in usr/share/common-licenses/GPL-2 usr/share/common-licenses/GPL-3; do
  if [ -f "$ROOTFS/$f" ]; then note "$f" OK; else note "$f" MISSING; fail=1; fi
done
if find "$ROOTFS/usr/share/doc" -name copyright -print -quit 2>/dev/null | grep -q .; then
  note "usr/share/doc/*/copyright" OK
else
  note "usr/share/doc/*/copyright" MISSING; fail=1
fi

echo "== host smoke test (guest binaries run natively on arm64)"
NODE="$ROOTFS/opt/node/bin/node"
if "$NODE" --version >/dev/null 2>&1; then note "node" "$("$NODE" --version)"; else note "node" FAILED; fail=1; fi
if "$ROOTFS/usr/bin/rg" --version >/dev/null 2>&1; then
  note "ripgrep" "$("$ROOTFS/usr/bin/rg" --version | head -1)"; else note "ripgrep" FAILED; fail=1; fi
if GIT_EXEC_PATH="$ROOTFS/usr/lib/git-core" "$ROOTFS/usr/bin/git" --version >/dev/null 2>&1; then
  note "git" "$(GIT_EXEC_PATH="$ROOTFS/usr/lib/git-core" "$ROOTFS/usr/bin/git" --version)"; else note "git" FAILED; fail=1; fi
# The opencode CLI is a single large binary; a broken hardlink or a missing
# platform package is invisible to the file checks above, so execute it.
if OC_VERSION="$("$ROOTFS/opt/opencode/lib/node_modules/@opencode/cli-linux-arm64/bin/opencode" --version 2>/dev/null)"; then
  note "opencode" "$OC_VERSION"; else note "opencode" FAILED; fail=1; fi
if OC_SETUP_VERSION="$("$NODE" "$ROOTFS/opt/opencode/lib/node_modules/@openchamber/web/build/bin/cli.js" --version 2>/dev/null)"; then
  note "openchamber" "$OC_SETUP_VERSION"; else note "openchamber" FAILED; fail=1; fi

echo
if [ "$fail" -eq 0 ]; then echo "runtime check: OK"; else echo "runtime check: FAILED" >&2; exit 1; fi
