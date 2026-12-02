#!/usr/bin/env bash
# Builds a signed, installable APK without Android Studio / Gradle.
#
# Uses only tools that exist for linux/arm64:
#   kotlinc  – Kotlin compiler (JVM)
#   aapt     – resource compiler (Ubuntu package "aapt")
#   d8 (r8)  – dexer (pure Java)
#   zipalign, apksigner, keytool
#
# Usage:
#   scripts/build-apk.sh            # release build (not debuggable) — for publishing
#   scripts/build-apk.sh --debug    # support build (debuggable, run-as allowed)
#
# Output: build/opencode-mobile-release.apk  (or -debug.apk)
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

BUILD_TYPE="release"
for arg in "$@"; do
  case "$arg" in
    --release) BUILD_TYPE="release" ;;
    --debug)   BUILD_TYPE="debug" ;;
    -h|--help)
      sed -n '2,14p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "unknown argument: $arg (use --release or --debug)" >&2
      exit 2
      ;;
  esac
done

if [ "$BUILD_TYPE" = "debug" ]; then
  DEBUGGABLE=true
else
  DEBUGGABLE=false
fi

BUILD="${BUILD_DIR:-$PROJECT_DIR/build/apk}"
DL="$BUILD/dl"
OUT="$PROJECT_DIR/build/opencode-mobile-$BUILD_TYPE.apk"

VERSION_PROPS="$PROJECT_DIR/version.properties"
[ -f "$VERSION_PROPS" ] || { echo "missing $VERSION_PROPS" >&2; exit 1; }
VERSION_NAME="$(sed -n 's/^versionName=//p' "$VERSION_PROPS" | head -1 | tr -d '[:space:]')"
VERSION_CODE="$(sed -n 's/^versionCode=//p' "$VERSION_PROPS" | head -1 | tr -d '[:space:]')"
[ -n "$VERSION_NAME" ] && [ -n "$VERSION_CODE" ] || {
  echo "version.properties must define versionName and versionCode" >&2
  exit 1
}

ANDROID_PLATFORM_ZIP="https://dl.google.com/android/repository/platform-28_r06.zip"
KOTLIN_ZIP="https://github.com/JetBrains/kotlin/releases/download/v2.0.21/kotlin-compiler-2.0.21.zip"
R8_JAR_URL="https://dl.google.com/dl/android/maven2/com/android/tools/r8/8.13.25/r8-8.13.25.jar"
CC_JAR_URL="https://repo1.maven.org/maven2/org/apache/commons/commons-compress/1.25.0/commons-compress-1.25.0.jar"
XZ_JAR_URL="https://repo1.maven.org/maven2/org/tukaani/xz/1.10/xz-1.10.jar"

# Pinned digests: a download that changes under us must fail the build.
ANDROID_PLATFORM_SHA="8452dbbf9668a428abb243c4f02a943b7aa83af3cca627629a15c4c09f28e7bd"
KOTLIN_SHA="0352c0a45bd22f80f6b26e485cd04da8047baa5de54865281fb9f89a4a7bcf2a"
R8_JAR_SHA="0d4f2f68c4fcbc9434eff122f41feb6fb1d98efd2faa530cec1abacab1cea03d"
CC_JAR_SHA="d0ec8014ebbb0749f471803122b21796afddf2e98e194e4374622e5fbaf69f49"
XZ_JAR_SHA="95c63c1a55b22dd6453890a419cc1a640f790bbf7d8ae82db1e30aefefb08888"

log() { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }

for t in java javac aapt zipalign apksigner keytool zip unzip curl sha256sum; do
  command -v "$t" >/dev/null || { echo "missing: $t (apt install aapt apksigner zipalign openjdk-17-jdk)" >&2; exit 1; }
done

# ---- preflight: never package an APK whose runtime or native libs are absent ----
APP="$PROJECT_DIR/app/src/main"
ASSETS="$APP/assets"
RUNTIME="$ASSETS/runtime-arm64.tar.xz"
VERSION_MARKER="$ASSETS/runtime-version.txt"

[ -f "$RUNTIME" ] || {
  echo "ERROR: $RUNTIME is missing." >&2
  echo "Run scripts/build-runtime.sh first; aapt would silently package an empty assets/ directory." >&2
  exit 1
}
[ -f "$VERSION_MARKER" ] || {
  echo "ERROR: $VERSION_MARKER is missing (run scripts/build-runtime.sh)." >&2
  exit 1
}
for lib in libproot.so libproot-loader.so libtalloc.so libandroid-shmem.so; do
  [ -f "$APP/jniLibs/arm64-v8a/$lib" ] || {
    echo "ERROR: missing $APP/jniLibs/arm64-v8a/$lib (run scripts/fetch-proot.sh)." >&2
    exit 1
  }
done

EXPECTED_RUNTIME_SHA="$(tr -d '[:space:]' < "$VERSION_MARKER")"
ACTUAL_RUNTIME_SHA="$(sha256sum "$RUNTIME" | cut -d' ' -f1)"
if [ "$EXPECTED_RUNTIME_SHA" != "$ACTUAL_RUNTIME_SHA" ]; then
  echo "ERROR: runtime-version.txt does not match the runtime archive." >&2
  echo "  marker:  $EXPECTED_RUNTIME_SHA" >&2
  echo "  archive: $ACTUAL_RUNTIME_SHA" >&2
  exit 1
fi
RUNTIME_MB=$(( $(stat -c %s "$RUNTIME") / 1024 / 1024 ))
log "preflight ok: $BUILD_TYPE v$VERSION_NAME ($VERSION_CODE), runtime ${RUNTIME_MB} MiB"

mkdir -p "$DL"

fetch() { # url sha dest
  local url="$1" sha="$2" dest="$3"
  if [ -f "$dest" ] && echo "$sha  $dest" | sha256sum -c --status -; then
    return
  fi
  log "download $(basename "$dest")"
  rm -f "$dest.part"
  curl -fsSL --retry 3 --max-time 1200 -o "$dest.part" "$url"
  echo "$sha  $dest.part" | sha256sum -c -
  mv "$dest.part" "$dest"
}

fetch "$ANDROID_PLATFORM_ZIP" "$ANDROID_PLATFORM_SHA" "$DL/platform-28.zip"
fetch "$R8_JAR_URL" "$R8_JAR_SHA" "$DL/r8.jar"
fetch "$CC_JAR_URL" "$CC_JAR_SHA" "$DL/commons-compress.jar"
fetch "$XZ_JAR_URL" "$XZ_JAR_SHA" "$DL/xz.jar"

if [ ! -d "$DL/android-9" ]; then
  unzip -qo "$DL/platform-28.zip" -d "$DL"
fi
ANDROID_JAR="$DL/android-9/android.jar"

KOTLINC="${KOTLINC:-$DL/kotlinc/bin/kotlinc}"
if [ ! -x "$KOTLINC" ]; then
  if command -v kotlinc >/dev/null; then
    KOTLINC="$(command -v kotlinc)"
  else
    fetch "$KOTLIN_ZIP" "$KOTLIN_SHA" "$DL/kotlin.zip"
    [ -f "$DL/kotlinc/bin/kotlinc" ] || unzip -qo "$DL/kotlin.zip" -d "$DL"
    KOTLINC="$DL/kotlinc/bin/kotlinc"
  fi
fi
# Some filesystems (Android app storage, FUSE) drop the execute bit that the
# zip stored, and chmod is a no-op there. The compiler is a shell script, so
# running it through bash works either way.
KOTLINC_CMD=("$KOTLINC")
if [ ! -x "$KOTLINC" ]; then
  [ -f "$KOTLINC" ] || { echo "kotlinc not found at $KOTLINC" >&2; exit 1; }
  KOTLINC_CMD=(bash "$KOTLINC")
fi

# Containment rules are cheap to verify and expensive to get wrong: a hostile
# or accidental archive entry must not escape the rootfs or delete user data.
log "check: tar extractor containment"
KOTLINC="$KOTLINC" bash scripts/check-extractor.sh

rm -rf "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$BUILD/pkg"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$BUILD/pkg" "$BUILD/manifest"

# Gradle injects the namespace at build time, but aapt1 still needs the legacy
# package attribute in the manifest. Patch a copy instead of the source file.
MANIFEST="$APP/AndroidManifest.xml"
MERGED_MANIFEST="$BUILD/manifest/AndroidManifest.xml"
if grep -q 'package=' "$MANIFEST"; then
  cp "$MANIFEST" "$MERGED_MANIFEST"
else
  sed '0,/<manifest /s//<manifest package="dev.opencode.mobile" /' \
    "$MANIFEST" > "$MERGED_MANIFEST"
fi

log "aapt: compile resources + generate R.java"
aapt package -f -m \
  -J "$BUILD/gen" \
  -M "$MERGED_MANIFEST" \
  -S "$APP/res" \
  -I "$ANDROID_JAR" \
  --min-sdk-version 26 \
  --target-sdk-version 28

cat > "$BUILD/gen/dev/opencode/mobile/BuildConfig.java" <<JAVA
package dev.opencode.mobile;

public final class BuildConfig {
    public static final boolean DEBUG = $DEBUGGABLE;
    public static final String APPLICATION_ID = "dev.opencode.mobile";
    public static final String BUILD_TYPE = "$BUILD_TYPE";
    public static final String VERSION_NAME = "$VERSION_NAME";
    public static final int VERSION_CODE = $VERSION_CODE;
}
JAVA

log "javac: R + BuildConfig"
javac -nowarn -source 17 -target 17 \
  -classpath "$ANDROID_JAR" \
  -d "$BUILD/classes" \
  "$BUILD/gen/dev/opencode/mobile/R.java" \
  "$BUILD/gen/dev/opencode/mobile/BuildConfig.java"

log "kotlinc: app sources"
"${KOTLINC_CMD[@]}" -nowarn -jvm-target 17 \
  -classpath "$ANDROID_JAR:$DL/commons-compress.jar:$DL/xz.jar:$BUILD/classes" \
  -d "$BUILD/classes" \
  "$APP"/java/dev/opencode/mobile/*.kt

STDLIB=""
for candidate in \
  "$(dirname "$KOTLINC")/../lib/kotlin-stdlib.jar" \
  "$DL/kotlinc/lib/kotlin-stdlib.jar" \
  /usr/share/kotlin/lib/kotlin-stdlib.jar \
  /usr/lib/kotlin/kotlin-stdlib.jar; do
  if [ -f "$candidate" ]; then
    STDLIB="$candidate"
    break
  fi
done
# A system kotlinc can be installed without its runtime jar. The compiler zip is
# pinned anyway, so fall back to it instead of failing late in d8.
if [ -z "$STDLIB" ]; then
  fetch "$KOTLIN_ZIP" "$KOTLIN_SHA" "$DL/kotlin.zip"
  [ -d "$DL/kotlinc" ] || unzip -qo "$DL/kotlin.zip" -d "$DL"
  STDLIB="$DL/kotlinc/lib/kotlin-stdlib.jar"
fi
[ -f "$STDLIB" ] || { echo "kotlin-stdlib.jar not found" >&2; exit 1; }

log "d8: dex"
(cd "$BUILD/classes" && jar cf "$BUILD/classes.jar" .)
java -Xmx2g -cp "$DL/r8.jar" com.android.tools.r8.D8 \
  --release --min-api 26 --lib "$ANDROID_JAR" \
  --output "$BUILD/dex" \
  "$BUILD/classes.jar" "$STDLIB" "$DL/commons-compress.jar" "$DL/xz.jar"

AAPT_DEBUG=()
[ "$DEBUGGABLE" = "false" ] || AAPT_DEBUG=(--debug-mode)

log "aapt: package resources + assets"
aapt package -f \
  -M "$MERGED_MANIFEST" \
  -S "$APP/res" \
  -A "$APP/assets" \
  -I "$ANDROID_JAR" \
  -F "$BUILD/pkg/app-unsigned.apk" \
  --min-sdk-version 26 \
  --target-sdk-version 28 \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  "${AAPT_DEBUG[@]}" \
  -0 .xz

log "add dex + native libs"
cp "$BUILD/dex/classes.dex" "$BUILD/pkg/classes.dex"
rm -rf "$BUILD/pkg/lib"
mkdir -p "$BUILD/pkg/lib/arm64-v8a"
cp "$APP"/jniLibs/arm64-v8a/*.so "$BUILD/pkg/lib/arm64-v8a/"
(cd "$BUILD/pkg" && zip -q -X app-unsigned.apk classes.dex && zip -q -X -r app-unsigned.apk lib)

log "zipalign"
zipalign -f -p 4 "$BUILD/pkg/app-unsigned.apk" "$BUILD/pkg/app-aligned.apk"

# A stable signing key is what lets an APK update keep the app's data: a
# different key makes Android refuse `install -r`, and the only way forward is
# uninstall + fresh install, which deletes files/ (runtime, workspace, home).
# Keep the key outside build/ so `rm -rf build` cannot rotate it.
SIGNING_DIR="$PROJECT_DIR/signing"
KEYSTORE="$SIGNING_DIR/debug.keystore"
KEY_GENERATED=0
mkdir -p "$SIGNING_DIR"
if [ ! -f "$KEYSTORE" ] && [ -f "$BUILD/debug.keystore" ]; then
  log "adopt existing signing key from $BUILD/debug.keystore"
  cp -p "$BUILD/debug.keystore" "$KEYSTORE"
fi
if [ ! -f "$KEYSTORE" ]; then
  if [ "${ALLOW_NEW_KEY:-0}" != "1" ]; then
    cat >&2 <<MSG
ERROR: signing key not found: $KEYSTORE

The same key must sign every published APK, otherwise Android refuses the
update and the only way forward is uninstall + reinstall (which deletes the
runtime, workspace and guest home). Restore your backup of the key, or, only
for a brand-new install line, re-run with:

  ALLOW_NEW_KEY=1 scripts/build-apk.sh
MSG
    exit 1
  fi
  log "generate a new signing key (ALLOW_NEW_KEY=1)"
  keytool -genkeypair -v -keystore "$KEYSTORE" -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
  KEY_GENERATED=1
fi

# Android only accepts an update signed by the certificate that signed the
# installed APK. Check it here, not just "a keystore exists": a wrong backup or
# a stray ALLOW_NEW_KEY run would otherwise produce a valid APK that every
# existing user is unable to install without wiping their data.
EXPECTED_SIGNER_SHA256="2f31a74eec949c2141d1d2a1b4c17c054a29b1a62b71ba54d0a6f5abdc49f89a"
ACTUAL_SIGNER_SHA256="$(keytool -list -v -keystore "$KEYSTORE" -storepass android \
  -alias androiddebugkey 2>/dev/null \
  | sed -n 's/^[[:space:]]*SHA256: //p' | head -1 \
  | tr -d ':' | tr '[:upper:]' '[:lower:]')"
if [ "$KEY_GENERATED" -eq 0 ] && [ "$ACTUAL_SIGNER_SHA256" != "$EXPECTED_SIGNER_SHA256" ]; then
  cat >&2 <<MSG
ERROR: the signing key does not match the published certificate.

  expected: $EXPECTED_SIGNER_SHA256
  actual:   ${ACTUAL_SIGNER_SHA256:-<unreadable>}

Publishing with this key would make Android reject the update; the only way
forward would be uninstall + reinstall, which deletes the runtime, workspace
and guest home. Restore the key that signed the previous release. If this is a
deliberate new install line, update EXPECTED_SIGNER_SHA256 and accept that
existing installs cannot be updated.
MSG
  exit 1
fi
[ "$KEY_GENERATED" -eq 0 ] && log "signing key ok: $ACTUAL_SIGNER_SHA256"

log "apksigner"
mkdir -p "$(dirname "$OUT")"
apksigner sign \
  --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --min-sdk-version 26 \
  --out "$OUT" "$BUILD/pkg/app-aligned.apk"

log "verify"
if [ "$KEY_GENERATED" -eq 0 ] && ! apksigner verify --print-certs "$OUT" 2>/dev/null \
    | grep -q "SHA-256 digest: $EXPECTED_SIGNER_SHA256"; then
  echo "ERROR: $OUT is not signed by the expected certificate" >&2
  exit 1
fi
# commons-compress >= 1.26 links against commons-io, which is not bundled on
# Android: the app would die with "Failed resolution of
# Lorg/apache/commons/io/input/CountingInputStream". Keep 1.25.0 and fail fast
# if a future bump reintroduces the dependency.
if grep -qa 'Lorg/apache/commons/io' "$BUILD/pkg/classes.dex"; then
  echo "ERROR: classes.dex references commons-io (pin commons-compress 1.25.0)" >&2
  exit 1
fi
for pkg in 'Lkotlin/' 'Lorg/apache/commons/compress/' 'Lorg/tukaani/xz/'; do
  if ! grep -qa "$pkg" "$BUILD/pkg/classes.dex"; then
    echo "ERROR: classes.dex is missing $pkg" >&2
    exit 1
  fi
done
if [ "$DEBUGGABLE" = "false" ] && aapt dump badging "$OUT" | grep -q 'application-debuggable'; then
  echo "ERROR: release APK carries android:debuggable=\"true\"" >&2
  exit 1
fi
apksigner verify --min-sdk-version 26 --verbose "$OUT" | head -8
aapt dump badging "$OUT" | head -6

log "done"
ls -lh "$OUT"
echo "sha256: $(sha256sum "$OUT" | cut -d' ' -f1)"
