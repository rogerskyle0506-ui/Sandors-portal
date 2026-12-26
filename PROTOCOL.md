# Sandors Mirrorcast Wire Protocol (v1)

Both apps speak this protocol. Keep `Wire.kt` identical in both projects.

## Discovery

- mDNS / DNS-SD service type: `_sandorscast._tcp.`
- Service name: `Sandors-XXXX` (last 4 hex chars of `ANDROID_ID` on the Fire Stick).
- Port advertised is the TCP control port.

## Control Channel (TCP)

Default port **47821**. One UTF-8 JSON object per newline-terminated line (`TCP_NODELAY` on, max 16 KB per line).

### Sender -> Receiver

| `t` | When | Fields |
| --- | --- | --- |
| `hello` | Immediately after TCP connect | `v` (1), `name`, `id` |
| `pin` | User enters 4-digit PIN | `pin` |
| `config` | Encoder emits SPS/PPS | `w`, `h`, `fps`, `sps` (base64), `pps` (base64) |
| `volume` | Volume changed | `v` (0-100) |
| `pause` / `resume` | Pause or resume cast | — |
| `ping` | Every 2 seconds | — |
| `stop` | User stopped or capture revoked | — |

### Receiver -> Sender

| `t` | When | Fields |
| --- | --- | --- |
| `pin_required` | Hello accepted; PIN shown on TV | — |
| `auth_ok` | PIN verified (constant-time) | `videoPort`, `audioPort` |
| `auth_fail` | PIN mismatch (750ms backoff) | `left` (tries remaining) |
| `keyframe` | Decoder needs a fresh IDR frame | — |
| `pong` | Reply to `ping` | — |
| `busy` | Another phone holds the Stick | — |
| `stop` | Receiver closing | — |

The 4-digit PIN uses `SecureRandom`, expires with the socket (180s pairing timeout, 3 tries). During an active session, if no message/ping arrives for 12 seconds, the receiver disconnects the dead peer and returns to `idle`.

## Media Datagrams (UDP)

Separate UDP sockets: video default **47822**, audio default **47823** (`auth_ok` carries actual bound ports).

20-byte big-endian header + payload (max **1200** bytes per datagram, up to **1024** fragments per access unit):

| Offset | Type | Field |
| --- | --- | --- |
| 0 | u32 | Magic `0x534E4452` (`SNDR`) |
| 4 | u8 | Version `1` |
| 5 | u8 | Kind: `1` video, `2` audio, `3` codec config |
| 6 | u8 | Flags: bit 0 keyframe, bit 1 config |
| 7 | u8 | Reserved `0` |
| 8 | u32 | Frame sequence |
| 12 | u32 | Timestamp, milliseconds |
| 16 | u16 | Fragment index |
| 18 | u16 | Fragment count |

- **Video:** Annex-B H.264 (0 B-frames, low-latency, 100ms repeat-frame for static screens). SPS/PPS sent over TCP `config` and prepended to every keyframe. Large keyframes are micro-paced to avoid overflowing Fire Stick Wi-Fi/UDP buffers.
- **Audio:** 48 kHz stereo PCM s16le in 960-byte (5 ms) single-datagram chunks (zero fragmentation).
