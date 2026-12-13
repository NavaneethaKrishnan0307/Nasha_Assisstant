# LoveBot Cloudflare Internet Audio Relay

Real-time cross-network audio streaming from **LoveBot Connect (Android)** to **ESP32-S3 N16R8** over the public internet using the existing Cloudflare Worker (`nasha-ai.navaneethakrishnan0307.workers.dev`) and a SQLite-backed Durable Object (`AudioRelay`) with WebSocket Hibernation.

```
Mobile 1 (AudioPlaybackCapture, 48kHz PCM16 Mono, 100–200ms)
  ──HTTPS/WSS──▶ Cloudflare Worker (/audio/pair, /audio/session/*, /audio/connect)
                   └──▶ AudioRelay Durable Object (in-memory binary relay)
                          ──WSS──▶ ESP32-S3 N16R8 (PSRAM Jitter Buffer + Core 1 I2S)
                                     └──▶ MAX98357A ──▶ 8Ω 1W Speaker
```

Mobile 1 and ESP32-S3 can be on completely independent networks (for example, 5G/LTE Mobile Data on Android and home/hotspot Wi-Fi on ESP32-S3). No local IP, port forwarding, or Bluetooth A2DP is used.

---

## 1. Binary Packet Protocol (`LBRA`)

24-byte fixed little-endian header followed directly by raw PCM bytes (transmitted over WebSocket **binary** frames — no Base64, no JSON audio):

| Offset | Size | Field | Description |
|---|---|---|---|
| `0..3` | 4 B | Magic | ASCII `"LBRA"` (`0x4C 0x42 0x52 0x41`) |
| `4` | 1 B | `version` | `1` |
| `5` | 1 B | `packetType` | `1 = AUDIO_PCM`, `2 = SILENCE_FRAME`, `3 = STREAM_SYNC`, `4 = STREAM_STOP` |
| `6` | 1 B | `channels` | `1` (mono default) |
| `7` | 1 B | `bitDepth` | `16` (signed 16-bit PCM little-endian) |
| `8..11` | 4 B | `sequenceNumber` | `uint32` LE monotonic sequence |
| `12..15` | 4 B | `sampleRate` | `uint32` LE (`48000` default) |
| `16..19` | 4 B | `timestampMs` | `uint32` LE relative stream timestamp |
| `20..21` | 2 B | `payloadLength` | `uint16` LE (`9600` bytes for 100 ms @ 48 kHz mono PCM16; `19200` for 200 ms) |
| `22` | 1 B | `codec` | `0 = PCM_S16LE` uncompressed |
| `23` | 1 B | `flags` | Bit `0`: non-silent audio; Bit `1`: sync/reset marker |
| `24..` | `N` B | Payload | Raw signed 16-bit little-endian PCM frames |

Audio bytes are **never stored** in Durable Object SQLite or Workers KV.

---

## 2. Security & Authentication Design

- **Zero hardcoded secrets in Android or ESP32 code**:
  - Android uses per-install UUID + secret (`X-LoveBot-Profile-Id` + `X-LoveBot-Device-Secret`) generated in `SharedPreferences`.
  - ESP32-S3 generates `deviceId` from its hardware eFuse MAC + a random 48-char hex `deviceToken` stored in NVS `Preferences`, sent in `Authorization: Bearer <deviceToken>`.
- **Zero credentials in URLs**: Query parameters carrying tokens/tickets/secrets (`?token=`, `?ticket=`, `?secret=`) are rejected with `400 CREDENTIALS_IN_URL_FORBIDDEN`.
- **Short-lived WebSocket Tickets**: `POST /audio/session/create` and `POST /audio/session/join` issue 120-second HMAC-SHA256 signed tickets (`AUDIO_RELAY_TOKEN_SECRET`) passed in `Authorization: Bearer <wsTicket>` during the WSS upgrade.
- **Prompt-stop control frame**: on the audio→silence transition the transmitter sends `{"type":"source_silence"}`, which the Durable Object forwards to receivers so they flush buffered audio immediately instead of playing out the jitter queue. Unknown control types are otherwise dropped by the DO — new types must be added to its forwarding branches.
- **Verified TLS**: ESP32-S3 uses `WiFiClientSecure.setCACert(CLOUDFLARE_ROOT_CA)` and `WebSocketsClient.beginSslWithCA(...)` (ISRG Root X1) — never `setInsecure()`.

## 2b. Session & Daily Limits (Free-plan guard)

Constants in `cloudflare-worker/src/audioRelayDO.js` (`AUDIO_RELAY_CONSTANTS`):

- **Per-session limit: 30 minutes** (`MAX_SESSION_DURATION_SEC`). At expiry the
  session Durable Object alarm closes the sockets with `SESSION_EXPIRED`.
  The Android transmitter now treats this as *renewable*: it drops the socket
  and automatically creates a fresh session (brief gap, song keeps playing on
  Mobile 1). The receiver resumes polling and rejoins the new session.
- **Daily limit: 4 hours/day per profile** (`DAILY_SESSION_QUOTA_SEC`, max 40
  sessions/day). Usage is keyed by UTC date (`usage_daily`), so the allowance
  resets at **00:00 UTC (05:30 IST)**. Once exhausted, session creation
  returns `429 QUOTA_EXCEEDED` and streaming stops until the reset.
- The last session of the day is shortened to the remaining daily seconds.
- LAN / PC-sender streaming is unaffected by these relay limits.
- **Group sessions (one transmitter → multiple receivers):** session creation
  accepts `deviceIds[]` (legacy single `deviceId` still works). The coordinator
  points every group member's `active_session_id` at the one session, the
  session DO fans each binary packet out to *all* attached receiver sockets,
  and quota/duration are counted once for the group session. The Android
  transmitter selects receivers with multi-select chips; receiver firmware
  (ESP32/phone) is unchanged. Receivers buffer independently, so multi-room
  playback is approximately — not sample-exactly — synchronized.

---

## 3. Cloudflare Worker Deployment Instructions

1. Configure the signing secret in Cloudflare (never commit it to Git):
   ```powershell
   cd C:\Users\navan\AndroidStudioProjects\LoveBotConnect\cloudflare-worker
   npx wrangler secret put AUDIO_RELAY_TOKEN_SECRET
   ```
   *(Enter a random 32+ character string, e.g. generated via `openssl rand -hex 32`.)*
2. Verify tests pass locally:
   ```powershell
   npm test
   ```
3. Deploy Worker + SQLite Durable Object migration (`AudioRelay` `v1`):
   ```powershell
   npx wrangler deploy
   ```
   Existing Gemma AI (`POST /`), `/tts`, `/esp32/talk`, and `/accounts` remain intact.

---

## 4. ESP32-S3 Flashing Instructions

1. Open `firmware/LoveBot_Cloudflare_Audio_Receiver/LoveBot_Cloudflare_Audio_Receiver.ino` in Arduino IDE 2.x.
2. Select **ESP32S3 Dev Module** with **PSRAM: OPI PSRAM** and **Flash Size: 16MB** (for N16R8).
3. Install libraries via Library Manager:
   - `WebSockets` by Markus Sattler (`Links2004/arduinoWebSockets` >= 2.4.1)
   - `Adafruit GFX Library` & `Adafruit ST7789` (or set `#define ENABLE_ST7789_TFT 0`)
4. Set `WIFI_SSID` and `WIFI_PASSWORD` to any internet-connected Wi-Fi router or hotspot.
5. Flash and open Serial Monitor at `115200` baud (or read the 3.5" ST7789 TFT) to view the 6-character pairing code.

---

## 5. Hardware & Cross-Network Verification Plan (Tests A–F)

| Test | Scenario | Expected Result |
|---|---|---|
| **A** | **Cross-Network Pairing** (Android on 4G/5G Mobile Data, ESP32-S3 on separate Wi-Fi) | ESP32 displays 6-char code; entering it in LoveBot Connect `Spotify Connect` pairs & shows device `Online`. |
| **B** | **Audio Capture & Playback** (Brave / YouTube / Chrome / local player / permitted apps) | Tap `Start Streaming`, accept MediaProjection dialog; speaker plays clean 48 kHz mono audio on MAX98357A. |
| **C** | **Network Interruption Recovery** (Toggle ESP32 Wi-Fi or Android network briefly) | Android shows `Reconnecting...`, refreshes short-lived ticket if needed, resumes playback cleanly without crashing. |
| **D** | **Stop & Resource Release** | Tap `Stop Streaming`; MAX98357A silences immediately, Android foreground capture stops, source media app keeps playing normally. |
| **E** | **Opt-Out / DRM App Handling** | Streaming an app that blocks `AudioPlaybackCapture` or plays DRM content displays the silence/restriction warning clearly. |
| **F** | **Gemma AI Regression Check** | Voice Assistant / Gemma chat (`POST /`) responds normally while audio relay endpoints are deployed. |
