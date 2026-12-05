#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

VARIANT="${1:-debug}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"

if [[ "$VARIANT" == "release" ]]; then
  ./gradlew --console=plain testDebugUnitTest assembleRelease
else
  ./gradlew --console=plain testDebugUnitTest assembleDebug
fi
ls -lh "$ROOT/app/build/outputs/apk/$VARIANT/"*.apk
