# Sandors Mirrorcast

![Sandors Mirrorcast](assets/og.jpg)

Direct, low-latency local Wi-Fi screen and system-audio mirroring from a **Google Pixel 10 (Android 16 / API 36)** to an **Amazon Fire TV Stick (Fire OS 7 / Android 9 & Fire OS 8)**. No Google Play Services, no cloud relay, no subscriptions, and no account sign-ins.

---

## Why This Exists (Fire Stick vs. Google Pixel Compatibility)

Out of the box, a Google Pixel and an Amazon Fire TV Stick cannot natively mirror screens to each other:

* **Ecosystem & protocol mismatch:** Amazon Fire TV Sticks are not Google Cast / Chromecast receivers, so Google Pixel's built-in Cast menu will not list a Fire Stick as a display target.
* **Miracast gap:** Fire TV Sticks rely on Miracast-style display mirroring, whereas Google Pixel phones do not include native Miracast screen mirroring support.
* **DRM / protected playback limits:** Streaming apps that enforce hardware DRM or opt out of `AudioPlaybackCapture` can still block frames or sound at the OS level, so native TV apps remain best for DRM-locked services.

**How Sandors Mirrorcast bridges the gap:** Instead of relying on Google Cast or Miracast, it pairs a dedicated Pixel sender (**SandorsSender**) directly with a lightweight Fire TV receiver (**SandorsReceiver**) over your home Wi-Fi using mDNS discovery (`_sandorscast._tcp.`), a 4-digit PIN handshake over TCP (`47821`), and paced UDP H.264 + PCM streams (`47822` / `47823`).

---

## Key Features & Visual Design

![Sandors Mirrorcast Mirror Emblem](assets/mirror-hero.jpg)

* **True Portrait-to-TV Stretch & Fit Toggle:** Unlike basic mirror apps that bake giant black bars into portrait video, Sandors Mirrorcast dynamically encodes at the Pixel's true orientation (in Fire OS 7-safe multiples of 16) and resizes the Fire TV `SurfaceView` live:
  * **Aspect: Fit** — Preserves the exact phone aspect ratio centered on the obsidian TV stage.
  * **Aspect: Stretch (TV)** — Stretches portrait or ultrawide screens edge-to-edge across the 16:9 TV with zero black bars and zero cropping.
  * Toggle from **either device**: tap **Fit / Stretch TV** on your Pixel 10 live controls, or press **OK / Menu / Info** on the Fire TV remote. Both apps stay synced and remember your choice.
* **Obsidian Glass HD Theme:** High-definition obsidian, crimson-red, electric-blue, and champagne-gold UI surfaces across both apps — including a Fire TV Leanback banner, adaptive launcher icons, ambient HUD stage backdrops, brushed glass buttons, and gold-rimmed Fire TV D-pad focus highlights.
* **Hardened LAN Security:**
  * 4-digit `SecureRandom` PIN verified in constant time (`MessageDigest.isEqual`) with 750 ms backoff and a 10-second per-IP cooldown after 3 wrong tries.
  * UDP video/audio sockets strictly ignore packets from any IP other than the authenticated TCP peer.
  * Bounded 16 KB TCP control line reader and 12-second dead-peer watchdog so a dropped phone never leaves the Stick stuck in `busy`.
* **Low-Latency Hardware Pipeline:**
  * Pixel 10 hardware H.264 encoding (0 B-frames, low-latency mode, 100 ms repeat-frame so static screens display instantly, single-`VirtualDisplay` quality & rotation switching compliant with Android 14–16).
  * Fire OS 7/8 direct `MediaCodec` Surface decoding on a dedicated drain thread with Annex-B `csd-0`/`csd-1` framing, micro-paced keyframe bursts, and debounced keyframe recovery.
  * System playback audio via `AudioPlaybackCapture` (48 kHz stereo PCM in 5 ms single-packet chunks; never records the microphone).

---

## Installation (After Downloading)

1. **Extract** the archive so `SandorsSender/` and `SandorsReceiver/` are unpacked cleanly.
2. **Uninstall older builds first:** If you previously installed an older Sandors Sender or Receiver APK signed with a different key, uninstall both first so Android does not reject the signature.

### 1. Fire TV Stick (`SandorsReceiver`)

1. On your Fire TV Stick, go to **Settings -> My Fire TV -> Developer options** and turn on **ADB debugging** and **Apps from Unknown Sources**.
2. Sideload the receiver APK over ADB:
   ```bash
   adb connect <STICK_IP>:5555
   adb install -r sandors-receiver-debug.apk
   ```
3. Launch **Sandors Receiver** once from your Apps row so Fire OS initializes it and allows boot-time listening.
4. Keep **Sandors Receiver** open on the TV when casting; it holds screen-on, wake, and Wi-Fi locks automatically.

### 2. Google Pixel 10 (`SandorsSender`)

1. Install `sandors-sender-debug.apk` on your Pixel 10.
2. Open **Sandors Mirrorcast** and grant **Notifications** and **Audio** permission (required by Android 10–16 for system `AudioPlaybackCapture`; if skipped, video still mirrors normally).
3. Pull down Quick Settings, edit tiles, and add the **Sandors** tile for one-tap casting.

---

## How to Use It

1. Connect your Pixel 10 and Fire TV Stick to the **same home Wi-Fi network** (multicast/mDNS must be allowed).
2. Open **Sandors Mirrorcast** (or tap the **Sandors** Quick Settings tile) and tap **Scan the room** — or tap a **Saved** Stick to reconnect immediately.
3. Select your Fire Stick and enter the **4-digit PIN** shown on the TV.
4. Approve the Android screen-capture dialog (**Entire screen** or a single app).
5. While live, control everything from either the in-app control panel or the persistent media notification:
   * **Fit / Stretch TV** — Switch between true aspect ratio and full-TV stretch.
   * **Pause / Resume** — Freeze/resume screen & audio transmission.
   * **Quality** — Cycle `720p30`, `1080p30`, and `1080p60` live without dropping the session.
   * **Volume & Stop** — Adjust TV playback gain or end the cast cleanly.
6. On the Fire TV remote, press **OK**, **Menu**, or **Info** during a cast to toggle **Fit / Stretch (TV)** and briefly show the HUD overlay (it auto-hides after 4 seconds).

### Troubleshooting

* **Fire Stick doesn't appear in scan:** Ensure both devices are on the same router/VLAN (not a guest network with client isolation) and **Sandors Receiver** is open.
* **Video mirrors with no sound:** Confirm Audio permission is granted for **Sandors Mirrorcast** in Android App Settings, and note that some DRM apps opt out of system audio capture.
* **App jumps back to scan after capture prompt:** Read the toast message on the Pixel for the exact cause; if you upgraded from an older build, uninstall both old APKs and reinstall.
* **Stick says busy after a Wi-Fi drop:** Wait up to 12 seconds for the dead-peer watchdog to clear the old session automatically.
