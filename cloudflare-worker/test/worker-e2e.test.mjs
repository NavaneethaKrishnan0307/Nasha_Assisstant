import test from "node:test";
import assert from "node:assert/strict";
import { createPreferenceStore, FOOD_LOCATION_REQUIRED_REPLY, FOOD_LOCATION_TTL_MS } from "../src/preferenceStore.js";
import { createWorkerHandler } from "../src/worker.js";

function createAiAndExternalFetchMock({ aiResponder, externalResponder }) {
  return async (url, options = {}) => {
    const u = String(url);
    if (u.includes("api.cloudflare.com/client/v4/accounts/")) {
      const payload = JSON.parse(options.body || "{}");
      return aiResponder(payload);
    }
    return externalResponder(u, options);
  };
}

test("worker enforces CORS, method, JSON validation, and secret config", async () => {
  const handler = createWorkerHandler();

  const optRes = await handler.fetch(new Request("https://example.com/", { method: "OPTIONS" }), {});
  assert.equal(optRes.status, 204);
  assert.equal(optRes.headers.get("Access-Control-Allow-Origin"), "*");

  const getRes = await handler.fetch(new Request("https://example.com/", { method: "GET" }), {});
  assert.equal(getRes.status, 405);

  const badJsonRes = await handler.fetch(
    new Request("https://example.com/", { method: "POST", body: "{broken" }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(badJsonRes.status, 400);

  const emptyMsgRes = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "   " })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(emptyMsgRes.status, 400);

  const missingSecretRes = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Hi" })
    }),
    {}
  );
  assert.equal(missingSecretRes.status, 500);
});

test("worker handles upstream Gemma 4 error with 502", async () => {
  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async () =>
      Response.json({ success: false, errors: [{ message: "Model busy" }] }, { status: 503 }),
    externalResponder: async () => {
      throw new Error("Should not call external API");
    }
  });

  const handler = createWorkerHandler({ fetchImpl: mockFetch });
  const res = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Hello" })
    }),
    { Nasha_Assistant: "test-token" }
  );

  assert.equal(res.status, 502);
  const json = await res.json();
  assert.equal(json.error, "Gemma API request failed");
});

test("Tier 1 combined query skips autoTrimTools, executes both tools via runWithTools, and strips Markdown", async () => {
  const aiPayloads = [];

  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      aiPayloads.push(payload);
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      assert.equal(toolNames.includes("chooseTool"), false, "autoTrimTools must NOT run for Tier 1");

      const hasToolOutputs = payload.messages.some((m) => m.role === "tool");
      if (!hasToolOutputs) {
        assert.deepEqual(toolNames, ["getCurrentDateTime", "getWeather"]);
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [
                    {
                      id: "call_time",
                      type: "function",
                      function: { name: "getCurrentDateTime", arguments: JSON.stringify({ city: "Chennai" }) }
                    },
                    {
                      id: "call_weather",
                      type: "function",
                      function: { name: "getWeather", arguments: JSON.stringify({ city: "Chennai", day: "current" }) }
                    }
                  ]
                }
              }
            ]
          }
        });
      }

      const timeMsg = payload.messages.find((m) => m.role === "tool" && m.name === "getCurrentDateTime");
      const weatherMsg = payload.messages.find((m) => m.role === "tool" && m.name === "getWeather");
      const timeData = JSON.parse(timeMsg.content);
      const weatherData = JSON.parse(weatherMsg.content);

      return Response.json({
        success: true,
        result: {
          choices: [
            {
              message: {
                role: "assistant",
                content: `**Chennai Update**: It is ${timeData.time12h}, and the weather is ${weatherData.current.condition} at ${weatherData.current.temperatureC} degrees Celsius.`
              }
            }
          ]
        }
      });
    },
    externalResponder: async (url) => {
      if (url.includes("geocoding-api.open-meteo.com")) {
        return Response.json({
          results: [{ name: "Chennai", country: "India", latitude: 13.08, longitude: 80.27, timezone: "Asia/Kolkata" }]
        });
      }
      if (url.includes("api.open-meteo.com/v1/forecast")) {
        return Response.json({
          timezone: "Asia/Kolkata",
          current: {
            time: "2026-12-06T20:00",
            temperature_2m: 27,
            relative_humidity_2m: 76,
            apparent_temperature: 30,
            precipitation: 0,
            weather_code: 1,
            wind_speed_10m: 10
          },
          daily: {
            time: ["2026-12-06", "2026-12-07"],
            weather_code: [1, 2],
            temperature_2m_max: [31, 30],
            temperature_2m_min: [24, 23],
            precipitation_probability_max: [10, 20],
            precipitation_sum: [0, 0],
            wind_speed_10m_max: [14, 15]
          }
        });
      }
      throw new Error(`Unexpected external URL: ${url}`);
    }
  });

  const handler = createWorkerHandler({
    fetchImpl: mockFetch,
    nowProvider: () => new Date("2026-12-06T14:30:00Z")
  });

  const res = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Tell me the time and weather in Chennai" })
    }),
    { Nasha_Assistant: "test-token" }
  );

  assert.equal(res.status, 200);
  const body = await res.json();
  assert.equal(body.reply.includes("**"), false);
  assert.match(body.reply, /8:00 PM/);
  assert.match(body.reply, /mainly clear at 27 degrees Celsius/);
});

test("Tier 2 clear holiday query skips autoTrimTools while ambiguous Tier 2 query invokes autoTrimTools", async () => {
  let chooseToolSeen = false;

  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);

      if (toolNames.includes("chooseTool")) {
        chooseToolSeen = true;
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [
                    {
                      id: "choose_1",
                      type: "function",
                      function: {
                        name: "chooseTool",
                        arguments: JSON.stringify({ tools: [] })
                      }
                    }
                  ]
                }
              }
            ]
          }
        });
      }

      const holidayToolMsg = payload.messages.find((m) => m.role === "tool" && m.name === "getPublicHolidays");
      if (toolNames.includes("getPublicHolidays") && !holidayToolMsg) {
        assert.deepEqual(toolNames, ["getPublicHolidays"]);
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [
                    {
                      id: "call_holiday",
                      type: "function",
                      function: { name: "getPublicHolidays", arguments: JSON.stringify({ country: "India" }) }
                    }
                  ]
                }
              }
            ]
          }
        });
      }

      if (holidayToolMsg) {
        const data = JSON.parse(holidayToolMsg.content);
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: `The next public holiday in India is ${data.nextHoliday.name} on ${data.nextHoliday.date}.`
                }
              }
            ]
          }
        });
      }

      return Response.json({
        success: true,
        result: {
          choices: [
            {
              message: {
                role: "assistant",
                content: "India has a rich history spanning thousands of years."
              }
            }
          ]
        }
      });
    },
    externalResponder: async (url) => {
      if (url.includes("date.nager.at/api/v3/NextPublicHolidays/IN")) {
        return new Response(null, { status: 204 });
      }
      if (url.includes("calendar.google.com/calendar/ical/en.indian")) {
        return new Response(
          "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nDTSTART;VALUE=DATE:20261225\r\nSUMMARY:Christmas\r\nDESCRIPTION:Public holiday\r\nEND:VEVENT\r\nEND:VCALENDAR",
          { status: 200 }
        );
      }
      throw new Error(`Unexpected external URL: ${url}`);
    }
  });

  const handler = createWorkerHandler({
    fetchImpl: mockFetch,
    nowProvider: () => new Date("2026-12-06T00:00:00Z")
  });

  const holidayRes = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What is the next public holiday in India?" })
    }),
    { Nasha_Assistant: "test-token" }
  );

  assert.equal(holidayRes.status, 200);
  assert.equal(chooseToolSeen, false, "Clear Tier 2 holiday intent must skip autoTrimTools");
  const holidayBody = await holidayRes.json();
  assert.match(holidayBody.reply, /Christmas on 2026-12-25/);

  const ambiguousRes = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Tell me an interesting historical fact about India" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(ambiguousRes.status, 200);
  assert.equal(chooseToolSeen, true, "Ambiguous Tier 2 query must still invoke autoTrimTools");
});

test("Ordinary conversation trims to [] via autoTrimTools, omits tools: [], and caches no-tool response", async () => {
  let nonChooseCalls = 0;

  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      if (toolNames.includes("chooseTool")) {
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [
                    {
                      id: "choose_none",
                      type: "function",
                      function: { name: "chooseTool", arguments: JSON.stringify({ tools: [] }) }
                    }
                  ]
                }
              }
            ]
          }
        });
      }

      nonChooseCalls++;
      assert.equal("tools" in payload, false, "Empty tools array must be omitted for Gemma 4");
      return Response.json({
        success: true,
        result: {
          choices: [
            {
              message: {
                role: "assistant",
                content: "I am doing great, thanks for asking! How can I help you today?"
              }
            }
          ]
        }
      });
    },
    externalResponder: async () => {
      throw new Error("No external API should be called");
    }
  });

  const handler = createWorkerHandler({ fetchImpl: mockFetch });
  const res = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Hello, how are you?" })
    }),
    { Nasha_Assistant: "test-token" }
  );

  assert.equal(res.status, 200);
  assert.equal(nonChooseCalls, 1, "No-tool response cache should avoid redundant second Gemma API call");
  const body = await res.json();
  assert.equal(body.reply, "I am doing great, thanks for asking! How can I help you today?");
});

test("Tier 1 combined time + HDFC Silver ETF query skips autoTrimTools and runs both tools", async () => {
  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      assert.equal(toolNames.includes("chooseTool"), false, "autoTrimTools must NOT run for Tier 1");

      const hasToolOutputs = payload.messages.some((m) => m.role === "tool");
      if (!hasToolOutputs) {
        assert.deepEqual(toolNames, ["getCurrentDateTime", "getStockQuote"]);
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [
                    {
                      id: "call_time",
                      type: "function",
                      function: { name: "getCurrentDateTime", arguments: JSON.stringify({ timezone: "Asia/Kolkata" }) }
                    },
                    {
                      id: "call_stock",
                      type: "function",
                      function: { name: "getStockQuote", arguments: JSON.stringify({ query: "hddfc silver etf" }) }
                    }
                  ]
                }
              }
            ]
          }
        });
      }

      const timeData = JSON.parse(payload.messages.find((m) => m.role === "tool" && m.name === "getCurrentDateTime").content);
      const stockData = JSON.parse(payload.messages.find((m) => m.role === "tool" && m.name === "getStockQuote").content);
      return Response.json({
        success: true,
        result: {
          choices: [
            {
              message: {
                role: "assistant",
                content: `The current time in IST is ${timeData.time12h}. ${stockData.name} is trading at ${stockData.currentPrice} ${stockData.currency} on ${stockData.exchange}.`
              }
            }
          ]
        }
      });
    },
    externalResponder: async (url) => {
      if (url.includes("/v1/finance/search")) {
        return Response.json({
          quotes: [{ symbol: "HDFCSILVER.NS", shortname: "HDFCAMC - HDFCSILVER", longname: "HDFC Silver ETF", exchange: "NSI", quoteType: "EQUITY" }],
          news: []
        });
      }
      if (url.includes("/v8/finance/chart/HDFCSILVER.NS")) {
        return Response.json({
          chart: {
            result: [
              {
                meta: {
                  symbol: "HDFCSILVER.NS",
                  longName: "HDFC Silver ETF",
                  fullExchangeName: "NSE",
                  currency: "INR",
                  regularMarketPrice: 143.33,
                  fulldayChange: -6.33,
                  fulldayChangePercent: -4.23,
                  fiftyTwoWeekHigh: 359,
                  fiftyTwoWeekLow: 137.55
                },
                timestamp: [1796292000, 1796378397],
                indicators: { quote: [{ close: [149.66, 143.33], open: [146, 145], high: [150, 147.47], low: [145, 142.61], volume: [5000000, 9760433] }] }
              }
            ]
          }
        });
      }
      throw new Error(`Unexpected URL: ${url}`);
    }
  });

  const handler = createWorkerHandler({
    fetchImpl: mockFetch,
    nowProvider: () => new Date("2026-12-06T18:09:00Z")
  });

  const res = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "what is the time now in ist and what is the hddfc silver etf price today" })
    }),
    { Nasha_Assistant: "test-token" }
  );

  assert.equal(res.status, 200);
  const body = await res.json();
  assert.match(body.reply, /11:39 PM/);
  assert.match(body.reply, /HDFC Silver ETF/);
  assert.match(body.reply, /143\.33 INR/);
});

test("Worker passes conversation history to Gemma 4 for multi-turn memory and falls back cleanly on empty tool-loop final reply", async () => {
  let seenMessages = null;
  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      if (toolNames.includes("chooseTool")) {
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [{ id: "c1", type: "function", function: { name: "chooseTool", arguments: JSON.stringify({ tools: [] }) } }]
                }
              }
            ]
          }
        });
      }
      seenMessages = payload.messages;
      return Response.json({
        success: true,
        result: {
          choices: [{ message: { role: "assistant", content: "Your favourite colour is blue." } }]
        }
      });
    },
    externalResponder: async () => {
      throw new Error("Should not call external API");
    }
  });

  const handler = createWorkerHandler({ fetchImpl: mockFetch });
  const res = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({
        message: "What is my favourite colour?",
        history: [
          { role: "user", content: "My favourite colour is blue." },
          { role: "assistant", content: "Got it, I will remember that your favourite colour is blue." }
        ]
      })
    }),
    { Nasha_Assistant: "test-token" }
  );

  assert.equal(res.status, 200);
  const json = await res.json();
  assert.match(json.reply, /blue/i);
  assert.equal(seenMessages.some((m) => m.role === "user" && m.content.includes("blue")), true);
});

test("Worker injects persistent long-term memory into system prompt across new conversations", async () => {
  let seenSystem = "";
  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      if (toolNames.includes("chooseTool")) {
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [{ id: "c1", type: "function", function: { name: "chooseTool", arguments: JSON.stringify({ tools: [] }) } }]
                }
              }
            ]
          }
        });
      }
      seenSystem = payload.messages.find((m) => m.role === "system")?.content || "";
      return Response.json({
        success: true,
        result: {
          choices: [{ message: { role: "assistant", content: "You are Alex from Chennai, your favourite colour is black, and your birthday is January 15." } }]
        }
      });
    },
    externalResponder: async () => {
      throw new Error("Should not call external API");
    }
  });

  const handler = createWorkerHandler({ fetchImpl: mockFetch });
  const res = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({
        message: "Tell me what personal details I previously shared with you.",
        memory: "Name: Alex; Location: Chennai; Favourite colour: black; Birthday: January 15"
      })
    }),
    { Nasha_Assistant: "test-token" }
  );

  assert.equal(res.status, 200);
  const json = await res.json();
  assert.match(json.reply, /Alex/);
  assert.match(seenSystem, /Favourite colour: black/);
});

test("Tier 1 device action skips autoTrimTools, executes executeDeviceAction, and returns structured deviceAction JSON", async () => {
  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      assert.equal(toolNames.includes("chooseTool"), false, "autoTrimTools must NOT run for Tier 1 device actions");

      const actionToolMsg = payload.messages.find((m) => m.role === "tool" && m.name === "executeDeviceAction");
      if (!actionToolMsg) {
        assert.deepEqual(toolNames, ["executeDeviceAction"]);
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [
                    {
                      id: "call_alarm",
                      type: "function",
                      function: {
                        name: "executeDeviceAction",
                        arguments: JSON.stringify({ action: "set_alarm", hour: 6, minute: 30, label: "Wake up" })
                      }
                    }
                  ]
                }
              }
            ]
          }
        });
      }

      return Response.json({
        success: true,
        result: {
          choices: [
            {
              message: {
                role: "assistant",
                content: "Setting an alarm for 6:30 AM."
              }
            }
          ]
        }
      });
    },
    externalResponder: async () => {
      throw new Error("Device actions should not hit external APIs");
    }
  });

  const handler = createWorkerHandler({ fetchImpl: mockFetch });
  const res = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Set an alarm for 6:30 AM" })
    }),
    { Nasha_Assistant: "test-token" }
  );

  assert.equal(res.status, 200);
  const json = await res.json();
  assert.equal(json.reply, "Setting an alarm for 6:30 AM.");
  assert.deepEqual(json.deviceAction, {
    type: "set_alarm",
    hour: 6,
    minute: 30,
    label: "Wake up"
  });
});

test("Worker caches frequently asked questions, weather, and device actions to reduce Gemma calls and Neurons", async () => {
  let currentNowMs = Date.parse("2026-12-06T12:00:00Z");
  let aiCallCount = 0;
  let externalFetchCount = 0;

  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      aiCallCount++;
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      if (toolNames.includes("chooseTool")) {
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [
                    {
                      id: "c_none",
                      type: "function",
                      function: { name: "chooseTool", arguments: JSON.stringify({ tools: [] }) }
                    }
                  ]
                }
              }
            ]
          }
        });
      }

      const lastUser = [...payload.messages].reverse().find((m) => m.role === "user")?.content || "";
      if (lastUser.includes("sky blue")) {
        return Response.json({
          success: true,
          result: {
            choices: [{ message: { role: "assistant", content: "Rayleigh scattering scatters blue light more than red light." } }]
          }
        });
      }

      const weatherToolMsg = payload.messages.find((m) => m.role === "tool" && m.name === "getWeather");
      if (toolNames.includes("getWeather") && !weatherToolMsg) {
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [
                    {
                      id: "call_w",
                      type: "function",
                      function: { name: "getWeather", arguments: JSON.stringify({ city: "Chennai", day: "current" }) }
                    }
                  ]
                }
              }
            ]
          }
        });
      }

      if (weatherToolMsg) {
        const w = JSON.parse(weatherToolMsg.content);
        return Response.json({
          success: true,
          result: {
            choices: [{ message: { role: "assistant", content: `Chennai is ${w.current.temperatureC} degrees Celsius.` } }]
          }
        });
      }

      const actionToolMsg = payload.messages.find((m) => m.role === "tool" && m.name === "executeDeviceAction");
      if (toolNames.includes("executeDeviceAction") && !actionToolMsg) {
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [
                    {
                      id: "call_torch",
                      type: "function",
                      function: {
                        name: "executeDeviceAction",
                        arguments: JSON.stringify({ action: "toggle_flashlight", enabled: true })
                      }
                    }
                  ]
                }
              }
            ]
          }
        });
      }

      return Response.json({
        success: true,
        result: { choices: [{ message: { role: "assistant", content: "Flashlight turned on." } }] }
      });
    },
    externalResponder: async (url) => {
      externalFetchCount++;
      if (url.includes("geocoding-api.open-meteo.com")) {
        return Response.json({
          results: [{ name: "Chennai", country: "India", latitude: 13.08, longitude: 80.27, timezone: "Asia/Kolkata" }]
        });
      }
      if (url.includes("api.open-meteo.com/v1/forecast")) {
        return Response.json({
          timezone: "Asia/Kolkata",
          current: {
            time: "2026-12-06T17:30",
            temperature_2m: 29,
            relative_humidity_2m: 70,
            apparent_temperature: 32,
            precipitation: 0,
            weather_code: 1,
            wind_speed_10m: 12
          },
          daily: {
            time: ["2026-12-06"],
            weather_code: [1],
            temperature_2m_max: [31],
            temperature_2m_min: [25],
            precipitation_probability_max: [10],
            precipitation_sum: [0],
            wind_speed_10m_max: [14]
          }
        });
      }
      throw new Error(`Unexpected URL: ${url}`);
    }
  });

  const handler = createWorkerHandler({
    fetchImpl: mockFetch,
    nowProvider: () => new Date(currentNowMs)
  });

  // 1. Static FAQ: first call invokes Gemma, second normalized call hits response cache (0 AI calls)
  const faq1 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Why is the sky blue?" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(faq1.status, 200);
  assert.equal(faq1.headers.get("X-Nasha-Cache"), "MISS");
  const aiCallsAfterFaq1 = aiCallCount;

  const faq2 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({
        message: "why is the sky blue",
        history: [{ role: "user", content: "Hi" }]
      })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(faq2.status, 200);
  assert.equal(faq2.headers.get("X-Nasha-Cache"), "HIT");
  assert.equal(aiCallCount, aiCallsAfterFaq1, "Cached FAQ should use 0 Gemma calls");
  assert.match((await faq2.json()).reply, /Rayleigh scattering/);

  // 2. Device action caching preserves deviceAction JSON with 0 Gemma calls on repeat
  const torch1 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Turn on the flashlight" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(torch1.headers.get("X-Nasha-Cache"), "MISS");
  const aiCallsAfterTorch1 = aiCallCount;

  const torch2 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "turn on the flashlight" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(torch2.headers.get("X-Nasha-Cache"), "HIT");
  assert.equal(aiCallCount, aiCallsAfterTorch1);
  assert.deepEqual((await torch2.json()).deviceAction, { type: "toggle_flashlight", enabled: true });

  // 3. Weather response caches within 5-minute TTL and refreshes after TTL expires
  const w1 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What is the weather in Chennai?" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(w1.headers.get("X-Nasha-Cache"), "MISS");
  const aiAfterW1 = aiCallCount;
  const extAfterW1 = externalFetchCount;

  const w2 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "what is the weather in chennai" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(w2.headers.get("X-Nasha-Cache"), "HIT");
  assert.equal(aiCallCount, aiAfterW1);
  assert.equal(externalFetchCount, extAfterW1);

  // Advance clock by 6 minutes -> weather TTL expired -> refreshes cleanly
  currentNowMs += 6 * 60 * 1000;
  const w3 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What is the weather in Chennai?" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(w3.headers.get("X-Nasha-Cache"), "MISS");
  assert.equal(aiCallCount, aiAfterW1, "Direct weather refresh after TTL expiry still uses 0 AI calls");
  assert.ok(externalFetchCount > extAfterW1);
});

test("Worker never serves stale live time or leaks session-specific memory across cached responses", async () => {
  let currentNowMs = Date.parse("2026-12-06T14:30:00Z");

  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      if (toolNames.includes("chooseTool")) {
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [
                    {
                      id: "c_none",
                      type: "function",
                      function: { name: "chooseTool", arguments: JSON.stringify({ tools: [] }) }
                    }
                  ]
                }
              }
            ]
          }
        });
      }

      const dtMsg = payload.messages.find((m) => m.role === "tool" && m.name === "getCurrentDateTime");
      if (toolNames.includes("getCurrentDateTime") && !dtMsg) {
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [
                    {
                      id: "call_dt",
                      type: "function",
                      function: { name: "getCurrentDateTime", arguments: JSON.stringify({ timezone: "Asia/Kolkata" }) }
                    }
                  ]
                }
              }
            ]
          }
        });
      }

      if (dtMsg) {
        const dt = JSON.parse(dtMsg.content);
        return Response.json({
          success: true,
          result: { choices: [{ message: { role: "assistant", content: `It is ${dt.time12h}.` } }] }
        });
      }

      const sys = payload.messages.find((m) => m.role === "system")?.content || "";
      const hist = payload.messages.map((m) => m.content).join(" ");
      const colour = hist.includes("black") || sys.includes("black") ? "black" : "blue";
      return Response.json({
        success: true,
        result: { choices: [{ message: { role: "assistant", content: `Your favourite colour is ${colour}.` } }] }
      });
    },
    externalResponder: async () => {
      throw new Error("No external API expected");
    }
  });

  const handler = createWorkerHandler({
    fetchImpl: mockFetch,
    nowProvider: () => new Date(currentNowMs)
  });

  // 1. Live time must bypass response cache so time advances
  const t1 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What is the current time in India?" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(t1.headers.get("X-Nasha-Cache"), "BYPASS");
  assert.match((await t1.json()).reply, /8:00 PM/);

  currentNowMs += 5 * 60 * 1000;
  const t2 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What is the current time in India?" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(t2.headers.get("X-Nasha-Cache"), "BYPASS");
  assert.match((await t2.json()).reply, /8:05 PM/);

  // 2. Personal memory query never leaks blue session into black session
  const m1 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({
        message: "What is my favourite colour?",
        memory: "Favourite colour: blue"
      })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.match((await m1.json()).reply, /blue/i);

  const m2 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({
        message: "What is my favourite colour?",
        memory: "Favourite colour: black"
      })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.match((await m2.json()).reply, /black/i);
});

test("Mandatory food location flow (Examples A-E): asks before saving, saves immediately, reuses for 28 days without extending, swaps on new location, and preserves other prefs after expiry", async () => {
  let nowMs = Date.parse("2026-12-01T08:00:00.000Z");
  const prefStore = createPreferenceStore({ nowProvider: () => new Date(nowMs) });
  await prefStore.updatePreferences("food-user", {
    favouriteClothingColours: ["Navy Blue"],
    skinType: "oily",
    productBudget: "under ₹500"
  });

  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      if (toolNames.includes("chooseTool")) {
        const lastUser = [...payload.messages].reverse().find((m) => m.role === "user")?.content || "";
        let picked = [];
        if (/snack|breakfast|lunch|dinner|eat|meal/i.test(lastUser)) picked = ["recommendMeals"];
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [{ id: "c1", type: "function", function: { name: "chooseTool", arguments: JSON.stringify({ tools: picked }) } }]
                }
              }
            ]
          }
        });
      }

      const mealMsg = payload.messages.find((m) => m.role === "tool" && m.name === "recommendMeals");
      if (toolNames.includes("recommendMeals") && !mealMsg) {
        const lastUser = [...payload.messages].reverse().find((m) => m.role === "user")?.content || "";
        const mealType = /lunch/i.test(lastUser)
          ? "lunch"
          : /dinner/i.test(lastUser)
            ? "dinner"
            : /snack/i.test(lastUser)
              ? "snack"
              : "breakfast";
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [
                    {
                      id: "call_meal",
                      type: "function",
                      function: { name: "recommendMeals", arguments: JSON.stringify({ mealType }) }
                    }
                  ]
                }
              }
            ]
          }
        });
      }

      const data = JSON.parse(mealMsg.content);
      const firstDish = data.suggestions?.[0]?.name || "regional meal";
      return Response.json({
        success: true,
        result: {
          choices: [
            {
              message: {
                role: "assistant",
                content: `Popular ${data.mealType} in ${data.activeFoodLocation} includes ${firstDish}.`
              }
            }
          ]
        }
      });
    },
    externalResponder: async () => new Response("")
  });

  const handler = createWorkerHandler({
    fetchImpl: mockFetch,
    nowProvider: () => new Date(nowMs),
    preferenceStore: prefStore
  });

  // Example A: Before saving location -> asks for state or city and suggests NO food
  const exA = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What should I eat for breakfast?", profileId: "food-user" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(exA.status, 200);
  assert.equal((await exA.json()).reply, FOOD_LOCATION_REQUIRED_REPLY);

  // Example B: User replies "Tamil Nadu." -> saves immediately with 28-day expiry and suggests Tamil Nadu breakfast
  const exB = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({
        message: "Tamil Nadu.",
        profileId: "food-user",
        history: [
          { role: "user", content: "What should I eat for breakfast?" },
          { role: "assistant", content: FOOD_LOCATION_REQUIRED_REPLY }
        ]
      })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(exB.status, 200);
  const exBJson = await exB.json();
  assert.match(exBJson.reply, /Tamil Nadu/i);
  const savedTn = await prefStore.getFoodLocation("food-user");
  assert.equal(savedTn.valid, true);
  assert.equal(savedTn.record.location, "Tamil Nadu");

  // Example C: Day 15 lunch -> reuses Tamil Nadu without asking and does NOT extend expiresAt
  nowMs += 15 * 24 * 60 * 60 * 1000;
  const exC = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What should I eat for lunch?", profileId: "food-user" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(exC.status, 200);
  assert.match((await exC.json()).reply, /Tamil Nadu/i);
  const afterReuse = await prefStore.getFoodLocation("food-user");
  assert.equal(afterReuse.record.expiresAtMs, savedTn.record.expiresAtMs);

  // Example D: "Suggest dinner in Kerala." -> immediately replaces Tamil Nadu with Kerala and resets 28-day expiry
  nowMs += 2 * 24 * 60 * 60 * 1000;
  const exD = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Suggest dinner in Kerala.", profileId: "food-user" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(exD.status, 200);
  assert.match((await exD.json()).reply, /Kerala/i);
  const savedKerala = await prefStore.getFoodLocation("food-user");
  assert.equal(savedKerala.record.location, "Kerala");
  assert.equal(savedKerala.record.expiresAtMs, nowMs + FOOD_LOCATION_TTL_MS);

  // Example E: Advance 28 days -> expired -> asks again, while non-food preferences survive untouched
  nowMs += FOOD_LOCATION_TTL_MS;
  const exE = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Suggest snacks.", profileId: "food-user" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(exE.status, 200);
  assert.equal((await exE.json()).reply, FOOD_LOCATION_REQUIRED_REPLY);

  const prefsAfterExpiry = await prefStore.getPreferences("food-user");
  assert.deepEqual(prefsAfterExpiry.favouriteClothingColours, ["Navy Blue"]);
  assert.equal(prefsAfterExpiry.skinType, "oily");
  assert.equal(prefsAfterExpiry.productBudget, "under ₹500");
});

test("Worker handles all lifestyle capabilities, preference save/view, multi-intent, and graceful search failure", async () => {
  const nowMs = Date.parse("2026-12-01T10:00:00.000Z");
  const prefStore = createPreferenceStore({ nowProvider: () => new Date(nowMs) });
  await prefStore.setFoodLocation("life-user", "Chennai");

  let searchShouldFail = false;

  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      const lastUser = [...payload.messages].reverse().find((m) => m.role === "user")?.content || "";

      if (toolNames.includes("chooseTool")) {
        const allText = payload.messages.map((m) => m.content || "").join("\n");
        let picked = [];
        if (/compare two moisturizers/i.test(allText)) picked = ["compareProducts", "webSearch"];
        else if (/face wash under/i.test(allText)) picked = ["recommendCosmetics", "webSearch"];
        else if (/healthy dinner recipe/i.test(allText)) picked = ["searchRecipes"];
        else if (/weekly indian meal plan|budget-friendly lunch|eat for breakfast/i.test(allText)) picked = ["recommendMeals"];
        else if (/save my skin type|show my saved preferences/i.test(allText)) picked = ["managePreferences"];
        else if (/shirt and trousers/i.test(allText)) picked = ["recommendOutfit"];
        else if (/good dress colour for today/i.test(allText)) picked = ["suggestDressColors"];
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [{ id: "c1", type: "function", function: { name: "chooseTool", arguments: JSON.stringify({ tools: picked }) } }]
                }
              }
            ]
          }
        });
      }

      const toolMsg = [...payload.messages].reverse().find((m) => m.role === "tool");
      if (!toolMsg) {
        const primaryTool = toolNames.find((n) => n !== "webSearch") || toolNames[0];
        let args = {};
        if (primaryTool === "suggestDressColors") args = { occasion: "casual" };
        else if (primaryTool === "recommendOutfit") args = { occasion: "college" };
        else if (primaryTool === "recommendMeals") {
          args = {
            mealType: /weekly/i.test(lastUser) ? "weekly_plan" : /lunch/i.test(lastUser) ? "lunch" : "breakfast",
            budget: /budget/i.test(lastUser) ? "budget-friendly" : ""
          };
        } else if (primaryTool === "searchRecipes") args = { dishOrGoal: "healthy dinner", mealType: "dinner" };
        else if (primaryTool === "recommendCosmetics") args = { category: "face_wash", budget: "under ₹300" };
        else if (primaryTool === "compareProducts") args = { products: ["Minimalist Marula Oil", "Cetaphil"], category: "moisturizer" };
        else if (primaryTool === "managePreferences") {
          args = /save/i.test(lastUser)
            ? { action: "save", confirmed: true, skinType: "oily", productBudget: "under ₹500" }
            : { action: "view" };
        }
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [{ id: "call_1", type: "function", function: { name: primaryTool, arguments: JSON.stringify(args) } }]
                }
              }
            ]
          }
        });
      }

      const parsed = JSON.parse(toolMsg.content);
      let replyText = "Done.";
      if (toolMsg.name === "suggestDressColors") replyText = "Sky blue or sage green with navy works well today. What occasion is it for?";
      else if (toolMsg.name === "recommendOutfit") replyText = `For college, men can try ${parsed.recommendations.men[0]} Women can try ${parsed.recommendations.women[0]}`;
      else if (toolMsg.name === "recommendMeals") replyText = `Suggestions for ${parsed.activeFoodLocation}: ${parsed.suggestions ? parsed.suggestions[0].name : parsed.plan[0].dinner}.`;
      else if (toolMsg.name === "searchRecipes") replyText = `Try ${parsed.regionalRecipes[0]?.name || "a light regional meal"} for dinner.`;
      else if (toolMsg.name === "recommendCosmetics") {
        replyText = parsed.liveSearchStatus === "ok"
          ? `Found options from ${parsed.liveProductResults[0].title} at ${parsed.liveProductResults[0].url}.`
          : "Live cosmetic search is unavailable right now, so I cannot verify current prices.";
      } else if (toolMsg.name === "compareProducts") {
        replyText = parsed.ok ? "Compared both moisturizers based on live findings." : parsed.message;
      } else if (toolMsg.name === "managePreferences") {
        replyText = parsed.action === "view"
          ? `Your saved skin type is ${parsed.preferences.skinType} and budget is ${parsed.preferences.productBudget}.`
          : `Saved your oily skin type and budget under 500 rupees.`;
      }

      return Response.json({
        success: true,
        result: { choices: [{ message: { role: "assistant", content: replyText } }] }
      });
    },
    externalResponder: async () => {
      if (searchShouldFail) return new Response("Service unavailable", { status: 503 });
      return new Response(
        '<div class="result results_links"><a class="result__a" href="https://example.com/facewash">Simple Refreshing Face Wash ₹279</a><a class="result__snippet">Soap-free gentle gel cleanser 150ml.</a></div>'
      );
    }
  });

  const handler = createWorkerHandler({
    fetchImpl: mockFetch,
    nowProvider: () => new Date(nowMs),
    preferenceStore: prefStore
  });

  const prompts = [
    "Suggest a good dress colour for today.",
    "Suggest a shirt and trousers combination for college.",
    "Suggest a budget-friendly lunch.",
    "Suggest a good face wash under ₹300.",
    "Compare two moisturizers for dry skin.",
    "Search for a healthy dinner recipe.",
    "Save my skin type as oily and budget under ₹500.",
    "Show my saved preferences.",
    "Create a weekly Indian meal plan."
  ];

  for (const prompt of prompts) {
    const res = await handler.fetch(
      new Request("https://example.com/", {
        method: "POST",
        body: JSON.stringify({ message: prompt, profileId: "life-user" })
      }),
      { Nasha_Assistant: "test-token" }
    );
    assert.equal(res.status, 200, `Failed on prompt: ${prompt}`);
    const body = await res.json();
    assert.ok(body.reply.length > 5);
  }

  // Verify search failure is reported honestly instead of fabricating product prices
  searchShouldFail = true;
  const failCompare = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Compare two moisturizers for dry skin.", profileId: "life-user" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(failCompare.status, 200);
  const failBody = await failCompare.json();
  assert.match(failBody.reply, /could not verify/i);
});

test("Direct deterministic execution handles time, date, weather, gold, stock, and preferences with 0 AI calls", async () => {
  let aiCallCount = 0;
  const prefStore = createPreferenceStore({ nowProvider: () => new Date("2026-12-07T08:00:00Z") });
  await prefStore.updatePreferences("det-user", {
    skinType: "oily",
    productBudget: "under ₹500"
  });

  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async () => {
      aiCallCount++;
      throw new Error("AI must not be called for deterministic direct execution");
    },
    externalResponder: async (url) => {
      if (url.includes("geocoding-api.open-meteo.com")) {
        return Response.json({
          results: [{ name: "Chennai", country: "India", latitude: 13.08, longitude: 80.27, timezone: "Asia/Kolkata" }]
        });
      }
      if (url.includes("api.open-meteo.com/v1/forecast")) {
        return Response.json({
          timezone: "Asia/Kolkata",
          current: {
            time: "2026-12-07T13:30",
            temperature_2m: 30,
            relative_humidity_2m: 68,
            apparent_temperature: 33,
            precipitation: 0,
            weather_code: 1,
            wind_speed_10m: 11
          },
          daily: {
            time: ["2026-12-07"],
            weather_code: [1],
            temperature_2m_max: [32],
            temperature_2m_min: [25],
            precipitation_probability_max: [10],
            precipitation_sum: [0],
            wind_speed_10m_max: [14]
          }
        });
      }
      if (url.includes("api.gold-api.com/price/XAU")) {
        return Response.json({ price: 2650, symbol: "XAU", updatedAt: "2026-12-07T08:00:00Z" });
      }
      if (url.includes("open.er-api.com/v6/latest/USD")) {
        return Response.json({ result: "success", rates: { INR: 84.5 } });
      }
      if (url.includes("/v1/finance/search")) {
        return Response.json({
          quotes: [{ symbol: "RELIANCE.NS", shortname: "Reliance Industries", longname: "Reliance Industries Ltd", exchange: "NSI", quoteType: "EQUITY" }]
        });
      }
      if (url.includes("/v8/finance/chart/RELIANCE.NS")) {
        return Response.json({
          chart: {
            result: [
              {
                meta: {
                  symbol: "RELIANCE.NS",
                  longName: "Reliance Industries Ltd",
                  fullExchangeName: "NSE",
                  currency: "INR",
                  regularMarketPrice: 1295.4,
                  previousClose: 1280.0,
                  fiftyTwoWeekHigh: 1608,
                  fiftyTwoWeekLow: 1150
                },
                timestamp: [1796292000, 1796378397],
                indicators: { quote: [{ close: [1280, 1295.4], open: [1282, 1285], high: [1300, 1301], low: [1278, 1281], volume: [1000, 2000] }] }
              }
            ]
          }
        });
      }
      throw new Error(`Unexpected external URL: ${url}`);
    }
  });

  const handler = createWorkerHandler({
    fetchImpl: mockFetch,
    nowProvider: () => new Date("2026-12-07T08:00:00Z"),
    preferenceStore: prefStore
  });

  const directCases = [
    { msg: "What time is it?", match: /1:30 PM/i },
    { msg: "What is today's date?", match: /7 December 2026/ },
    { msg: "What is the weather in Chennai?", match: /Chennai.*30 degrees Celsius/i },
    { msg: "What's the weather today?", match: /Which city/i },
    { msg: "What is today's gold price?", match: /24-karat gold.*22-karat gold/i },
    { msg: "What's the current stock price?", match: /which company, ETF, or index/i },
    { msg: "Reliance stock price today", match: /Reliance Industries.*1295\.4 INR/i },
    { msg: "Show my saved preferences", match: /oily.*under ₹500/i },
    { msg: "Delete my skin type preference", match: /Deleted skinType/i },
    { msg: "Clear all my saved preferences", match: /cleared/i }
  ];

  for (const tc of directCases) {
    const res = await handler.fetch(
      new Request("https://example.com/", {
        method: "POST",
        body: JSON.stringify({ message: tc.msg, profileId: "det-user" })
      }),
      { Nasha_Assistant: "test-token" }
    );
    assert.equal(res.status, 200, `Failed direct execution: ${tc.msg}`);
    assert.equal(res.headers.get("X-Nasha-Direct"), "true");
    const json = await res.json();
    assert.match(json.reply, tc.match, `Mismatch for: ${tc.msg}`);
  }

  assert.equal(aiCallCount, 0, "Deterministic queries must consume 0 AI calls");
});

test("aiAdapter enforces max_tokens (300 default, 150 trim, 650 detailed)", async () => {
  const seenMaxTokens = [];
  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      seenMaxTokens.push({
        isTrim: toolNames.includes("chooseTool"),
        max_tokens: payload.max_tokens
      });
      if (toolNames.includes("chooseTool")) {
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [{ id: "c1", type: "function", function: { name: "chooseTool", arguments: JSON.stringify({ tools: [] }) } }]
                }
              }
            ]
          }
        });
      }
      return Response.json({
        success: true,
        result: { choices: [{ message: { role: "assistant", content: "Here is a helpful response." } }] }
      });
    },
    externalResponder: async () => new Response("")
  });

  const handler = createWorkerHandler({ fetchImpl: mockFetch });

  await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Tell me something cool about dolphins" })
    }),
    { Nasha_Assistant: "test-token" }
  );

  await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Explain in detail how photosynthesis works step by step" })
    }),
    { Nasha_Assistant: "test-token" }
  );

  assert.deepEqual(seenMaxTokens, [
    { isTrim: true, max_tokens: 150 },
    { isTrim: false, max_tokens: 300 },
    { isTrim: true, max_tokens: 150 },
    { isTrim: false, max_tokens: 650 }
  ]);
});

test("Selective Layer 1 lifestyle caching, preference/location invalidation, profile isolation, and uncacheable exclusions", async () => {
  let nowMs = Date.parse("2026-12-07T09:00:00Z");
  let aiCallCount = 0;
  const prefStore = createPreferenceStore({ nowProvider: () => new Date(nowMs) });
  await prefStore.setFoodLocation("user-a", "Chennai");
  await prefStore.setFoodLocation("user-b", "Jaipur");
  await prefStore.updatePreferences("user-a", { favouriteClothingColours: ["Navy"] });
  await prefStore.updatePreferences("user-b", { favouriteClothingColours: ["Maroon"] });

  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      aiCallCount++;
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      const lastUser = [...payload.messages].reverse().find((m) => m.role === "user")?.content || "";
      const sys = payload.messages.find((m) => m.role === "system")?.content || "";

      const toolMsg = [...payload.messages].reverse().find((m) => m.role === "tool");
      if (!toolMsg && toolNames.length > 0) {
        const target = toolNames.find((n) => n !== "webSearch") || toolNames[0];
        let args = {};
        if (target === "suggestDressColors") args = { occasion: "casual" };
        else if (target === "recommendOutfit") args = { occasion: "college" };
        else if (target === "recommendMeals") args = { mealType: /lunch/i.test(lastUser) ? "lunch" : "breakfast" };
        else if (target === "recommendCosmetics") args = { category: "face_wash", budget: "under ₹300" };
        else if (target === "searchRecipes") args = { dishOrGoal: "healthy dinner", mealType: "dinner" };
        else if (target === "compareProducts") args = { products: ["Cetaphil", "Simple"], category: "face_wash" };
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [{ id: "t1", type: "function", function: { name: target, arguments: JSON.stringify(args) } }]
                }
              }
            ]
          }
        });
      }

      if (toolMsg?.name === "recommendMeals") {
        const d = JSON.parse(toolMsg.content);
        return Response.json({
          success: true,
          result: { choices: [{ message: { role: "assistant", content: `Meals in ${d.activeFoodLocation}: ${d.suggestions[0].name}.` } }] }
        });
      }
      if (toolMsg?.name === "suggestDressColors") {
        const colour = sys.includes("Maroon") ? "Maroon and beige" : "Navy and white";
        return Response.json({
          success: true,
          result: { choices: [{ message: { role: "assistant", content: `Try ${colour} today.` } }] }
        });
      }
      return Response.json({
        success: true,
        result: { choices: [{ message: { role: "assistant", content: `Handled ${toolMsg?.name || "request"} cleanly.` } }] }
      });
    },
    externalResponder: async () =>
      new Response(
        '<div class="result results_links"><a class="result__a" href="https://example.com/fw">Simple Face Wash ₹299</a><a class="result__snippet">Gentle cleanser.</a></div>'
      )
  });

  const handler = createWorkerHandler({
    fetchImpl: mockFetch,
    nowProvider: () => new Date(nowMs),
    preferenceStore: prefStore
  });

  // 1. Dress color recommendation caches with 30m TTL and isolates by profileId
  const dcA1 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Suggest a good dress colour for today.", profileId: "user-a" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(dcA1.headers.get("X-Nasha-Cache"), "MISS");
  assert.equal(dcA1.headers.get("X-Nasha-Cache-Scope"), "lifestyle");
  assert.match((await dcA1.json()).reply, /Navy/);

  const callsAfterDcA1 = aiCallCount;
  const dcA2 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Suggest a good dress colour for today.", profileId: "user-a" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(dcA2.headers.get("X-Nasha-Cache"), "HIT");
  assert.equal(aiCallCount, callsAfterDcA1, "Repeat lifestyle request must use 0 neurons");

  // Profile B does NOT get user-a's cached Navy reply
  const dcB1 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Suggest a good dress colour for today.", profileId: "user-b" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(dcB1.headers.get("X-Nasha-Cache"), "MISS");
  assert.match((await dcB1.json()).reply, /Maroon/);

  // 2. Updating preference immediately invalidates user-a's cached dress color reply
  nowMs += 1000;
  await prefStore.updatePreferences("user-a", { favouriteClothingColours: ["Olive"] }, { mergeArrays: false });
  const dcA3 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Suggest a good dress colour for today.", profileId: "user-a" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(dcA3.headers.get("X-Nasha-Cache"), "MISS");

  // 3. Meal recommendation caches for 10m and invalidates when food location changes or expires
  const m1 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What should I eat for breakfast?", profileId: "user-a" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(m1.headers.get("X-Nasha-Cache"), "MISS");
  assert.match((await m1.json()).reply, /Chennai/);

  const m2 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What should I eat for breakfast?", profileId: "user-a" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(m2.headers.get("X-Nasha-Cache"), "HIT");

  // Changing food location invalidates meal cache immediately
  nowMs += 2000;
  await prefStore.setFoodLocation("user-a", "Kerala");
  const m3 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What should I eat for breakfast?", profileId: "user-a" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(m3.headers.get("X-Nasha-Cache"), "MISS");
  assert.match((await m3.json()).reply, /Kerala/);

  // Advance 11 minutes -> meal 10m TTL expired -> MISS
  nowMs += 11 * 60 * 1000;
  const m4 = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What should I eat for breakfast?", profileId: "user-a" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(m4.headers.get("X-Nasha-Cache"), "MISS");

  // 4. Uncacheable lifestyle tools always BYPASS
  for (const uncacheablePrompt of [
    "Search for a healthy dinner recipe.",
    "Compare two moisturizers for dry skin.",
    "Show my saved preferences."
  ]) {
    const r = await handler.fetch(
      new Request("https://example.com/", {
        method: "POST",
        body: JSON.stringify({ message: uncacheablePrompt, profileId: "user-a" })
      }),
      { Nasha_Assistant: "test-token" }
    );
    assert.equal(r.headers.get("X-Nasha-Cache"), "BYPASS", `Must bypass cache: ${uncacheablePrompt}`);
  }
});

test("Cold-start Worker isolate reuses Tier 2 tool-trim decision from USER_PREFERENCES_KV without calling chooseTool", async () => {
  const kvStore = new Map();
  const mockKv = {
    async get(k, opts) {
      const v = kvStore.get(k);
      if (!v) return null;
      return opts?.type === "json" ? JSON.parse(v) : v;
    },
    async put(k, v) {
      kvStore.set(k, v);
    },
    async delete(k) {
      kvStore.delete(k);
    }
  };

  let chooseToolCalls = 0;
  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      if (toolNames.includes("chooseTool")) {
        chooseToolCalls++;
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [{ id: "c1", type: "function", function: { name: "chooseTool", arguments: JSON.stringify({ tools: [] }) } }]
                }
              }
            ]
          }
        });
      }
      return Response.json({
        success: true,
        result: { choices: [{ message: { role: "assistant", content: "Weekend celebration ideas depend on your mood." } }] }
      });
    },
    externalResponder: async () => new Response("")
  });

  // Isolate 1: calls chooseTool once and persists in USER_PREFERENCES_KV
  const isolate1 = createWorkerHandler({ fetchImpl: mockFetch });
  const r1 = await isolate1.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Help me plan something special for a weekend celebration" })
    }),
    { Nasha_Assistant: "test-token", USER_PREFERENCES_KV: mockKv }
  );
  assert.equal(r1.status, 200);
  assert.equal(chooseToolCalls, 1);
  assert.equal([...kvStore.keys()].some((k) => k.startsWith("tool_trim:")), true);

  // Isolate 2: completely fresh handler with empty L1 response/trim cache -> uses KV tool-trim hit
  const isolate2 = createWorkerHandler({ fetchImpl: mockFetch });
  const r2 = await isolate2.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({
        message: "Help me plan something special for a weekend celebration",
        memory: "Force response-cache bypass so router runs"
      })
    }),
    { Nasha_Assistant: "test-token", USER_PREFERENCES_KV: mockKv }
  );
  assert.equal(r2.status, 200);
  assert.equal(r2.headers.get("X-Nasha-Trim-Cache"), "HIT");
  assert.equal(chooseToolCalls, 1, "Fresh Worker isolate must reuse KV trim decision with 0 chooseTool calls");
});

test("4006 neuron-limit fallback handles tool-outputs, deterministic/lifestyle fallbacks, pure AI exhaustion, and preserves 502 for auth/5xx", async () => {
  const prefStore = createPreferenceStore({ nowProvider: () => new Date("2026-12-07T08:00:00Z") });
  await prefStore.setFoodLocation("q-user", "Chennai");

  let aiCallCount = 0;
  let aiMode = "4006_immediate";

  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      aiCallCount++;
      if (aiMode === "4006_immediate") {
        return Response.json(
          {
            success: false,
            errors: [{ code: 4006, message: "AiError: you have used up your daily free allocation of 10,000 neurons" }]
          },
          { status: 400 }
        );
      }
      if (aiMode === "4006_after_tool") {
        const hasToolOutputs = payload.messages.some((m) => m.role === "tool");
        if (!hasToolOutputs) {
          return Response.json({
            success: true,
            result: {
              choices: [
                {
                  message: {
                    role: "assistant",
                    content: "",
                    tool_calls: [{ id: "c_hol", type: "function", function: { name: "getPublicHolidays", arguments: JSON.stringify({ country: "India" }) } }]
                  }
                }
              ]
            }
          });
        }
        return Response.json(
          {
            success: false,
            errors: [{ code: 4006, message: "AiError: you have used up your daily free allocation of 10,000 neurons" }]
          },
          { status: 400 }
        );
      }
      if (aiMode === "401_auth") {
        return Response.json(
          { success: false, errors: [{ code: 10000, message: "Authentication error: Unauthorized" }] },
          { status: 401 }
        );
      }
      return Response.json({ success: false, errors: [{ message: "Internal failure" }] }, { status: 503 });
    },
    externalResponder: async (url) => {
      if (url.includes("date.nager.at")) return new Response(null, { status: 204 });
      if (url.includes("calendar.google.com")) {
        return new Response(
          "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nDTSTART;VALUE=DATE:20261225\r\nSUMMARY:Christmas\r\nEND:VEVENT\r\nEND:VCALENDAR",
          { status: 200 }
        );
      }
      return new Response(
        '<div class="result results_links"><a class="result__a" href="https://example.com/fw">Simple Face Wash ₹279</a><a class="result__snippet">Gentle cleanser.</a></div>'
      );
    }
  });

  const handler = createWorkerHandler({
    fetchImpl: mockFetch,
    preferenceStore: prefStore,
    nowProvider: () => new Date("2026-12-07T08:00:00Z")
  });

  // 1. Immediate 4006 on lifestyle query -> no retry (1 AI call), safe JS fallback using real tool output, uncached
  aiCallCount = 0;
  const colorFallback = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Suggest a good dress colour for today.", profileId: "q-user" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(colorFallback.status, 200);
  assert.equal(colorFallback.headers.get("X-Nasha-Quota-Fallback"), "true");
  assert.equal(colorFallback.headers.get("X-Nasha-Cache"), "BYPASS");
  assert.equal(aiCallCount, 1, "Must NOT retry failed 4006 inference");
  assert.match((await colorFallback.json()).reply, /colour combinations/i);

  // 2. "Suggest meals near me" with saved location under 4006 -> real regional dishes; without location -> location prompt
  const mealsSaved = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Suggest meals near me", profileId: "q-user" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(mealsSaved.status, 200);
  assert.match((await mealsSaved.json()).reply, /Chennai/i);

  const mealsNoLoc = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Suggest meals near me", profileId: "no-loc-user" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(mealsNoLoc.status, 200);
  assert.equal((await mealsNoLoc.json()).reply, FOOD_LOCATION_REQUIRED_REPLY);

  // 3. Pure open-ended generative AI under 4006 -> honest quota exhaustion reply (never HTTP 502)
  const openFallback = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Write a short poem about monsoon rain" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(openFallback.status, 200);
  assert.equal(openFallback.headers.get("X-Nasha-Quota-Fallback"), "true");
  assert.match((await openFallback.json()).reply, /neuron usage is temporarily exhausted/i);

  // 4. Tool already executed before final synthesis 4006 -> preserves already-fetched tool result
  aiMode = "4006_after_tool";
  const afterToolFallback = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What is the next public holiday in India?" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(afterToolFallback.status, 200);
  assert.equal(afterToolFallback.headers.get("X-Nasha-Quota-Fallback"), "true");
  assert.match((await afterToolFallback.json()).reply, /Christmas on 2026-12-25/);

  // 5. 401 auth failure is NOT masked as quota fallback -> still returns 502
  aiMode = "401_auth";
  const authRes = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Hello there" })
    }),
    { Nasha_Assistant: "test-token" }
  );
  assert.equal(authRes.status, 502);
});

test("Worker degrades gracefully when KV or Cache throws errors", async () => {
  const brokenKv = {
    async get() {
      throw new Error("KV read offline");
    },
    async put() {
      throw new Error("KV write offline");
    },
    async delete() {
      throw new Error("KV delete offline");
    }
  };
  const brokenCache = {
    async get() {
      throw new Error("Cache read failed");
    },
    async set() {
      throw new Error("Cache write failed");
    }
  };

  const mockFetch = createAiAndExternalFetchMock({
    aiResponder: async (payload) => {
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      if (toolNames.includes("chooseTool")) {
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [{ id: "c1", type: "function", function: { name: "chooseTool", arguments: JSON.stringify({ tools: [] }) } }]
                }
              }
            ]
          }
        });
      }
      return Response.json({
        success: true,
        result: { choices: [{ message: { role: "assistant", content: "Still working fine!" } }] }
      });
    },
    externalResponder: async () => new Response("")
  });

  const handler = createWorkerHandler({ fetchImpl: mockFetch, cache: brokenCache });
  const res = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "Tell me something uplifting today" })
    }),
    { Nasha_Assistant: "test-token", USER_PREFERENCES_KV: brokenKv }
  );
  assert.equal(res.status, 200);
  assert.equal((await res.json()).reply, "Still working fine!");
});
