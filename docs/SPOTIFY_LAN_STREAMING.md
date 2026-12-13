# Spotify / LoveBot Audio — Same-Network (LAN) Streaming

Phone plays the song (e.g. Spotify), LoveBot plays the audio — both on the
**same Wi-Fi network**, streamed directly over LAN. No Cloudflare relay,
no pairing code, no session timer/quota.

The Cloudflare Internet Relay (`AudioTransportMode.CLOUDFLARE_RELAY`) remains
available as an optional mode for *different* networks; see
[CLOUDFLARE_AUDIO_RELAY.md](CLOUDFLARE_AUDIO_RELAY.md). Same-network LAN
(`LOCAL_WIFI_UDP`, label **"Same Wi-Fi (LAN)"**) is the default.

## How it works

```
Mobile 1 (song playing, e.g. Spotify)
  Android AudioPlaybackCapture (MediaProjection, foreground service)
    └─ PCM16 mono (48 kHz default) ──HTTP control + UDP "LBAU" packets──▶ Receiver
                                                                          ├─ ESP32-S3 LoveBot speaker (real target), or
                                                                          └─ Mobile 2 phone speaker (temporary test receiver)
```

| | ESP32-S3 LoveBot (real) | Mobile 2 phone (test receiver) |
|---|---|---|
| HTTP control port | `80` | `8889` (enter host as `IP:8889`) |
| UDP audio port | `8888` | `8888` |
| Firmware / code | `firmware/LoveBot_WiFi_Audio_Receiver/` | `LocalWifiAudioReceiverClient` (`LocalWifiPhoneReceiverManager`) |

Note: Spotify itself still needs internet to *stream* a song unless the song
is downloaded/offline. The LAN audio path itself needs no internet.

## Playing Spotify/YouTube today: PC sender (recommended test route)

Android blocks capture of the Spotify/YouTube **apps**, so play the song on
your **Windows PC** (Spotify desktop app, Chrome, or a local file) and let
the PC sender stream it to the same receiver:

```powershell
cd pc-audio-sender
py -m pip install -r requirements.txt
py sender.py --host <Mobile2-IP>:8889   # or <ESP32-IP> for port 80
```

Full steps: [`pc-audio-sender/README.md`](../pc-audio-sender/README.md).
The receiver side (Mobile 2 emulator / ESP32 firmware) is unchanged.

## Phase 2A — Initial testing with a second phone (no ESP32 needed)

1. Put both phones on the **same Wi-Fi router**, or — simplest for testing —
   turn on **Mobile 2 hotspot** and connect Mobile 1 to it.
2. **Mobile 2** → *Spotify Connect* → **Mobile 2 · Receiver (Test)** →
   **Same Wi-Fi (LAN)** → copy the endpoint shown (`192.168.x.x:8889`) →
   **Start Listening**. Keep the app in the foreground/screen on and disable
   battery optimization for the app (the test receiver runs in-process and
   Android may kill it in the background).
3. **Mobile 1** → *Spotify Connect* → Transmitter → **Same Wi-Fi (LAN)** →
   enter Mobile 2's endpoint exactly (`IP:8889`) → PCM rate **48 kHz** →
   *Open Spotify App* → play a song → **Start Streaming** → grant
   `RECORD_AUDIO`, notifications, and MediaProjection consent.
4. Verify: Mobile 1 shows Streaming + audio level > 0% + packets sent rising;
   Mobile 2 shows Playing + packets RX rising, buffer stable, drops ~0.

## Phase 2B — Real LoveBot ESP32 on the same network

1. Flash **`firmware/LoveBot_WiFi_Audio_Receiver/LoveBot_WiFi_Audio_Receiver.ino`**
   (not the Cloudflare sketch). If you edit firmware, keep the embedded copy in
   `Esp32AudioReceiverFirmware.kt` in sync (its header requires this).
2. Choose a network mode in the sketch:

   | Mode | Setup | Receiver address | Internet for Spotify |
   |---|---|---|---|
   | **STA (recommended)** | Set `STA_SSID`/`STA_PASSWORD`; ESP32 joins home router | Router-assigned IP on TFT/Serial (bare IP, port 80) | Yes — phone stays on router Wi-Fi |
   | **SoftAP** | Leave STA SSID empty; phone joins `LoveBot_Studio_AP` | `192.168.4.1` (already the app default) | No — use downloaded/offline songs |

3. **Mobile 1**: Local Wi-Fi mode → enter ESP32 IP → play song → **Start Streaming**.
   Multiple LAN receivers: comma-separate IPs (e.g. `192.168.1.50,192.168.1.42:8889`)
   to fan the same stream out to all of them.
4. Verify on the *LoveBot Audio Output* card: Receiving = Yes, Playing,
   buffer %, packets sent/drop/underrun sane.

## Troubleshooting (in this order)

0c. **App closes right after selecting the app/entire screen in the system
   “Share your screen” dialog, and “Cloudflare Relay WSS: Disconnected”** —
   the playback-observer registration (`activePlaybackConfigurations` /
   `registerAudioPlaybackCallback`) requires `MODIFY_AUDIO_SETTINGS` and
   threw `SecurityException` on some Android versions/OEMs, killing the
   process before capture started (hence WSS also never connected). Fixed:
   permission declared, observer wrapped in try/catch (optional feature),
   projection-callback registration guarded, service scope has an exception
   handler. **Logcat-confirmed root cause (Android 16):**
   `ForegroundServiceDidNotStartInTimeException` — any early-exit path that
   stopped the service before `startForeground()` still triggered the FGS
   watchdog kill. Correct pattern (now implemented, Android 16 logcat):
   manager stores the consent result → starts the service → service enters
   foreground with type `MEDIA_PROJECTION` **first** → then calls
   `getMediaProjection()` (which throws `SecurityException: Media
   projections require a foreground service of type …` if no such FGS is
   running). Follow-up hardening: `Process.setThreadPriority` in the capture
   job is also guarded, relay/Wi-Fi streaming jobs catch generic `Exception`
   (not only cancellation), and foreground-service start failures surface as
   UI errors. Note WSS legitimately shows **Disconnected while idle** — it
   only connects during an active streaming session. The Spotify screen is
   now persisted across process death (reopen returns to Spotify, not Home).
0b. **Pair fails: “failed to connect to /10.0.2.2 (port 17860) … after 10000ms”** —
   the relay endpoint was derived from the TTS-server URL preference, which
   pointed at the local VoiceBox gateway (`http://10.0.2.2:17860` on
   emulator). Relay calls now only honour HTTPS Worker URLs and otherwise
   fall back to the deployed `workers.dev` relay
   (`CloudflareAudioRelayClient.resolveRelayEndpoint`). Separately, if this
   error appears in Voice Studio/TTS, the local gateway service itself is
   not running on the PC (nothing listening on 17860) — start
   `voice-tts-service` or set the TTS server URL back to the Worker URL.
0a. **App automatically closes when clicking Pair (Cloudflare relay)** — the
   pair network call ran on `Dispatchers.IO` and its completion callback
   showed a Toast on that Looper-less thread, throwing and killing the app.
   Fixed: callbacks now run via `withContext(Dispatchers.Main)`, and the
   manager scope has a `CoroutineExceptionHandler` that surfaces failures in
   UI state instead of crashing. Update to the latest build.
0. **App automatically closes on Start Streaming** — on Android 14+ the
   `MediaProjection` token must be created **before** starting the
   media-projection foreground service, otherwise the system kills the app
   (`SecurityException`). Fixed in `UniversalAudioCaptureService` (create
   projection → then `startForeground`); update to the latest build. If it
   still closes at a different step, capture `adb logcat AndroidRuntime:E *:S`
   right after the close and share the stack trace.
1. **"Unreachable on host:port"** — wrong IP/port, phones not on the same
   network, router/hotspot **client isolation** enabled, or receiver not
   listening. Test phone = `IP:8889`; ESP32 = bare IP (port 80) or `192.168.4.1`.
2. **Packets received but no sound** — check the receiver's **Input Signal**
   row and **Packets (RX / Silent / …)** count. If it shows
   `Silent — source blocked` (silent packets climbing), the source app is
   delivering silent PCM: Android `AudioPlaybackCapture` returns zeros when
   an app opts out (Spotify and YouTube do) or for DRM streams. This is an
   Android/source restriction, not a Wi-Fi fault — packet counts still rise
   and Mobile 1 shows level 0% + the red warning. To prove the LAN pipeline
   end-to-end, test with a local MP3 in a capturable player (e.g. VLC or the
   phone's music app). Playing actual Spotify audio to LoveBot would require
   the Spotify Web API instead of capture (separate feature). Note on
   stop/start responsiveness: the transmitter sends an out-of-band
   `source_silence` control frame only after ~300 ms of sustained silence
   (brief quiet moments in music must not flush the receiver queue — that
   caused audible gaps) and
   receivers flush buffered audio immediately on it (prompt stop), then
   resume with a reduced warm-path prebuffer; a fixed ~0.4–0.8 s
   end-to-end delay on the internet relay is inherent to packetization +
   jitter buffering and cannot be zero.
3. **Crackles / underruns / drops rising** — move devices closer to the router,
   try **24 kHz** PCM rate, reduce other Wi-Fi traffic.
4. **Dies after a few minutes** — Mobile 2 background/battery kill (2A), Wi-Fi
   sleep, or ESP32 got a new DHCP IP (set a router static lease for the ESP32).
   **Receiver stops when you press Home:** the phone receiver used to run
   in-process only, so Android/OEM battery management froze or killed it in
   the background (notably vivo/FuntouchOS). It now runs inside
   `PhoneReceiverService` (media-playback foreground service + partial
   WakeLock, notification with Stop action). On aggressive OEMs also set the
   app to **Unrestricted battery** + **Autostart allowed** as a belt-and-braces
   measure.

## Phase 4 — Remove the Mobile 2 test-receiver feature *(later, gated)*

Only after **all** of these pass on the real ESP32 over LAN: full song plays
5+ minutes without silence/crackle · packet counts match, drops ≈ 0 ·
Stop/Start clean · survives Wi-Fi off/on (reconnect) · works in your chosen
mode (STA and/or SoftAP).

Then, in one commit (`refactor(spotify): …`):

1. `SpotifyScreen.kt` — remove the Mobile 1/Mobile 2 role switcher and the
   entire receiver branch (both Cloudflare-phone-receiver and
   Local-Wi-Fi-phone-receiver cards), plus unused imports/state.
2. `audio/LocalWifiAudioReceiverClient.kt` — delete `LocalWifiPhoneReceiverManager`
   and the client (grep the app first for other callers).
3. `audio/CloudflareAudioReceiverClient.kt` — delete only
   `CloudflarePhoneReceiverManager` (grep first for other callers).
4. Tests — remove/replace receiver cases in `UniversalAudioStreamTest`;
   keep `AudioStreamProtocol` / `WifiAudioStreamer` LAN tests.
5. Re-run `:app:testDebugUnitTest` + one ESP32 LAN song check; update
   `CLOUDFLARE_AUDIO_RELAY.md` (remove Mobile 2 test sections).

Kept untouched by Phase 4: transmitter/capture service, `WifiAudioStreamer`,
`AudioStreamProtocol`, LAN firmware, and the Cloudflare relay transmitter
path (removing cross-network relay entirely is a separate decision).

## Sign-off test matrix

| # | Route | Pass criteria |
|---|---|---|
| 1 | Mobile 1 + Mobile 2 receiver, same hotspot/Wi-Fi | Song on Mobile 2, level > 0, drops ~0 |
| 2 ★ | Mobile 1 + ESP32, home router (STA) | Song on ESP32, 5+ min stable — **gate for Phase 4** |
| 3 | Mobile 1 + ESP32 SoftAP (`192.168.4.1`) | Works with downloaded songs |
| 4 | Relay regression (existing) | Different-network pairing/streaming unchanged |
| 5 | After Phase 4 | Test-phone UI gone; row 2 still passes |
