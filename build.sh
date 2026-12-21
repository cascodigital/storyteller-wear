#!/usr/bin/env bash
# Zero-Gradle builder for Storyteller Wear OS standalone client.
# Usage:
#   ./build.sh             -> dist/storyteller-watch.apk
#   ./build.sh provision   -> dist/storyteller-setup.apk (optional ADB credential helper)
set -euo pipefail

project=$(cd "$(dirname "$0")" && pwd)
[[ -f "$project/.buildenv" ]] && . "$project/.buildenv"

source_root="$project"
apk_name="storyteller-watch.apk"
if [[ ${1:-} == provision ]]; then
    source_root="$project/provision"
    apk_name="storyteller-setup.apk"
else
    for component in Main Player Download Books; do
        [[ -f "$source_root/src/com/cascodigital/storyteller/$component.java" ]] || {
            echo "Missing source file: $component.java" >&2
            exit 1
        }
    done
fi

[[ -n "${JAVA_HOME:-}" ]] && export PATH="$JAVA_HOME/bin:$PATH"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"

if [[ -z "${BUILD_TOOLS:-}" && -n "$sdk" && -d "$sdk/build-tools" ]]; then
    BUILD_TOOLS=$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)
fi
if [[ -z "${ANDROID_JAR:-}" && -n "$sdk" ]]; then
    ANDROID_JAR="$sdk/platforms/android-34/android.jar"
fi

bt="${BUILD_TOOLS:?Set BUILD_TOOLS or ANDROID_HOME}"
platform="${ANDROID_JAR:?Set ANDROID_JAR or ANDROID_HOME (API 34 platform required)}"
[[ -x "$bt/aapt2" ]] || { echo "aapt2 not found in $bt" >&2; exit 1; }
[[ -f "$platform" ]] || { echo "android.jar not found at $platform" >&2; exit 1; }

ks="${KEYSTORE:-$project/keys/sign.jks}"
kp="${KEYSTORE_PASS_FILE:-$project/keys/sign.pass}"
if [[ ! -f "$ks" ]]; then
    if [[ "${NEW_KEY:-0}" == "1" ]]; then
        mkdir -p "$(dirname "$ks")"
        head -c 24 /dev/urandom | base64 | tr -d '/+=\n' > "$kp"
        chmod 600 "$kp"
        keytool -genkeypair -keystore "$ks" -storepass "$(cat "$kp")" \
            -alias storyteller -keyalg RSA -keysize 2048 -validity 10000 \
            -dname "CN=Storyteller Wear" >/dev/null 2>&1
    else
        echo "Signing keystore not found at $ks." >&2
        echo "Restore your existing keystore or run with NEW_KEY=1 for a first install." >&2
        exit 1
    fi
fi

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
mkdir -p classes gen dex "$project/dist"

resources=()
if [[ -d "$source_root/res" ]]; then
    "$bt/aapt2" compile --dir "$source_root/res" -o resources.zip
    resources+=(resources.zip)
fi
"$bt/aapt2" link -o base.apk -I "$platform" --manifest "$source_root/AndroidManifest.xml" --java gen "${resources[@]}"

mapfile -d '' sources < <(find "$source_root/src" gen -type f -name '*.java' -print0)
bootcp="$platform"
[[ -f "$bt/core-lambda-stubs.jar" ]] && bootcp="$platform:$bt/core-lambda-stubs.jar"
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -bootclasspath "$bootcp" -d classes "${sources[@]}"
jar cf classes.jar -C classes .

if [[ -n "${R8_JAR:-}" && -f "${R8_JAR}" ]]; then
    java -cp "$R8_JAR" com.android.tools.r8.D8 --min-api 30 --lib "$platform" --output dex classes.jar
elif [[ -x "$bt/d8" ]]; then
    "$bt/d8" --min-api 30 --lib "$platform" --output dex classes.jar
elif [[ -f "$bt/lib/d8.jar" ]]; then
    java -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --min-api 30 --lib "$platform" --output dex classes.jar
else
    echo "Neither R8_JAR nor d8 found in $bt" >&2
    exit 1
fi

(cd dex && zip -q -0 ../base.apk classes*.dex)
"$bt/zipalign" -f 4 base.apk aligned.apk
"$bt/apksigner" sign --v4-signing-enabled false --ks "$ks" --ks-pass "file:$kp" --out signed.apk aligned.apk
"$bt/apksigner" verify signed.apk
install -m 0644 signed.apk "$project/dist/$apk_name"
echo "$project/dist/$apk_name"
