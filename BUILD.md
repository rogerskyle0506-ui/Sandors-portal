# Build Sandors Mirrorcast

Two standalone Android projects built with **AGP 9.5.0** (built-in Kotlin), **Gradle 9.9.4**, **JDK 21** (Java 17 bytecode target), and **Android SDK 36**:

- `SandorsSender` — Pixel 10 (`minSdk 29`, `targetSdk 36`, `compileSdk 36`).
- `SandorsReceiver` — Fire TV Stick on Fire OS 7 / 8 (`minSdk 28`, `targetSdk 28`, `compileSdk 36`).

## GitHub Actions (Automatic Unzip + Build)

1. Commit `.github/workflows/unzip-source.yml` and `.github/workflows/build-apks.yml`.
2. Upload `sandors-mirrorcast-v2.zip` to the repository root.
3. `unzip-source.yml` unpacks both Android folders, removes the zip, and immediately triggers `build-apks.yml`.
4. Download `sandors-sender` and `sandors-receiver` from **Actions -> Build Android APKs -> Artifacts**.

## Installing on Devices

- Uninstall any older Sandors Sender / Receiver APKs before installing a new GitHub Actions build (different debug signing keys).
- **Fire Stick:** Enable Developer Options -> ADB Debugging & Apps from Unknown Sources, then:
  ```bash
  adb connect <STICK_IP>:5555
  adb install -r sandors-receiver-debug.apk
  ```
  Launch **Sandors Receiver** once so it registers its background/boot listener.
- **Pixel 10:** Install `sandors-sender-debug.apk`, grant Notifications and Audio Capture (optional—needed only for system audio; video works either way), add the **Sandors** Quick Settings tile, scan, enter the 4-digit TV PIN, and approve screen capture.
