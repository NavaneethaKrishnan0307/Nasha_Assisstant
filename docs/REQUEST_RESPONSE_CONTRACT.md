# LoveBot Request/Response Contract

Canonical contract between the Android app (`Nasha_Assisstant/app`) and the
Cloudflare Worker (`cloudflare-worker/src`). Golden tests in
`cloudflare-worker/test/golden-scenarios.test.mjs` enforce this contract.

## Chat endpoint: `POST /`

### Request body (JSON)

| Field | Type | Required | Notes |
|---|---|---|---|
| `message` | string | yes | Trimmed; empty → `400`; >4000 chars → `400` |
| `history` | array<{role,content}> | no | Sanitized Worker-side: max 12 turns, 600 chars/turn, tool dumps dropped |
| `memory` | string | no | Android `UserMemoryStore` summary; trimmed |
| `profileId` | string | no | Default `"default"`; also accepted via `X-LoveBot-Profile-Id` header |
| `language` / `languageTag` / `languageName` | string | no | Resolved via `languageSupport.js` (16 languages); falls back to synced voice prefs, else `en-US` |
| `personality` | string | no | One of the 16 app personalities; unknown → Friendly style. Max 32 chars |
| `botName` | string | no | Display name used in persona instruction; sanitized, default `LoveBot` |
| `userNickname` | string | no | Addressed sparingly (≤1 in 4 replies); sanitized |
| `stream` | boolean | no | Also enabled by `Accept: text/event-stream` |

Invalid JSON body → `400`. Neither Workers AI binding nor `Nasha_Assistant`
secret configured → `500`.

### Non-streaming response (`application/json`)

```json
{
  "reply": "spoken, markdown-free text",
  "requestId": "8f770ed1-f73",
  "deviceAction": { "type": "…", "hour": 7, "minute": 30 },
  "deviceActions": [ ],
  "richPayload": { },
  "display": {
    "type": "general", "status": "success", "title": "LoveBot",
    "requestId": "8f770ed1-f73", "results": [],
    "speech": "spoken, markdown-free text", "expression": "speaking"
  }
}
```

`requestId`/`display` are the additive ESP32 display protocol (see
`ESP32_DISPLAY_PROTOCOL.md`); Android ignores unknown fields.

Headers: `X-Nasha-Language`, `X-Nasha-Cache: HIT|MISS|BYPASS`,
`X-Nasha-Cache-Scope`, `X-Nasha-Ai-Provider`, `X-Nasha-Ai-Model`,
`X-Nasha-Fallback-Reason`, `X-Nasha-Trim-Cache`, `X-Nasha-Direct`,
`X-Nasha-Quota-Fallback` (present only when applicable).

### Streaming response (`text/event-stream`)

- `event: delta` — `{delta: string}` fragments (TTS starts on first sentence)
- `event: done` — terminal payload, same shape as the JSON response above
- `event: error` — `{error: string}`

If the Worker returns plain JSON to a streaming client, the Android parser
treats it as a completed reply (see `NashaAiApiService` fallback).

### Errors

| Condition | Worker | Android user message |
|---|---|---|
| Empty message | `400` (Worker) / local guard | "I didn't catch any words…" |
| No internet | — | "No internet connection…" |
| Timeout | upstream `502 TIMEOUT_ERROR` | "Still couldn't finish fetching live results…" |
| Quota (4006 neurons) | Gemini backup, else `QUOTA_FALLBACK` deterministic reply | Normal reply, or quota message after 5:30 AM IST reset |
| HTTP 401/403 | `502 AUTH_ERROR` (redacted) | "AI request failed (HTTP …)" |
| HTTP 429 | `502 RATE_LIMITED` | "Too many requests right now…" |
| HTTP 5xx / other upstream | `502` | "LoveBot AI service is temporarily unavailable…" |
| Empty/invalid AI reply | `502 EMPTY_AI_REPLY` / `InvalidJson` | "LoveBot AI returned an empty reply…" |

## Routing tiers (Worker `router.js`)

`FOOD_LOCATION_GATE` → `DIRECT_EXECUTION` (date/time, weather, gold, stock,
preferences, Chennai suburban — zero AI calls for English) →
`HYBRID_COMBINED` / `BASIC_TOOLS` / `ADVANCED_TOOLS_DIRECT` /
`CONVERSATIONAL_DIRECT` / `STATIC_DIRECT` / `ADVANCED_TOOLS` (LLM tool
selection via auto-trim) → `QUOTA_FALLBACK`.

Live facts (prices, times, weather, schedules, seats) must come from tools;
the system prompt forbids guessing and booking requires `confirmed=true`.

## Tools

- **Basic (5):** `getCurrentDateTime`, `getGoldPrice`, `getWeather`,
  `getStockQuote`, `executeDeviceAction`
- **Advanced (70):** knowledge/search (`webSearch`, `fetchWebpage`,
  `getWikiSummary`, `searchNews`, `researchWithGemini`, …), lifestyle
  (outfit, meals, recipes, cosmetics), preferences, movies, trains/buses,
  shopping price comparison + purchase, quick commerce, Zomato, Chennai
  suburban trains, connected accounts. Full list: `createAdvancedTools()` in
  `tools/advancedTools.js`.

## Other endpoints (summary)

| Route | Purpose |
|---|---|
| `POST /esp32/talk` | ESP32: persona-aware chat reply, optional `format:"json"` display payload (see `ESP32_DISPLAY_PROTOCOL.md`) |
| `POST /tts`, `GET /voices`, `GET /tts/health` | Speech synthesis gateway (profile-authenticated) |
| `GET/POST /voice/preferences` | Per-profile voice/language prefs |
| `/purchase/search|prepare|confirm` | Quick-commerce purchase flow |
| `/accounts`, `/accounts/connect|disconnect|oauth/callback` | Connected-account (OAuth) management |
| `GET /price-history`, `POST /price-history/track` | Price tracking |
| `GET/POST /chennai-trains`, `POST /chennai-trains/refresh` | Chennai suburban timetable |
| `/audio/pair|session/create|session/join|connect` | Cloudflare audio relay (WebSocket, Durable Object) |
| `/api/search`, `/api/bus/open`, `/api/actors`, `/api/usage`, `/api/storage/*`, `/api/supabase/*`, `/admin/database` | Unified search/execution and admin APIs |

## Caching

Responses are cached by (language × personality × scope): shared, session
(memory+history digest), and lifestyle (prefs/food-location digest). TTLs in
`cache.js` (`resolveResponseCacheTtlMs`); commerce/travel, preferences and
creative-variety requests are never cached. A reply cached for one persona is
never served to another.

## Sampling

Temperature is intent-aware (`resolveResponseTemperature`): 0 tool-trim,
0.25 factual/tool-backed, 0.45 tool choice, 0.7 conversational, 0.85 creative.
Default `max_tokens` 300, 650 for detailed plans/comparisons/recipes.
