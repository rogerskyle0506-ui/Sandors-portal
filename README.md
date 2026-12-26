# Sandors Mirrorcast (v2.0.0)

![Sandors Mirrorcast](assets/og.jpg)

Direct, low-latency LAN screen + system-audio mirroring from a **Google Pixel 10 (Android 16 / API 36)** to an **Amazon Fire TV Stick (Fire OS 7 / Android 9 & Fire OS 8)**. No Play Services, no cloud relay, no subscriptions.

## What's Inside

- `SandorsSender/` — Pixel 10 sender app (`minSdk 29`, `targetSdk 36`, `compileSdk 36`).
- `SandorsReceiver/` — Fire TV Stick receiver app (`minSdk 28`, `targetSdk 28`, `compileSdk 36`).
- `PROTOCOL.md` — Wire protocol (mDNS `_sandorscast._tcp.`, TCP JSON control, paced UDP video/audio).
- `BUILD.md` — Local build, sideloading, and GitHub Actions setup.
- `.github/workflows/unzip-source.yml` — Auto-unzips uploaded `.zip` archives and immediately triggers `build-apks.yml`.
- `.github/workflows/build-apks.yml` — Builds both APKs sequentially on JDK 21 + Gradle 9.9.4 + AGP 9.5.0 with caching.

## Quick GitHub Actions Setup

1. Put `.github/workflows/unzip-source.yml` and `.github/workflows/build-apks.yml` in your repo.
2. Upload `sandors-mirrorcast-v2.zip` to the repository root.
3. GitHub automatically unpacks the zip and immediately kicks off the APK build.
4. Download `sandors-sender` and `sandors-receiver` from the workflow run's **Artifacts** section.
