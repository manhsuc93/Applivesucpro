#!/usr/bin/env bash
set -euo pipefail

PROJECT_ROOT="${CM_BUILD_DIR:-$(cd "$(dirname "$0")/.." && pwd)}"
ANDROID_DIR="$PROJECT_ROOT/android"

# Flutter's Gradle settings require local.properties to identify the SDKs.
FLUTTER_BIN="$(python3 -c 'import os,shutil; p=shutil.which("flutter"); print(os.path.realpath(p) if p else "")')"
if [ -z "$FLUTTER_BIN" ]; then
  echo "ERROR: Flutter executable was not found on PATH."
  exit 1
fi
FLUTTER_ROOT="$(cd "$(dirname "$FLUTTER_BIN")/.." && pwd)"
{
  printf 'flutter.sdk=%s\n' "$FLUTTER_ROOT"
  if [ -n "${ANDROID_SDK_ROOT:-}" ]; then
    printf 'sdk.dir=%s\n' "$ANDROID_SDK_ROOT"
  elif [ -n "${ANDROID_HOME:-}" ]; then
    printf 'sdk.dir=%s\n' "$ANDROID_HOME"
  fi
} > "$ANDROID_DIR/local.properties"

WRAPPER_JAR="$ANDROID_DIR/gradle/wrapper/gradle-wrapper.jar"
WRAPPER_SCRIPT="$ANDROID_DIR/gradlew"

if [ ! -f "$WRAPPER_JAR" ] || [ ! -f "$WRAPPER_SCRIPT" ]; then
  echo "Gradle Wrapper is missing from source. Generating Gradle 8.12 wrapper..."
  if command -v gradle >/dev/null 2>&1; then
    GRADLE_CMD="$(command -v gradle)"
  else
    echo "System Gradle not found; downloading Gradle 8.12 to generate the wrapper."
    TEMP_GRADLE_DIR="${TMPDIR:-/tmp}/live-sucpro-gradle"
    mkdir -p "$TEMP_GRADLE_DIR"
    if [ ! -x "$TEMP_GRADLE_DIR/gradle-8.12/bin/gradle" ]; then
      curl --fail --location --silent --show-error \
        https://services.gradle.org/distributions/gradle-8.12-bin.zip \
        --output "$TEMP_GRADLE_DIR/gradle-8.12-bin.zip"
      unzip -q -o "$TEMP_GRADLE_DIR/gradle-8.12-bin.zip" -d "$TEMP_GRADLE_DIR"
    fi
    GRADLE_CMD="$TEMP_GRADLE_DIR/gradle-8.12/bin/gradle"
  fi
  "$GRADLE_CMD" -p "$ANDROID_DIR" wrapper --gradle-version 8.12 --distribution-type all
fi

if [ ! -f "$WRAPPER_JAR" ] || [ ! -f "$WRAPPER_SCRIPT" ]; then
  echo "ERROR: Gradle Wrapper generation did not produce gradlew and gradle-wrapper.jar."
  exit 1
fi

chmod +x "$WRAPPER_SCRIPT"
echo "Gradle Wrapper is ready."
