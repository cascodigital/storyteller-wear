# storyteller-wear

Standalone Wear OS audiobook client for Storyteller 2.x with sentence-level Readium position sync across e-readers and mobile devices.

![License](https://img.shields.io/badge/license-MIT-blue) ![Java](https://img.shields.io/badge/java-8%20%7C%20Android%20API%2030--34-orange) ![Status](https://img.shields.io/badge/status-active-green)

![storyteller-wear catalog and player screens on a Galaxy Watch6 Classic](media/preview.png)

## Overview

Storyteller aligns EPUB ebooks with audiobooks using EPUB 3 Media Overlays (SMIL) so readers can switch between reading text and listening to audio at the exact sentence. The official Storyteller mobile app is built with React Native for phones and tablets and does not run on Wear OS smartwatches. `storyteller-wear` is a dependency-free native Android client (`~80 KB` APK) designed for round Wear OS screens, allowing users to download selected readaloud books over Wi-Fi, leave their phone behind, listen offline over Bluetooth headphones, and synchronize exact sentence positions back to the Storyteller server.

## Features

- List aligned Storyteller 2.x readaloud books alongside watch free space and per-book download sizes.
- Download and delete individual books manually on the watch with cancellable transfers and two-tap delete confirmation.
- Index EPUB 3 SMIL Media Overlays locally into SQLite (`sentences.db`) for offline sentence-to-timestamp mapping.
- Play audiobooks offline with screen off via a foreground `MediaSession` service, Bluetooth earbud skip gestures (`-15s` / `+30s`), and automatic pause on headset disconnect.
- Control media volume directly with the physical rotating crown or bezel on the playback screen while keeping rotary list scrolling on the catalog screen.
- Adjust speech playback speed (`1.0x` to `2.0x`) without pitch distortion.
- Synchronize sentence-level Readium locators (`fragments`, `cssSelector`, `progression`, `totalProgression`) compatible with Storyteller mobile clients and `storytellersync.koplugin` for KOReader.
- Provision server URL and Bearer token headlessly over ADB to avoid typing long credentials on a watch keyboard.

## How it works

The client communicates directly with a self-hosted Storyteller 2.x API (`/api/token`, `/api/v2/books`, `/api/v2/books/<uuid>/files?format=readaloud`, and `/api/v2/books/<uuid>/positions`). When a book is downloaded, `Books.java` streams the readaloud EPUB container, parses `META-INF/container.xml`, the OPF spine, and each SMIL overlay, writes audio tracks to app-private storage, and builds an indexed SQLite database mapping `(href, fragment)` sentence spans to `(track, millisecond)` offsets and synthetic Readium page numbers.

```mermaid
flowchart LR
    Server["Storyteller 2.x API"] <-->|"GET / POST positions (Readium locator)"| Player["Player Service (MediaSession)"]
    Server -->|"GET readaloud EPUB"| Download["Download Service"]
    Download -->|"Extract audio + parse SMIL"| DB[("SQLite sentences.db + local tracks")]
    DB --> Player
    UI["Round Wear OS UI + Rotary Volume"] <--> Player
    UI --> Download
```

Conflict resolution follows Storyteller's timestamp semantics: when playback starts or **Sync** is pressed, the watch pulls the remote locator if its Unix millisecond timestamp is newer than the local checkpoint, or pushes the local sentence locator if the watch was played offline more recently.

## Requirements

- Wear OS 3.0 or newer smartwatch (`minSdkVersion 30`, `targetSdkVersion 34`).
- Self-hosted Storyteller 2.x server reachable over Wi-Fi (`http://` or `https://`) for catalog sync, book downloads, and position updates.
- Build host on Linux or macOS with:
  - JDK 11+ (compiles Java 8 bytecode)
  - Android SDK Build-Tools 34+ (`aapt2`, `d8` or standalone `r8.jar`, `zipalign`, `apksigner`)
  - Android API 34 platform (`android.jar`)
  - `adb` (Android Platform-Tools) for wireless installation

## Quick start

1. Clone the repository and configure your Android SDK path:
   ```bash
   git clone https://github.com/cascodigital/storyteller-wear.git
   cd storyteller-wear
   export ANDROID_HOME="$HOME/Android/Sdk"
   ```
2. Build and sign the Wear OS APK (pass `NEW_KEY=1` on the first build to generate a local signing key in `keys/sign.jks`):
   ```bash
   NEW_KEY=1 ./build.sh
   ```
3. Pair and connect to your watch over Wireless Debugging, then install the APK:
   ```bash
   adb pair <WATCH_IP>:<PAIRING_PORT> <PAIRING_CODE>
   adb connect <WATCH_IP>:<CONNECT_PORT>
   adb -s <WATCH_IP>:<CONNECT_PORT> install -r dist/storyteller-watch.apk
   ```
4. Launch the app on the watch (or verify from the host):
   ```bash
   adb -s <WATCH_IP>:<CONNECT_PORT> shell am start -n com.cascodigital.storyteller/.Main
   ```

## Configuration

Build overrides can be exported in the environment or placed in an optional gitignored `.buildenv` file in the project root:

| Variable / key | Required | Default | Description |
|---|---|---|---|
| `ANDROID_HOME` | Yes (unless `BUILD_TOOLS` and `ANDROID_JAR` are set) | — | Root directory of the Android SDK |
| `BUILD_TOOLS` | No | Latest version under `$ANDROID_HOME/build-tools` | Path containing `aapt2`, `d8`, `zipalign`, and `apksigner` |
| `ANDROID_JAR` | No | `$ANDROID_HOME/platforms/android-34/android.jar` | Android API 34 platform jar |
| `R8_JAR` | No | Uses `$BUILD_TOOLS/d8` | Optional path to a standalone `r8.jar` for D8 dexing |
| `JAVA_HOME` | No | System `PATH` JDK | JDK installation directory |
| `KEYSTORE` | No | `./keys/sign.jks` | Signing keystore path |
| `KEYSTORE_PASS_FILE` | No | `./keys/sign.pass` | File containing the keystore password |
| `NEW_KEY` | No | `0` | Set to `1` on first build to generate `KEYSTORE` and `KEYSTORE_PASS_FILE` |

## Usage

### Signing in on the watch

Open **Storyteller** on the watch, tap **Connect to server**, enter your server URL (for example `https://storyteller.example.com` or `http://198.51.100.10:8001`), username, and password, and tap **Sign in**. Only books whose readaloud status is `ALIGNED` are listed. Nothing is downloaded automatically; open a book and tap **Download** to store it offline, or scroll down and double-tap **Delete** when finished to reclaim watch storage.

### Optional headless provisioning via ADB

To configure the server URL and Bearer token from a computer instead of typing on the watch keyboard, build and run the instrumentation helper:

```bash
./build.sh provision
adb -s <WATCH_IP>:<CONNECT_PORT> install -r dist/storyteller-setup.apk

TOKEN=$(curl -fsSL -X POST "https://storyteller.example.com/api/token" \
  -d "username=YOUR_USER&password=YOUR_PASSWORD" | python3 -c "import sys,json; print(json.load(sys.stdin)['access_token'])")

adb -s <WATCH_IP>:<CONNECT_PORT> shell am instrument -w \
  -e server "https://storyteller.example.com" \
  -e token "$TOKEN" \
  com.cascodigital.storyteller.setup/.Setup

adb -s <WATCH_IP>:<CONNECT_PORT> uninstall com.cascodigital.storyteller.setup
```

### Localization

The UI ships with English (`res/values/strings.xml`) as default and Portuguese (`res/values-pt/strings.xml`) activated automatically when the watch system locale is Portuguese.

## Limitations

- Requires books aligned as EPUB 3 readaloud packages (`ALIGNED` status) in Storyteller 2.x; audio-only books without SMIL Media Overlays are excluded.
- Downloads the full readaloud EPUB archive over Wi-Fi before extracting tracks and discarding the temporary ZIP, so free watch storage must exceed the archive size plus at least 32 MB of headroom during installation.
- Designed for audio playback on Wear OS; it does not render ebook text on the watch display.

## License

MIT — see [LICENSE](LICENSE).
