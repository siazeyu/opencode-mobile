#!/usr/bin/env bash
# Cheap checks that do not need the Android toolchain. Run locally and in CI.
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_DIR"

echo "== bash syntax"
for f in scripts/*.sh; do
  bash -n "$f"
done

echo "== script executable bits"
not_exec="$(git ls-files -s 'scripts/*.sh' | awk '$1 != "100755" { print $4 }')"
if [ -n "$not_exec" ]; then
  echo "  scripts must be tracked as executable (100755):" >&2
  echo "$not_exec" | sed 's/^/    /' >&2
  exit 1
fi
echo "  ok"

echo "== JavaScript"
if command -v node >/dev/null 2>&1; then
  node --check docs/assets/site.js
  node --check app/src/main/assets/speech-shim.js
else
  echo "  node not installed, skipping"
fi

echo "== HTML structure and local references"
python3 - <<'PY'
import os
import re
import sys
from html.parser import HTMLParser

VOID = {
    "area", "base", "br", "col", "embed", "hr", "img", "input", "link",
    "meta", "param", "source", "track", "wbr",
}

class Checker(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.stack = []
        self.errors = []
        self.refs = []

    def handle_starttag(self, tag, attrs):
        for key, value in attrs:
            if key in ("href", "src") and value:
                self.refs.append(value)
        if tag not in VOID:
            self.stack.append((tag, self.getpos()))

    def handle_startendtag(self, tag, attrs):
        for key, value in attrs:
            if key in ("href", "src") and value:
                self.refs.append(value)

    def handle_endtag(self, tag):
        if tag in VOID:
            return
        if not self.stack:
            self.errors.append(f"unexpected </{tag}> at {self.getpos()}")
            return
        open_tag, pos = self.stack.pop()
        if open_tag != tag:
            self.errors.append(f"</{tag}> at {self.getpos()} closes <{open_tag}> from {pos}")

failed = False
for page in ("docs/index.html", "docs/404.html"):
    checker = Checker()
    with open(page, encoding="utf-8") as handle:
        checker.feed(handle.read())
    if checker.stack:
        checker.errors.append(f"unclosed tags: {[t for t, _ in checker.stack]}")
    if checker.errors:
        failed = True
        for error in checker.errors:
            print(f"  {page}: {error}", file=sys.stderr)

    for ref in checker.refs:
        if ref.startswith(("http://", "https://", "mailto:", "data:", "#", "javascript:")):
            continue
        path = ref.split("#", 1)[0].split("?", 1)[0]
        if not path:
            continue
        if path.startswith("/opencode-mobile/"):
            path = "docs/" + path[len("/opencode-mobile/"):]
        elif path.startswith("/"):
            continue
        else:
            path = os.path.join(os.path.dirname(page), path)
        if not os.path.exists(path):
            failed = True
            print(f"  {page}: missing local reference {ref}", file=sys.stderr)

if failed:
    sys.exit(1)
print("  ok")
PY

echo "== version consistency"
python3 - <<'PY'
import json
import re
import sys

props = {}
for line in open("version.properties", encoding="utf-8"):
    line = line.strip()
    if not line or line.startswith("#"):
        continue
    key, _, value = line.partition("=")
    props[key.strip()] = value.strip()

name = props.get("versionName", "")
code = props.get("versionCode", "")
errors = []
if not name or not code:
    errors.append("version.properties must define versionName and versionCode")

runtime = open("scripts/build-runtime.sh", encoding="utf-8").read()
opencode = re.search(r'OPENCODE_VERSION="([^"]+)"', runtime)
openchamber = re.search(r'OPENCHAMBER_VERSION="([^"]+)"', runtime)
if not opencode or not openchamber:
    errors.append("build-runtime.sh is missing OPENCODE_VERSION/OPENCHAMBER_VERSION")

pins = json.load(open("scripts/runtime/package.json", encoding="utf-8"))["dependencies"]
if opencode and pins.get("@opencode/cli") != opencode.group(1):
    errors.append("scripts/runtime/package.json @opencode/cli does not match build-runtime.sh")
if openchamber and pins.get("@openchamber/web") != openchamber.group(1):
    errors.append("scripts/runtime/package.json @openchamber/web does not match build-runtime.sh")

site = open("docs/index.html", encoding="utf-8").read()
fallback = re.search(r'data-release-version>([^<]+)<', site)
if fallback and name and fallback.group(1) != f"v{name}":
    errors.append(f"docs/index.html fallback {fallback.group(1)} != v{name}")

for path in ("app/build.gradle.kts", "scripts/build-apk.sh"):
    text = open(path, encoding="utf-8").read()
    if re.search(r'versionName\s*=\s*"', text) or re.search(r'--version-name\s+\d', text):
        errors.append(f"{path} hardcodes a version instead of reading version.properties")

if errors:
    for error in errors:
        print(f"  {error}", file=sys.stderr)
    sys.exit(1)
print(f"  ok: v{name} ({code})")
PY

echo "== secret scan"
if git grep -nE 'ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AKIA[0-9A-Z]{16}|sk-[A-Za-z0-9]{20,}' -- \
    . ':!CHANGELOG.md' ':!SECURITY.md' 2>/dev/null; then
  echo "possible secret in tracked files" >&2
  exit 1
fi

echo
echo "static checks: OK"
