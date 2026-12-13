# LoveBot Request/Response Coverage Report

Generated from the golden-scenario program (see
`REQUEST_RESPONSE_CONTRACT.md` for the contract being enforced).
All tests are deterministic: AI providers and external APIs are faked, so
results do not depend on network, quota, or live prices.

## Totals (verified locally, 2026-12-13)

| Suite | Result |
|---|---|
| Worker (`npm test` in `cloudflare-worker/`) | **293 / 293 pass** (166 pre-existing + 127 golden) |
| Android (`:app:testDebugUnitTest`) | **151 tests, 11 suites, 0 failures** |

## Golden coverage (`test/golden-scenarios.test.mjs`, 127 tests)

| Area | Coverage |
|---|---|
| Advanced tools | **70 / 70 individually** — 67 tool-execution rows + `managePreferences`, `searchChennaiSuburbanTrains`, `getChennaiTrainRoute` via deterministic direct scenarios. Each asserts HTTP 200, markdown-free reply, and that the named tool actually executed. |
| Basic tools | 5 / 5 — date/time, weather, gold, stock via deterministic direct execution (asserts **0 AI calls** for English + `X-Nasha-Direct`); `executeDeviceAction` (alarm) asserts the returned `deviceAction` payload. |
| Conversational | Greeting (temp 0.7), joke + story (temp 0.85), trim calls temp 0, markdown stripping, history follow-up, memory recall via system prompt. |
| Personas | **16 / 16** — each personality's style keyword + bot name must appear in the model system prompt (Mother … Calm). |
| Languages | **16 / 16** — language instruction (or intentional absence for en-US) + `X-Nasha-Language` header per tag. |
| Streaming | SSE `delta`→`done` for chat and for a tool-backed reply; done payload carries the full reply. |
| Errors/edges | Empty, overlong (>4000), invalid JSON, non-string and missing `message` → 400; missing AI config → 500; upstream 503 → 502 with no fabricated reply; quota 4006 on creative request → honest 200 fallback; 20-turn history truncated to last 12; persona cache isolation (different personas never share a cached reply). |
| Android contract | 5 new tests (`AssistantPersonaRequestTest`): persona fields in plain + streaming payloads, blank-field omission, repository threading (+ profile header), ViewModel passing fresh settings. Plus `VoiceStudioTest` personality persistence asserts. |

## Bugs found by golden testing and fixed

1. **`refreshChennaiSuburbanTimetable` was unreachable from chat** — the
   deterministic Chennai shortcut always ran search and Tier-2 detection
   never selected the refresh tool. Fixed in `router.js`
   (explicit refresh+timetable now routes to the refresh tool).
2. **History silently halved** — Android sends 12 turns, Worker kept 6.
   `sanitizeConversationHistory` default raised to 12, matching the
   contract and Android `MAX_HISTORY_TURNS`.

## Explicit decisions / deferred items

- **Typed vs voice mode — not separated.** Both paths speak the reply via
  TTS, so a longer "typed" answer would still be read aloud; detail already
  expands via `DETAILED_RESPONSE_PATTERN` (650 tokens) for plans/recipes/
  comparisons. Revisit only if a silent text-only mode is added.
- **Filler phrase while tools run — deferred.** A spoken filler would need a
  new SSE event type so it is not merged into the reply transcript/TTS
  queue; current streaming already starts speech on the first sentence.
- **Deterministic direct replies stay templated (English).** Factual
  answers (time/weather/gold/stock) intentionally put accuracy before
  persona flavour; persona styling applies to LLM-routed replies.
- **Live external APIs are mocked in the deterministic suite.**
  `test/live-apis.test.mjs` remains the manual live smoke path.
- **Instrumented UI tests deferred.** Only a placeholder exists; compose
  test dependencies and an emulator are not set up in this environment.
  CI at least compile-checks them (`assembleDebugAndroidTest`).
- **ESP32 hardware** is covered by protocol unit tests
  (`esp32-protocol.test.mjs`, `Esp32DisplayProtocolTest`); on-device checks
  remain manual per `docs/ESP32_DISPLAY_PROTOCOL.md`.
- **Deployment pending:** the persona/temperature Worker changes still need
  `npm run deploy` in `cloudflare-worker/` to go live.
- **Duplicate project:** `LoveBotConnect/` (stale, 2026-12-10) is not kept
  in sync; `Nasha_Assisstant/` is canonical. Delete or archive the stale
  copy to avoid testing the wrong tree.
