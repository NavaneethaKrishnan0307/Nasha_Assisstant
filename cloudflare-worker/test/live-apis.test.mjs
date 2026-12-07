import test from "node:test";
import assert from "node:assert/strict";
import { createAdvancedTools } from "../src/tools/advancedTools.js";
import { createBasicTools } from "../src/tools/basicTools.js";

const basicTools = createBasicTools();
const advancedTools = createAdvancedTools();

const getTool = (tools, name) => tools.find((t) => t.name === name);

test("LIVE: getWeather resolves Chennai and rejects invalid city", async () => {
  const weather = getTool(basicTools, "getWeather");

  const chennai = await weather.function({ city: "Chennai", day: "tomorrow" });
  assert.equal(chennai.ok, true);
  assert.equal(chennai.location.name, "Chennai");
  assert.equal(typeof chennai.current.temperatureC, "number");
  assert.equal(typeof chennai.current.humidityPercent, "number");
  assert.equal(typeof chennai.current.windSpeedKmh, "number");
  assert.equal(typeof chennai.tomorrow.rainProbabilityPercent, "number");

  const invalid = await weather.function({ city: "XyzNotARealCity98765" });
  assert.equal(invalid.ok, false);
  assert.equal(invalid.error, "CITY_NOT_FOUND");
});

test("LIVE: getGoldPrice fetches real spot gold rate in INR", async () => {
  const gold = getTool(basicTools, "getGoldPrice");
  const res = await gold.function({ currency: "INR" });
  assert.equal(res.ok, true);
  assert.equal(res.currency, "INR");
  assert.ok(res.pricePerGram24K > 1000);
  assert.ok(res.pricePerGram22K > 1000);
});

test("LIVE: getCurrentDateTime returns real date and time for Asia/Kolkata", async () => {
  const dt = getTool(basicTools, "getCurrentDateTime");
  const res = await dt.function({ timezone: "Asia/Kolkata" });
  assert.equal(res.ok, true);
  assert.equal(res.timezone, "Asia/Kolkata");
  assert.ok(res.date.length > 5);
  assert.ok(res.time12h.length > 3);
});

test("LIVE: getWikiSummary returns live Wikipedia summary", async () => {
  const wiki = getTool(advancedTools, "getWikiSummary");
  const res = await wiki.function({ topic: "Artificial intelligence" });
  assert.equal(res.ok, true);
  assert.match(res.summary, /intelligence/i);
});

test("LIVE: getWordDefinition returns live definition for ephemeral", async () => {
  const dict = getTool(advancedTools, "getWordDefinition");
  const res = await dict.function({ word: "ephemeral" });
  assert.equal(res.ok, true);
  assert.equal(res.word, "ephemeral");
  assert.ok(res.meanings.length > 0);
});

test("LIVE: getPublicHolidays returns live upcoming holiday for India and US", async () => {
  const holidays = getTool(advancedTools, "getPublicHolidays");

  const india = await holidays.function({ country: "India" });
  assert.equal(india.ok, true);
  assert.equal(india.countryCode, "IN");
  assert.ok(india.nextHoliday?.name);
  assert.ok(india.nextHoliday?.date);

  const us = await holidays.function({ country: "US" });
  assert.equal(us.ok, true);
  assert.equal(us.countryCode, "US");
  assert.ok(us.nextHoliday?.name);
});

test("LIVE: convertCurrency converts USD to INR with live FX rate", async () => {
  const fx = getTool(advancedTools, "convertCurrency");
  const res = await fx.function({ amount: 10, from: "USD", to: "INR" });
  assert.equal(res.ok, true);
  assert.ok(res.convertedAmount > 500);
});

test("LIVE: webSearch returns live results", async () => {
  const search = getTool(advancedTools, "webSearch");
  const res = await search.function({ query: "ISRO India" });
  assert.equal(res.ok, true);
  assert.ok(res.results.length > 0);
});

test("LIVE: getStockQuote and analyzeStock fetch live HDFC Silver ETF (with STT typo) and AAPL", async () => {
  const quote = getTool(basicTools, "getStockQuote");
  const analyze = getTool(advancedTools, "analyzeStock");

  const etf = await quote.function({ query: "hddfc silver etf" });
  assert.equal(etf.ok, true);
  assert.equal(etf.symbol, "HDFCSILVER.NS");
  assert.equal(etf.currency, "INR");
  assert.equal(typeof etf.currentPrice, "number");
  assert.equal(typeof etf.fiftyTwoWeekHigh, "number");

  const aapl = await analyze.function({ query: "Apple" });
  assert.equal(aapl.ok, true);
  assert.equal(aapl.symbol, "AAPL");
  assert.equal(aapl.currency, "USD");
  assert.equal(typeof aapl.currentPrice, "number");
});
