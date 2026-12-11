# Publishing an Android update (sideloaded build)

The `sideload` flavor (default) checks GitHub releases for a newer build; the `play` flavor has no updater
and no `REQUEST_INSTALL_PACKAGES` permission. Constants live in
`app/src/main/kotlin/com/arcticlauncher/android/update/UpdateConfig.kt`.

## How the app finds an update

1. `GET https://api.github.com/repos/brksfrb/arctic-launcher/releases?per_page=30`
2. Newest non-draft, non-prerelease release whose tag is `android-vX.Y.Z` (other tags, like the desktop's, are ignored).
3. That release's asset `latest.json` (`{versionCode, versionName, url, sha256, notes}`).
4. If `versionCode` > the installed one: dialog, download, sha256 check, signing-certificate check
   (must equal the installed app's), then a PackageInstaller session.

A private repo, a 404 or being offline is silent on launch (checks run at most every 6 hours) and shows a
short message on Settings > Check for updates. The repository must be public (or the assets reachable
without a login) for the app to see releases.

## Publish

1. Bump Android’s `versionName` and `versionCode` in `app/build.gradle.kts`. Use major*10000 + minor*100 + patch
   (0.6.18 -> 618) and increase the code with every update. Android-only updates can advance independently of Cargo.
2. Build the release APK, signed with the release keystore (env vars or untracked `android/keystore.properties`:
   `ARCTIC_KEYSTORE`, `ARCTIC_KEYSTORE_PASSWORD`, `ARCTIC_KEY_ALIAS`, `ARCTIC_KEY_PASSWORD`):
   `cd android && ./gradlew clean assembleSideloadRelease`
   -> `app/build/outputs/apk/sideload/release/app-sideload-release.apk`
3. Copy it to `arctic-android.apk`, then `sha256sum arctic-android.apk`.
4. Write `latest.json`:
   ```json
   {
     "versionCode": 618,
     "versionName": "0.6.18",
     "url": "https://github.com/brksfrb/arctic-launcher/releases/download/android-v0.6.18/arctic-android.apk",
     "sha256": "<64 hex chars from step 3>",
     "notes": "What changed, one or two lines."
   }
   ```
   `url` must be https and the APK's own versionCode must equal `versionCode`.
5. Create a GitHub release tagged `android-v0.6.18` (not a draft, not a pre-release) with the two assets
   `arctic-android.apk` and `latest.json`.

## The keystore must never change

Android only installs an update signed with the same certificate, and the app refuses downloads signed
differently. Keep the keystore (and its password) outside the repo; `*.jks` and `keystore.properties` are
git-ignored. Release certificate SHA-256:
`76:08:85:0C:1B:11:4B:B0:1B:4F:8D:B6:60:E5:4F:03:C9:A6:8D:3C:4F:2E:81:9F:78:67:68:84:F6:BC:3C:DE`

Builds signed with an older (debug) key cannot be updated in place; uninstall them once.
