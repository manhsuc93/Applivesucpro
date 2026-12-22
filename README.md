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

Do not upload an extra enclosing `Applivesucpro-main/` folder.

## Codemagic workflows

- `live-sucpro-both-test`: builds a debug-signed Android release APK and an **unsigned** iOS IPA on a macOS M2 build machine.
- `live-sucpro-apk`: builds the Android test APK on Linux.
- `live-sucpro-apk-signed`: builds an Android APK signed with the Codemagic Android keystore reference `livecast_keystore`. Upload your own permanent keystore before selecting this workflow.
- `live-sucpro-ios-unsigned`: builds an unsigned iOS IPA. It cannot be installed directly on a physical iPhone.

## Android signing

The first test APK uses the Android debug key when no permanent keystore is configured. For future production updates, upload the original permanent keystore to Codemagic as `livecast_keystore`. Do not generate a replacement if an existing published app must be updated with the same signing identity.

## iOS signing

An unsigned IPA is only a build artifact; it is not installable directly on an iPhone. Installing on a physical iPhone requires a valid Apple development signing identity and provisioning profile. A free Apple ID can be used for limited personal development through Xcode, but does not provide normal distribution signing or TestFlight.

## Gradle Wrapper

The source archive does not need to contain a prebuilt Gradle Wrapper JAR. Each Codemagic workflow runs `scripts/ensure_gradle_wrapper.sh` before Flutter invokes Gradle. The script checks that the repository has `android/`, writes the machine-specific `android/local.properties`, then uses installed Gradle or downloads Gradle 8.12 to generate the wrapper.

## Build

In Codemagic, connect the GitHub repository, select the workflow, and start a build. For the first run, choose `live-sucpro-both-test` if you want both Android and iOS build artifacts.
