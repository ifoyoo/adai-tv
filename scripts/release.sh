#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ADB="$ANDROID_HOME/platform-tools/adb"

cd "$ROOT_DIR"
./gradlew assembleRelease --no-daemon

APK="$ROOT_DIR/app/build/outputs/apk/release/app-release.apk"
"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify "$APK"
ls -lh "$APK"

if [ -z "${DEPLOY_HOST:-}" ] && [ -f "$ROOT_DIR/signing.properties" ]; then
    DEPLOY_HOST="$(grep -E '^deployHost=' "$ROOT_DIR/signing.properties" | head -n1 | cut -d= -f2- || true)"
fi

if [ -n "${DEPLOY_HOST:-}" ]; then
    echo "==> Uploading to ${DEPLOY_HOST}:/srv/www/adai-tv.apk ..."
    scp -o BatchMode=yes "$APK" "${DEPLOY_HOST}:/srv/www/adai-tv.apk"
    ssh -o BatchMode=yes "$DEPLOY_HOST" 'chmod 644 /srv/www/adai-tv.apk'
fi

if [ -n "${1:-}" ]; then
    echo "==> Installing via ADB to $1 ..."
    "$ADB" connect "$1"
    "$ADB" -s "$1" install -r "$APK"
    "$ADB" -s "$1" shell am start -n com.adai.tv/.ui.MainActivity
fi
echo "Done."
