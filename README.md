# PyQuest for Android

A beginner Python game: follow the trail, write real Python, run it, earn XP, levels, streaks and trophies. Python runs right on the phone through Pyodide, which is bundled into the app at build time, so it works offline.

## Install on your phone

1. Open this repo's **Releases** page on your phone (in the GitHub app or a browser where you're signed in).
2. Under the newest release, tap **PyQuest.apk**.
3. Open the download. If Android asks, allow installs from that app (Chrome or GitHub), then tap **Install**.

Every push to `main` builds a new release. New versions install over the old one and keep your progress.

## How it's built

- `app/src/main/assets/pyquest/index.html` is the whole game: one self-contained page.
- `MainActivity.java` shows it full screen in a WebView. It serves the game from `https://appassets.androidplatform.net/assets/`, handles the status and navigation bars and the keyboard, and sends the phone's Back button to the game first.
- `.github/workflows/build.yml` downloads Pyodide 0.27.2 into the app, builds a release APK, and publishes it as a GitHub release.
- `app/sideload.keystore` is a debug-style signing key with the public password `android`. It's kept here on purpose so every build is signed the same way and can update the last one. It's fine for installing on your own phone, but use a private key if this ever goes to the Play Store.

## Build on a PC instead

Open the folder in Android Studio and press Run. Without the Pyodide step, the app downloads Python (about 10 MB) the first time you press Run in a mission.
