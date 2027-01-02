# Safelight (Android)

Tom's film camera app for Android (package `dev.spektracam`). The permanent signing key `app/spektracam.jks` is NOT in this repository (it is public). Put the key at `app/spektracam.jks` to build locally; GitHub Actions gets it from the secret `SAFELIGHT_KEYSTORE_B64` (base64 of the file). Every build must be signed with it so it installs over the last one.

## Releases and in-app updates

**How builds are published now:** `tools/publish-apk.sh <signed.apk> <versionName> <versionCode> RELEASE-NOTES.md` rewrites the `apk` branch with `latest.json` and the APK in parts under 45 MB. The app reads that branch. Run it after every build (it force-pushes only the `apk` branch).

**Also:** on every push to main the workflow `.github/workflows/android-release.yml`: it reads `versionName` from `app/build.gradle.kts`; if there is no release `android-<versionName>` yet, it builds `:app:assembleRelease`, checks the signer (SHA-256 `fe15f64e…`) and publishes a release with `Safelight-<versionName>.apk` and `RELEASE-NOTES.md` as its text. A push without a version bump does nothing.

The app (Settings › App › Updates) reads the `apk` branch and these releases (no token needed while the repository is public), downloads the newest APK and installs it over the running version.

To ship a build: bump `versionCode`/`versionName` (and `MainActivity.VERSION`), write `RELEASE-NOTES.md`, build and test, commit and push the source, then run `tools/publish-apk.sh`.

## Build locally

`./gradlew :app:assembleRelease` with an Android SDK (compileSdk 35) in `local.properties`.

## The computer app (`desktop/`)

Develops the phone's photos on Windows, Mac or Linux over a shared NAS folder. It is a separate Gradle build that compiles the phone's own developing files (the list `engine` in `desktop/build.gradle.kts`), so both give the same picture. None of those files may use Android beyond the small stand-ins in `desktop/src/main/kotlin/stub`.

- Run: `cd desktop && gradle run` (Java 21). Tests: `gradle test`. Without a window: `Safelight --once <folder>`.
- The folder's layout is in `WorkFolder.kt`, the settings file that travels with each photo in `ComputerJob.kt`.
- `.github/workflows/desktop-release.yml` builds the installers and publishes them as release `desktop-<versionName>` when something the computer app is made of changed.
