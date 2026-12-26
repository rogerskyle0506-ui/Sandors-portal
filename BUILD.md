# Build Sandors Mirrorcast (v3.0.0)

Two standalone Android projects built with **AGP 9.5.0** (built-in Kotlin), **Gradle 9.9.4**, **JDK 21** (Java 17 bytecode), and **Android SDK 36**:

- `SandorsSender` — Google Pixel 10 (`minSdk 29`, `targetSdk 36`, `compileSdk 36`).
- `SandorsReceiver` — Amazon Fire TV Stick on Fire OS 7 / 8 (`minSdk 28`, `targetSdk 28`, `compileSdk 36`).

## Local Build

```bash
cd SandorsSender && ./gradlew assembleDebug
cd ../SandorsReceiver && ./gradlew assembleDebug
```

## Installing on Devices

- Uninstall any older Sandors Sender or Receiver APKs signed with a different debug key first.
- **Fire TV Stick:** Enable Developer Options -> ADB Debugging & Apps from Unknown Sources, then run:
  ```bash
  adb connect <STICK_IP>:5555
  adb install -r sandors-receiver-debug.apk
  ```
  Launch **Sandors Receiver** once so it registers its background/boot listener.
- **Pixel 10:** Install `sandors-sender-debug.apk`, allow Notifications + Audio Capture (for system audio; video still casts without it), and add the **Sandors** Quick Settings tile.
