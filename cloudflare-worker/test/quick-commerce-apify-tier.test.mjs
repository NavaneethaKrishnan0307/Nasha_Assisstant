import test from "node:test";
import assert from "node:assert/strict";
import { createQuickCommerceService } from "../src/services/quickCommerceService.js";
import { detectClearTier2ToolNames, VOICE_SYSTEM_PROMPT } from "../src/router.js";

const nowProvider = () => new Date("2026-12-11T10:00:00.000Z");

function mockApifyClient(itemsOrFn) {
  const calls = [];
  return {
    calls,
    isConfigured: () => true,
    async runActorAndGetDataset(args) {
      calls.push(args);
      const items = typeof itemsOrFn === "function" ? itemsOrFn(calls.length, args) : itemsOrFn;
      return { ok: true, items };
    }
  };
}

test("Apify tier-2 returns live Zepto price when no partner feed is configured (tolerant field mapping)", async () => {
  const apifyClient = mockApifyClient([
    {
      name: "Amul Taaza Milk",
      currentPrice: 27,
      originalPrice: 28,
      packSize: "500 ml",
      link: "https://www.zeptonow.com/product/amul-taaza",
      inStock: true
    }
  ]);
  const svc = createQuickCommerceService({
    env: { ZEPTO_APIFY_ACTOR_ID: "zepto-actor" },
    apifyClient,
    nowProvider
  });

  const res = await svc.searchZeptoProducts({
    query: "Amul Taaza milk 500 ml",
    pincode: "600020"
  });

  assert.equal(res.ok, true);
  assert.match(res.source, /Apify/);
  assert.equal(res.selling_price, 27);
  assert.equal(res.mrp, 28);
  assert.equal(res.items[0].verificationStatus, "PROVIDER_REPORTED");
  assert.equal(apifyClient.calls.length, 1);
  // Freshness contract: actor dataset cache disabled, bounded result count.
  assert.equal(apifyClient.calls[0].cacheTtlMs, 0);
  assert.ok(apifyClient.calls[0].maxItems <= 100);
  assert.equal(apifyClient.calls[0].input.pincode, "600020");
});

test("Apify tier never serves stale prices: consecutive queries re-fetch live", async () => {
  const prices = [27, 29];
  const apifyClient = mockApifyClient((callNo) => [
    { title: "Amul Taaza Milk 500 ml", price: prices[callNo - 1], mrp: 30, url: "https://www.zeptonow.com/p" }
  ]);
  const svc = createQuickCommerceService({
    env: { BLINKIT_APIFY_ACTOR_ID: "blinkit-actor" },
    apifyClient,
    nowProvider
  });

  const first = await svc.searchBlinkitProducts({ query: "Amul Taaza milk 500 ml", pincode: "600020" });
  const second = await svc.searchBlinkitProducts({ query: "Amul Taaza milk 500 ml", pincode: "600020" });

  assert.equal(first.selling_price, 27);
  assert.equal(second.selling_price, 29, "second query must fetch live again, not replay the first price");
  assert.equal(apifyClient.calls.length, 2);
});

test("partner feed (Tier 1) takes precedence and Apify is not called", async () => {
  const apifyClient = mockApifyClient([{ name: "Wrong Price Milk", price: 999 }]);
  const svc = createQuickCommerceService({
    env: {
      ZEPTO_API_URL: "https://zepto.partner.test/search",
      ZEPTO_API_KEY: "zepto-test-key",
      ZEPTO_APIFY_ACTOR_ID: "zepto-actor"
    },
    apifyClient,
    nowProvider,
    fetchImpl: async () =>
      new Response(
        JSON.stringify({
          items: [{ name: "Amul Taaza Milk 500 ml", price: 30, mrp: 32, url: "https://www.zeptonow.com/x" }]
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      )
  });

  const res = await svc.searchZeptoProducts({ query: "Amul Taaza milk 500 ml", pincode: "600020" });
  assert.equal(res.ok, true);
  assert.equal(res.selling_price, 30);
  assert.match(res.source, /Partner API/);
  assert.equal(apifyClient.calls.length, 0, "Tier-1 partner result must never also trigger the Apify tier");
});

test("without partner env or actor id, quick-commerce stays honestly unavailable", async () => {
  const apifyClient = mockApifyClient([{ name: "Milk", price: 27 }]);
  const svc = createQuickCommerceService({ env: {}, apifyClient, nowProvider });
  const res = await svc.searchInstamartProducts({ query: "Milk 500 ml", pincode: "600020" });
  assert.equal(res.missingProvider, true);
  assert.equal(res.selling_price, null);
  assert.equal(apifyClient.calls.length, 0, "actor must not run without a configured actor id");
});

test("slow partner/Feed-B fetch is not aborted by the stock short timeout", async () => {
  // Feed-B (headed browser on the home PC) takes ~10-30s. The partner tier
  // must allow that long even when the factory timeout is small.
  const slowFetch = (url, opts = {}) =>
    new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        resolve(
          new Response(
            JSON.stringify({
              items: [{ name: "Amul Taaza Milk 500 ml", price: 30, mrp: 32, url: "https://www.zeptonow.com/x" }]
            }),
            { status: 200, headers: { "Content-Type": "application/json" } }
          )
        );
      }, 1200);
      opts.signal?.addEventListener("abort", () => {
        clearTimeout(timer);
        reject(new Error("aborted"));
      });
    });
  const svc = createQuickCommerceService({
    env: { ZEPTO_API_URL: "https://feed.partner.test/search", ZEPTO_API_KEY: "k" },
    timeoutMs: 50,
    fetchImpl: slowFetch,
    nowProvider
  });
  const res = await svc.searchZeptoProducts({ query: "Amul Taaza milk 500 ml", pincode: "600100" });
  assert.equal(res.ok, true);
  assert.equal(res.selling_price, 30);
});

test("router: route fare query searches trains instead of stalling for a train number (TC-TRN-00)", () => {
  assert.deepEqual(
    detectClearTier2ToolNames("Trains from Chennai to Madurai tomorrow and what is the fare?"),
    ["searchTrains"]
  );
  assert.deepEqual(
    detectClearTier2ToolNames("What is the fare for train 12635 from Chennai Egmore to Madurai in sleeper class?"),
    ["getTrainFare"]
  );
  assert.deepEqual(detectClearTier2ToolNames("Show trains from Chennai to Madurai tomorrow"), ["searchTrains"]);
});

test("system prompt forbids stating prices absent from tool results", () => {
  assert.match(VOICE_SYSTEM_PROMPT, /Never state any price not in tool results/);
  assert.ok(VOICE_SYSTEM_PROMPT.length <= 1650, `prompt too long: ${VOICE_SYSTEM_PROMPT.length}`);
});
