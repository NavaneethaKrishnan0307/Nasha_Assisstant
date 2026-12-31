import test from "node:test";
import assert from "node:assert/strict";
import {
  classifyCloudflareAiError,
  DEFAULT_GEMINI_MODEL,
  DEFAULT_MODEL
} from "../src/aiAdapter.js";
import {
  buildGeminiRequestPayload,
  normalizeGeminiResponse
} from "../src/geminiProvider.js";
import { createWorkerHandler } from "../src/worker.js";

function createDualProviderFetchMock({
  cfResponder,
  geminiResponder,
  externalResponder
}) {
  return async (url, options = {}) => {
    const u = String(url);
    if (u.includes("api.cloudflare.com/client/v4/accounts/")) {
      const payload = JSON.parse(options.body || "{}");
      return cfResponder(payload, u, options);
    }
    if (u.includes("generativelanguage.googleapis.com/")) {
      const payload = JSON.parse(options.body || "{}");
      return geminiResponder(payload, u, options);
    }
    return externalResponder(u, options);
  };
}

function captureConsoleLogs(fn) {
  const logs = [];
  const origLog = console.log;
  const origWarn = console.warn;
  const origError = console.error;
  console.log = (...args) => logs.push({ level: "log", text: args.join(" ") });
  console.warn = (...args) => logs.push({ level: "warn", text: args.join(" ") });
  console.error = (...args) => logs.push({ level: "error", text: args.join(" ") });

  return Promise.resolve()
    .then(fn)
    .finally(() => {
      console.log = origLog;
      console.warn = origWarn;
      console.error = origError;
    })
    .then((result) => ({ result, logs }));
}

test("Test 1 & 8: Gemini Flash primary success handles normal conversation without calling Cloudflare", async () => {
  let geminiCalls = 0;
  let cfCalls = 0;

  const mockFetch = createDualProviderFetchMock({
    cfResponder: async () => {
      cfCalls++;
      throw new Error("Cloudflare must not be called when Gemini primary succeeds");
    },
    geminiResponder: async (payload) => {
      geminiCalls++;
      if (payload.tools?.[0]?.functionDeclarations?.[0]?.name === "chooseTool") {
        return Response.json({
          candidates: [
            {
              content: {
                role: "model",
                parts: [{ functionCall: { name: "chooseTool", args: { tools: [] } } }]
              }
            }
          ]
        });
      }
      return Response.json({
        candidates: [
          {
            content: {
              role: "model",
              parts: [{ text: "I am doing great! How can I help?" }]
            }
          }
        ]
      });
    },
    externalResponder: async () => {
      throw new Error("Unexpected external fetch");
    }
  });

  const handler = createWorkerHandler({ fetchImpl: mockFetch });
  const { result: res, logs } = await captureConsoleLogs(() =>
    handler.fetch(
      new Request("https://example.com/", {
        method: "POST",
        body: JSON.stringify({ message: "Hello Nasha, how are you today?" })
      }),
      {
        Nasha_Assistant: "cf-secret",
        GEMINI_API_KEY: "AIzaFakeSecretKeyForTestingOnly12345"
      }
    )
  );

  assert.equal(res.status, 200);
  assert.equal(cfCalls, 0);
  assert.equal(geminiCalls, 2, "trim + final both run on Gemini primary");
  assert.equal(res.headers.get("X-Nasha-Ai-Provider"), "google_ai_studio");
  assert.equal(res.headers.get("X-Nasha-Ai-Model"), DEFAULT_GEMINI_MODEL);
  assert.equal(res.headers.get("X-Nasha-Fallback-Reason"), null);

  const json = await res.json();
  assert.equal(json.reply, "I am doing great! How can I help?");
  assert.equal(logs.some((l) => l.text.includes("AIzaFakeSecretKeyForTestingOnly12345")), false);
  assert.equal(logs.some((l) => l.text.includes('"selectedProvider":"google_ai_studio"')), true);
});

test("Test 2 & 4: Gemini quota exceeded triggers Cloudflare Gemma backup and preserves Android response format", async () => {
  let geminiCalls = 0;
  let cfBindingCalls = 0;
  let seenUrl = "";
  let seenHeaders = null;
  let seenBody = null;

  const mockFetch = createDualProviderFetchMock({
    cfResponder: async () => {
      throw new Error("Should use env.AI binding in this test");
    },
    geminiResponder: async (payload, url, options) => {
      geminiCalls++;
      seenUrl = url;
      seenHeaders = options.headers;
      seenBody = payload;
      return Response.json(
        {
          error: {
            code: 429,
            message: "Resource has been exhausted. Check your quota.",
            status: "RESOURCE_EXHAUSTED"
          }
        },
        { status: 429 }
      );
    },
    externalResponder: async () => new Response("")
  });

  const env = {
    AI: {
      async run(model, payload) {
        cfBindingCalls++;
        const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
        if (toolNames.includes("chooseTool")) {
          return {
            choices: [{
              message: {
                role: "assistant",
                content: "",
                tool_calls: [{
                  id: "c1",
                  type: "function",
                  function: { name: "chooseTool", arguments: JSON.stringify({ tools: [] }) }
                }]
              }
            }]
          };
        }
        return {
          choices: [{
            message: { role: "assistant", content: "**Monsoon Rain**: Silver clouds drift across the warm evening sky." }
          }]
        };
      }
    },
    GEMINI_API_KEY: "AIzaFakeSecretKeyForTestingOnly12345"
  };

  const handler = createWorkerHandler({ fetchImpl: mockFetch });
  const { result: res, logs } = await captureConsoleLogs(() =>
    handler.fetch(
      new Request("https://example.com/", {
        method: "POST",
        body: JSON.stringify({ message: "Write a one-sentence poem about monsoon rain" })
      }),
      env
    )
  );

  assert.equal(res.status, 200);
  assert.equal(geminiCalls, 1, "Gemini quota failure on first call must switch to Gemma for the rest of the request");
  assert.equal(cfBindingCalls, 2, "Gemma handles trim + final after failover");
  assert.match(seenUrl, /generativelanguage\.googleapis\.com\/v1beta\/models\/gemini-3\.5-flash-lite:generateContent$/);
  assert.equal(seenUrl.includes("AIza"), false, "API key must never appear in URL");
  assert.equal(new Headers(seenHeaders).get("x-goog-api-key"), "AIzaFakeSecretKeyForTestingOnly12345");
  assert.ok(seenBody.contents?.[0]?.parts?.[0]?.text?.includes("monsoon rain"), "trim payload must carry the user request");
  assert.equal(res.headers.get("X-Nasha-Ai-Provider"), "cloudflare");
  assert.equal(res.headers.get("X-Nasha-Ai-Model"), DEFAULT_MODEL);
  assert.equal(res.headers.get("X-Nasha-Fallback-Reason"), "quota_exceeded");

  const json = await res.json();
  // Additive ESP32 display fields (requestId/display) are intentionally
  // present; the Android parser reads known keys and ignores the rest.
  assert.deepEqual(Object.keys(json), ["reply", "requestId", "display"]);
  assert.equal(json.reply, "Monsoon Rain: Silver clouds drift across the warm evening sky.");
  assert.equal(logs.some((l) => l.text.includes("AIzaFakeSecretKeyForTestingOnly12345")), false);
  assert.equal(logs.some((l) => l.text.includes('"backupActivated":true')), true);
});

test("Test 3: Eligible Gemini 429 quota and 503 errors fallback to Cloudflare Gemma, while 401 and 400 bad-request do NOT", async () => {
  const geminiErrorFor = (mode) =>
    mode === "429"
      ? Response.json(
          { error: { code: 429, message: "Resource has been exhausted. Check your quota.", status: "RESOURCE_EXHAUSTED" } },
          { status: 429 }
        )
      : Response.json(
          { error: { code: 503, message: "The service is currently unavailable.", status: "UNAVAILABLE" } },
          { status: 503 }
        );

  for (const mode of ["429", "503"]) {
    let geminiCalled = 0;
    let cfBindingCalls = 0;
    const mockFetch = createDualProviderFetchMock({
      cfResponder: async () => {
        throw new Error("Should use env.AI binding in this test");
      },
      geminiResponder: async () => {
        geminiCalled++;
        return geminiErrorFor(mode);
      },
      externalResponder: async () => new Response("")
    });

    const env = {
      AI: {
        async run(model, payload) {
          cfBindingCalls++;
          const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
          if (toolNames.includes("chooseTool")) {
            return {
              choices: [{
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [{
                    id: "c1",
                    type: "function",
                    function: { name: "chooseTool", arguments: JSON.stringify({ tools: [] }) }
                  }]
                }
              }]
            };
          }
          return {
            choices: [{ message: { role: "assistant", content: `Recovered via Gemma after ${mode}.` } }]
          };
        }
      },
      Nasha_Assistant: "cf-secret",
      GEMINI_API_KEY: "AIzaFakeSecretKeyForTestingOnly12345"
    };

    const handler = createWorkerHandler({ fetchImpl: mockFetch });
    const res = await handler.fetch(
      new Request("https://example.com/", {
        method: "POST",
        body: JSON.stringify({ message: `Tell me a fun fact about oceans (${mode})` })
      }),
      env
    );
    assert.equal(res.status, 200);
    assert.ok(geminiCalled >= 1);
    assert.ok(cfBindingCalls >= 1, "Gemma backup must take over after Gemini failure");
    assert.equal(
      res.headers.get("X-Nasha-Fallback-Reason"),
      mode === "429" ? "quota_exceeded" : "upstream_http_503"
    );
    assert.match((await res.clone().json()).reply, new RegExp(`Recovered via Gemma after ${mode}`));
  }

  for (const nonFallbackStatus of [401, 400]) {
    let cfBindingCalls = 0;
    const mockFetch = createDualProviderFetchMock({
      cfResponder: async () => {
        throw new Error("Should use env.AI binding in this test");
      },
      geminiResponder: async () =>
        Response.json(
          {
            error: {
              code: nonFallbackStatus,
              message:
                nonFallbackStatus === 401
                  ? "API key not valid. Please pass a valid API key."
                  : "Invalid JSON payload received. Expecting a valid request.",
              status: nonFallbackStatus === 401 ? "UNAUTHENTICATED" : "INVALID_ARGUMENT"
            }
          },
          { status: nonFallbackStatus }
        ),
      externalResponder: async () => new Response("")
    });

    const env = {
      AI: {
        async run() {
          cfBindingCalls++;
          throw new Error("Must NOT fallback on auth or invalid user request");
        }
      },
      Nasha_Assistant: "cf-secret",
      GEMINI_API_KEY: "AIzaFakeSecretKeyForTestingOnly12345"
    };

    const handler = createWorkerHandler({ fetchImpl: mockFetch });
    const res = await handler.fetch(
      new Request("https://example.com/", {
        method: "POST",
        body: JSON.stringify({ message: `Hello test ${nonFallbackStatus}` })
      }),
      env
    );
    assert.equal(res.status, 502);
    assert.equal(cfBindingCalls, 0, `Status ${nonFallbackStatus} must NOT trigger Gemma backup`);
  }

  assert.equal(
    classifyCloudflareAiError(new TypeError("Cannot read properties of undefined")).fallbackEligible,
    false
  );
});

test("Test 5: Both providers unavailable returns graceful error response without exposing secrets", async () => {
  const mockFetch = createDualProviderFetchMock({
    cfResponder: async () => {
      throw new Error("Should use env.AI binding in this test");
    },
    geminiResponder: async () =>
      Response.json(
        { error: { code: 503, message: "The service is currently unavailable.", status: "UNAVAILABLE" } },
        { status: 503 }
      ),
    externalResponder: async () => new Response("")
  });

  const env = {
    AI: {
      async run() {
        const err = new Error("Cloudflare AI outage");
        err.code = 503;
        throw err;
      }
    },
    Nasha_Assistant: "cf-secret",
    GEMINI_API_KEY: "AIzaFakeSecretKeyForTestingOnly12345"
  };

  const handler = createWorkerHandler({ fetchImpl: mockFetch });
  const { result: res, logs } = await captureConsoleLogs(() =>
    handler.fetch(
      new Request("https://example.com/", {
        method: "POST",
        body: JSON.stringify({ message: "Explain quantum entanglement simply" })
      }),
      env
    )
  );

  assert.equal(res.status, 502);
  const json = await res.json();
  assert.match(json.error, /Both primary Google AI Studio and backup Cloudflare AI providers are unavailable/i);
  assert.equal(JSON.stringify(json).includes("AIza"), false);
  assert.equal(JSON.stringify(json).includes("cf-secret"), false);
  assert.equal(logs.some((l) => l.text.includes("AIzaFakeSecretKeyForTestingOnly12345")), false);
});

test("Test 6 & 7: BASIC_TOOLS and ADVANCED_TOOLS work through Google backup and NEVER execute the same tool twice on mid-flight failover", async () => {
  let externalWeatherCalls = 0;
  let externalHolidayCalls = 0;
  let cfSynthesisCalls = 0;

  const mockFetch = createDualProviderFetchMock({
    cfResponder: async () => {
      throw new Error("Holiday synthesis must use env.AI binding in this test");
    },
    geminiResponder: async (payload) => {
      const declNames = (payload.tools?.[0]?.functionDeclarations || []).map((d) => d.name);
      const hasFnResponse = payload.contents.some((c) =>
        c.parts?.some((p) => Boolean(p.functionResponse))
      );

      // Mid-flight holiday failover: Gemini requests the tool on turn 1,
      // the tool executes once, then Gemini quota is exhausted on turn 2
      // synthesis -> Cloudflare Gemma finishes WITHOUT re-running the tool.
      const holidayRespPart = payload.contents
        .flatMap((c) => c.parts || [])
        .find((p) => p.functionResponse?.name === "getPublicHolidays");
      if (holidayRespPart) {
        return Response.json(
          { error: { code: 429, message: "Resource has been exhausted. Check your quota.", status: "RESOURCE_EXHAUSTED" } },
          { status: 429 }
        );
      }
      if (declNames.includes("getPublicHolidays")) {
        return Response.json({
          candidates: [
            {
              content: {
                role: "model",
                parts: [
                  {
                    functionCall: { id: "g_hol_1", name: "getPublicHolidays", args: { country: "India" } },
                    thoughtSignature: "sig_hol_1"
                  }
                ]
              }
            }
          ]
        });
      }

      // Combined BASIC_TOOLS: time + weather via Gemini function calling
      if (declNames.includes("getCurrentDateTime") && declNames.includes("getWeather")) {
        if (!hasFnResponse) {
          return Response.json({
            candidates: [
              {
                content: {
                  role: "model",
                  parts: [
                    {
                      functionCall: { id: "g_t1", name: "getCurrentDateTime", args: { city: "Chennai" } },
                      thoughtSignature: "sig_time_1"
                    },
                    {
                      functionCall: { id: "g_w1", name: "getWeather", args: { city: "Chennai", day: "current" } }
                    }
                  ]
                }
              }
            ]
          });
        }
        const parts = payload.contents.flatMap((c) => c.parts || []);
        const timeData = parts.find((p) => p.functionResponse?.name === "getCurrentDateTime").functionResponse.response;
        const weatherData = parts.find((p) => p.functionResponse?.name === "getWeather").functionResponse.response;
        return Response.json({
          candidates: [
            {
              content: {
                role: "model",
                parts: [
                  {
                    text: `In Chennai it is ${timeData.time12h} and ${weatherData.current.temperatureC} degrees Celsius.`
                  }
                ]
              }
            }
          ]
        });
      }

      // Word definition via Gemini
      if (declNames.includes("getWordDefinition")) {
        if (!hasFnResponse) {
          return Response.json({
            candidates: [
              {
                content: {
                  role: "model",
                  parts: [{ functionCall: { name: "getWordDefinition", args: { word: "ephemeral" } } }]
                }
              }
            ]
          });
        }
        const def = payload.contents
          .flatMap((c) => c.parts || [])
          .find((p) => p.functionResponse?.name === "getWordDefinition").functionResponse.response;
        return Response.json({
          candidates: [
            {
              content: {
                role: "model",
                parts: [{ text: `Ephemeral means ${def.meanings[0].definitions[0].definition}` }]
              }
            }
          ]
        });
      }

      // Wiki summary via Gemini
      if (declNames.includes("getWikiSummary")) {
        if (!hasFnResponse) {
          return Response.json({
            candidates: [
              {
                content: {
                  role: "model",
                  parts: [{ functionCall: { name: "getWikiSummary", args: { topic: "ISRO" } } }]
                }
              }
            ]
          });
        }
        const wiki = payload.contents
          .flatMap((c) => c.parts || [])
          .find((p) => p.functionResponse?.name === "getWikiSummary").functionResponse.response;
        return Response.json({
          candidates: [
            { content: { role: "model", parts: [{ text: wiki.summary }] } }
          ]
        });
      }

      throw new Error(`Unexpected Gemini declarations: ${JSON.stringify(declNames)}`);
    },
    externalResponder: async (url) => {
      if (url.includes("geocoding-api.open-meteo.com")) {
        return Response.json({
          results: [{ name: "Chennai", country: "India", latitude: 13.08, longitude: 80.27, timezone: "Asia/Kolkata" }]
        });
      }
      if (url.includes("api.open-meteo.com/v1/forecast")) {
        externalWeatherCalls++;
        return Response.json({
          timezone: "Asia/Kolkata",
          current: {
            time: "2026-12-06T20:00",
            temperature_2m: 28,
            relative_humidity_2m: 72,
            apparent_temperature: 30,
            precipitation: 0,
            weather_code: 1,
            wind_speed_10m: 9
          },
          daily: {
            time: ["2026-12-06"],
            weather_code: [1],
            temperature_2m_max: [31],
            temperature_2m_min: [24],
            precipitation_probability_max: [10],
            precipitation_sum: [0],
            wind_speed_10m_max: [12]
          }
        });
      }
      if (url.includes("date.nager.at")) {
        externalHolidayCalls++;
        return new Response(null, { status: 204 });
      }
      if (url.includes("calendar.google.com/calendar/ical/en.indian")) {
        return new Response(
          "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nDTSTART;VALUE=DATE:20261225\r\nSUMMARY:Christmas\r\nEND:VEVENT\r\nEND:VCALENDAR",
          { status: 200 }
        );
      }
      if (url.includes("dictionaryapi.dev")) {
        return Response.json([
          {
            word: "ephemeral",
            meanings: [{ partOfSpeech: "adjective", definitions: [{ definition: "lasting for a very short time" }] }]
          }
        ]);
      }
      if (url.includes("en.wikipedia.org/api/rest_v1/page/summary")) {
        return Response.json({
          title: "ISRO",
          extract: "The Indian Space Research Organisation is India's national space agency."
        });
      }
      throw new Error(`Unexpected external URL: ${url}`);
    }
  });

  const handler = createWorkerHandler({
    fetchImpl: mockFetch,
    nowProvider: () => new Date("2026-12-06T14:30:00Z")
  });
  const env = {
    AI: {
      async run(model, payload) {
        cfSynthesisCalls++;
        const toolMsg = (payload.messages || []).find(
          (m) => m.role === "tool" && m.name === "getPublicHolidays"
        );
        if (!toolMsg) {
          throw new Error("Gemma synthesis expected the holiday tool output in messages");
        }
        const holidayData = JSON.parse(toolMsg.content);
        return {
          choices: [{
            message: {
              role: "assistant",
              content: `The next public holiday in India is ${holidayData.nextHoliday.name} on ${holidayData.nextHoliday.date}.`
            }
          }]
        };
      }
    },
    Nasha_Assistant: "cf-secret",
    GEMINI_API_KEY: "AIzaFakeSecretKeyForTestingOnly12345"
  };

  // Mid-flight failover: Gemini called getPublicHolidays -> tool ran ONCE ->
  // Gemini quota exhausted on turn 2 -> Gemma finished without re-running tool
  const holidayRes = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What is the next public holiday in India?" })
    }),
    env
  );
  assert.equal(holidayRes.status, 200);
  assert.equal(externalHolidayCalls, 1, "Public holiday tool must execute ONCE even across mid-flight failover");
  // ai-utils invokes the synthesis turn twice (recursive + top-level) with the
  // same tool-output payload; the invariant that matters is the holiday tool
  // executed exactly once (asserted above via externalHolidayCalls).
  assert.ok(cfSynthesisCalls >= 1, "Gemma must synthesize after Gemini quota failover");
  assert.match((await holidayRes.json()).reply, /Christmas on 2026-12-25/);

  // Combined BASIC_TOOLS via Gemini backup
  const basicRes = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Tell me the time and weather in Chennai" })
    }),
    env
  );
  assert.equal(basicRes.status, 200);
  assert.equal(externalWeatherCalls, 1);
  assert.match((await basicRes.json()).reply, /8:00 PM and 28 degrees Celsius/);

  // Dictionary & Wiki via Gemini backup
  const defRes = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Define ephemeral" })
    }),
    env
  );
  assert.equal(defRes.status, 200);
  assert.match((await defRes.json()).reply, /lasting for a very short time/i);

  const wikiRes = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Tell me about ISRO on Wikipedia" })
    }),
    env
  );
  assert.equal(wikiRes.status, 200);
  assert.match((await wikiRes.json()).reply, /Indian Space Research Organisation/i);
});

test("Test 9: Invalid Google API key produces clear server-side diagnostic without exposing the key", async () => {
  const fakeBadKey = "AIzaInvalidTestKey9876543210987654321";
  let cfCalls = 0;

  const mockFetch = createDualProviderFetchMock({
    cfResponder: async () => {
      cfCalls++;
      return Response.json({ success: false, errors: [{ code: 4006, message: "Neurons exhausted" }] }, { status: 400 });
    },
    geminiResponder: async () =>
      Response.json(
        {
          error: {
            code: 400,
            message: `API key not valid. Key ${fakeBadKey} rejected.`,
            status: "INVALID_ARGUMENT",
            details: [{ "@type": "type.googleapis.com/google.rpc.ErrorInfo", reason: "API_KEY_INVALID" }]
          }
        },
        { status: 400 }
      ),
    externalResponder: async () => new Response("")
  });

  const handler = createWorkerHandler({ fetchImpl: mockFetch });
  const { result: res, logs } = await captureConsoleLogs(() =>
    handler.fetch(
      new Request("https://example.com/", {
        method: "POST",
        body: JSON.stringify({ message: "Hello there" })
      }),
      {
        Nasha_Assistant: "cf-secret",
        GEMINI_API_KEY: fakeBadKey
      }
    )
  );

  assert.equal(res.status, 502);
  const bodyText = await res.text();
  assert.equal(bodyText.includes(fakeBadKey), false, "API key must NEVER appear in response");
  const json = JSON.parse(bodyText);
  assert.match(json.error, /authentication failed/i);

  assert.equal(cfCalls, 0, "Auth failure on the Gemini primary must NOT fall back to Cloudflare");
  const diagnosticLog = logs.find((l) => l.text.includes("aiPrimaryDiagnostic"));
  assert.ok(diagnosticLog, "Must log clear server-side diagnostic for invalid GEMINI_API_KEY");
  assert.match(diagnosticLog.text, /Verify the GEMINI_API_KEY Worker secret/);
  assert.equal(logs.some((l) => l.text.includes(fakeBadKey)), false, "API key must NEVER appear in logs");
});

test("Configured GEMINI_MODEL override falls back to Gemma when the Gemini model cannot call tools", async () => {
  let requestedModelUrl = "";
  const mockFetch = createDualProviderFetchMock({
    cfResponder: async () => {
      throw new Error("Should use env.AI binding in this test");
    },
    geminiResponder: async (_payload, url) => {
      requestedModelUrl = url;
      return Response.json(
        {
          error: {
            code: 400,
            message: "Function calling is not enabled for models/gemma-3-27b-it",
            status: "INVALID_ARGUMENT"
          }
        },
        { status: 400 }
      );
    },
    externalResponder: async (url) => {
      if (url.includes("date.nager.at")) return new Response(null, { status: 204 });
      if (url.includes("calendar.google.com/calendar/ical/en.indian")) {
        return new Response(
          "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nDTSTART;VALUE=DATE:20261225\r\nSUMMARY:Christmas\r\nEND:VEVENT\r\nEND:VCALENDAR",
          { status: 200 }
        );
      }
      return new Response("");
    }
  });

  const env = {
    AI: {
      async run(model, payload) {
        const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
        const toolMsg = (payload.messages || []).find(
          (m) => m.role === "tool" && m.name === "getPublicHolidays"
        );
        if (toolMsg) {
          const holidayData = JSON.parse(toolMsg.content);
          return {
            choices: [{
              message: {
                role: "assistant",
                content: `The next public holiday in India is ${holidayData.nextHoliday.name} on ${holidayData.nextHoliday.date}.`
              }
            }]
          };
        }
        if (toolNames.includes("chooseTool")) {
          return {
            choices: [{
              message: {
                role: "assistant",
                content: "",
                tool_calls: [{
                  id: "c1",
                  type: "function",
                  function: { name: "chooseTool", arguments: JSON.stringify({ tools: ["getPublicHolidays"] }) }
                }]
              }
            }]
          };
        }
        return {
          choices: [{
            message: {
              role: "assistant",
              content: "",
              tool_calls: [{
                id: "cf_hol_1",
                type: "function",
                function: { name: "getPublicHolidays", arguments: JSON.stringify({ country: "India" }) }
              }]
            }
          }]
        };
      }
    },
    Nasha_Assistant: "cf-secret",
    GEMINI_API_KEY: "AIzaFakeSecretKeyForTestingOnly12345",
    GEMINI_MODEL: "gemma-3-27b-it"
  };

  const handler = createWorkerHandler({
    fetchImpl: mockFetch,
    nowProvider: () => new Date("2026-12-07T08:00:00Z")
  });
  const res = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What is the next public holiday in India?" })
    }),
    env
  );

  assert.equal(res.status, 200, "Gemma backup must complete the request when the Gemini model cannot call tools");
  assert.match(requestedModelUrl, /models\/gemma-3-27b-it:generateContent$/);
  assert.equal(res.headers.get("X-Nasha-Ai-Provider"), "cloudflare");
  assert.equal(res.headers.get("X-Nasha-Fallback-Reason"), "primary_tools_unsupported");
  assert.match((await res.json()).reply, /Christmas on 2026-12-25/);
});

test("buildGeminiRequestPayload and normalizeGeminiResponse preserve thoughtSignature and tool call IDs", () => {
  const payload = buildGeminiRequestPayload({
    messages: [
      { role: "system", content: "You are Nasha." },
      { role: "user", content: "Weather in Chennai?" },
      {
        role: "assistant",
        content: "",
        tool_calls: [
          {
            id: "call_1",
            type: "function",
            function: { name: "getWeather", arguments: '{"city":"Chennai"}' },
            thoughtSignature: "real_sig_abc",
            providerCallId: "gem_call_99"
          }
        ]
      },
      { role: "tool", tool_call_id: "call_1", name: "getWeather", content: '{"ok":true,"temp":29}' }
    ],
    tools: [
      {
        type: "function",
        function: {
          name: "getWeather",
          description: "Get weather",
          parameters: { type: "object", properties: { city: { type: "string" } } }
        }
      }
    ],
    maxTokens: 300
  });

  assert.equal(payload.contents[1].parts[0].thoughtSignature, "real_sig_abc");
  assert.equal(payload.contents[1].parts[0].functionCall.id, "gem_call_99");
  assert.equal(payload.contents[2].parts[0].functionResponse.id, "gem_call_99");

  const normalized = normalizeGeminiResponse({
    candidates: [
      {
        content: {
          role: "model",
          parts: [
            { thought: true, text: "Hidden chain of thought" },
            { text: "It is 29 degrees in Chennai." }
          ]
        }
      }
    ]
  });
  assert.equal(normalized.response, "It is 29 degrees in Chennai.");
  assert.deepEqual(normalized.tool_calls, []);
});

test("Failover Scenarios 3, 4, 5, 6, 8: Gemini primary enforces webSearch via ANY toolConfig when search is required, and router blocks outdated memory on search failure", async () => {
  // Scenario 3 + 4 + 5: Gemini is primary now; buildGeminiRequestPayload
  // forces webSearch via mode=ANY for required-search routes, and Gemini
  // summarizes verified results. Cloudflare must not be called.
  const observedGeminiToolConfigs = [];
  let webSearchHits = 0;
  let cfCalls = 0;

  const mockFetchSuccess = createDualProviderFetchMock({
    cfResponder: async () => {
      cfCalls++;
      throw new Error("Cloudflare must not be called when Gemini primary succeeds");
    },
    geminiResponder: async (payload) => {
      observedGeminiToolConfigs.push(payload.toolConfig || null);
      const hasFnResponse = payload.contents.some((c) =>
        c.parts?.some((p) => Boolean(p.functionResponse))
      );
      if (!hasFnResponse) {
        return Response.json({
          candidates: [
            {
              content: {
                role: "model",
                parts: [
                  {
                    functionCall: {
                      name: "webSearch",
                      args: { query: "current Chief Minister Tamil Nadu" }
                    }
                  }
                ]
              }
            }
          ]
        });
      }
      const searchRes = payload.contents
        .flatMap((c) => c.parts || [])
        .find((p) => p.functionResponse?.name === "webSearch").functionResponse.response;
      assert.equal(searchRes.ok, true);
      assert.ok(searchRes.results.some((r) => r.title.includes("Joseph Vijay")));
      return Response.json({
        candidates: [
          {
            content: {
              role: "model",
              parts: [
                {
                  text: `The current Chief Minister of Tamil Nadu is C. Joseph Vijay, according to the Government of Tamil Nadu (${searchRes.results[0].url}).`
                }
              ]
            }
          }
        ]
      });
    },
    externalResponder: async (url) => {
      if (url.includes("bing.com/news/search")) {
        webSearchHits++;
        return new Response(
          `<rss><channel><item><title>C. Joseph Vijay sworn in as Chief Minister of Tamil Nadu</title><link>https://www.bing.com/news/apiclick.aspx?url=${encodeURIComponent(
            "https://www.tn.gov.in/cm"
          )}</link><description>Official Tamil Nadu Government update: C. Joseph Vijay assumed office as Chief Minister.</description></item></channel></rss>`
        );
      }
      return new Response("");
    }
  });

  const handlerOk = createWorkerHandler({ fetchImpl: mockFetchSuccess });
  const okRes = await handlerOk.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Who is the current Chief Minister of Tamil Nadu?" })
    }),
    {
      Nasha_Assistant: "cf-secret",
      GEMINI_API_KEY: "AIzaFakeSecretKeyForTestingOnly12345"
    }
  );

  assert.equal(okRes.status, 200);
  assert.equal(cfCalls, 0);
  assert.equal(okRes.headers.get("X-Nasha-Ai-Provider"), "google_ai_studio");
  assert.equal(okRes.headers.get("X-Nasha-Fallback-Reason"), null);
  assert.equal(observedGeminiToolConfigs[0]?.functionCallingConfig?.mode, "ANY");
  assert.deepEqual(observedGeminiToolConfigs[0]?.functionCallingConfig?.allowedFunctionNames, ["webSearch"]);
  assert.equal(observedGeminiToolConfigs[1], null, "Turn 2 synthesis must NOT force another tool call");
  assert.equal(webSearchHits, 1);
  const okJson = await okRes.json();
  assert.match(okJson.reply, /Joseph Vijay/);
  assert.match(okJson.reply, /https:\/\/www\.tn\.gov\.in\/cm/);

  // Scenario 6 + 8: Web search fails and the model attempts to answer from outdated memory ("M.K. Stalin") ->
  // Router safety guard blocks outdated memory and reports verification failure honestly.
  const mockFetchSearchFails = createDualProviderFetchMock({
    cfResponder: async () => {
      throw new Error("Cloudflare must not be called when Gemini primary handles the request");
    },
    geminiResponder: async (payload) => {
      const hasFnResponse = payload.contents.some((c) =>
        c.parts?.some((p) => Boolean(p.functionResponse))
      );
      if (!hasFnResponse) {
        return Response.json({
          candidates: [
            {
              content: {
                role: "model",
                parts: [{ functionCall: { name: "webSearch", args: { query: "Chief Minister Tamil Nadu" } } }]
              }
            }
          ]
        });
      }
      return Response.json({
        candidates: [
          {
            content: {
              role: "model",
              parts: [{ text: "The current Chief Minister of Tamil Nadu is M.K. Stalin." }]
            }
          }
        ]
      });
    },
    externalResponder: async () => new Response("Search unavailable", { status: 503 })
  });

  const handlerFail = createWorkerHandler({ fetchImpl: mockFetchSearchFails });
  const failRes = await handlerFail.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Who is the current Chief Minister of Tamil Nadu?" })
    }),
    {
      Nasha_Assistant: "cf-secret",
      GEMINI_API_KEY: "AIzaFakeSecretKeyForTestingOnly12345"
    }
  );
  assert.equal(failRes.status, 200);
  const failJson = await failRes.json();
  assert.equal(failJson.reply.includes("Stalin"), false, "Outdated memory must be blocked when live search fails");
  assert.match(failJson.reply, /could not verify/i);
});

test("buildGeminiRequestPayload skips mode=ANY on Turn 1 for static queries once chooseTool returns []", () => {
  const choosePayload = buildGeminiRequestPayload({
    messages: [{ role: "user", content: "Who was the first Prime Minister of India?" }],
    tools: [
      {
        type: "function",
        function: {
          name: "chooseTool",
          description: "Choose tools",
          parameters: { type: "object", properties: { tools: { type: "array" } } }
        }
      }
    ]
  });
  assert.equal(choosePayload.toolConfig?.functionCallingConfig?.mode, "ANY");
  assert.deepEqual(choosePayload.toolConfig?.functionCallingConfig?.allowedFunctionNames, ["chooseTool"]);

  const staticAnswerPayload = buildGeminiRequestPayload({
    messages: [{ role: "user", content: "Who was the first Prime Minister of India?" }],
    tools: []
  });
  assert.equal(staticAnswerPayload.tools, undefined);
  assert.equal(staticAnswerPayload.toolConfig, undefined);
});
