#!/usr/bin/env bash
# Builds a signed, installable APK without Android Studio / Gradle.
#
# Uses only tools that exist for linux/arm64:
#   kotlinc  – Kotlin compiler (JVM)
#   aapt     – resource compiler (Ubuntu package "aapt")
#   d8 (r8)  – dexer (pure Java)
#   zipalign, apksigner, keytool
#
# Output: build/opencode-mobile-debug.apk
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BUILD="${BUILD_DIR:-$PROJECT_DIR/build/apk}"
DL="$BUILD/dl"
OUT="$PROJECT_DIR/build/opencode-mobile-debug.apk"

ANDROID_PLATFORM_ZIP="https://dl.google.com/android/repository/platform-28_r06.zip"
KOTLIN_ZIP="https://github.com/JetBrains/kotlin/releases/download/v2.0.21/kotlin-compiler-2.0.21.zip"
R8_JAR_URL="https://dl.google.com/dl/android/maven2/com/android/tools/r8/8.13.25/r8-8.13.25.jar"
CC_JAR_URL="https://repo1.maven.org/maven2/org/apache/commons/commons-compress/1.25.0/commons-compress-1.25.0.jar"
XZ_JAR_URL="https://repo1.maven.org/maven2/org/tukaani/xz/1.10/xz-1.10.jar"

log() { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }

for t in java javac aapt zipalign apksigner keytool zip unzip curl; do
  command -v "$t" >/dev/null || { echo "missing: $t (apt install aapt apksigner zipalign openjdk-17-jdk)" >&2; exit 1; }
done

mkdir -p "$DL"

fetch() { # url dest
  [ -f "$2" ] || curl -fsSL --retry 3 --max-time 1200 -o "$2.part" "$1" && { [ -f "$2" ] || mv "$2.part" "$2"; }
}

fetch "$ANDROID_PLATFORM_ZIP" "$DL/platform-28.zip"
fetch "$R8_JAR_URL" "$DL/r8.jar"
fetch "$CC_JAR_URL" "$DL/commons-compress.jar"
fetch "$XZ_JAR_URL" "$DL/xz.jar"

if [ ! -d "$DL/android-9" ]; then
  unzip -qo "$DL/platform-28.zip" -d "$DL"
fi
ANDROID_JAR="$DL/android-9/android.jar"

KOTLINC="${KOTLINC:-$DL/kotlinc/bin/kotlinc}"
if [ ! -x "$KOTLINC" ]; then
  if command -v kotlinc >/dev/null; then
    KOTLINC="$(command -v kotlinc)"
  else
    fetch "$KOTLIN_ZIP" "$DL/kotlin.zip"
    unzip -qo "$DL/kotlin.zip" -d "$DL"
    KOTLINC="$DL/kotlinc/bin/kotlinc"
  fi
fi

APP="$PROJECT_DIR/app/src/main"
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

cat > "$BUILD/gen/dev/opencode/mobile/BuildConfig.java" <<'JAVA'
package dev.opencode.mobile;

public final class BuildConfig {
    public static final boolean DEBUG = true;
    public static final String APPLICATION_ID = "dev.opencode.mobile";
    public static final String BUILD_TYPE = "debug";
    public static final String VERSION_NAME = "0.1.0";
    public static final int VERSION_CODE = 1;
}
JAVA

log "javac: R + BuildConfig"
javac -nowarn -source 17 -target 17 \
  -classpath "$ANDROID_JAR" \
  -d "$BUILD/classes" \
  "$BUILD/gen/dev/opencode/mobile/R.java" \
  "$BUILD/gen/dev/opencode/mobile/BuildConfig.java"

log "kotlinc: app sources"
"$KOTLINC" -nowarn -jvm-target 17 \
  -classpath "$ANDROID_JAR:$DL/commons-compress.jar:$DL/xz.jar:$BUILD/classes" \
  -d "$BUILD/classes" \
  "$APP"/java/dev/opencode/mobile/*.kt

STDLIB="$(dirname "$KOTLINC")/../lib/kotlin-stdlib.jar"
[ -f "$STDLIB" ] || STDLIB="$DL/kotlinc/lib/kotlin-stdlib.jar"
[ -f "$STDLIB" ] || { echo "kotlin-stdlib.jar not found" >&2; exit 1; }

log "d8: dex"
(cd "$BUILD/classes" && jar cf "$BUILD/classes.jar" .)
java -Xmx2g -cp "$DL/r8.jar" com.android.tools.r8.D8 \
  --release --min-api 26 --lib "$ANDROID_JAR" \
  --output "$BUILD/dex" \
  "$BUILD/classes.jar" "$STDLIB" "$DL/commons-compress.jar" "$DL/xz.jar"

log "aapt: package resources + assets"
aapt package -f \
  -M "$MERGED_MANIFEST" \
  -S "$APP/res" \
  -A "$APP/assets" \
  -I "$ANDROID_JAR" \
  -F "$BUILD/pkg/app-unsigned.apk" \
  --min-sdk-version 26 \
  --target-sdk-version 28 \
  --version-code 1 \
  --version-name 0.1.0 \
  --debug-mode \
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
mkdir -p "$SIGNING_DIR"
if [ ! -f "$KEYSTORE" ] && [ -f "$BUILD/debug.keystore" ]; then
  log "adopt existing signing key from $BUILD/debug.keystore"
  cp -p "$BUILD/debug.keystore" "$KEYSTORE"
fi
if [ ! -f "$KEYSTORE" ]; then
  log "generate debug keystore"
  keytool -genkeypair -v -keystore "$KEYSTORE" -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

log "apksigner"
mkdir -p "$(dirname "$OUT")"
apksigner sign \
  --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --min-sdk-version 26 \
  --out "$OUT" "$BUILD/pkg/app-aligned.apk"

log "verify"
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
apksigner verify --min-sdk-version 26 --verbose "$OUT" | head -8
aapt dump badging "$OUT" | head -6

log "done"
ls -lh "$OUT"
echo "sha256: $(sha256sum "$OUT" | cut -d' ' -f1)"
