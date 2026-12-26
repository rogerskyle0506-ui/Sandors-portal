# Sandors Mirrorcast

![Sandors Mirrorcast](assets/og.jpg)

Direct, low-latency local Wi-Fi screen and system-audio mirroring from a **Google Pixel 10 (Android 16 / API 36)** to an **Amazon Fire TV Stick (Fire OS 7 / Android 9 & Fire OS 8)**. No Google Play Services, no cloud relay, no subscriptions, and no account sign-ins.

---

## Why This Exists (Fire Stick vs. Google Pixel Compatibility)

Originally, a Google Pixel and an Amazon Fire TV Stick do not talk to each other for full-screen mirroring:

* **Ecosystem & protocol mismatch:** Fire TV Sticks are not Google Cast / Chromecast receivers, and apps that only support Chromecast will not expose a Fire Stick as a target.
* **Miracast gap:** Fire TV Sticks rely on Miracast-style display mirroring (primarily aimed at Windows and select third-party devices), whereas Google Pixel phones do not offer native Miracast screen mirroring to Fire TV.
* **DRM / protected playback limits:** Streaming services that enforce DRM or opt out of playback capture can still block frames or audio at the OS/app layer, so dedicated apps on the TV remain best for protected catalogs.

**How Sandors Mirrorcast bridges it:** Instead of waiting on Google Cast or Miracast, it pairs a standalone Android sender (**SandorsSender**) with a standalone Fire TV receiver (**SandorsReceiver**) over your home LAN using mDNS (`_sandorscast._tcp.`), a 4-digit `SecureRandom` PIN over TCP (`47821`), and direct UDP video/audio streams (`47822` / `47823`).

---

## What It's Built For & Key Features

Built for home-LAN mirroring where you want control over latency, hardware decoding, and background stability without ad-heavy receiver apps:

* **PIN-paired LAN handshake:** 4-digit `SecureRandom` PIN displayed on the TV, verified in constant time with 3 attempts, 180-second pairing timeout, 750 ms wrong-PIN backoff, and a 12-second dead-peer watchdog so a dropped phone does not leave the Stick stuck in `busy`.
* **Saved-Stick fast reconnect:** Remembers the last paired Stick (`host`, `port`, `name`) so later launches can reconnect directly.
* **Pixel 10 capture & controls:** Foreground `MediaProjection` service (`mediaProjection` type), single-`VirtualDisplay` quality switching (`720p30`, `1080p30`, `1080p60`), Quick Settings tile (**Sandors**), and a media notification with pause/resume, next quality, remote volume, and stop.
* **System audio without mic capture:** Uses `AudioPlaybackCapture` (`RECORD_AUDIO` permission for Android 10–16 playback capture; never records from the microphone) in 960-byte (5 ms) 48 kHz stereo PCM s16le chunks; if audio permission is denied or an app opts out, video still mirrors.
* **Direct Fire TV decoding:** Bypasses heavy container/jitter buffers by decoding Annex-B H.264 (0 B-frames, SPS/PPS prepended on keyframes, automatic `keyframe` recovery on drops) straight to a `Surface` with a sticky `pendingSurface` handoff.

---

## How It Works Under the Hood

1. **Discovery:** `SandorsReceiver` advertises `Sandors-XXXX` (last 4 of `ANDROID_ID`) under `_sandorscast._tcp.`. `SandorsSender` acquires a multicast lock and resolves via `ServiceInfoCallback` on Android 14+ (waiting for host addresses).
2. **Control (TCP 47821):** Newline-delimited UTF-8 JSON (`TCP_NODELAY`, 16 KB line cap) with `hello`, `pin_required`, `pin`, `auth_ok`/`auth_fail`, `config` (base64 SPS/PPS), `volume`, `pause`/`resume`, `keyframe`, `ping`/`pong`, and `stop`.
3. **Media (UDP 47822 video, 47823 audio):** 20-byte big-endian `SNDR` header + up to 1,200-byte payload (up to 1,024 fragments), with micro-paced keyframe bursts and zero-allocation packetization on the sender.

---

## Installation (After You've Downloaded the Archive)

1. **Extract** `sandors-mirrorcast-v2.zip` locally so `SandorsSender/` and `SandorsReceiver/` are separate folders.
2. **Uninstall older builds first:** If you previously installed an older Sandors Sender or Receiver APK signed with a different key, uninstall it before sideloading the new debug APKs.

### 1. Fire TV Stick (`SandorsReceiver`)

1. On the Fire Stick, enable **Settings -> My Fire TV -> Developer options -> ADB debugging** and **Apps from Unknown Sources**.
2. Sideload the receiver debug APK over ADB (for example, `adb connect <STICK_IP>:5555` then `adb install -r sandors-receiver-debug.apk`).
3. Open **Sandors Receiver** once from the Apps row so it initializes and registers for boot/background use.
4. Keep the receiver open on the TV while casting; it holds screen-on, wake, and Wi-Fi locks for the session.

### 2. Google Pixel 10 (`SandorsSender`)

1. Install the sender debug APK on the Pixel 10.
2. Launch **Sandors Mirrorcast** and allow **Notifications** (Android 13+) and **Audio Capture / Microphone prompt** if you want system audio (video still works without it).
3. Pull down Quick Settings, edit tiles, and add **Sandors**.

---

## Using It (First Cast & Daily Routine)

1. Put the Pixel 10 and Fire Stick on the **same home Wi-Fi** with multicast enabled (guest/enterprise networks often block mDNS).
2. Open **Sandors Mirrorcast** (or tap the **Sandors** tile) and tap **Scan the room** (or tap a **Saved** Stick to reconnect).
3. Select your Stick; enter the 4-digit PIN shown on the TV.
4. Approve the Android screen-capture consent dialog (**Entire screen** or a single app).
5. Leave the app if you want—the foreground service keeps encoding; use the media notification to **Pause/Play**, **Next quality**, adjust **volume**, or **Stop cast**.

### Quick Troubleshooting

* **Stick never shows up:** Confirm both devices are on the same band/SSID, multicast isn't blocked, and **Sandors Receiver** is open.
* **Jumps back to scan after consent:** Check the toast message on the Pixel; if it's a signature mismatch from an old build, uninstall both old APKs and reinstall.
* **Video connects, no sound:** Confirm `RECORD_AUDIO` was granted in app permissions and the source app allows `AudioPlaybackCapture`.
* **Stuck `busy` on TV:** Wait up to 12 seconds for the dead-peer watchdog to clear the stale socket, or force-stop and reopen **Sandors Receiver**.
