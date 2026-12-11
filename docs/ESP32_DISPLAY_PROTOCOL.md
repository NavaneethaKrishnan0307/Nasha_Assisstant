# LoveBot ESP32-S3 Display Protocol

Hybrid architecture (unchanged components, one new display channel):

```
Android (LoveBot Connect) ──HTTPS chat──▶ Cloudflare Worker (Gemma + tools)
        │                                        │
        │  POST /display (local Wi-Fi)           │  richPayload ──▶ display JSON
        ├───────────────────────────────────────▶│  /esp32/talk?format=json
        │  relay text frame {"type":"display"}   │  AudioRelay DO forwards to receiver
        ▼                                        ▼
ESP32-S3 N16R8 (ST7789 TFT + MAX98357A I2S + INMP441-class audio paths)
  • Parses display JSON, renders cards/expressions, speaks via existing audio
  • Never runs Gemma/Chrome/WebView locally; never receives cookies or tokens
```

## Standard JSON (all response types)

```json
{
  "type": "product_results",
  "status": "success",
  "title": "Grocery Prices",
  "requestId": "abc123",
  "results": [
    { "name": "Amul Taaza Milk 500 ml", "price": "₹30", "platform": "Zepto", "availability": "In Stock", "detail": "500 ml" }
  ],
  "pagination": { "page": 0, "totalPages": 3, "hasMore": true, "nextPage": 1, "totalResults": 9 },
  "speech": "Amul Taaza milk is 30 rupees on Zepto.",
  "expression": "speaking"
}
```

| Field | Meaning |
|---|---|
| `type` | `general` · `product_results` · `shopping_results` · `food_results` · `movie_results` · `train_results` · `bus_results` · `booking_confirmation` · `error` |
| `status` | `success` · `empty` · `error` · `loading` |
| `results[]` | ≤12 items; `price` is a display string (₹…), `detail` carries pack/times/route info |
| `pagination` | Sender metadata; firmware paginates locally 4-per-screen |
| `speech` | Text the robot speaks (already sent via existing audio paths) |
| `expression` | `happy` · `listening` · `thinking` · `speaking` · `idle` · `sad` (error) |
| `requestId` | Matches responses to requests end-to-end |

Builders: Worker `src/services/esp32Protocol.js` (chat responses + `/esp32/talk` JSON mode),
Android `assistant/display/Esp32DisplayProtocol.kt` (mirrored mapping). Only display fields
are transmitted — no HTML, URLs with tokens, cookies, or credentials.

## Transports

### 1. Local Wi-Fi HTTP (primary, `LoveBot_WiFi_Audio_Receiver.ino`)
- `POST http://<esp32-ip>/display` — body = standard JSON (≤16 KB). Returns `{"ok":true,"requestId":…}`.
- `GET /display/status` — current type/expression/page/count.
- `GET /display/next` · `GET /display/prev` — local pagination re-render.
- ESP32 in SoftAP mode: join `LoveBot_Studio_AP` (password in sketch), IP `192.168.4.1`.
  In STA mode set `STA_SSID/STA_PASSWORD` in the sketch; Android default host is
  `192.168.4.1`, override via prefs `esp32_display_host`, disable via `esp32_display_enabled=false`.
- Audio is untouched: UDP LBAU streaming + `/audio/*` routes run as before (I2S task on Core 1);
  display renders in `loop()` and never blocks audio DMA.

### 2. Cloudflare relay text frames (`LoveBot_Cloudflare_Audio_Receiver.ino`)
- Android transmitter sends `{"type":"display", …standard JSON…}` on the existing
  relay WebSocket (`/audio/connect`, transmitter role).
- `AudioRelay` DO forwards it verbatim to paired receiver sockets (≤16 KB, transmitter-only,
  ack `display_ack`); binary LBRA audio path is unchanged.
- Firmware `WStype_TEXT` branch parses `type=="display"`; the display page takes precedence
  over the status screen for 60 s, then the status screen resumes.

### 3. Direct cloud chat (`POST /esp32/talk`, `format:"json"`)
- Returns `{reply, speech, expression, display:{…standard…}}` instead of audio bytes —
  for ESP32s that poll the Worker directly. Default audio mode is unchanged.

## Firmware files

| File | Change |
|---|---|
| `firmware/LoveBot_WiFi_Audio_Receiver/*.ino` | Added ST7789 (same pins CS10/DC4/RST5/MOSI11/SCLK12/BL6 as Cloudflare sketch), `POST /display` + status/pagination routes, expression faces (happy/listening/thinking/speaking/sad), loading spinner, idle screen |
| `firmware/LoveBot_Cloudflare_Audio_Receiver/*.ino` | `WStype_TEXT` display handling + same rendering; status screen resumes after 60 s |

Dependencies (Arduino Library Manager): **ArduinoJson ≥7**, Adafruit GFX, Adafruit ST7789,
WebSockets by Markus Sattler (Cloudflare sketch, as before).
Board: ESP32S3 Dev Module, 16 MB Flash, 8 MB OPI PSRAM (existing settings unchanged).
Results/state live in fixed 12-entry string arrays (PSRAM-friendly, no heap churn);
JSON documents are capped at 16 KB.

## Optional TTP223 touch pagination

Both sketches include optional capacitive-touch page navigation for
multi-page results: tap **PREV** for the previous page, **NEXT** for the
next page (220 ms debounce, one page per tap, release to re-arm).

- Controlled by `#define ENABLE_TTP223_TOUCH` (set `0` to compile out).
- Pins are provisional `#define`s — `TOUCH_PREV_PIN 13`, `TOUCH_NEXT_PIN 14`
  — because the modules are **not wired on the bench unit yet**. Change
  them to your wiring before connecting: `VCC -> 3V3`, `GND -> GND`,
  `OUT -> pin` (TTP223 OUT is HIGH on touch, LOW idle).
- Safe while unwired: inputs use `INPUT_PULLUP` and a tap only registers
  on a LOW→HIGH edge after the pin was seen LOW, so floating pins never
  flip pages. Not yet compile/hardware-verified (no Arduino CLI here).

## Saved-login session testing (§7 of the integration spec)

Sessions live in two places, **never on the ESP32**:
- **PC Feed-B profiles** (`price-feed-service/browser-profiles/<platform>/`) — Chromium-managed
  cookies/local storage, one isolated profile per platform, created by `login.py` (headed).
- **Phone platform apps/browser** — Android opens provider apps/Custom Tabs; their sessions persist per app.

Manual test checklist:
1. Log in per platform (Feed-B `login.py <platform>` and/or phone app).
2. Close + reopen the source (Feed-B server / phone app) → prices still returned / session intact.
3. Force-stop the Android app → relaunch → platform session still intact (app-level), Feed-B unaffected.
4. Attempt a second platform → cookies isolated (different profile dirs; verify no cross-login).
5. Expire a session (clear site data for one profile only) → that platform returns empty/unavailable,
   others unaffected; re-login only that platform via `login.py`.
6. OTP/CAPTCHA: complete manually in the headed browser when prompted; automation never solves them.
   If a CAPTCHA/login wall appears during a fetch, Feed-B returns no items and the Worker falls back
   to the honest handoff — it never fabricates prices.

## Connection instructions (quick start)

1. Flash `LoveBot_WiFi_Audio_Receiver.ino` (local mode) **or** `LoveBot_Cloudflare_Audio_Receiver.ino` (relay mode).
2. Local: join `LoveBot_Studio_AP` from the phone (or set STA credentials), open LoveBot Connect, ask a question — the robot shows the thinking face, then the result cards + speaking face.
3. Relay: keep the existing pairing flow (ESP32 shows 6-char code → pair in app → audio session), then any display JSON sent by the transmitter appears on the robot for 60 s.
4. Verify with: `curl http://192.168.4.1/display/status` on the robot's network.
