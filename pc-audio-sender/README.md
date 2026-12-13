# LoveBot PC Audio Sender (Windows)

Play a song on **this PC** — Spotify desktop app, Spotify/YouTube in Chrome,
or a local MP3 in VLC — and stream the PC's sound over your Wi-Fi/LAN to
LoveBot. This bypasses Android's per-app capture block (which silences the
Spotify/YouTube *apps* on the phone) because the PC plays the song itself.

```
PC (Spotify / YouTube / local file playing)
  └─ WASAPI loopback capture (sender.py)
       └─ HTTP control + UDP "LBAU" packets ──Wi-Fi/LAN──► Receiver
            ├─ Mobile 2 phone speaker   http://<phone-ip>:8889  (test)
            └─ LoveBot ESP32-S3         http://<esp32-ip>:80
```

Protocol is identical to the Android transmitter
(`app/.../audio/AudioStreamProtocol.kt`, `WifiAudioStreamer.kt`).

## Install (one time)

```powershell
cd pc-audio-sender
py -m pip install -r requirements.txt
py sender.py --list-devices
```

## Test today with Mobile 2 (second phone as speaker)

1. **Mobile 2:** LoveBot Connect → Spotify → **Mobile 2 · Receiver (Test)** →
   **Same Wi-Fi (LAN)** → **Start Listening**. Note the endpoint, e.g.
   `192.168.1.42:8889`.
2. **PC:** same Wi-Fi/LAN as the phones. Run:

   ```powershell
   py sender.py --host 192.168.1.42:8889
   ```

   It waits for the receiver, negotiates UDP 8888, then streams.
   (Windows Firewall may ask — allow on **Private** network.)
3. **Play on the PC:** Spotify desktop app, Chrome (`open.spotify.com` /
   YouTube), or VLC with a local MP3.
4. **Verify on Mobile 2:** *Input Signal = Audio detected*, packets RX
   climbing, song audible. The sender prints receiver status every 2 s.
5. **Stop:** Ctrl+C in the sender window (graceful stop sent to receiver),
   then Stop Listening on Mobile 2.

## Multiple receivers at once (LAN fan-out)

Repeat `--host` (or comma-separate) to stream the same PC audio to several
receivers simultaneously — e.g. an ESP32 plus Mobile 2 test receiver:

```powershell
py sender.py --host 192.168.1.50 --host 192.168.1.42:8889
py sender.py --host "192.168.1.50,192.168.1.51,192.168.1.42:8889"
```

Each receiver gets its own HTTP start/stop negotiation; UDP packets are
copied to every target. Receivers buffer independently, so multi-room
playback is approximately — not sample-exactly — synchronized.

## Test with real ESP32 LoveBot

Flash `firmware/LoveBot_WiFi_Audio_Receiver/` (STA home-router mode or
SoftAP `192.168.4.1`), then:

```powershell
py sender.py --host 192.168.1.50      # ESP32 router IP (port 80 default)
py sender.py --host 192.168.4.1       # ESP32 SoftAP
```

## Options

```
py sender.py --help
  --host HOST          receiver IP[:port]  (required)
  --sample-rate 48000  capture rate Hz, 8000-48000 (default 48000)
  --device NAME        playback device whose output to capture (substring;
                       default = Windows default output device)
  --status-seconds 2   receiver status print interval (0 = off)
  --list-devices       list playback devices and exit
```

## Troubleshooting

| Symptom | Fix |
|---|---|
| "Waiting for receiver…" forever | Receiver not listening yet, wrong IP/port, or devices on different networks / guest Wi-Fi isolation. Mobile 2 endpoint must include `:8889`; ESP32 is bare IP (port 80) |
| Receiver shows **Silent — source blocked** | PC output is muted, or you picked the wrong playback device. Check Windows volume mixer — the captured device must be the one actually playing sound. Run `--list-devices`, use `--device` |
| Sender says no default playback device | Set the intended output as Windows default sound device, or pass `--device <name>` |
| Firewall prompt | Allow Python on Private networks (home Wi-Fi) |
| Crackles / drops on receiver | Same Wi-Fi congestion: move closer to router, or `--sample-rate 24000` (restart sender to apply) |

Personal/home listening only — don't record or redistribute copyrighted audio.
