#!/bin/bash
# macOS / Linux twin of build_apk.ps1: unit tests, resources, javac, d8, package, sign.
# Usage:  android/build_apk.sh [--install] [--device <serial>]
# Needs the Android SDK (ANDROID_HOME or ~/Library/Android/sdk) with platforms/android-34
# and a build-tools version, plus a JDK (javac, keytool). No Gradle.
set -euo pipefail

root="$(cd "$(dirname "$0")" && pwd)"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
bt="$(ls -d "$sdk"/build-tools/*/ | sort -V | tail -1)"
bt="${bt%/}"
android_jar="$sdk/platforms/android-34/android.jar"
adb="$sdk/platform-tools/adb"
out="$root/build"
install=0
device=""
while [ $# -gt 0 ]; do
    case "$1" in
        --install) install=1 ;;
        --device) device="$2"; shift ;;
        *) echo "unknown option $1" >&2; exit 2 ;;
    esac
    shift
done

rm -rf "$out"
mkdir -p "$out/res" "$out/gen" "$out/classes" "$out/test-classes" "$out/dex"

echo "== 1. Unit tests (plain Java)"
logic=()
for f in MotionProcessor Packet World AirMouse AccelTools SteeringWheel GravityFilter VoiceLevel Notes PitchTracker SliceMath Melody FlickAim; do logic+=("$root/src/com/milo/motion/$f.java"); done
javac -encoding UTF-8 -d "$out/test-classes" "${logic[@]}" "$root/test/MotionTest.java"
java -cp "$out/test-classes" MotionTest

echo "== 2. Images"
[ -f "$root/res/drawable/banner.png" ] || { echo "res/drawable/banner.png missing (python tools/make_logo.py makes it)" >&2; exit 1; }

echo "== 3. Resources (aapt2)"
"$bt/aapt2" compile --dir "$root/res" -o "$out/res/res.zip"
"$bt/aapt2" link -o "$out/base.apk" -I "$android_jar" --manifest "$root/AndroidManifest.xml" \
    --java "$out/gen" --min-sdk-version 29 --target-sdk-version 34 "$out/res/res.zip"

echo "== 4. Compile Java"
srcs=()
while IFS= read -r f; do srcs+=("$f"); done < <(find "$root/src" "$out/gen" -name '*.java')
javac -encoding UTF-8 --release 11 -Xlint:-options -classpath "$android_jar" -d "$out/classes" "${srcs[@]}"

echo "== 5. Dex (d8)"
classes=()
while IFS= read -r f; do classes+=("$f"); done < <(find "$out/classes" -name '*.class')
"$bt/d8" --release --min-api 29 --lib "$android_jar" --output "$out/dex" "${classes[@]}"

echo "== 6. Package"
cp "$out/base.apk" "$out/unaligned.apk"
(cd "$out/dex" && zip -q -j "$out/unaligned.apk" classes.dex)
# Retro games (PS1/SEGA emulator) native libraries, imported by tools/import_retro.ps1
if [ -d "$root/jniLibs" ]; then
    rm -rf "$out/lib" && mkdir -p "$out/lib" && cp -r "$root/jniLibs/." "$out/lib/"
    (cd "$out" && zip -q -r "$out/unaligned.apk" lib)
fi
"$bt/zipalign" -f -p 4 "$out/unaligned.apk" "$out/aligned.apk"

echo "== 7. Sign"
ks="$HOME/.android/debug.keystore"
if [ ! -f "$ks" ]; then
    mkdir -p "$(dirname "$ks")"
    keytool -genkeypair -keystore "$ks" -storepass android -alias androiddebugkey -keypass android \
        -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
fi
apk="$root/MiloMotion.apk"
"$bt/apksigner" sign --ks "$ks" --ks-pass pass:android --key-pass pass:android \
    --ks-key-alias androiddebugkey --out "$apk" "$out/aligned.apk"
"$bt/apksigner" verify "$apk"
echo "APK OK: $apk ($(stat -f%z "$apk" 2>/dev/null || stat -c%s "$apk") bytes)"

if [ "$install" = 1 ]; then
    sel=()
    [ -n "$device" ] && sel=(-s "$device")
    "$adb" "${sel[@]}" install -r -g "$apk"
    "$adb" "${sel[@]}" shell am start -n com.milo.motion/.MainActivity
    echo "Installed and launched."
fi
