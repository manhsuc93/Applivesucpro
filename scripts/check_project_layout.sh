#!/usr/bin/env bash
set -euo pipefail

ROOT="${CM_BUILD_DIR:-$(cd "$(dirname "$0")/.." && pwd)}"
cd "$ROOT"

required=(
  codemagic.yaml
  pubspec.yaml
  android/settings.gradle
  android/app/build.gradle
  ios/Runner.xcodeproj/project.pbxproj
  ios/Runner/Base.lproj/Main.storyboard
  ios/Runner/Base.lproj/LaunchScreen.storyboard
  lib/main.dart
)
for item in "${required[@]}"; do
  if [ ! -e "$item" ]; then
    echo "ERROR: Required project item is missing at repository root: $item"
    echo "Upload the CONTENTS of the source ZIP to the GitHub repository root; do not upload an enclosing folder."
    exit 1
  fi
done

echo "Project layout OK at: $ROOT"
