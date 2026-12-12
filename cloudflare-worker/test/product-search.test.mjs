import assert from "node:assert/strict";
import test from "node:test";

import {
  ALL_PRODUCT_PLATFORMS,
  cleanProductQuery,
  createProductSearchService,
  detectNamedProductPlatforms
} from "../src/services/productSearchService.js";

function fakeKv() {
  const store = new Map();
  return {
    store,
    async get(key) {
      return store.has(key) ? store.get(key) : null;
    },
    async put(key, value) {
      store.set(key, value);
    }
  };
}

const ENV = {
  FEED_B_URL: "https://feed.example/search",
  FEED_B_API_KEY: "test-key"
};

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" }
  });
}

const PINTOLA = {
  name: "Pintola High Protein Oats 1 kg",
  price: 449,
  mrp: 599,
  discount: "25% off",
  discountPercent: 25,
  quantity: "1 kg",
  imageUrl: "https://cdn.example/pintola.jpg",
  url: "https://www.zeptonow.com/product/pintola-oats/p1",
  urlConfidence: "product",
  matchConfidence: "exact",
  inStock: true,
  platform: "Zepto",
  platformKey: "zepto"
};

test("cleanProductQuery strips the request scaffolding", () => {
  assert.equal(cleanProductQuery("What is the price of Pintola protein oats?"), "Pintola protein oats");
  assert.equal(cleanProductQuery("how much is Pintola protein oats"), "Pintola protein oats");
  assert.equal(cleanProductQuery("price of Pintola protein oats on Blinkit"), "Pintola protein oats");
  assert.equal(cleanProductQuery("Find the latest price of Samsung Galaxy S25 in India"), "Samsung Galaxy S25");
});

test("detectNamedProductPlatforms identifies the five supported sites", () => {
  assert.deepEqual(detectNamedProductPlatforms("price on blinkit and zepto"), ["blinkit", "zepto"]);
  assert.deepEqual(detectNamedProductPlatforms("Pintola protein oats"), []);
});

test("searchProductPrices fans out to all five platforms and passes images/discounts/links through", async () => {
  const calls = [];
  const fetchImpl = async (url, options) => {
    calls.push({ url: String(url), body: JSON.parse(options.body) });
    return jsonResponse({
      ok: true,
      query: "pintola protein oats",
      collectedAt: "2026-12-12T10:00:00Z",
      source: "Feed-B (live local browser)",
      total: 1,
      hasMore: false,
      items: [PINTOLA],
      platforms: ALL_PRODUCT_PLATFORMS.map((key) => ({
        platformKey: key,
        status: key === "zepto" ? "OK" : "EMPTY",
        itemCount: key === "zepto" ? 1 : 0
      }))
    });
  };

  const service = createProductSearchService({ env: ENV, fetchImpl });
  const result = await service.searchProductPrices({ query: "what is the price of pintola protein oats" });

  assert.equal(calls.length, 1);
  assert.ok(calls[0].url.endsWith("/search-all"));
  assert.deepEqual(calls[0].body.platforms, []);
  assert.equal(result.ok, true);
  assert.equal(result.total, 1);
  const item = result.items[0];
  assert.equal(item.productName, "Pintola High Protein Oats 1 kg");
  assert.equal(item.productPrice, 449);
  assert.equal(item.imageUrl, "https://cdn.example/pintola.jpg");
  assert.equal(item.discountPercent, 25);
  assert.equal(item.productUrl, "https://www.zeptonow.com/product/pintola-oats/p1");
  assert.deepEqual(result.platformKeys, ALL_PRODUCT_PLATFORMS);
});

test("a named platform searches only that platform", async () => {
  const calls = [];
  const fetchImpl = async (url, options) => {
    calls.push(JSON.parse(options.body));
    return jsonResponse({ ok: true, items: [], platforms: [], total: 0, hasMore: false });
  };

  const service = createProductSearchService({ env: ENV, fetchImpl });
  const result = await service.searchProductPrices({ query: "Pintola protein oats", platform: "Blinkit" });

  assert.deepEqual(calls[0].platforms, ["blinkit"]);
  assert.equal(result.ok, true);
  assert.equal(result.items.length, 0);
  assert.equal(result.missingProvider, true);
});

test("prepare -> confirm only yields the official cart URL after explicit confirmation", async () => {
  const kv = fakeKv();
  const calls = [];
  const fetchImpl = async (url, options) => {
    const body = JSON.parse(options.body);
    calls.push({ url: String(url), body });
    if (String(url).endsWith("/cart/add")) {
      return jsonResponse({
        ok: true,
        added: {
          name: "Pintola High Protein Oats 1 kg",
          price: 449,
          imageUrl: "https://cdn.example/pintola.jpg",
          productUrl: "https://www.zeptonow.com/product/pintola-oats/p1"
        },
        items: [
          {
            name: "Pintola High Protein Oats 1 kg",
            price: 449,
            mrp: 599,
            discount: "25% off",
            discountPercent: 25,
            quantity: "1 kg",
            imageUrl: "https://cdn.example/pintola.jpg",
            url: "https://www.zeptonow.com/product/pintola-oats/p1"
          }
        ],
        totalText: "To pay ₹449",
        cartUrl: "https://zepto.com/cart",
        collectedAt: "2026-12-12T10:00:00Z"
      });
    }
    return jsonResponse({ ok: true, items: [], platforms: [] });
  };

  const service = createProductSearchService({
    env: { ...ENV, USER_PREFERENCES_KV: kv },
    fetchImpl,
    profileId: "profile-1"
  });

  const prepared = await service.prepareProductPurchase({
    platform: "zepto",
    url: "https://www.zeptonow.com/product/pintola-oats/p1",
    query: "Pintola protein oats",
    price: 449
  });

  assert.equal(prepared.ok, true);
  assert.equal(calls.at(-1).body.expectPrice, 449);
  assert.equal(prepared.cartSummary.items[0].price, 449);
  assert.equal(prepared.cartSummary.items[0].imageUrl, "https://cdn.example/pintola.jpg");
  assert.equal(prepared.cartSummary.items[0].discountPercent, 25);
  assert.equal(prepared.cartSummary.totalText, "To pay ₹449");
  assert.equal(prepared.stage, "AWAITING_USER_CONFIRMATION");
  assert.equal(prepared.paymentUrl, null);
  const purchaseId = prepared.purchaseConfirmation.purchaseId;
  assert.ok(kv.store.has(`purchase:profile-1:${purchaseId}`));

  const refused = await service.confirmProductPurchase({ purchaseId, confirmed: false });
  assert.equal(refused.ok, false);
  assert.equal(refused.error, "CONFIRMATION_REQUIRED");
  assert.equal(refused.paymentUrl, undefined);

  const confirmed = await service.confirmProductPurchase({ purchaseId, confirmed: true });
  assert.equal(confirmed.ok, true);
  assert.equal(confirmed.paymentUrl, "https://zepto.com/cart");
  assert.equal(confirmed.paymentHandoff.botCompletesPayment, false);
  // Android opens this only after the explicit Yes.
  assert.equal(confirmed.richPayload.providerAction.url, "https://zepto.com/cart");

  // A later bare "yes" (no purchaseId in the message) resolves through the
  // pending pointer instead of failing.
  const resumed = await service.confirmProductPurchase({ confirmed: true });
  assert.equal(resumed.ok, true);
  assert.equal(resumed.platformKey, "zepto");

  // A model-fabricated id (e.g. "ZEPTO_CART_269") must not hide the real
  // pending purchase; the pointer remains authoritative.
  const inventedId = await service.confirmProductPurchase({
    purchaseId: "ZEPTO_CART_269",
    confirmed: true
  });
  assert.equal(inventedId.ok, true);
  assert.equal(inventedId.paymentUrl, "https://zepto.com/cart");
});

test("cart add refusal (price changed) is surfaced and nothing is added", async () => {
  const fetchImpl = async () =>
    jsonResponse({
      ok: false,
      error: "PRICE_CHANGED",
      message: "The live Zepto price is ₹499, not the ₹449 shown earlier.",
      expectedPrice: 449,
      actualPrice: 499
    });

  const service = createProductSearchService({ env: ENV, fetchImpl });
  const result = await service.prepareProductPurchase({
    platform: "zepto",
    url: "https://www.zeptonow.com/product/pintola-oats/p1",
    price: 449
  });

  assert.equal(result.ok, false);
  assert.equal(result.error, "PRICE_CHANGED");
  assert.equal(result.nothingAdded, true);
  assert.equal(result.actualPrice, 499);
});

test("without Feed-B configuration the service never invents data", async () => {
  const service = createProductSearchService({ env: {}, fetchImpl: async () => jsonResponse({}) });
  const result = await service.searchProductPrices({ query: "pintola protein oats" });
  assert.equal(result.ok, false);
  assert.equal(result.error, "LIVE_PRODUCT_SEARCH_UNAVAILABLE");
  assert.ok(Array.isArray(result.officialSearchUrls));
});
