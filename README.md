# Live Sucpro – Codemagic build

Flutter app with native Android/iOS live-streaming code.

## Repository layout

Keep these items directly at the GitHub repository root:
- `android/`
- `ios/`
- `lib/`
- `scripts/`
- `pubspec.yaml`
- `codemagic.yaml`

Do not upload an extra enclosing source folder.

## Which workflow should I choose?

- **`live-sucpro-both-test`**: choose this first to build both Android and iOS on `mac_mini_m2` (Mac mini M2). It creates:
  - `Live_Sucpro_test.apk` – Android test APK (debug-key signed).
  - `Live_Sucpro_unsigned.ipa` – iOS unsigned IPA artifact.
- **`live-sucpro-apk`**: Android-only on `linux_x2`; use only if you want to build Android separately and your Codemagic plan permits that machine.
- **`live-sucpro-apk-signed`**: Android signed release APK; requires your own permanent Android keystore configured in Codemagic with reference `livecast_keystore`.
- **`live-sucpro-ios-unsigned`**: iOS unsigned IPA on `mac_mini_m2`.

## Important iPhone installation note

`Live_Sucpro_unsigned.ipa` is an unsigned build artifact. It is **not installable directly** on a physical iPhone. Installing on a physical iPhone requires a valid Apple development signing identity and provisioning profile. A free Apple ID does not provide normal Ad Hoc distribution or TestFlight signing. This workflow produces the IPA file for build verification, not a ready-to-install iPhone package.

## Android signing note

The Android test APK is signed with the standard debug key when no permanent keystore is configured. It is suitable for testing, but it is not a production release signing identity. If an already-published app must be updated, keep and use its original keystore; do not replace it.

## Gradle Wrapper

The source archive does not include `android/gradlew` or `gradle-wrapper.jar`. Each workflow runs `scripts/ensure_gradle_wrapper.sh` before building Android. The script writes machine-specific `android/local.properties` and prepares Gradle 8.12 if the wrapper is absent.

## Start the first build

In Codemagic, select **`live-sucpro-both-test`** and start the build. Its build machine is `mac_mini_m2`. If Codemagic reports that this machine is unavailable for your billing plan, the build cannot start until the plan/instance access is resolved; changing Dart or Gradle source files will not fix that account-level restriction.
