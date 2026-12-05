#!/usr/bin/env bash
# Smoke-tests the bundled runtime on a Linux arm64 host (glibc), without proot.
# Verifies that Node, the OpenCode CLI and the OpenChamber server in the tarball
# actually work together — the same payload the APK extracts on the device.
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ASSET="$PROJECT_DIR/app/src/main/assets/runtime-arm64.tar.xz"
WORK="${WORK:-/tmp/opencode/dev-poc}"
OC_PORT="${OC_PORT:-9131}"
PASSWORD="${PASSWORD:-test123}"

[ -f "$ASSET" ] || { echo "missing $ASSET — run scripts/build-runtime.sh first" >&2; exit 1; }

echo "==> extract runtime to $WORK"
rm -rf "$WORK"
mkdir -p "$WORK/rootfs" "$WORK/bin" "$WORK/home" "$WORK/ws"
tar -xJf "$ASSET" -C "$WORK/rootfs" -m

R="$WORK/rootfs"
printf '#!/bin/sh\nexec %s/opt/opencode/lib/node_modules/@opencode/cli/bin/opencode.exe "$@"\n' "$R" \
  > "$WORK/bin/opencode"
chmod +x "$WORK/bin/opencode"

echo "==> versions"
"$WORK/bin/opencode" --version
"$R/opt/node/bin/node" --version

echo "==> node-pty"
"$R/opt/node/bin/node" -e "
const pty = require('$R/opt/opencode/lib/node_modules/node-pty');
const p = pty.spawn('/bin/bash', ['-lc', 'echo pty-ok'], {});
p.onData(d => process.stdout.write(d));
p.onExit(e => process.exit(e.exitCode));
"

echo "==> start OpenChamber on 127.0.0.1:$OC_PORT"
cd "$WORK/ws"
env -i \
  PATH="$WORK/bin:$R/opt/node/bin:/usr/bin:/bin" \
  HOME="$WORK/home" \
  TERM=xterm-256color \
  LANG=C.UTF-8 LC_ALL=C.UTF-8 \
  OPENCODE_BINARY="$R/opt/opencode/lib/node_modules/@opencode/cli/bin/opencode.exe" \
  OPENCHAMBER_OPENCODE_CWD="$WORK/ws" \
  OPENCODE_DIRECTORY="$WORK/ws" \
  "$R/opt/node/bin/node" \
  "$R/opt/opencode/lib/node_modules/@openchamber/web/bin/cli.js" \
  serve --foreground --host 127.0.0.1 --port "$OC_PORT" --ui-password="$PASSWORD" \
  > "$WORK/serve.log" 2>&1 &
PID=$!
trap 'kill $PID 2>/dev/null || true' EXIT

for _ in $(seq 1 60); do
  if curl -fsS --max-time 1 "http://127.0.0.1:$OC_PORT/health" >/dev/null 2>&1; then
    echo "==> server is up"
    break
  fi
  sleep 1
done

curl -s -o /dev/null -w 'GET /      -> %{http_code}\n' "http://127.0.0.1:$OC_PORT/"
curl -s -o /dev/null -w 'POST auth -> %{http_code}\n' \
  -X POST "http://127.0.0.1:$OC_PORT/auth/session" \
  -H 'Content-Type: application/json' \
  -d "{\"password\":\"$PASSWORD\",\"trustDevice\":true}"

echo "==> log tail"
tail -15 "$WORK/serve.log"
