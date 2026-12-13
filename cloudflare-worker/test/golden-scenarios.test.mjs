import test from "node:test";
import assert from "node:assert/strict";
import { createWorkerHandler } from "../src/worker.js";
import { FOOD_LOCATION_REQUIRED_REPLY } from "../src/preferenceStore.js";

// Golden request/response scenarios: one individually named test per request
// type in the Android <-> Worker contract (docs/REQUEST_RESPONSE_CONTRACT.md).
// The fake AI follows the same protocol as test/worker-e2e.test.mjs: it
// answers chooseTool trims, emits one scenario tool call, then a final reply
// once tool outputs are present. External APIs are stubbed deterministically.

const NOW = () => new Date("2026-12-06T14:30:00Z");
const ENV = { Nasha_Assistant: "test-token" };

function toolCallResponse(name, args) {
  return Response.json({
    success: true,
    result: {
      choices: [{
        message: {
          role: "assistant",
          content: "",
          tool_calls: [{
            id: `call_${name}`,
            type: "function",
            function: { name, arguments: JSON.stringify(args ?? {}) }
          }]
        }
      }]
    }
  });
}

function multiToolCallResponse(calls) {
  return Response.json({
    success: true,
    result: {
      choices: [{
        message: {
          role: "assistant",
          content: "",
          tool_calls: calls.map(([name, args], i) => ({
            id: `call_${name}_${i}`,
            type: "function",
            function: { name, arguments: JSON.stringify(args ?? {}) }
          }))
        }
      }]
    }
  });
}

function finalResponse(text) {
  return Response.json({
    success: true,
    result: { choices: [{ message: { role: "assistant", content: text } }] }
  });
}

function sseResponse(text) {
  const parts = text.split(/(?<=\s)/).filter(Boolean);
  const body = parts
    .map((p) => `data: ${JSON.stringify({ choices: [{ delta: { content: p } }] })}\n\n`)
    .join("") + "data: [DONE]\n\n";
  return new Response(body, { headers: { "Content-Type": "text/event-stream" } });
}

function genericExternal(url) {
  const u = String(url);
  if (u.includes("geocoding-api.open-meteo.com")) {
    return Response.json({ results: [{ name: "Chennai", country: "India", latitude: 13.08, longitude: 80.27, timezone: "Asia/Kolkata" }] });
  }
  if (u.includes("api.open-meteo.com/v1/forecast")) {
    return Response.json({
      timezone: "Asia/Kolkata",
      current: { time: "2026-12-06T20:00", temperature_2m: 27, relative_humidity_2m: 76, apparent_temperature: 30, precipitation: 0, weather_code: 1, wind_speed_10m: 10 },
      daily: { time: ["2026-12-06", "2026-12-07"], weather_code: [1, 2], temperature_2m_max: [31, 30], temperature_2m_min: [24, 23], precipitation_probability_max: [10, 20], precipitation_sum: [0, 0], wind_speed_10m_max: [14, 15] }
    });
  }
  if (u.includes("api.gold-api.com/price/XAU")) return Response.json({ price: 2400, currency: "USD" });
  if (u.includes("open.er-api.com")) return Response.json({ rates: { USD: 1, INR: 83 } });
  if (u.includes("/v1/finance/search")) {
    return Response.json({ quotes: [{ symbol: "HDFCSILVER.NS", shortname: "HDFCAMC - HDFCSILVER", longname: "HDFC Silver ETF", exchange: "NSI", quoteType: "EQUITY" }], news: [] });
  }
  if (u.includes("/v8/finance/chart/")) {
    return Response.json({
      chart: { result: [{
        meta: { symbol: "HDFCSILVER.NS", longName: "HDFC Silver ETF", fullExchangeName: "NSE", currency: "INR", regularMarketPrice: 143.33, fulldayChange: -6.33, fulldayChangePercent: -4.23, fiftyTwoWeekHigh: 359, fiftyTwoWeekLow: 137.55 },
        timestamp: [1796292000, 1796378397],
        indicators: { quote: [{ close: [149.66, 143.33], open: [146, 145], high: [150, 147.47], low: [145, 142.61], volume: [5000000, 9760433] }] }
      }] }
    });
  }
  if (u.includes("date.nager.at")) return new Response(null, { status: 204 });
  if (u.includes("calendar.google.com")) {
    return new Response("BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nDTSTART;VALUE=DATE:20261225\r\nSUMMARY:Christmas\r\nEND:VEVENT\r\nEND:VCALENDAR", { status: 200 });
  }
  if (u.includes("wikipedia")) return Response.json({ title: "Test", extract: "Verified summary text.", thumbnail: null });
  if (u.includes("exchange") || u.includes("er-api")) return Response.json({ rates: { USD: 1, INR: 83 } });
  return Response.json({});
}

function makeFetch(scenario, captured) {
  return async (url, options = {}) => {
    const u = String(url);
    if (u.includes("api.cloudflare.com/client/v4/accounts/")) {
      const payload = JSON.parse(options.body || "{}");
      captured.payloads.push(payload);
      if (scenario.aiMode === "503") {
        return Response.json({ success: false, errors: [{ message: "Model busy" }] }, { status: 503 });
      }
      if (scenario.aiMode === "quota") {
        return Response.json(
          { success: false, errors: [{ code: 4006, message: "AiError: you have used up your daily free allocation of 10,000 neurons" }] },
          { status: 400 }
        );
      }
      const toolNames = (payload.tools || []).map((t) => t.function?.name || t.name);
      if (toolNames.includes("chooseTool")) {
        const chosen = scenario.tool ? [scenario.tool] : [];
        return toolCallResponse("chooseTool", { tools: chosen });
      }
      const hasToolOutputs = (payload.messages || []).some((m) => m.role === "tool");
      if (payload.stream) return sseResponse(scenario.finalReply || "Streaming reply ready.");
      if (!hasToolOutputs && scenario.toolCalls) {
        return multiToolCallResponse(scenario.toolCalls);
      }
      if (!hasToolOutputs && scenario.tool) {
        return toolCallResponse(scenario.tool, scenario.toolArgs || {});
      }
      return finalResponse(scenario.finalReply || `Result ready for ${scenario.tool || "your request"}.`);
    }
    captured.externals.push(u);
    if (scenario.externalResponder) return scenario.externalResponder(u, options);
    return genericExternal(u);
  };
}

function makeHandler(scenario = {}) {
  const captured = { payloads: [], externals: [] };
  const handler = createWorkerHandler({ fetchImpl: makeFetch(scenario, captured), nowProvider: NOW });
  return { handler, captured };
}

async function postChat(handler, body, { stream = false } = {}) {
  return handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      headers: stream ? { Accept: "text/event-stream" } : undefined,
      body: JSON.stringify(body)
    }),
    ENV
  );
}

function executedToolNames(captured) {
  const names = [];
  for (const payload of captured.payloads) {
    for (const m of payload.messages || []) {
      if (m.role === "tool" && m.name) names.push(m.name);
    }
  }
  return names;
}

function systemPrompts(captured) {
  return captured.payloads
    .map((p) => (p.messages || []).find((m) => m.role === "system")?.content || "")
    .filter(Boolean);
}

function assertCleanReply(t, scenario, body) {
  assert.equal(typeof body.reply, "string", `${scenario.id}: reply must be a string`);
  assert.notEqual(body.reply.trim(), "", `${scenario.id}: reply must not be empty`);
  assert.equal(body.reply.includes("**"), false, `${scenario.id}: reply must be markdown-free for TTS`);
}

// ---------------------------------------------------------------------------
// 1. Every advanced tool: one realistic request, tool must execute, reply ok.
//    Rows: [tool, utterance, toolArgs]
// ---------------------------------------------------------------------------
const TOOL_SCENARIOS = [
  ["getWikiSummary", "Who was Mahatma Gandhi?", { query: "Mahatma Gandhi" }],
  ["getPublicHolidays", "What is the next public holiday in India?", { country: "India" }],
  ["getWordDefinition", "What is the meaning of serendipity?", { word: "serendipity" }],
  ["webSearch", "Search the web for the latest ISRO news", { query: "ISRO latest news" }],
  ["fetchWebpage", "Open this webpage and summarise it: https://example.com/news", { url: "https://example.com/news" }],
  ["convertCurrency", "Convert 10 USD to INR", { from: "USD", to: "INR", amount: 10 }],
  ["analyzeStock", "Analyse HDFC Bank stock performance", { query: "HDFC Bank" }],
  ["suggestDressColors", "What colour shirt matches navy trousers?", { color: "navy" }],
  ["recommendOutfit", "Suggest an outfit for a college party", { occasion: "college party" }],
  ["recommendMeals", "Suggest a lunch popular in Chennai", { mealType: "lunch", location: "Chennai" }],
  ["searchRecipes", "Find a tomato pasta recipe popular in Chennai", { query: "tomato pasta", location: "Chennai" }],
  ["recommendCosmetics", "Recommend a face wash for oily skin", { query: "face wash", skinType: "oily" }],
  ["compareProducts", "Compare these two moisturisers for me", { query: "moisturiser" }],
  ["searchMovies", "Find movies playing this weekend in Chennai", { query: "movies Chennai" }],
  ["searchTheatres", "Find cinema theatres in Chennai", { location: "Chennai" }],
  ["getMovieShowtimes", "Showtimes for Dune in Chennai tomorrow", { movie: "Dune", city: "Chennai", date: "2026-12-07" }],
  ["listMovieTheatresAndShowtimes", "List theatres and showtimes for Dune in Chennai", { movie: "Dune", city: "Chennai", date: "2026-12-07" }],
  ["getCinemaAvailability", "Is Dune available at PVR Chennai tomorrow?", { movie: "Dune", theatre: "PVR", city: "Chennai", date: "2026-12-07" }],
  ["getMovieSeatAvailability", "Are seats available for Dune tomorrow evening?", { movie: "Dune", date: "2026-12-07" }],
  ["validateMovieSeatSelection", "Are seats A1 and A2 good seats?", { seats: ["A1", "A2"] }],
  ["getMovieBookingDetails", "Show my movie booking details", { selectionId: "x" }],
  ["openMovieBooking", "Book movie tickets for Dune", { confirmed: false, movie: "Dune" }],
  ["searchTrains", "Find trains from Chennai to Bengaluru tomorrow", { from: "Chennai", to: "Bengaluru", date: "2026-12-07" }],
  ["refreshChennaiSuburbanTimetable", "Refresh the Chennai suburban timetable", {}],
  ["getTrainSchedule", "Show the schedule of the Brindavan Express", { trainNumber: "12639" }],
  ["getTrainFare", "What is the fare for train 12639 from Chennai to Bengaluru?", { trainNumber: "12639", from: "Chennai", to: "Bengaluru" }],
  ["getTrainSeatAvailability", "Check seat availability on train 12639", { trainNumber: "12639", date: "2026-12-07" }],
  ["getTrainBookingDetails", "Show the train booking details", { selectionId: "x" }],
  ["openTrainBooking", "Open train booking for tomorrow", { confirmed: false }],
  ["searchBuses", "Find buses from Chennai to Bengaluru tomorrow", { from: "Chennai", to: "Bengaluru", date: "2026-12-07" }],
  ["getBusSchedule", "Bus schedule from Chennai to Madurai", { from: "Chennai", to: "Madurai" }],
  ["getBusSeatLayout", "Show the seat layout for that bus", { tripId: "x" }],
  ["getBusSeatAvailability", "Are seats available on that bus?", { tripId: "x" }],
  ["getBusBookingDetails", "Show the bus booking details", { selectionId: "x" }],
  ["openBusBooking", "Open bus booking to continue", { confirmed: false }],
  ["searchAmazonProducts", "Search Amazon for wireless earbuds", { query: "wireless earbuds" }],
  ["searchFlipkartProducts", "Find wireless earbuds on Flipkart", { query: "wireless earbuds" }],
  ["searchMyntraProducts", "Find running shoes on Myntra", { query: "running shoes" }],
  ["searchMeeshoProducts", "Find a kurta on Meesho", { query: "kurta" }],
  ["compareProductPrices", "Compare prices of iPhone 15 across stores", { query: "iPhone 15" }],
  ["getProductReviews", "Show reviews for Sony WH-1000XM5 headphones", { query: "Sony WH-1000XM5" }],
  ["buyShoppingProduct", "I want to buy those earbuds", { confirmed: false, query: "wireless earbuds" }],
  ["listMyBookings", "List my bookings", {}],
  ["cancelBooking", "Cancel my booking", { bookingId: "x" }],
  ["getPriceHistory", "Show price history of iPhone 15", { query: "iPhone 15" }],
  ["searchZeptoProducts", "Find milk on Zepto", { query: "milk" }],
  ["searchBlinkitProducts", "Find bread on Blinkit", { query: "bread" }],
  ["searchInstamartProducts", "Find eggs on Instamart", { query: "eggs" }],
  ["compareGroceryPrices", "Compare grocery prices for milk", { query: "milk" }],
  ["searchProductPrices", "Search prices for headphones", { query: "headphones" }],
  ["prepareProductPurchase", "Prepare to buy headphones", { confirmed: false, query: "headphones" }],
  ["confirmProductPurchase", "Confirm the purchase of headphones", { confirmed: true, query: "headphones" }],
  ["prepareQuickCommercePurchase", "Order milk on Zepto", { confirmed: false, query: "milk", platform: "Zepto" }],
  ["searchZomatoRestaurants", "Find restaurants near me in Chennai", { location: "Chennai" }],
  ["searchZomatoMenu", "Show the menu of A2B restaurant", { restaurant: "A2B", query: "dosa" }],
  ["compareRestaurantOptions", "Compare the best biryani restaurants in Chennai", { query: "biryani Chennai" }],
  ["openZomatoRestaurant", "Open that restaurant on Zomato", { confirmed: false }],
  ["getConnectedAccounts", "Show my connected accounts", {}],
  ["getProviderCapabilities", "What providers can you connect to?", {}],
  ["searchLocalPlaces", "Find coffee shops near me in Chennai", { query: "coffee shops", location: "Chennai" }],
  ["searchNews", "Latest cricket news today", { query: "cricket news" }],
  ["searchYouTube", "Search YouTube for lofi music", { query: "lofi music" }],
  ["researchWithGemini", "Research electric vehicle battery trends in depth", { query: "electric vehicle battery trends" }],
  ["getAiSearchAnswers", "What do AI search engines say about monsoon predictions?", { query: "monsoon predictions" }],
  ["searchQuickCommerce", "Search quick commerce for coffee", { query: "coffee" }],
  ["openSelectedBus", "Open the selected bus booking page", { provider: "redBus", tripId: "x" }],
  ["getMissingProvidersReport", "Which providers are not configured?", {}]
];

for (const [tool, message, toolArgs] of TOOL_SCENARIOS) {
  test(`golden tool ${tool}: "${message}"`, async () => {
    const scenario = { id: tool, tool, toolArgs };
    const { handler, captured } = makeHandler(scenario);
    const res = await postChat(handler, { message });
    assert.equal(res.status, 200, `${tool}: expected HTTP 200`);
    const body = await res.json();
    assertCleanReply(test, scenario, body);
    assert.ok(
      executedToolNames(captured).includes(tool),
      `${tool}: tool must execute (executed: ${executedToolNames(captured).join(",") || "none"})`
    );
  });
}

// ---------------------------------------------------------------------------
// 2. Basic tools + deterministic direct execution (stubbed live data)
// ---------------------------------------------------------------------------
const DIRECT_SCENARIOS = [
  {
    id: "direct-datetime",
    message: "What time is it in Chennai?",
    expectReply: /Chennai[\s\S]*\d{1,2}:\d{2}/,
    expectNoAi: true
  },
  {
    id: "direct-weather",
    message: "What is the weather in Chennai today?",
    expectReply: /Chennai[\s\S]*27/,
    expectNoAi: true
  },
  {
    id: "direct-gold",
    message: "What is the gold price today?",
    expectReply: /per gram|24K/i,
    expectNoAi: true
  },
  {
    id: "direct-stock",
    message: "What is the HDFC Silver ETF price today?",
    expectReply: /HDFC Silver ETF/,
    expectNoAi: true
  },
  {
    id: "direct-combined-time-weather",
    message: "Tell me the time and weather in Chennai",
    toolCalls: [
      ["getCurrentDateTime", { city: "Chennai" }],
      ["getWeather", { city: "Chennai", day: "current" }]
    ],
    finalReply: "It is 8:00 PM in Chennai, mainly clear at 27 degrees Celsius.",
    expectReply: /8:00 PM[\s\S]*27/
  },
  {
    id: "direct-device-alarm",
    message: "Set an alarm for 7:30 AM tomorrow",
    tool: "executeDeviceAction",
    toolArgs: { action: "set_alarm", hour: 7, minute: 30, label: "Wake up" },
    finalReply: "Alarm set for 7:30 AM.",
    expectReply: /alarm/i,
    expectDeviceActionType: "set_alarm"
  },
  {
    id: "direct-chennai-suburban",
    message: "Chennai suburban trains from Tambaram to Chennai Beach",
    expectReply: /Tambaram/,
    expectNoAi: true,
    noToolAssert: true
  },
  {
    id: "direct-chennai-train-route",
    message: "Which stations does train 40501 stop at?",
    expectReply: /station|stop/i,
    noToolAssert: true
  },
  {
    id: "direct-manage-preferences",
    message: "Show my saved preferences",
    expectReply: /preference/i,
    noToolAssert: true
  },
  {
    id: "direct-food-location-gate",
    message: "Suggest a lunch for me",
    expectReplyExact: FOOD_LOCATION_REQUIRED_REPLY,
    noToolAssert: true
  }
];

for (const scenario of DIRECT_SCENARIOS) {
  test(`golden ${scenario.id}: "${scenario.message}"`, async () => {
    const { handler, captured } = makeHandler(scenario);
    const res = await postChat(handler, { message: scenario.message });
    assert.equal(res.status, 200, `${scenario.id}: expected HTTP 200`);
    const body = await res.json();
    assertCleanReply(test, scenario, body);
    if (scenario.expectReply) assert.match(body.reply, scenario.expectReply, `${scenario.id}: reply mismatch`);
    if (scenario.expectReplyExact) assert.equal(body.reply, scenario.expectReplyExact);
    if (scenario.expectNoAi) {
      assert.equal(captured.payloads.length, 0, `${scenario.id}: deterministic English must make 0 AI calls`);
      assert.equal(res.headers.get("X-Nasha-Direct"), "true", `${scenario.id}: must be flagged direct`);
    }
    if (scenario.tool) {
      assert.ok(executedToolNames(captured).includes(scenario.tool), `${scenario.id}: ${scenario.tool} must execute`);
    }
    if (scenario.toolCalls) {
      for (const [name] of scenario.toolCalls) {
        assert.ok(executedToolNames(captured).includes(name), `${scenario.id}: ${name} must execute`);
      }
    }
    if (scenario.expectDeviceActionType) {
      assert.equal(body.deviceAction?.type, scenario.expectDeviceActionType, `${scenario.id}: deviceAction missing/wrong`);
    }
  });
}

// ---------------------------------------------------------------------------
// 3. Conversational / creative / memory / follow-up
// ---------------------------------------------------------------------------
const CHAT_SCENARIOS = [
  {
    id: "chat-greeting",
    message: "Hello, how are you?",
    finalReply: "I am doing great, thanks for asking! How can I help you today?",
    expectTemperature: 0.7
  },
  {
    id: "chat-joke",
    message: "Tell me a funny joke",
    finalReply: "Why did the robot cross the road? To recharge on the other side!",
    expectTemperature: 0.85
  },
  {
    id: "chat-story",
    message: "Tell me a short bedtime story",
    finalReply: "Once upon a time, a little lamp learned to shine for its friends.",
    expectTemperature: 0.85
  },
  {
    id: "chat-followup-history",
    message: "What is my name?",
    history: [
      { role: "user", content: "My name is Arun" },
      { role: "assistant", content: "Nice to meet you, Arun!" }
    ],
    finalReply: "Your name is Arun.",
    expectHistoryInPrompt: "My name is Arun"
  },
  {
    id: "chat-memory-recall",
    message: "Where do I live?",
    memory: "Name: Arun; Location: Chennai",
    finalReply: "You live in Chennai.",
    expectSystemContains: "User memory: Name: Arun"
  },
  {
    id: "chat-markdown-stripped",
    message: "Tell me about Chennai",
    finalReply: "**Chennai**: a coastal city.\n- Famous for Marina Beach",
    expectNoMarkdown: true
  }
];

for (const scenario of CHAT_SCENARIOS) {
  test(`golden ${scenario.id}: "${scenario.message}"`, async () => {
    const { handler, captured } = makeHandler(scenario);
    const res = await postChat(handler, {
      message: scenario.message,
      history: scenario.history || [],
      memory: scenario.memory || ""
    });
    assert.equal(res.status, 200, `${scenario.id}: expected HTTP 200`);
    const body = await res.json();
    assertCleanReply(test, scenario, body);
    if (scenario.expectNoMarkdown) {
      assert.equal(body.reply.includes("**"), false);
      assert.equal(body.reply.includes("- "), false);
    }
    if (scenario.expectTemperature !== undefined) {
      const temps = captured.payloads.map((p) => p.temperature).filter((t) => typeof t === "number");
      assert.ok(temps.includes(scenario.expectTemperature), `${scenario.id}: expected temperature ${scenario.expectTemperature}, saw ${temps.join(",")}`);
      assert.ok(temps.includes(0), `${scenario.id}: tool-trim call must use temperature 0`);
    }
    if (scenario.expectHistoryInPrompt) {
      const allMessages = captured.payloads.flatMap((p) => p.messages || []);
      assert.ok(allMessages.some((m) => m.content === scenario.expectHistoryInPrompt), `${scenario.id}: history must reach the model`);
    }
    if (scenario.expectSystemContains) {
      assert.ok(systemPrompts(captured).some((s) => s.includes(scenario.expectSystemContains)), `${scenario.id}: system prompt must contain memory section`);
    }
  });
}

// ---------------------------------------------------------------------------
// 4. Persona sweep (16) and language sweep (16) at the HTTP layer
// ---------------------------------------------------------------------------
const PERSONAS = [
  ["Mother", "motherly"], ["Father", "fatherly"], ["Girlfriend", "teasing"],
  ["Lady", "refined"], ["Child", "bubbly"], ["Small Baby", "baby companion"],
  ["Grandfather", "grandfather"], ["Grandmother", "grandmother"], ["Boy", "cheekily"],
  ["Girl", "laughter"], ["Friendly", "dependable"], ["Funny", "comedian"],
  ["Romantic", "poetic"], ["Professional", "JARVIS"], ["Playful", "gamer"], ["Calm", "zen"]
];

for (const [personality, keyword] of PERSONAS) {
  test(`golden persona ${personality}: system prompt carries its style`, async () => {
    const scenario = { id: `persona-${personality}`, finalReply: "That sounds lovely, tell me more." };
    const { handler, captured } = makeHandler(scenario);
    const res = await postChat(handler, { message: "Tell me something nice", personality, botName: "LoveBot", userNickname: "Darling" });
    assert.equal(res.status, 200);
    const prompts = systemPrompts(captured);
    assert.ok(prompts.length > 0, "persona: model must receive a system prompt");
    assert.ok(prompts.some((s) => s.includes(keyword)), `persona ${personality}: expected style keyword "${keyword}" in system prompt`);
    assert.ok(prompts.every((s) => s.includes("Your name is LoveBot")), "persona: bot name must be injected");
  });
}

const LANGUAGES = [
  // en-US intentionally gets no LANGUAGE REQUIREMENT line (buildLanguageInstruction returns "").
  ["en-US", null], ["en-GB", "British English"], ["es-ES", "Spanish"],
  ["fr-FR", "French"], ["de-DE", "German"], ["ja-JP", "Japanese"],
  ["ko-KR", "Korean"], ["hi-IN", "Devanagari"], ["ta-IN", "Tamil"],
  ["te-IN", "Telugu"], ["it-IT", "Italian"], ["pt-BR", "Portuguese"],
  ["pl-PL", "Polish"], ["ru-RU", "Russian"], ["ar-SA", "Arabic"], ["zh-CN", "Chinese"]
];

for (const [languageTag, keyword] of LANGUAGES) {
  test(`golden language ${languageTag}: system prompt carries language instruction`, async () => {
    const scenario = { id: `lang-${languageTag}`, finalReply: "Okay, sure." };
    const { handler, captured } = makeHandler(scenario);
    const res = await postChat(handler, { message: "Hello, tell me something nice", languageTag });
    assert.equal(res.status, 200);
    const prompts = systemPrompts(captured);
    if (keyword === null) {
      assert.ok(prompts.every((s) => !s.includes("LANGUAGE REQUIREMENT")), `language ${languageTag}: default English must not add a language requirement`);
    } else {
      assert.ok(prompts.some((s) => s.includes(keyword)), `language ${languageTag}: expected "${keyword}" in system prompt`);
    }
    assert.equal(res.headers.get("X-Nasha-Language"), languageTag);
  });
}

// ---------------------------------------------------------------------------
// 5. Streaming (SSE) contract
// ---------------------------------------------------------------------------
test("golden streaming conversational: delta events then done with full reply", async () => {
  const scenario = { id: "stream-chat", finalReply: "Streaming reply works well." };
  const { handler } = makeHandler(scenario);
  const res = await postChat(handler, { message: "Hello, tell me something nice", stream: true }, { stream: true });
  assert.equal(res.status, 200);
  assert.match(res.headers.get("Content-Type") || "", /text\/event-stream/);
  const text = await res.text();
  assert.match(text, /event: delta/, "stream must emit delta events");
  assert.match(text, /event: done/, "stream must emit terminal done event");
  assert.match(text, /Streaming reply works well\./, "done payload must carry the full reply");
});

test("golden streaming with tool: holidays stream the tool-backed reply", async () => {
  const scenario = {
    id: "stream-tool",
    tool: "getPublicHolidays",
    toolArgs: { country: "India" },
    finalReply: "The next holiday is Christmas on 2026-12-25."
  };
  const { handler, captured } = makeHandler(scenario);
  const res = await postChat(handler, { message: "What is the next public holiday in India?", stream: true }, { stream: true });
  assert.equal(res.status, 200);
  const text = await res.text();
  assert.match(text, /event: done/);
  assert.match(text, /Christmas on 2026-12-25/);
  assert.ok(executedToolNames(captured).includes("getPublicHolidays"));
});

// ---------------------------------------------------------------------------
// 6. Error and edge cases
// ---------------------------------------------------------------------------
test("golden edge empty message: HTTP 400", async () => {
  const { handler } = makeHandler({});
  const res = await postChat(handler, { message: "   " });
  assert.equal(res.status, 400);
});

test("golden edge overlong message: HTTP 400", async () => {
  const { handler } = makeHandler({});
  const res = await postChat(handler, { message: "x".repeat(4001) });
  assert.equal(res.status, 400);
});

test("golden edge invalid JSON body: HTTP 400", async () => {
  const { handler } = makeHandler({});
  const res = await handler.fetch(new Request("https://example.com/", { method: "POST", body: "{broken" }), ENV);
  assert.equal(res.status, 400);
});

test("golden edge missing AI configuration: HTTP 500", async () => {
  const { handler } = makeHandler({});
  const res = await handler.fetch(
    new Request("https://example.com/", { method: "POST", body: JSON.stringify({ message: "Hi" }) }),
    {}
  );
  assert.equal(res.status, 500);
});

test("golden edge upstream unavailable (503): HTTP 502, no fabricated reply", async () => {
  const { handler } = makeHandler({ aiMode: "503" });
  const res = await postChat(handler, { message: "Hello" });
  assert.equal(res.status, 502);
  const body = await res.json();
  assert.equal(body.reply, undefined);
});

test("golden edge quota exhausted on creative request: honest 200 fallback, never 502", async () => {
  const { handler } = makeHandler({ aiMode: "quota" });
  const res = await postChat(handler, { message: "Write a short poem about monsoon rain" });
  assert.equal(res.status, 200);
  assert.equal(res.headers.get("X-Nasha-Quota-Fallback"), "true");
  const body = await res.json();
  assert.match(body.reply, /temporarily exhausted/i);
});

test("golden edge non-string message: HTTP 400", async () => {
  const { handler } = makeHandler({});
  const res = await postChat(handler, { message: 42 });
  assert.equal(res.status, 400);
});

test("golden edge missing message field: HTTP 400", async () => {
  const { handler } = makeHandler({});
  const res = await postChat(handler, { history: [] });
  assert.equal(res.status, 400);
});

test("golden edge history truncated to last 12 turns (matches Android MAX_HISTORY_TURNS)", async () => {
  const scenario = { id: "history-12", finalReply: "Got it." };
  const { handler, captured } = makeHandler(scenario);
  const history = Array.from({ length: 20 }, (_, i) => ({ role: i % 2 ? "assistant" : "user", content: `Turn ${i}` }));
  const res = await postChat(handler, { message: "Hello, continue", history });
  assert.equal(res.status, 200);
  const sentContents = captured.payloads.flatMap((p) => p.messages || []).map((m) => m.content);
  assert.ok(!sentContents.includes("Turn 0"), "oldest turns must be dropped beyond 12");
  assert.ok(sentContents.includes("Turn 19"), "newest turn must reach the model");
  assert.ok(sentContents.includes("Turn 8"), "turn 8 is the oldest of the last 12");
});

test("golden edge persona cache isolation: different personas never share a cached reply", async () => {
  const scenario = { id: "persona-cache", finalReply: "Same canned reply." };
  const { handler, captured } = makeHandler(scenario);
  const mother = await postChat(handler, { message: "Hello, how are you today?", personality: "Mother" });
  assert.equal(mother.status, 200);
  const callsAfterMother = captured.payloads.length;
  const girlfriend = await postChat(handler, { message: "Hello, how are you today?", personality: "Girlfriend" });
  assert.equal(girlfriend.status, 200);
  assert.ok(captured.payloads.length > callsAfterMother, "different persona must not be served the cached reply");
});
