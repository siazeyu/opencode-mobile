#!/usr/bin/env bash
# Regression checks for the tar extractor's containment rules.
#
# The runtime archive is trusted today, but the extractor promises that no
# entry can write outside the rootfs. This test pins that promise: absolute
# symlinks are stored relative to the rootfs, traversal entries are rejected,
# and the "clean the old rootfs" walker never follows a link out of the tree.
#
# Runs from scripts/build-apk.sh once kotlinc and the jars are available. It is
# skipped (not failed) on a machine that has not downloaded them yet.
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_DIR"

DL="$PROJECT_DIR/build/apk/dl"
KOTLINC="${KOTLINC:-}"
if [ -z "$KOTLINC" ] || [ ! -f "$KOTLINC" ]; then
  for candidate in "$DL/kotlinc/bin/kotlinc" "$(command -v kotlinc 2>/dev/null || true)"; do
    if [ -n "$candidate" ] && [ -f "$candidate" ]; then
      KOTLINC="$candidate"
      break
    fi
  done
fi
CC_JAR="$DL/commons-compress.jar"
XZ_JAR="$DL/xz.jar"

if [ -z "$KOTLINC" ] || [ ! -f "$CC_JAR" ] || [ ! -f "$XZ_JAR" ]; then
  echo "extractor checks: skipped (kotlinc/commons-compress/xz not downloaded)"
  exit 0
fi

JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
command -v "$JAVA" >/dev/null 2>&1 || JAVA=java
command -v python3 >/dev/null 2>&1 || {
  echo "extractor checks: skipped (python3 not installed)"
  exit 0
}

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/src" "$WORK/outside"
printf 'keep\n' > "$WORK/outside/keep.txt"

python3 - "$WORK" <<'PY'
import io
import lzma
import os
import sys
import tarfile

work = sys.argv[1]


def add(tar, name, data=None, link=None):
    info = tarfile.TarInfo(name)
    if link is not None:
        info.type = tarfile.SYMTYPE
        info.linkname = link
        info.size = 0
        tar.addfile(info)
    elif data is not None:
        payload = data.encode()
        info.size = len(payload)
        info.mode = 0o644
        tar.addfile(info, io.BytesIO(payload))
    else:
        info.type = tarfile.DIRTYPE
        info.mode = 0o755
        tar.addfile(info)


def write(name, entries):
    raw = os.path.join(work, name + ".tar")
    with tarfile.open(raw, "w") as tar:
        for entry in entries:
            add(tar, *entry)
    with open(raw, "rb") as src, lzma.open(os.path.join(work, name + ".tar.xz"), "wb") as dst:
        dst.write(src.read())
    os.unlink(raw)


# Absolute targets must be stored relative to the extraction root. The real
# runtime archive starts with the "./" root entry (tar -C rootfs .), which must
# be skipped instead of being mistaken for a link pointing outside the root.
write("runtime", [
    ("./",),
    ("./usr",),
    ("./usr/bin",),
    ("./usr/bin/tool", "hi\n"),
    ("./absolute", None, "/sdcard"),
    ("./usr/bin/absolute", None, "/sdcard"),
    ("./relative", None, "usr/bin/tool"),
])

# A traversal entry must abort the extraction before writing anything outside.
write("bad", [
    ("../escape", "owned\n"),
])
PY

cat > "$WORK/src/ExtractorCheck.kt" <<'KOTLIN'
package dev.opencode.mobile

import java.io.File
import java.nio.file.Files

fun fail(message: String): Nothing = error(message)

fun main(args: Array<String>) {
    val work = File(args[0])
    val dest = File(work, "dest")
    File(work, "runtime.tar.xz").inputStream().use { TarExtractor.extractXz(it, dest) }

    val absolute = File(dest, "absolute")
    if (!Files.isSymbolicLink(absolute.toPath())) fail("absolute is not a symlink")
    val stored = Files.readSymbolicLink(absolute.toPath()).toString()
    if (stored.startsWith("/")) fail("absolute link kept a host-absolute target: $stored")
    val resolved = absolute.parentFile.toPath().resolve(stored).normalize()
    if (!resolved.startsWith(dest.canonicalFile.toPath())) {
        fail("absolute link does not resolve inside the rootfs: $stored")
    }

    val relative = File(dest, "relative")
    if (Files.readSymbolicLink(relative.toPath()).toString() != "usr/bin/tool") {
        fail("relative link was rewritten")
    }

    val nested = File(dest, "usr/bin/absolute")
    val nestedStored = Files.readSymbolicLink(nested.toPath()).toString()
    if (nestedStored.startsWith("/")) fail("nested link kept a host-absolute target")
    val nestedResolved = nested.parentFile.toPath().resolve(nestedStored).normalize()
    if (nestedResolved != dest.canonicalFile.toPath().resolve("sdcard").normalize()) {
        fail("nested absolute link resolves to $nestedResolved")
    }

    // A link to the outside must be removed, not followed, by the cleanup walker.
    val outside = File(work, "outside")
    Files.createSymbolicLink(File(dest, "escape").toPath(), outside.toPath())
    if (!FileTree.deleteNoFollow(dest)) fail("rootfs delete reported failure")
    if (dest.exists()) fail("rootfs directory survived deletion")
    if (!File(outside, "keep.txt").isFile) fail("deleteNoFollow followed a symlink outside")

    val badDest = File(work, "bad-dest")
    val blocked = try {
        File(work, "bad.tar.xz").inputStream().use { TarExtractor.extractXz(it, badDest) }
        false
    } catch (e: SecurityException) {
        true
    }
    if (!blocked) fail("traversal entry was accepted")
    if (File(work, "escape").exists()) fail("traversal entry wrote outside the rootfs")

    println("extractor checks: OK")
}
KOTLIN

if [ -x "$KOTLINC" ]; then
  KOTLINC_CMD=("$KOTLINC")
else
  KOTLINC_CMD=(bash "$KOTLINC")
fi

"${KOTLINC_CMD[@]}" -nowarn -jvm-target 17 -include-runtime \
  -classpath "$CC_JAR:$XZ_JAR" \
  -d "$WORK/check.jar" \
  app/src/main/java/dev/opencode/mobile/TarExtractor.kt \
  app/src/main/java/dev/opencode/mobile/FileTree.kt \
  "$WORK/src/ExtractorCheck.kt"

"$JAVA" -cp "$WORK/check.jar:$CC_JAR:$XZ_JAR" dev.opencode.mobile.ExtractorCheckKt "$WORK"
