import test from "node:test";
import assert from "node:assert/strict";
import { createHybridCache } from "../src/cache.js";
import {
  createPreferenceStore,
  extractIndianLocationFromText,
  FOOD_LOCATION_TTL_MS,
  parseIndianLocation
} from "../src/preferenceStore.js";
import { createAdvancedTools, parseGoogleCalendarHolidaysIcs } from "../src/tools/advancedTools.js";
import { createBasicTools } from "../src/tools/basicTools.js";

function findTool(tools, name) {
  const tool = tools.find((t) => t.name === name);
  assert.ok(tool, `Tool ${name} should exist`);
  return tool;
}

test("getWeather handles current, today, and tomorrow forecasts from Open-Meteo", async () => {
  const mockFetch = async (url) => {
    if (String(url).includes("geocoding-api.open-meteo.com")) {
      return Response.json({
        results: [
          {
            name: "Chennai",
            admin1: "Tamil Nadu",
            country: "India",
            latitude: 13.08784,
            longitude: 80.27847,
            timezone: "Asia/Kolkata"
          }
        ]
      });
    }
    if (String(url).includes("api.open-meteo.com/v1/forecast")) {
      return Response.json({
        timezone: "Asia/Kolkata",
        current: {
          time: "2026-12-06T20:15",
          temperature_2m: 26.4,
          relative_humidity_2m: 78,
          apparent_temperature: 29.1,
          precipitation: 0,
          weather_code: 2,
          wind_speed_10m: 11.5
        },
        daily: {
          time: ["2026-12-06", "2026-12-07", "2026-12-08"],
          weather_code: [2, 61, 3],
          temperature_2m_max: [30.2, 28.9, 29.5],
          temperature_2m_min: [23.1, 22.8, 23.0],
          precipitation_probability_max: [20, 75, 30],
          precipitation_sum: [0.2, 8.4, 0.5],
          wind_speed_10m_max: [15.2, 18.0, 14.1]
        }
      });
    }
    throw new Error(`Unexpected URL: ${url}`);
  };

  const weatherTool = findTool(createBasicTools({ fetchImpl: mockFetch }), "getWeather");
  const res = await weatherTool.function({ city: "Chennai", day: "tomorrow" });

  assert.equal(res.ok, true);
  assert.equal(res.location.name, "Chennai");
  assert.equal(res.requestedDay, "tomorrow");
  assert.equal(res.current.temperatureC, 26.4);
  assert.equal(res.current.humidityPercent, 78);
  assert.equal(res.current.windSpeedKmh, 11.5);
  assert.equal(res.current.condition, "partly cloudy");
  assert.equal(res.tomorrow.rainProbabilityPercent, 75);
  assert.equal(res.tomorrow.condition, "light rain");
});

test("getWeather handles missing city, invalid city, and API failures without fabricating", async () => {
  const missingCityTool = findTool(createBasicTools({ fetchImpl: async () => new Response("nope") }), "getWeather");
  const missingRes = await missingCityTool.function({ city: "  " });
  assert.equal(missingRes.ok, false);
  assert.equal(missingRes.error, "MISSING_CITY");

  const notFoundTool = findTool(
    createBasicTools({ fetchImpl: async () => Response.json({ results: [] }) }),
    "getWeather"
  );
  const notFoundRes = await notFoundTool.function({ city: "AtlantisNotReal" });
  assert.equal(notFoundRes.ok, false);
  assert.equal(notFoundRes.error, "CITY_NOT_FOUND");

  const errorTool = findTool(
    createBasicTools({
      fetchImpl: async () => new Response("upstream error", { status: 503 })
    }),
    "getWeather"
  );
  const errorRes = await errorTool.function({ city: "Chennai" });
  assert.equal(errorRes.ok, false);
  assert.equal(errorRes.error, "WEATHER_API_ERROR");
  assert.equal(errorRes.current, undefined);
});

test("getWeather handles request timeouts cleanly without fabricating", async () => {
  const hangingFetch = (_url, options) =>
    new Promise((_resolve, reject) => {
      options.signal.addEventListener("abort", () => {
        const err = new Error("Aborted");
        err.name = "AbortError";
        reject(err);
      });
    });

  const tool = findTool(createBasicTools({ fetchImpl: hangingFetch, timeoutMs: 25 }), "getWeather");
  const res = await tool.function({ city: "Chennai" });
  assert.equal(res.ok, false);
  assert.equal(res.error, "WEATHER_API_ERROR");
  assert.match(res.message, /timed out/i);
});

test("getGoldPrice computes live 24K/22K/18K INR rates and never fabricates on failure", async () => {
  const mockFetch = async (url) => {
    if (String(url).includes("api.gold-api.com/price/XAU")) {
      return Response.json({ price: 2650.0, updatedAt: "2026-12-06T12:00:00Z" });
    }
    if (String(url).includes("open.er-api.com/v6/latest/USD")) {
      return Response.json({ result: "success", rates: { INR: 84.5 } });
    }
    throw new Error(`Unexpected URL: ${url}`);
  };

  const goldTool = findTool(createBasicTools({ fetchImpl: mockFetch }), "getGoldPrice");
  const okRes = await goldTool.function({ currency: "India" });
  assert.equal(okRes.ok, true);
  assert.equal(okRes.currency, "INR");
  assert.ok(okRes.pricePerGram24K > okRes.pricePerGram22K);
  assert.ok(okRes.pricePerGram22K > okRes.pricePerGram18K);

  const failTool = findTool(
    createBasicTools({ fetchImpl: async () => new Response("down", { status: 500 }) }),
    "getGoldPrice"
  );
  const failRes = await failTool.function({ currency: "INR" });
  assert.equal(failRes.ok, false);
  assert.equal(failRes.error, "GOLD_API_ERROR");
  assert.equal(failRes.pricePerGram24K, undefined);
});

test("getCurrentDateTime resolves default IST and geocoded city timezones", async () => {
  const fixedNow = () => new Date("2026-12-06T14:30:00.000Z");
  const mockFetch = async () =>
    Response.json({
      results: [{ name: "Reykjavik", country: "Iceland", timezone: "Atlantic/Reykjavik" }]
    });

  const dtTool = findTool(createBasicTools({ fetchImpl: mockFetch, nowProvider: fixedNow }), "getCurrentDateTime");
  const ist = await dtTool.function({});
  assert.equal(ist.ok, true);
  assert.equal(ist.timezone, "Asia/Kolkata");
  assert.equal(ist.time24h, "20:00");

  const reyk = await dtTool.function({ city: "Reykjavik" });
  assert.equal(reyk.ok, true);
  assert.equal(reyk.timezone, "Atlantic/Reykjavik");
  assert.equal(reyk.time24h, "14:30");
});

test("getPublicHolidays uses Nager.Date when available and Google Calendar ICS fallback for India", async () => {
  const sampleIcs = [
    "BEGIN:VCALENDAR",
    "BEGIN:VEVENT",
    "DTSTART;VALUE=DATE:20261224",
    "SUMMARY:Christmas Eve",
    "DESCRIPTION:Observance\\nTo hide observances\\, go to settings",
    "END:VEVENT",
    "BEGIN:VEVENT",
    "DTSTART;VALUE=DATE:20261225",
    "SUMMARY:Christmas",
    "DESCRIPTION:Public holiday",
    "END:VEVENT",
    "BEGIN:VEVENT",
    "DTSTART;VALUE=DATE:20270126",
    "SUMMARY:Republic Day",
    "DESCRIPTION:Public holiday",
    "END:VEVENT",
    "END:VCALENDAR"
  ].join("\r\n");

  const parsed = parseGoogleCalendarHolidaysIcs(sampleIcs, "2026-12-06");
  assert.equal(parsed.length, 3);
  assert.equal(parsed[1].isPublicHoliday, true);

  const mockFetch = async (url) => {
    if (String(url).includes("date.nager.at/api/v3/NextPublicHolidays/IN")) {
      return new Response(null, { status: 204 });
    }
    if (String(url).includes("calendar.google.com/calendar/ical/en.indian")) {
      return new Response(sampleIcs, { status: 200 });
    }
    if (String(url).includes("date.nager.at/api/v3/NextPublicHolidays/US")) {
      return Response.json([{ date: "2026-12-25", name: "Christmas Day", localName: "Christmas Day", global: true }]);
    }
    throw new Error(`Unexpected URL: ${url}`);
  };

  const holidayTool = findTool(
    createAdvancedTools({ fetchImpl: mockFetch, nowProvider: () => new Date("2026-12-06T00:00:00Z") }),
    "getPublicHolidays"
  );

  const inRes = await holidayTool.function({ country: "India" });
  assert.equal(inRes.ok, true);
  assert.equal(inRes.countryCode, "IN");
  assert.equal(inRes.nextHoliday.name, "Christmas");
  assert.equal(inRes.nextHoliday.date, "2026-12-25");

  const usRes = await holidayTool.function({ country: "US" });
  assert.equal(usRes.ok, true);
  assert.equal(usRes.source, "Nager.Date");
  assert.equal(usRes.nextHoliday.name, "Christmas Day");
});

test("getWikiSummary, getWordDefinition, convertCurrency, and webSearch handle valid & error paths", async () => {
  const mockFetch = async (url) => {
    const u = String(url);
    if (u.includes("en.wikipedia.org/api/rest_v1/page/summary/")) {
      return Response.json({
        title: "Artificial intelligence",
        description: "Intelligence of machines",
        extract: "Artificial intelligence is the capability of computational systems to perform tasks associated with human intelligence."
      });
    }
    if (u.includes("api.dictionaryapi.dev/api/v2/entries/en/ephemeral")) {
      return Response.json([
        {
          word: "ephemeral",
          phonetic: "/ɪˈfɛmərəl/",
          meanings: [
            {
              partOfSpeech: "adjective",
              definitions: [{ definition: "Lasting for a very short time." }]
            }
          ]
        }
      ]);
    }
    if (u.includes("api.dictionaryapi.dev/api/v2/entries/en/notarealword")) {
      return new Response("Not Found", { status: 404 });
    }
    if (u.includes("open.er-api.com/v6/latest/USD")) {
      return Response.json({ result: "success", rates: { INR: 84.5 }, time_last_update_utc: "Sun, 06 Dec 2026 00:00:01 +0000" });
    }
    if (u.includes("html.duckduckgo.com")) {
      return new Response(
        '<div class="result results_links"><a class="result__a" href="https://example.com/isro">ISRO Official</a><a class="result__snippet">Indian Space Research Organisation updates.</a></div>'
      );
    }
    if (u.includes("bing.com/search")) {
      return new Response(
        "<rss><channel><item><title>ISRO Gaganyaan Mission Update</title><link>https://example.com/isro-gaganyaan</link><description>ISRO schedules next uncrewed test flight.</description></item><item><title>Watermelon Sugar Lyrics</title><link>https://example.com/lyrics</link><description>Unrelated spam result.</description></item></channel></rss>"
      );
    }
    if (u.includes("api.duckduckgo.com")) {
      return Response.json({ AbstractText: "ISRO is India's space agency.", Heading: "ISRO", AbstractSource: "Wikipedia" });
    }
    if (u.includes("news.google.com/rss/search")) {
      return new Response("<rss><channel><item><title><![CDATA[ISRO launches satellite - The Hindu]]></title><pubDate>Fri, 04 Dec 2026 07:13:07 GMT</pubDate></item></channel></rss>");
    }
    if (u.includes("en.wikipedia.org/w/api.php")) {
      return Response.json({ query: { search: [{ title: "ISRO", snippet: "Indian Space Research Organisation" }] } });
    }
    if (u.includes("hn.algolia.com")) {
      return Response.json({
        hits: [
          {
            objectID: "123",
            title: "ISRO open-sources telemetry tools",
            url: "https://example.com/hn-isro",
            created_at: "2026-12-06T10:00:00Z",
            points: 120
          }
        ]
      });
    }
    throw new Error(`Unexpected URL: ${u}`);
  };

  const tools = createAdvancedTools({ fetchImpl: mockFetch });
  const wiki = await findTool(tools, "getWikiSummary").function({ topic: "Artificial intelligence" });
  assert.equal(wiki.ok, true);
  assert.match(wiki.summary, /computational systems/);

  const defOk = await findTool(tools, "getWordDefinition").function({ word: "ephemeral" });
  assert.equal(defOk.ok, true);
  assert.equal(defOk.meanings[0].definitions[0].definition, "Lasting for a very short time.");

  const defMissing = await findTool(tools, "getWordDefinition").function({ word: "notarealword" });
  assert.equal(defMissing.ok, false);
  assert.equal(defMissing.error, "WORD_NOT_FOUND");

  const fx = await findTool(tools, "convertCurrency").function({ amount: 100, from: "dollar", to: "rupee" });
  assert.equal(fx.ok, true);
  assert.equal(fx.convertedAmount, 8450);

  const search = await findTool(tools, "webSearch").function({ query: "ISRO" });
  assert.equal(search.ok, true);
  assert.ok(search.results.length >= 2);
  assert.equal(
    search.results.some((r) => /Watermelon Sugar/i.test(r.title)),
    false,
    "Unrelated Bing spam results must be filtered out"
  );
});

test("webSearch fetches broad tech news from Ars Technica, TechCrunch, HN, and Google News without poisoned web spam", async () => {
  const mockFetch = async (url) => {
    const u = String(url);
    if (u.includes("feeds.arstechnica.com")) {
      return new Response(
        "<rss><channel><item><title>NSA advises transition to quantum-safe crypto</title><link>https://arstechnica.com/1</link><pubDate>Sun, 06 Dec 2026 12:00:00 GMT</pubDate></item></channel></rss>"
      );
    }
    if (u.includes("techcrunch.com/feed")) {
      return new Response(
        "<rss><channel><item><title>AI detector CEO discusses accuracy</title><link>https://techcrunch.com/1</link><pubDate>Sun, 06 Dec 2026 13:00:00 GMT</pubDate></item></channel></rss>"
      );
    }
    if (u.includes("news.google.com/rss/search")) {
      return new Response(
        "<rss><channel><item><title>Mistral releases Crash Dynamics model</title><link>https://news.google.com/1</link><source>Mistral</source><pubDate>Sun, 06 Dec 2026 14:00:00 GMT</pubDate></item></channel></rss>"
      );
    }
    if (u.includes("hn.algolia.com")) {
      return Response.json({
        hits: [{ objectID: "1", title: "Show HN: Fast SQLite", url: "https://example.com/hn", points: 200 }]
      });
    }
    if (u.includes("bing.com/search")) {
      return new Response(
        "<rss><channel><item><title>Sunrise in Leicester</title><link>https://timeanddate.com</link><description>Sunrise time</description></item></channel></rss>"
      );
    }
    return new Response("");
  };

  const tools = createAdvancedTools({ fetchImpl: mockFetch });
  const res = await findTool(tools, "webSearch").function({ query: "top technology news headlines today" });
  assert.equal(res.ok, true);
  assert.ok(res.results.some((r) => r.source === "Ars Technica"));
  assert.ok(res.results.some((r) => r.source === "TechCrunch"));
  assert.ok(res.results.some((r) => r.source === "Mistral"));
});

test("getStockQuote & analyzeStock resolve STT typos like 'hddfc silver etf', compute moving averages, and never fabricate on errors", async () => {
  const closes = Array.from({ length: 50 }, (_, i) => 140 + i * 0.2);
  const timestamps = Array.from({ length: 50 }, (_, i) => 1790000000 + i * 86400);

  const mockFetch = async (url) => {
    const u = String(url);
    if (u.toLowerCase().includes("/v1/finance/search?q=hdfc%20silver%20etf")) {
      return Response.json({
        quotes: [
          {
            symbol: "HDFCSILVER.NS",
            shortname: "HDFCAMC - HDFCSILVER",
            longname: "HDFC Silver ETF",
            exchange: "NSI",
            quoteType: "EQUITY"
          }
        ],
        news: [{ title: "Silver ETFs see strong inflows", publisher: "Mint" }]
      });
    }
    if (u.includes("/v8/finance/chart/HDFCSILVER.NS")) {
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
                regularMarketDayHigh: 147.47,
                regularMarketDayLow: 142.61,
                regularMarketVolume: 9760433,
                fiftyTwoWeekHigh: 359,
                fiftyTwoWeekLow: 137.55,
                regularMarketTime: 1796378397
              },
              timestamp: timestamps,
              indicators: {
                quote: [{ close: closes, open: closes, high: closes, low: closes, volume: closes }]
              }
            }
          ]
        }
      });
    }
    throw new Error(`Unexpected URL: ${u}`);
  };

  const basic = createBasicTools({ fetchImpl: mockFetch });
  const advanced = createAdvancedTools({ fetchImpl: mockFetch });

  const quote = await findTool(basic, "getStockQuote").function({ query: "hddfc silver etf" });
  assert.equal(quote.ok, true);
  assert.equal(quote.symbol, "HDFCSILVER.NS");
  assert.equal(quote.name, "HDFC Silver ETF");
  assert.equal(quote.currency, "INR");
  assert.equal(quote.currentPrice, 143.33);
  assert.equal(quote.dayChange, -6.33);
  assert.equal(quote.fiftyTwoWeekHigh, 359);
  assert.ok(quote.movingAverages.sma20 > 140);
  assert.ok(quote.movingAverages.sma50 > 140);
  assert.equal(quote.recentNews[0].title, "Silver ETFs see strong inflows");

  const analysis = await findTool(advanced, "analyzeStock").function({ query: "HDFC Silver ETF" });
  assert.equal(analysis.ok, true);
  assert.equal(analysis.symbol, "HDFCSILVER.NS");

  const failTool = findTool(
    createBasicTools({ fetchImpl: async () => new Response("down", { status: 503 }) }),
    "getStockQuote"
  );
  const failRes = await failTool.function({ query: "HDFC Silver ETF" });
  assert.equal(failRes.ok, false);
  assert.equal(failRes.error, "STOCK_API_ERROR");
  assert.equal(failRes.currentPrice, undefined);

  // Reversed word order ("silver sbi etf") should retry "sbi silver etf" and never pick Gold ETF
  const sbiMockFetch = async (url) => {
    const u = String(url).toLowerCase();
    if (u.includes("/v1/finance/search?q=silver%20sbi%20etf")) {
      return Response.json({ quotes: [] });
    }
    if (u.includes("/v1/finance/search?q=sbi%20silver%20etf")) {
      return Response.json({
        quotes: [
          { symbol: "SBIGOLD.NS", longname: "SBI ETF Gold", quoteType: "EQUITY" },
          { symbol: "SBISILVER.NS", longname: "SBI Silver ETF", quoteType: "EQUITY" }
        ]
      });
    }
    if (u.includes("/v8/finance/chart/sbisilver.ns")) {
      return Response.json({
        chart: {
          result: [
            {
              meta: { symbol: "SBISILVER.NS", longName: "SBI Silver ETF", currency: "INR", regularMarketPrice: 147.28 },
              timestamp: timestamps,
              indicators: { quote: [{ close: closes, open: closes, high: closes, low: closes, volume: closes }] }
            }
          ]
        }
      });
    }
    throw new Error(`Unexpected URL: ${u}`);
  };
  const sbiRes = await findTool(createBasicTools({ fetchImpl: sbiMockFetch }), "getStockQuote").function({
    query: "silver sbi etf"
  });
  assert.equal(sbiRes.ok, true);
  assert.equal(sbiRes.symbol, "SBISILVER.NS");
});

test("fetchWebpage extracts title, headings, links, content, and blocks private IPs or PDFs cleanly", async () => {
  const mockFetch = async (url) => {
    const u = String(url);
    if (u === "https://example.com/moto") {
      return new Response(
        `<html><head>
          <title>Moto Edge 70 Fusion</title>
          <meta name="author" content="Alex Tech">
          <meta property="article:published_time" content="2026-12-01T10:00:00Z">
        </head><body>
          <h1>Motorola Edge 70 Fusion</h1>
          <h2>Battery</h2><p>Massive 7000 mAh battery with 68W charging.</p>
          <table><tr><th>Model</th><th>Battery</th><th>Charging</th></tr><tr><td>Edge 70 Fusion</td><td>7000 mAh</td><td>68W</td></tr><tr><td>Edge 60 Fusion</td><td>5500 mAh</td><td>68W</td></tr></table>
          <a href="/specs">Full Specs</a>
          <script>console.log("ignore");</script>
        </body></html>`,
        { status: 200, headers: { "content-type": "text/html; charset=utf-8" } }
      );
    }
    throw new Error(`Unexpected URL: ${u}`);
  };

  const tools = createAdvancedTools({ fetchImpl: mockFetch });
  const pageTool = findTool(tools, "fetchWebpage");

  const okRes = await pageTool.function({ url: "https://example.com/moto", focus: "battery" });
  assert.equal(okRes.ok, true);
  assert.equal(okRes.title, "Moto Edge 70 Fusion");
  assert.equal(okRes.author, "Alex Tech");
  assert.equal(okRes.publishedAt, "2026-12-01T10:00:00Z");
  assert.deepEqual(okRes.headings, ["Motorola Edge 70 Fusion", "Battery"]);
  assert.equal(okRes.links[0].url, "https://example.com/specs");
  assert.equal(okRes.tables.length, 1);
  assert.match(okRes.tables[0][1], /Edge 70 Fusion \| 7000 mAh/);
  assert.match(okRes.content, /7000 mAh battery/);
  assert.match(okRes.content, /Edge 70 Fusion \| 7000 mAh/);

  const ssrfRes = await pageTool.function({ url: "http://127.0.0.1:8080/admin" });
  assert.equal(ssrfRes.ok, false);
  assert.equal(ssrfRes.error, "BLOCKED_URL");

  const pdfRes = await pageTool.function({ url: "https://espressif.com/esp32-s3_datasheet_en.pdf" });
  assert.equal(pdfRes.ok, false);
  assert.equal(pdfRes.error, "BINARY_PDF_UNSUPPORTED");
});

test("tool caching avoids duplicate external API fetches for repeated tool calls and skips failed outputs", async () => {
  let fetchCalls = 0;
  let shouldFail = true;
  const mockFetch = async () => {
    fetchCalls++;
    if (shouldFail) {
      return new Response("upstream error", { status: 503 });
    }
    return Response.json({
      source: "Wikipedia",
      title: "Quantum computing",
      extract: "Quantum computing uses quantum-mechanical phenomena."
    });
  };

  const cache = createHybridCache({ useEdgeCache: false });
  const wiki = findTool(createAdvancedTools({ fetchImpl: mockFetch, cache }), "getWikiSummary");

  const failedRes = await wiki.function({ topic: "Quantum computing" });
  assert.equal(failedRes.ok, false);
  assert.equal(fetchCalls, 1);

  // Failed results must NOT be cached
  shouldFail = false;
  const ok1 = await wiki.function({ topic: "Quantum computing" });
  assert.equal(ok1.ok, true);
  assert.equal(fetchCalls, 2);

  // Second call hits tool cache
  const ok2 = await wiki.function({ topic: "quantum computing" });
  assert.equal(ok2.ok, true);
  assert.equal(fetchCalls, 2);
});

test("preferenceStore manages 28-day food location expiry separately from personal preferences", async () => {
  let nowMs = Date.parse("2026-12-01T10:00:00.000Z");
  const store = createPreferenceStore({ nowProvider: () => new Date(nowMs) });

  assert.equal(parseIndianLocation("Tamil Nadu.")?.location, "Tamil Nadu");
  assert.equal(parseIndianLocation("Chennai")?.state, "Tamil Nadu");
  assert.equal(extractIndianLocationFromText("Suggest dinner in Kerala.")?.location, "Kerala");
  assert.equal(extractIndianLocationFromText("Suggest dinner in Atlantis."), null);

  // Save regular personal preferences (must never expire)
  await store.updatePreferences("p1", {
    favouriteClothingColours: ["Navy", "Black"],
    skinType: "oily",
    allergies: ["peanut"],
    productBudget: "under ₹500"
  });

  // Save food location -> expires at savedAtMs + 28 days
  const saved = await store.setFoodLocation("p1", "Tamil Nadu");
  assert.equal(saved.location, "Tamil Nadu");
  assert.equal(saved.expiresAtMs - saved.savedAtMs, FOOD_LOCATION_TTL_MS);

  // Day 15: read must NOT extend expiresAt
  nowMs += 15 * 24 * 60 * 60 * 1000;
  const day15 = await store.getFoodLocation("p1");
  assert.equal(day15.valid, true);
  assert.equal(day15.record.expiresAtMs, saved.expiresAtMs);

  // Replace location with Kerala -> restarts 28-day period
  const replaced = await store.setFoodLocation("p1", "Kerala");
  assert.equal(replaced.location, "Kerala");
  assert.equal(replaced.expiresAtMs, nowMs + FOOD_LOCATION_TTL_MS);

  // Advance exactly 28 days from Kerala save -> expired and deleted, while regular prefs survive
  nowMs += FOOD_LOCATION_TTL_MS;
  const expiredCheck = await store.getFoodLocation("p1");
  assert.equal(expiredCheck.valid, false);
  assert.equal(expiredCheck.expired, true);
  assert.equal(expiredCheck.expiredLocation, "Kerala");

  const survivingPrefs = await store.getPreferences("p1");
  assert.deepEqual(survivingPrefs.favouriteClothingColours, ["Navy", "Black"]);
  assert.equal(survivingPrefs.skinType, "oily");
  assert.deepEqual(survivingPrefs.allergies, ["peanut"]);
});

test("webSearch prioritizes Cloudflare Web Search API when available and falls back cleanly on failure", async () => {
  let cfCalled = false;
  const envWithCfSearch = {
    AI: {
      websearch: async ({ query, provider, limit }) => {
        cfCalled = true;
        assert.equal(query, "face wash under 300");
        assert.equal(provider, "ceramic");
        assert.equal(limit, 4);
        return Response.json({
          results: [
            {
              title: "Simple Refreshing Facial Wash 150ml",
              url: "https://example.com/simple-face-wash",
              description: "Soap-free gel cleanser priced around ₹279."
            }
          ]
        });
      }
    }
  };

  const cfTools = createAdvancedTools({ env: envWithCfSearch, fetchImpl: async () => new Response("", { status: 500 }) });
  const cfRes = await findTool(cfTools, "webSearch").function({ query: "face wash under 300", maxResults: 4 });
  assert.equal(cfCalled, true);
  assert.equal(cfRes.ok, true);
  assert.match(cfRes.source, /Cloudflare Web Search/);
  assert.equal(cfRes.results[0].url, "https://example.com/simple-face-wash");

  // Unavailable / failed search reports error honestly without fabricating links
  const failingEnv = {
    AI: {
      websearch: async () => {
        throw new Error("Gateway unavailable");
      }
    }
  };
  const failTools = createAdvancedTools({
    env: failingEnv,
    fetchImpl: async () => new Response("unavailable", { status: 503 })
  });
  const failRes = await findTool(failTools, "webSearch").function({ query: "unknown cosmetic xyz" });
  assert.equal(failRes.ok, false);
  assert.equal(failRes.results, undefined);
});

test("lifestyle tools handle fashion, mandatory food location + allergens, cosmetics, product comparison, and preference permission checks", async () => {
  const nowMs = Date.parse("2026-12-01T10:00:00.000Z");
  const prefStore = createPreferenceStore({ nowProvider: () => new Date(nowMs) });
  await prefStore.updatePreferences("user1", {
    dietaryType: "vegetarian",
    allergies: ["peanut", "dairy"],
    favouriteClothingColours: ["Olive"],
    skinType: "dry"
  });

  const mockFetch = async (url) => {
    const u = String(url);
    if (u.includes("html.duckduckgo.com")) {
      return new Response(
        '<div class="result results_links"><a class="result__a" href="https://example.com/moisturizer">Cetaphil Moisturising Cream 80g</a><a class="result__snippet">Fragrance-free barrier cream with glycerin and niacinamide, ₹499.</a></div>'
      );
    }
    return new Response("");
  };

  const tools = createAdvancedTools({
    fetchImpl: mockFetch,
    preferenceStore: prefStore,
    profileId: "user1",
    nowProvider: () => new Date(nowMs)
  });

  // 1. Dress colours & outfit never assume gender and ask missing details
  const colors = await findTool(tools, "suggestDressColors").function({ weather: "33C sunny" });
  assert.equal(colors.ok, true);
  assert.ok(colors.colourCombinations.some((c) => /Olive/i.test(c.top)));
  assert.match(colors.weatherAdvice, /light tones/i);

  const outfit = await findTool(tools, "recommendOutfit").function({ occasion: "college" });
  assert.equal(outfit.ok, true);
  assert.ok(outfit.recommendations.men.length > 0);
  assert.ok(outfit.recommendations.women.length > 0);

  // 2. Meals block without location, then save location + enforce vegetarian + strict allergen exclusion
  const blockedMeal = await findTool(tools, "recommendMeals").function({ mealType: "breakfast" });
  assert.equal(blockedMeal.ok, false);
  assert.equal(blockedMeal.error, "FOOD_LOCATION_REQUIRED");

  const tnBreakfast = await findTool(tools, "recommendMeals").function({
    mealType: "breakfast",
    location: "Tamil Nadu"
  });
  assert.equal(tnBreakfast.ok, true);
  assert.equal(tnBreakfast.activeFoodLocation, "Tamil Nadu");
  assert.ok(tnBreakfast.suggestions.length > 0);
  for (const dish of tnBreakfast.suggestions) {
    assert.ok(["vegetarian", "vegan"].includes(dish.diet));
    const joined = `${dish.name} ${dish.ingredients.join(" ")}`.toLowerCase();
    assert.equal(/\b(?:peanut|groundnut|ghee|milk|paneer|curd|yogurt)\b/i.test(joined), false);
  }

  // Placeholder location values like "unknown" or "not specified" must reuse saved location
  const reusedLunch = await findTool(tools, "recommendMeals").function({
    mealType: "lunch",
    location: "not specified"
  });
  assert.equal(reusedLunch.ok, true);
  assert.equal(reusedLunch.activeFoodLocation, "Tamil Nadu");

  // 3. Cosmetics and compareProducts include search findings & safety disclaimers
  const cosmetics = await findTool(tools, "recommendCosmetics").function({
    category: "face_wash",
    budget: "under ₹300"
  });
  assert.equal(cosmetics.ok, true);
  assert.match(cosmetics.safetyDisclaimer, /Do not make medical claims/i);

  const comparison = await findTool(tools, "compareProducts").function({
    products: ["Minimalist Marula Oil Moisturizer", "Cetaphil Moisturising Cream"],
    category: "moisturizer"
  });
  assert.equal(comparison.ok, true);
  assert.equal(comparison.findings.length, 2);

  // 4. managePreferences enforces permission before saving and supports view/update/delete
  const prefsTool = findTool(tools, "managePreferences");
  const unconfirmedSave = await prefsTool.function({ action: "save", hairType: "curly" });
  assert.equal(unconfirmedSave.ok, false);
  assert.equal(unconfirmedSave.error, "PERMISSION_REQUIRED");

  const confirmedSave = await prefsTool.function({
    action: "update",
    confirmed: true,
    hairType: "curly",
    productBudget: "under ₹500"
  });
  assert.equal(confirmedSave.ok, true);
  assert.equal(confirmedSave.preferences.hairType, "curly");
  assert.equal(confirmedSave.preferences.productBudget, "under ₹500");

  const deleted = await prefsTool.function({ action: "delete", deleteFields: ["hairType"] });
  assert.equal(deleted.ok, true);
  assert.equal(deleted.preferences.hairType, "");
});
