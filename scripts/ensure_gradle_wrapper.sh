#!/usr/bin/env bash
set -euo pipefail

# Run from the repository root (Codemagic sets CM_BUILD_DIR to that directory).
PROJECT_ROOT="${CM_BUILD_DIR:-$(cd "$(dirname "$0")/.." && pwd)}"
ANDROID_DIR="$PROJECT_ROOT/android"

if [ ! -d "$ANDROID_DIR" ]; then
  echo "ERROR: Android project folder was not found: $ANDROID_DIR"
  echo "Expected repository layout: android/, ios/, lib/, pubspec.yaml, codemagic.yaml"
  exit 1
fi
if [ ! -f "$ANDROID_DIR/settings.gradle" ] || [ ! -f "$ANDROID_DIR/app/build.gradle" ]; then
  echo "ERROR: Android project is incomplete. Expected android/settings.gradle and android/app/build.gradle."
  exit 1
fi

FLUTTER_BIN="$(python3 -c 'import os,shutil; p=shutil.which("flutter"); print(os.path.realpath(p) if p else "")')"
if [ -z "$FLUTTER_BIN" ]; then
  echo "ERROR: Flutter executable was not found on PATH."
  exit 1
fi
FLUTTER_ROOT="$(cd "$(dirname "$FLUTTER_BIN")/.." && pwd)"
mkdir -p "$ANDROID_DIR/gradle/wrapper"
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
WRAPPER_VERSION="9.3.1"

if [ ! -s "$WRAPPER_JAR" ] || [ ! -s "$WRAPPER_SCRIPT" ]; then
  echo "Gradle Wrapper is absent; preparing Gradle $WRAPPER_VERSION."
  if command -v gradle >/dev/null 2>&1; then
    GRADLE_CMD="$(command -v gradle)"
  else
    echo "System Gradle not found; downloading Gradle $WRAPPER_VERSION."
    TEMP_GRADLE_DIR="${TMPDIR:-/tmp}/live-sucpro-gradle"
    mkdir -p "$TEMP_GRADLE_DIR"
    if [ ! -x "$TEMP_GRADLE_DIR/gradle-$WRAPPER_VERSION/bin/gradle" ]; then
      curl --fail --location --retry 3 --retry-delay 2 \
        "https://services.gradle.org/distributions/gradle-$WRAPPER_VERSION-bin.zip" \
        --output "$TEMP_GRADLE_DIR/gradle-$WRAPPER_VERSION-bin.zip"
      unzip -q -o "$TEMP_GRADLE_DIR/gradle-$WRAPPER_VERSION-bin.zip" -d "$TEMP_GRADLE_DIR"
    fi
    GRADLE_CMD="$TEMP_GRADLE_DIR/gradle-$WRAPPER_VERSION/bin/gradle"
  fi
  "$GRADLE_CMD" --no-daemon -p "$ANDROID_DIR" wrapper \
    --gradle-version "$WRAPPER_VERSION" --distribution-type all
fi

if [ ! -s "$WRAPPER_JAR" ] || [ ! -s "$WRAPPER_SCRIPT" ]; then
  echo "ERROR: Wrapper generation did not produce android/gradlew and android/gradle/wrapper/gradle-wrapper.jar."
  exit 1
fi
chmod +x "$WRAPPER_SCRIPT"
if ! grep -q "gradle-$WRAPPER_VERSION-all.zip" "$ANDROID_DIR/gradle/wrapper/gradle-wrapper.properties"; then
  echo "ERROR: Gradle Wrapper distribution does not match the configured Gradle $WRAPPER_VERSION."
  exit 1
fi
echo "Gradle Wrapper ready: Gradle $WRAPPER_VERSION."
