import test from "node:test";
import assert from "node:assert/strict";
import { createHybridCache } from "../src/cache.js";
import { classifyUnifiedIntent, UNIFIED_INTENTS } from "../src/router.js";
import {
  FOOD_DELIVERY_SUPPORTED_MARKETPLACES,
  getActorSpec,
  getMissingProviderReport,
  inspectActorSchema,
  PRIMARY_EIGHT_ACTORS,
  validateActorInput
} from "../src/services/apifyActorRegistry.js";
import { createApifyClient } from "../src/services/apifyClient.js";
import { openSelectedBus } from "../src/services/busService.js";
import {
  comparePrices,
  computeNormalizedUnitPrice
} from "../src/services/comparisonService.js";
import { createEightActorsService } from "../src/services/eightActorsService.js";
import { searchQuickCommerce } from "../src/services/quickCommerceService.js";
import {
  formatBusComparisonMarkdown,
  formatCinemaComparisonMarkdown,
  formatNewsListMarkdown,
  formatPlacesListMarkdown,
  formatProductComparisonMarkdown,
  formatYouTubeListMarkdown
} from "../src/services/responseFormatter.js";
import {
  normalizeGoogleNewsItems,
  normalizeGooglePlacesItems,
  PRICE_TYPES
} from "../src/services/resultNormalizer.js";
import {
  ALL_STORAGE_AREAS,
  createSearchStorageStore,
  STORAGE_AREAS
} from "../src/services/searchStorageStore.js";
import { DATA_VERIFICATION_STATUS } from "../src/services/verification.js";
import { createWorkerHandler } from "../src/worker.js";

function createFakeKv() {
  const map = new Map();
  return {
    async get(key, opts = {}) {
      const val = map.get(key);
      if (val === undefined) return null;
      if (opts?.type === "json") return JSON.parse(val);
      return val;
    },
    async put(key, val) {
      map.set(key, String(val));
    },
    async delete(key) {
      map.delete(key);
    },
    _map: map
  };
}

test("PRIMARY_EIGHT_ACTORS preserves exact 8 Actor IDs and safe cost-controlled defaults", () => {
  const exactIds = Object.values(PRIMARY_EIGHT_ACTORS).map((a) => a.actorId);
  assert.deepEqual(exactIds, [
    "compass/crawler-google-places",
    "scrape.badger/google-news-scraper",
    "junglee/free-amazon-product-scraper",
    "e-commerce/food-delivery-scraper",
    "apify/google-search-scraper",
    "streamers/youtube-scraper",
    "apify/gemini-search-scraper",
    "hyperbach/ai-search-answers"
  ]);

  const placesInput = PRIMARY_EIGHT_ACTORS.GOOGLE_PLACES.buildInput({
    query: "restaurants",
    location: "Tambaram, Chennai"
  });
  assert.equal(placesInput.scrapeContacts, false);
  assert.equal(placesInput.maxReviews, 0);
  assert.equal(placesInput.includeWebResults, false);

  const googleSearchInput = PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH.buildInput({
    query: "Southern Railway timetable"
  });
  assert.equal(typeof googleSearchInput.queries, "string");
  assert.equal(googleSearchInput.websiteContentScraper.enable, false);
  assert.equal(googleSearchInput.aiOverview.scrapeFullAiOverview, false);

  const ytInput = PRIMARY_EIGHT_ACTORS.YOUTUBE.buildInput({ query: "Pixel 9 review" });
  assert.equal(ytInput.transcriptionAndSubtitle, "NONE");

  const foodInput = PRIMARY_EIGHT_ACTORS.FOOD_DELIVERY.buildInput({
    query: "biryani",
    location: "Adyar, Chennai",
    marketplacesDelivery: ["www.swiggy.com", "blinkit.com"]
  });
  assert.deepEqual(foodInput.marketplacesDelivery, ["www.swiggy.com"]);
  assert.equal(validateActorInput(PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH, { queries: "" }).ok, false);
  assert.equal(
    validateActorInput(PRIMARY_EIGHT_ACTORS.FOOD_DELIVERY, {
      marketplacesDelivery: ["blinkit.com"]
    }).error,
    "UNSUPPORTED_FOOD_DELIVERY_MARKETPLACE"
  );
  assert.equal(inspectActorSchema("compass/crawler-google-places").ok, true);
  assert.equal(getActorSpec("unknown/actor"), null);
  assert.equal(FOOD_DELIVERY_SUPPORTED_MARKETPLACES.includes("www.swiggy.com"), true);
});

test("apifyClient handles async run polling, pagination, retries, budget ceiling, and secret redaction", async () => {
  const secretToken = "apify_api_SECRET_TOKEN_SHOULD_NOT_LEAK";
  const kv = createFakeKv();
  const storageStore = createSearchStorageStore({
    kv,
    env: { APIFY_API_TOKEN: secretToken, APIFY_MAX_BUDGET_USD: "0.5" }
  });

  let statusPollCount = 0;
  let datasetOffsets = [];
  let retryAttempt = 0;

  const mockFetch = async (url) => {
    const u = String(url);
    if (u.includes("/runs?")) {
      return new Response(JSON.stringify({ data: { id: "run_async_1", status: "RUNNING" } }), {
        status: 201,
        headers: { "Content-Type": "application/json" }
      });
    }
    if (u.includes("/actor-runs/run_async_1")) {
      statusPollCount += 1;
      const status = statusPollCount >= 2 ? "SUCCEEDED" : "RUNNING";
      return new Response(
        JSON.stringify({ data: { id: "run_async_1", status, defaultDatasetId: "ds_123" } }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if (u.includes("/datasets/ds_123/items")) {
      const parsed = new URL(u);
      const offset = Number(parsed.searchParams.get("offset") || 0);
      datasetOffsets.push(offset);
      const items =
        offset === 0
          ? [{ title: "News 1", link: "https://thehindu.com/1", source: "The Hindu" }]
          : [];
      return new Response(JSON.stringify(items), {
        status: 200,
        headers: { "Content-Type": "application/json" }
      });
    }
    if (u.includes("/run-sync-get-dataset-items")) {
      retryAttempt += 1;
      if (retryAttempt === 1) {
        return new Response(`Upstream busy with token ${secretToken}`, { status: 503 });
      }
      return new Response(
        JSON.stringify([
          {
            searchQuery: { term: "test" },
            organicResults: [{ title: "Official Page", url: "https://example.com", description: "Desc" }]
          }
        ]),
        {
          status: 200,
          headers: {
            "Content-Type": "application/json",
            "x-apify-run-id": "run_sync_2",
            "x-apify-dataset-id": "ds_sync_2"
          }
        }
      );
    }
    return new Response("Not Found", { status: 404 });
  };

  const client = createApifyClient({
    env: { APIFY_API_TOKEN: secretToken, APIFY_MAX_BUDGET_USD: "0.5" },
    fetchImpl: mockFetch,
    cache: createHybridCache(),
    sleepFn: async () => {},
    storageStore
  });

  // Async run + polling + dataset fetch
  const asyncRes = await client.runActorAndGetDataset({
    platformKey: "google_news",
    actorSpec: PRIMARY_EIGHT_ACTORS.GOOGLE_NEWS,
    input: PRIMARY_EIGHT_ACTORS.GOOGLE_NEWS.buildInput({ query: "Chennai metro" }),
    asyncPoll: true
  });
  assert.equal(asyncRes.ok, true);
  assert.equal(statusPollCount, 2);
  assert.equal(datasetOffsets[0], 0);
  assert.equal(asyncRes.items.length, 1);

  // Sync run with 503 retry
  const syncRes = await client.runActorAndGetDataset({
    platformKey: "google_search",
    actorSpec: PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH,
    input: PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH.buildInput({ query: "Chennai metro official" })
  });
  assert.equal(syncRes.ok, true);
  assert.equal(retryAttempt, 2);
  assert.equal(syncRes.runId, "run_sync_2");

  // Budget exceeded enforcement
  await storageStore.logActorRun({
    actorId: "apify/gemini-search-scraper",
    status: "SUCCEEDED",
    itemCount: 3,
    estimatedCostUsd: 0.6
  });
  const blockedRes = await client.runActorAndGetDataset({
    platformKey: "gemini_search",
    actorSpec: PRIMARY_EIGHT_ACTORS.GEMINI_SEARCH,
    input: PRIMARY_EIGHT_ACTORS.GEMINI_SEARCH.buildInput({ query: "expensive query" })
  });
  assert.equal(blockedRes.ok, false);
  assert.equal(blockedRes.error, "APIFY_BUDGET_EXCEEDED");

  // Secret redaction in stored logs
  const logs = await storageStore.listRecords(STORAGE_AREAS.ACTOR_RUN_LOGS);
  assert.equal(logs.ok, true);
  assert.equal(JSON.stringify(logs).includes(secretToken), false);
});

test("comparisonService & responseFormatter handle variant mismatches, unit price, PRICE_TYPES ranking, and Markdown output", () => {
  const unit500ml = computeNormalizedUnitPrice(30, "500 ml", 1);
  const unit1000ml = computeNormalizedUnitPrice(54, "1 L", 1);
  assert.equal(unit500ml.pricePer100Unit, 6);
  assert.equal(unit1000ml.pricePer100Unit, 5.4);

  const comparison = comparePrices(
    [
      {
        platform: "Amazon India",
        productName: "Samsung Galaxy S25 256GB Titanium",
        productPrice: 79999,
        deliveryFee: 0,
        priceType: PRICE_TYPES.VERIFIED_LIVE,
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
        productUrl: "https://www.amazon.in/dp/B0TEST256"
      },
      {
        platform: "Web Snippet",
        productName: "Samsung Galaxy S25 256GB",
        productPrice: 74999,
        deliveryFee: 0,
        priceType: PRICE_TYPES.SEARCH_SNIPPET,
        verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
        productUrl: "https://example.com/s25"
      },
      {
        platform: "Amazon India",
        productName: "Samsung Galaxy S25 128GB",
        productPrice: 69999,
        deliveryFee: 0,
        priceType: PRICE_TYPES.VERIFIED_LIVE,
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
        productUrl: "https://www.amazon.in/dp/B0TEST128"
      }
    ],
    { query: "Samsung Galaxy S25 256GB" }
  );

  // 128GB must be excluded when 256GB is requested
  assert.equal(comparison.excludedMismatches.length, 1);
  // VERIFIED_LIVE must outrank cheaper SEARCH_SNIPPET
  assert.equal(comparison.lowestVerifiedPrice.platform, "Amazon India");
  assert.equal(comparison.lowestVerifiedPrice.productPrice, 79999);

  const prodMd = formatProductComparisonMarkdown(comparison, {
    source: "junglee/free-amazon-product-scraper"
  });
  assert.match(prodMd, /\| Platform \| Product \| Price \| Availability \|/);
  assert.match(prodMd, /_Source: junglee\/free-amazon-product-scraper/);

  const newsMd = formatNewsListMarkdown(
    normalizeGoogleNewsItems([
      {
        title: "RBI announces digital payment update",
        source: "The Hindu",
        published_at: "2026-04-05T10:00:00Z",
        link: "https://www.thehindu.com/business/rbi-update",
        snippet: "Summary text"
      },
      {
        title: "Invalid url article",
        source: "Bad",
        link: "javascript:alert(1)"
      }
    ])
  );
  assert.match(newsMd, /RBI announces digital payment update/);
  assert.equal(newsMd.includes("javascript:alert"), false);

  const placesMd = formatPlacesListMarkdown(
    normalizeGooglePlacesItems([
      {
        title: "A2B Adyar Ananda Bhavan",
        categoryName: "South Indian Restaurant",
        address: "Tambaram West, Chennai",
        totalScore: 4.3,
        reviewsCount: 1850,
        url: "https://maps.google.com/?cid=12345"
      }
    ])
  );
  assert.match(placesMd, /A2B Adyar Ananda Bhavan/);

  const ytMd = formatYouTubeListMarkdown([
    {
      structured_fields: {
        title: "Pixel 9 Full Review",
        channel_name: "TechReviewer",
        duration: "12:34",
        published_at: "2026-03-20",
        video_url: "https://www.youtube.com/watch?v=abc123"
      }
    }
  ]);
  assert.match(ytMd, /Pixel 9 Full Review/);

  const busMd = formatBusComparisonMarkdown({
    fromCity: "Chennai",
    toCity: "Coimbatore",
    buses: [{ operator: "KPN Travels", departureTime: "22:00", arrivalTime: "06:00", finalPayableFare: 890 }]
  });
  assert.match(busMd, /KPN Travels/);

  const cinemaMd = formatCinemaComparisonMarkdown({ city: "Chennai", showtimes: [] });
  assert.match(cinemaMd, /unavailable/i);
});

test("eightActorsService runs multi-actor review, news verification, and graceful Gemini -> Google Search degradation", async () => {
  const kv = createFakeKv();
  const storageStore = createSearchStorageStore({ kv });

  const mockFetch = async (url) => {
    const u = String(url);
    if (u.includes("h7sDV53CddomktSi5")) {
      return new Response(
        JSON.stringify([
          {
            title: "Google Pixel 9 Honest Review",
            id: "px9rev",
            url: "https://www.youtube.com/watch?v=px9rev",
            channelName: "Dave2D",
            duration: "10:15",
            viewCount: 520000,
            date: "2026-02-10"
          }
        ]),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if (u.includes("UHdeBVIYHvgkJaall")) {
      return new Response(
        JSON.stringify([
          {
            title: "Google Gemini 2.5 launch",
            source: "Reuters",
            published_at: "2026-04-01T08:00:00Z",
            link: "https://www.reuters.com/tech/gemini",
            snippet: "Details"
          }
        ]),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if (u.includes("lDSPLbCvtMwFPuHDk")) {
      // Simulate Gemini Search failure -> should gracefully degrade to Google Search
      return new Response("Gemini rate limit", { status: 429 });
    }
    if (u.includes("nFJndFXA5zjCTuudP")) {
      return new Response(
        JSON.stringify([
          {
            searchQuery: { term: "query" },
            organicResults: [
              {
                title: "Primary Official Source",
                url: "https://blog.google/technology/ai/",
                description: "Official announcement"
              }
            ]
          }
        ]),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    return new Response("[]", { status: 200 });
  };

  const service = createEightActorsService({
    env: { APIFY_API_TOKEN: "test-apify-token" },
    fetchImpl: mockFetch,
    storageStore,
    apifyClient: createApifyClient({
      env: { APIFY_API_TOKEN: "test-apify-token" },
      fetchImpl: mockFetch,
      sleepFn: async () => {},
      storageStore
    })
  });

  const reviewsRes = await service.searchProductReviews({ query: "Pixel 9" });
  assert.equal(reviewsRes.ok, true);
  assert.equal(reviewsRes.videos.length, 1);
  assert.equal(reviewsRes.webReviews.length, 1);

  const verifyRes = await service.verifyClaimOrNews({ query: "Google Gemini launch" });
  assert.equal(verifyRes.ok, true);
  assert.equal(verifyRes.newsCount, 1);
  assert.equal(verifyRes.webCount, 1);

  const geminiDegraded = await service.researchWithGemini({ query: "best flagship phones under 70000" });
  assert.equal(geminiDegraded.ok, true);
  assert.equal(geminiDegraded.degradedFrom, "apify/gemini-search-scraper");
  assert.equal(geminiDegraded.source, "apify/google-search-scraper");
  assert.equal(geminiDegraded.verificationResults.length, 1);

  const qcBlocked = await service.searchFoodDelivery({
    query: "milk on Blinkit",
    location: "Adyar, Chennai"
  });
  assert.equal(qcBlocked.ok, false);
  assert.equal(qcBlocked.error, "UNSUPPORTED_QUICK_COMMERCE_PLATFORM");
});

test("quickCommerceService & openSelectedBus enforce modular missing-provider honesty and all Section 10 handoff rules", async () => {
  const missingQc = await searchQuickCommerce("blinkit", "Amul Taaza 500 ml", "Adyar, Chennai", {
    env: {}
  });
  assert.equal(missingQc.missingProvider, true);
  assert.equal(missingQc.selling_price, null);
  assert.equal(missingQc.richPayload.priceComparison.lowestVerifiedPrice, null);

  const partnerQc = await searchQuickCommerce("zepto", "Amul Taaza 500 ml", "Adyar, Chennai", {
    env: { ZEPTO_API_URL: "https://partner.zepto.example/search", ZEPTO_API_KEY: "zk_123" },
    fetchImpl: async () =>
      new Response(
        JSON.stringify({
          items: [
            {
              name: "Amul Taaza Toned Milk 500 ml",
              brand: "Amul",
              quantity: "500 ml",
              price: 27,
              mrp: 29,
              deliveryFee: 0,
              inStock: true,
              url: "https://www.zeptonow.com/pn/amul-taaza-500ml"
            }
          ]
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      )
  });
  assert.equal(partnerQc.missingProvider, false);
  assert.equal(partnerQc.selling_price, 27);

  // Bus Section 10: missing tripId rejected
  const missingTrip = await openSelectedBus("redBus", "", {});
  assert.equal(missingTrip.ok, false);
  assert.equal(missingTrip.error, "MISSING_TRIP_ID");
  assert.equal(missingTrip.bookingConfirmed, false);

  // Bus Section 10: without partner tripBookingUrl, NEVER fabricates `?tripId=...`
  const noDeepLink = await openSelectedBus(
    "redBus",
    "TRIP_991",
    {
      fromCity: "Chennai",
      toCity: "Coimbatore",
      date: "2026-12-20",
      operator: "KPN Travels",
      confirmed: false
    },
    { nowProvider: () => new Date("2026-12-08T10:00:00.000Z") }
  );
  assert.equal(noDeepLink.ok, true);
  assert.equal(noDeepLink.hasTripSpecificDeepLink, false);
  assert.equal(noDeepLink.tripBookingUrl, null);
  assert.equal(noDeepLink.bookingUrl.includes("tripId="), false);
  assert.match(noDeepLink.deepLinkLimitation, /does not expose a direct pre-selected trip deep link/i);
  assert.equal(noDeepLink.bookingConfirmed, false);
  assert.equal(noDeepLink.bookingState, "AWAITING_USER_CONFIRMATION");

  // Bus Section 10: SeatSeller /tripdetails recheck + confirmed=true handoff
  const recheckedBus = await openSelectedBus(
    "redBus",
    "TRIP_992",
    {
      fromCity: "Chennai",
      toCity: "Coimbatore",
      date: "2026-12-20",
      confirmed: true
    },
    {
      nowProvider: () => new Date("2026-12-08T10:00:00.000Z"),
      env: { REDBUS_API_URL: "https://seatseller.example", REDBUS_API_KEY: "rb_key" },
      fetchImpl: async (url) => {
        assert.match(String(url), /\/tripdetails\?id=TRIP_992/);
        return new Response(
          JSON.stringify({
            bookingUrl: "https://www.redbus.in/seat-layout/TRIP_992",
            seats: [
              { name: "L1", available: true, fare: 850 },
              { name: "L2", available: false, fare: 850 }
            ]
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
    }
  );
  assert.equal(recheckedBus.ok, true);
  assert.equal(recheckedBus.availabilityRechecked, true);
  assert.equal(recheckedBus.recheckedFare ?? recheckedBus.fare, 850);
  assert.equal(recheckedBus.availableSeats, 1);
  assert.equal(recheckedBus.hasTripSpecificDeepLink, true);
  assert.equal(recheckedBus.bookingUrl, "https://www.redbus.in/seat-layout/TRIP_992");
  assert.equal(recheckedBus.bookingConfirmed, false);
  assert.equal(recheckedBus.richPayload.providerAction.autoOpen, true);
});

test("classifyUnifiedIntent accurately routes all 13 required prompt categories", () => {
  const cases = [
    ["Find restaurants near Tambaram", UNIFIED_INTENTS.LOCAL_BUSINESS_SEARCH, ["compass/crawler-google-places"]],
    ["Find cinemas near Tambaram", UNIFIED_INTENTS.CINEMA_SEARCH, ["compass/crawler-google-places", "apify/google-search-scraper"]],
    ["Latest AI news today", UNIFIED_INTENTS.NEWS_SEARCH, ["scrape.badger/google-news-scraper"]],
    ["Verify news about Google Gemini launch", UNIFIED_INTENTS.SOURCE_VERIFICATION, ["scrape.badger/google-news-scraper", "apify/google-search-scraper"]],
    ["Search Samsung Galaxy S25 256GB on Amazon India", UNIFIED_INTENTS.AMAZON_PRODUCT_SEARCH, ["junglee/free-amazon-product-scraper"]],
    ["Compare Sony WH-1000XM5 price on Amazon vs Flipkart", UNIFIED_INTENTS.PRODUCT_PRICE_COMPARISON, ["junglee/free-amazon-product-scraper", "apify/google-search-scraper"]],
    ["Find biryani restaurants in Adyar on Swiggy", UNIFIED_INTENTS.FOOD_DELIVERY_SEARCH, ["e-commerce/food-delivery-scraper"]],
    ["Check Amul Taaza 500ml on Blinkit and Zepto in Adyar", UNIFIED_INTENTS.QUICK_COMMERCE_SEARCH, []],
    ["Search YouTube reviews for Pixel 9", UNIFIED_INTENTS.PRODUCT_REVIEWS, ["streamers/youtube-scraper", "apify/google-search-scraper"]],
    ["Deep research on best flagship phones under 70000", UNIFIED_INTENTS.AI_RESEARCH, ["apify/gemini-search-scraper", "apify/google-search-scraper"]],
    ["Ask Perplexity about UPI international support", UNIFIED_INTENTS.AI_SEARCH_ANSWERS, ["hyperbach/ai-search-answers"]],
    ["Find Tambaram to Chengalpattu local trains tomorrow", UNIFIED_INTENTS.CHENNAI_SUBURBAN_TRAIN_SEARCH, []],
    ["Find buses from Chennai to Coimbatore tomorrow", UNIFIED_INTENTS.BUS_TICKET_SEARCH, ["compass/crawler-google-places", "apify/google-search-scraper"]],
    ["Open selected bus trip from redBus tripId 12345", UNIFIED_INTENTS.EXACT_BOOKING_LINK, []]
  ];

  for (const [prompt, expectedIntent, expectedActors] of cases) {
    const res = classifyUnifiedIntent(prompt);
    assert.equal(res.intent, expectedIntent, `Intent mismatch for: ${prompt}`);
    assert.deepEqual(res.actorsPlanned, expectedActors, `Actors mismatch for: ${prompt}`);
  }
});

test("worker exposes /api/actors, /api/usage, /api/storage/:area, /api/bus/open, and /api/search with secret redaction", async () => {
  const kv = createFakeKv();
  const secretToken = "apify_api_TOP_SECRET_12345";

  const mockFetch = async (url) => {
    const u = String(url);
    if (u.includes("nwua9Gu5YrADL7ZDj")) {
      return new Response(
        JSON.stringify([
          {
            title: "PVR Grand Galada Pallavaram",
            categoryName: "Movie theater",
            address: "Pallavaram, Chennai",
            totalScore: 4.4,
            reviewsCount: 9200,
            url: "https://maps.google.com/?cid=999"
          }
        ]),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if (u.includes("nFJndFXA5zjCTuudP")) {
      return new Response(
        JSON.stringify([
          {
            searchQuery: { term: "cinemas" },
            organicResults: [
              { title: "BookMyShow Chennai", url: "https://in.bookmyshow.com/explore/movies-chennai" }
            ]
          }
        ]),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if (u.includes("XVDTQc4a7MDTqSTMJ")) {
      return new Response(
        JSON.stringify([
          {
            title: "Samsung Galaxy S25 256GB",
            asin: "B0S25TEST",
            price: { value: 79999, currency: "₹" },
            url: "https://www.amazon.in/dp/B0S25TEST",
            inStock: true
          }
        ]),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    return new Response("[]", { status: 200, headers: { "Content-Type": "application/json" } });
  };

  const worker = createWorkerHandler({
    fetchImpl: mockFetch,
    nowProvider: () => new Date("2026-12-08T10:00:00.000Z")
  });
  const env = {
    USER_PREFERENCES_KV: kv,
    APIFY_API_TOKEN: secretToken
  };

  // 1. GET /api/actors
  const actorsRes = await worker.fetch(new Request("https://worker.local/api/actors"), env);
  assert.equal(actorsRes.status, 200);
  const actorsJson = await actorsRes.json();
  assert.equal(actorsJson.count, 8);
  assert.equal(actorsJson.apifyConfigured, true);
  assert.equal(Array.isArray(actorsJson.missingProviders.providers), true);

  // 2. POST /api/search -> Cinema discovery (Google Places + Google Search, no fake showtimes)
  const cinemaRes = await worker.fetch(
    new Request("https://worker.local/api/search", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ query: "Find cinemas near Chennai" })
    }),
    env
  );
  assert.equal(cinemaRes.status, 200);
  const cinemaJson = await cinemaRes.json();
  assert.equal(cinemaJson.intent, UNIFIED_INTENTS.CINEMA_SEARCH);
  assert.equal(cinemaJson.liveShowtimesSupported, false);
  assert.equal(JSON.stringify(cinemaJson).includes(secretToken), false);

  // 3. POST /api/search -> Amazon product search
  const amazonRes = await worker.fetch(
    new Request("https://worker.local/api/search", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ query: "Search Samsung Galaxy S25 256GB on Amazon India" })
    }),
    env
  );
  assert.equal(amazonRes.status, 200);
  const amazonJson = await amazonRes.json();
  assert.equal(amazonJson.intent, UNIFIED_INTENTS.AMAZON_PRODUCT_SEARCH);
  assert.equal(amazonJson.items[0].asin, "B0S25TEST");

  // 4. POST /api/search -> Chennai Suburban local trains
  const trainRes = await worker.fetch(
    new Request("https://worker.local/api/search", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ query: "Tambaram to Chengalpattu local trains tomorrow" })
    }),
    env
  );
  assert.equal(trainRes.status, 200);
  const trainJson = await trainRes.json();
  assert.equal(trainJson.intent, UNIFIED_INTENTS.CHENNAI_SUBURBAN_TRAIN_SEARCH);
  assert.equal(trainJson.success, true);

  // 5. POST /api/bus/open
  const busOpenRes = await worker.fetch(
    new Request("https://worker.local/api/bus/open", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        provider: "redBus",
        tripId: "BUS_555",
        fromCity: "Chennai",
        toCity: "Coimbatore",
        date: "2026-12-20"
      })
    }),
    env
  );
  assert.equal(busOpenRes.status, 200);
  const busOpenJson = await busOpenRes.json();
  assert.equal(busOpenJson.hasTripSpecificDeepLink, false);
  assert.equal(busOpenJson.bookingConfirmed, false);

  // 6. GET /api/usage
  const usageRes = await worker.fetch(new Request("https://worker.local/api/usage"), env);
  assert.equal(usageRes.status, 200);
  const usageJson = await usageRes.json();
  assert.equal(usageJson.ok, true);
  assert.ok(usageJson.summary.totalRuns >= 1);
  assert.equal(JSON.stringify(usageJson).includes(secretToken), false);

  // 7. GET /api/storage/:area across all 14 areas + invalid area 400
  assert.equal(ALL_STORAGE_AREAS.length, 14);
  for (const area of ALL_STORAGE_AREAS) {
    const stRes = await worker.fetch(new Request(`https://worker.local/api/storage/${area}`), env);
    assert.equal(stRes.status, 200, `Storage area ${area} failed`);
    const stJson = await stRes.json();
    assert.equal(stJson.ok, true);
    assert.equal(stJson.area, area);
    assert.equal(Array.isArray(stJson.records), true);
    assert.equal(JSON.stringify(stJson).includes(secretToken), false);
  }

  const invalidStRes = await worker.fetch(
    new Request("https://worker.local/api/storage/not_a_real_area"),
    env
  );
  assert.equal(invalidStRes.status, 400);

  // 8. Missing providers audit helper
  const missingReport = getMissingProviderReport({});
  assert.equal(missingReport.providers.length, 7);
});
