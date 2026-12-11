import test from "node:test";
import assert from "node:assert/strict";
import { createHybridCache } from "../src/cache.js";
import { createPreferenceStore } from "../src/preferenceStore.js";
import {
  detectClearTier2ToolNames,
  isFoodRecommendationRequest,
  matchDirectAdvancedTools,
  runHybridRouter
} from "../src/router.js";
import { createBasicTools } from "../src/tools/basicTools.js";
import {
  computePkceChallengeS256,
  createAccountConnectionStore,
  decryptAccountTokenPayload,
  encryptAccountTokenPayload,
  verifyPkceS256
} from "../src/services/accountConnectionStore.js";
import { normalizeSeatSellerLayout } from "../src/services/busService.js";
import {
  areVariantsCompatible,
  comparePrices,
  parseProductVariantAttributes
} from "../src/services/comparisonService.js";
import { findAdjacentAvailableSeats } from "../src/services/movieService.js";
import {
  extractStructuredDataFromHtml,
  inspectPublicPage
} from "../src/services/pageInspector.js";
import {
  AUTHORIZATION_STATUS,
  CONNECTION_STATUS,
  DATA_ACCESS_STATUS,
  getAllProviderDefinitions,
  isOfficialProviderUrl
} from "../src/services/providerRegistry.js";
import { getApifyPlatformConfig } from "../src/services/apifyActorRegistry.js";
import { createApifyClient } from "../src/services/apifyClient.js";
import { createPriceHistoryStore } from "../src/services/priceHistoryStore.js";
import {
  normalizeEcommerceActorItems,
  normalizeTrainActorItems
} from "../src/services/resultNormalizer.js";
import { resolveStationCode } from "../src/services/trainService.js";
import {
  alignSpokenReplyWithRichPayload,
  BOOKING_STATES,
  DATA_VERIFICATION_STATUS,
  resolveAsiaKolkataDate
} from "../src/services/verification.js";
import { createAdvancedTools } from "../src/tools/advancedTools.js";
import { createCommerceTravelTools } from "../src/tools/commerceTravelTools.js";
import { redactSecrets } from "../src/utils.js";
import { createWorkerHandler } from "../src/worker.js";

const FIXED_NOW = new Date("2026-12-07T18:21:00.000Z"); // 2026-12-07 23:51 IST
const nowProvider = () => FIXED_NOW;

test("resolveAsiaKolkataDate resolves upcoming dates and rejects past or invalid dates", () => {
  const dec8 = resolveAsiaKolkataDate("8 December", nowProvider);
  assert.equal(dec8.ok, true);
  assert.equal(dec8.isoDate, "2026-12-08");

  const tmrw = resolveAsiaKolkataDate("tomorrow", nowProvider);
  assert.equal(tmrw.ok, true);
  assert.equal(tmrw.isoDate, "2026-12-08");

  // January 5 has already passed in Dec 2026 -> resolves to next upcoming 2027-01-05
  const janNext = resolveAsiaKolkataDate("5 January", nowProvider);
  assert.equal(janNext.ok, true);
  assert.equal(janNext.isoDate, "2027-01-05");

  // Explicit past year/date rejected
  const past = resolveAsiaKolkataDate("2026-12-01", nowProvider);
  assert.equal(past.ok, false);
  assert.equal(past.error, "PAST_DATE");

  const yesterday = resolveAsiaKolkataDate("yesterday", nowProvider);
  assert.equal(yesterday.ok, false);
  assert.equal(yesterday.error, "PAST_DATE");

  const invalid = resolveAsiaKolkataDate("31 February", nowProvider);
  assert.equal(invalid.ok, false);
  assert.equal(invalid.error, "INVALID_DATE");
});

test("comparisonService enforces exact variant compatibility and separates item price from delivery fee", () => {
  const target = parseProductVariantAttributes("Amul Taaza milk 500 ml");
  assert.equal(target.quantityUnit, "ml");
  assert.equal(target.quantityValue, 500);

  const same = parseProductVariantAttributes("Amul Taaza Toned Milk 500 ml Pouch");
  assert.equal(areVariantsCompatible(target, same).compatible, true);

  const wrongSize = parseProductVariantAttributes("Amul Taaza Toned Milk 250 ml");
  assert.equal(areVariantsCompatible(target, wrongSize).compatible, false);

  const wrongLiter = parseProductVariantAttributes("Amul Taaza Toned Milk 1 L");
  assert.equal(areVariantsCompatible(target, wrongLiter).compatible, false);

  const phoneTarget = parseProductVariantAttributes("Samsung Galaxy S24 8 GB RAM 256 GB");
  const phoneMismatch = parseProductVariantAttributes("Samsung Galaxy S24 12 GB RAM 256 GB");
  assert.equal(areVariantsCompatible(phoneTarget, phoneMismatch).compatible, false);

  const cmp = comparePrices(
    [
      {
        platform: "Zepto",
        productName: "Amul Taaza Toned Milk 500 ml",
        productPrice: 28,
        deliveryFee: 15,
        availability: "In Stock",
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
        productUrl: "https://www.zeptonow.com/"
      },
      {
        platform: "Blinkit",
        productName: "Amul Taaza Toned Milk 500 ml",
        productPrice: 29,
        deliveryFee: 0,
        availability: "In Stock",
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
        productUrl: "https://blinkit.com/"
      },
      {
        platform: "Swiggy Instamart",
        productName: "Amul Taaza Toned Milk 250 ml",
        productPrice: 16,
        deliveryFee: 0,
        availability: "In Stock",
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
      },
      {
        platform: "OtherMart",
        productName: "Amul Taaza Toned Milk 500 ml",
        productPrice: null,
        availability: "Out of Stock",
        verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE
      }
    ],
    { query: "Amul Taaza milk 500 ml", domain: "quick_commerce", location: "600001", nowProvider }
  );

  // 250 ml excluded from comparable 500 ml list; OtherMart 500 ml remains as UNAVAILABLE
  assert.equal(cmp.excludedMismatches.length, 1);
  assert.equal(cmp.items.length, 3);
  // Blinkit total 29+0 = 29 beats Zepto total 28+15 = 43
  assert.equal(cmp.lowestVerifiedPrice.platform, "Blinkit");
  assert.equal(cmp.lowestVerifiedPrice.totalEstimatedCost, 29);
  assert.deepEqual(cmp.unavailablePlatforms, ["OtherMart"]);
});

test("findAdjacentAvailableSeats finds real consecutive same-row seats and rejects gaps/occupied seats", () => {
  const seats = [
    { row: "B", seatNumber: "B1", column: 1, category: "Prime", price: 240, status: "AVAILABLE" },
    { row: "B", seatNumber: "B2", column: 2, category: "Prime", price: 240, status: "OCCUPIED" },
    { row: "B", seatNumber: "B3", column: 3, category: "Prime", price: 240, status: "AVAILABLE" },
    { row: "B", seatNumber: "B4", column: 4, category: "Prime", price: 240, status: "AVAILABLE" },
    { row: "B", seatNumber: "B5", column: 5, category: "Recliner", price: 450, status: "AVAILABLE" }
  ];

  const pairs = findAdjacentAvailableSeats(seats, 2);
  assert.equal(pairs.length, 1);
  assert.deepEqual(pairs[0].seats, ["B3", "B4"]);
  assert.equal(pairs[0].category, "Prime");
});

test("normalizeSeatSellerLayout maps redBus SeatSeller upper/lower deck and ladies seats accurately", () => {
  const layout = normalizeSeatSellerLayout(
    {
      maxSeatsPerTicket: "4",
      seats: [
        { name: "L1", row: "0", column: "0", zIndex: "0", length: "1", width: "1", available: "true", ladiesSeat: "false", fare: "850" },
        { name: "U2", row: "1", column: "0", zIndex: "1", length: "2", width: "1", available: "false", ladiesSeat: "true", fare: "1100" }
      ]
    },
    "trip-99"
  );

  assert.equal(layout.seatMapSupported, true);
  assert.equal(layout.hasUpperDeck, true);
  assert.equal(layout.availableSeatsCount, 1);
  assert.equal(layout.seats[0].deck, "LOWER");
  assert.equal(layout.seats[1].deck, "UPPER");
  assert.equal(layout.seats[1].isSleeper, true);
  assert.equal(layout.seats[1].ladiesSeat, true);
  assert.equal(layout.seats[1].status, "OCCUPIED");
});

test("movie, train, bus, and zomato tools enforce confirmation gate and partner API integration", async () => {
  const mockFetch = async (url) => {
    const u = String(url);
    if (u.includes("movies.partner.test/movies/seats")) {
      return new Response(
        JSON.stringify({
          movieName: "Pushpa 2",
          theatreName: "PVR Grand Mall Velachery",
          showtime: "6:30 PM",
          seats: [
            { row: "C", seatNumber: "C5", column: 5, category: "Executive", price: 220, status: "AVAILABLE" },
            { row: "C", seatNumber: "C6", column: 6, category: "Executive", price: 220, status: "AVAILABLE" }
          ]
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if (u.includes("rail.partner.test/trains/betweenStations")) {
      return new Response(
        JSON.stringify({
          trains: [
            {
              trainNumber: "12675",
              trainName: "Kovai Express",
              from: "MAS",
              to: "CBE",
              departureTime: "06:10",
              arrivalTime: "14:05",
              duration: "7h 55m",
              classes: ["CC", "2S"],
              availabilityStatus: "AVAILABLE 42"
            }
          ]
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if (u.includes("redbus.partner.test/availabletrips")) {
      return new Response(
        JSON.stringify({
          availableTrips: [
            {
              id: "1001",
              travels: "IntrCity SmartBus",
              busType: "AC Sleeper (2+1)",
              departureTime: "1350",
              arrivalTime: "360",
              duration: "7h 30m",
              fares: [999],
              availableSeats: 18,
              AC: "true",
              sleeper: "true",
              seater: "false"
            }
          ]
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    throw new Error(`Unexpected fetch URL: ${u}`);
  };

  const tools = createCommerceTravelTools({
    fetchImpl: mockFetch,
    env: {
      MOVIE_PROVIDER_API_URL: "https://movies.partner.test",
      MOVIE_PROVIDER_API_KEY: "secret-movie-key",
      RAIL_API_BASE_URL: "https://rail.partner.test",
      RAIL_API_KEY: "secret-rail-key",
      REDBUS_API_URL: "https://redbus.partner.test",
      REDBUS_API_KEY: "secret-bus-key"
    },
    nowProvider,
    webSearchTool: {
      function: async () => ({ ok: true, source: "DuckDuckGo", results: [] })
    },
    preferenceStore: createPreferenceStore({ nowProvider })
  });

  const byName = new Map(tools.map((t) => [t.name, t]));
  assert.equal(tools.length, 56);

  // Movie seat availability + validation + confirmation gate
  const seatRes = await byName.get("getMovieSeatAvailability").function({ showId: "show-1", ticketCount: 2 });
  assert.equal(seatRes.ok, true);
  assert.equal(seatRes.verificationStatus, DATA_VERIFICATION_STATUS.LIVE_VERIFIED);
  assert.deepEqual(seatRes.adjacentOptions[0].seats, ["C5", "C6"]);

  const valRes = await byName.get("validateMovieSeatSelection").function({
    showId: "show-1",
    seats: ["C5", "C6"]
  });
  assert.equal(valRes.ok, true);
  assert.equal(valRes.ticketSubtotal, 440);

  const openBlocked = await byName.get("openMovieBooking").function({ confirmed: false, city: "Chennai" });
  assert.equal(openBlocked.ok, false);
  assert.equal(openBlocked.error, "CONFIRMATION_REQUIRED");

  const openAllowed = await byName.get("openMovieBooking").function({ confirmed: true, city: "Chennai" });
  assert.equal(openAllowed.ok, true);
  assert.equal(openAllowed.bookingState, BOOKING_STATES.OPENING_PROVIDER);
  assert.equal(openAllowed.richPayload.providerAction.autoOpen, true);

  // Train search
  assert.equal(resolveStationCode("Chennai"), "MAS");
  assert.equal(resolveStationCode("Coimbatore"), "CBE");
  const trainRes = await byName.get("searchTrains").function({
    source: "Chennai",
    destination: "Coimbatore",
    date: "tomorrow"
  });
  assert.equal(trainRes.ok, true);
  assert.equal(trainRes.trains[0].trainNumber, "12675");

  const trainOpenBlocked = await byName.get("openTrainBooking").function({ confirmed: false });
  assert.equal(trainOpenBlocked.ok, false);

  // Bus search
  const busRes = await byName.get("searchBuses").function({
    fromCity: "Chennai",
    toCity: "Bengaluru",
    date: "tomorrow",
    busType: "AC sleeper"
  });
  assert.equal(busRes.ok, true);
  assert.equal(busRes.buses[0].operator, "IntrCity SmartBus");
  assert.equal(busRes.buses[0].departureTime, "22:30");

  // Zomato confirmation gate
  const zomatoBlocked = await byName.get("openZomatoRestaurant").function({ confirmed: false });
  assert.equal(zomatoBlocked.ok, false);
});

test("shopping and quick-commerce partner APIs + missing locality handling", async () => {
  const mockFetch = async (url, opts = {}) => {
    const u = String(url);
    if (u.includes("api.amazon.co.uk/auth/o2/token")) {
      return new Response(JSON.stringify({ access_token: "lwa-token", expires_in: 3600 }), {
        status: 200,
        headers: { "Content-Type": "application/json" }
      });
    }
    if (u.includes("creatorsapi.amazon/catalog/v1/searchItems")) {
      assert.equal(opts.headers["x-marketplace"], "www.amazon.in");
      return new Response(
        JSON.stringify({
          searchResult: {
            items: [
              {
                itemInfo: { title: { displayValue: "Samsung Galaxy S24 5G 256 GB" } },
                offersV2: {
                  listings: [
                    {
                      price: { money: { amount: 64999, currency: "INR" } },
                      availability: { message: "In Stock" }
                    }
                  ]
                },
                detailPageURL: "https://www.amazon.in/dp/B0CS123"
              }
            ]
          }
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if (u.includes("affiliate-api.flipkart.net")) {
      return new Response(
        JSON.stringify({
          products: [
            {
              productBaseInfoV1: {
                title: "Samsung Galaxy S24 5G 256 GB",
                flipkartSellingPrice: { amount: 63999, currency: "INR" },
                maximumRetailPrice: { amount: 79999 },
                inStock: true,
                productUrl: "https://www.flipkart.com/samsung-s24"
              }
            }
          ]
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    throw new Error(`Unexpected URL: ${u}`);
  };

  const tools = createCommerceTravelTools({
    fetchImpl: mockFetch,
    env: {
      AMAZON_CREDENTIAL_ID: "amz-id",
      AMAZON_CREDENTIAL_SECRET: "amz-secret-1234",
      AMAZON_PARTNER_TAG: "lovebot-21",
      FLIPKART_AFFILIATE_ID: "fk-id",
      FLIPKART_AFFILIATE_TOKEN: "fk-token-5678"
    },
    nowProvider,
    preferenceStore: createPreferenceStore({ nowProvider })
  });
  const byName = new Map(tools.map((t) => [t.name, t]));

  const cmp = await byName.get("compareProductPrices").function({
    query: "Samsung Galaxy S24 256 GB"
  });
  assert.equal(cmp.ok, true);
  assert.equal(cmp.items.length, 2);
  assert.equal(cmp.lowestVerifiedPrice.platform, "Flipkart");
  assert.equal(cmp.lowestVerifiedPrice.productPrice, 63999);
  assert.ok(cmp.richPayload.priceComparison);

  // Quick commerce rejects missing location/pincode instead of guessing from IP
  const qcMissingLoc = await byName.get("compareGroceryPrices").function({
    query: "Amul Taaza milk 500 ml"
  });
  assert.equal(qcMissingLoc.ok, false);
  assert.equal(qcMissingLoc.error, "MISSING_DELIVERY_LOCATION");

  // With pincode, returns comparison payload cleanly
  const qcWithPin = await byName.get("compareGroceryPrices").function({
    query: "Amul Taaza milk 500 ml",
    pincode: "600001"
  });
  assert.equal(qcWithPin.ok, true);
  assert.equal(qcWithPin.location, "600001");
  assert.equal(qcWithPin.items.length, 3);
});

test("router detects new commerce/travel intents cleanly without breaking existing food location gate", () => {
  const advancedTools = createAdvancedTools({ nowProvider });

  assert.deepEqual(
    detectClearTier2ToolNames("On 8 December, I'm going with my girlfriend to watch a movie at PVR in Chennai."),
    ["searchMovies", "searchTheatres"]
  );
  assert.deepEqual(
    detectClearTier2ToolNames("Show trains from Chennai to Coimbatore tomorrow"),
    ["searchTrains"]
  );
  assert.deepEqual(
    detectClearTier2ToolNames("Find AC sleeper buses from Chennai to Bengaluru tonight"),
    ["searchBuses"]
  );
  assert.deepEqual(
    detectClearTier2ToolNames("Compare Samsung Galaxy S24 on Amazon and Flipkart"),
    ["compareProductPrices"]
  );
  assert.deepEqual(
    detectClearTier2ToolNames("Compare Amul Taaza milk 500 ml on Zepto, Blinkit, and Instamart"),
    ["compareGroceryPrices"]
  );
  assert.deepEqual(
    detectClearTier2ToolNames("Find chicken biryani on Zomato in Adyar Chennai"),
    ["searchZomatoRestaurants"]
  );

  // Zomato queries must NOT hit the regional meal 28-day gate, while "Suggest dinner" MUST still hit it
  assert.equal(isFoodRecommendationRequest("Find biryani on Zomato in Chennai"), false);
  assert.equal(isFoodRecommendationRequest("Suggest dinner"), true);

  // Follow-up in movie context routes without autoTrim
  const followUpTools = matchDirectAdvancedTools(
    "Show all movies",
    advancedTools,
    [{ role: "assistant", content: "Sure! Which movie would you like to watch at PVR in Chennai?" }]
  ).map((t) => t.name);
  assert.deepEqual(followUpTools, ["searchMovies", "searchTheatres"]);
});

test("createWorkerHandler exposes richPayload alongside reply and bypasses stale cache for commerce/travel", async () => {
  let aiCallCount = 0;
  const mockFetch = async (url, options = {}) => {
    const u = String(url);
    if (u.includes("api.cloudflare.com/client/v4/accounts/")) {
      aiCallCount++;
      const payload = JSON.parse(options.body || "{}");
      const hasToolMsg = (payload.messages || []).some((m) => m.role === "tool");
      if (!hasToolMsg) {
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
                      id: "call_1",
                      type: "function",
                      function: {
                        name: "compareGroceryPrices",
                        arguments: JSON.stringify({ query: "Amul Taaza milk 500 ml", pincode: "600001" })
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
                content:
                  "I checked Zepto, Blinkit, and Swiggy Instamart for Amul Taaza milk 500 ml at 600001. Check the comparison card on screen."
              }
            }
          ]
        }
      });
    }
    if (u.includes("html.duckduckgo.com") || u.includes("duckduckgo.com")) {
      return new Response("<html><body></body></html>", { status: 200 });
    }
    if (u.includes("en.wikipedia.org")) {
      return new Response(JSON.stringify({ query: { search: [] } }), {
        status: 200,
        headers: { "Content-Type": "application/json" }
      });
    }
    return new Response("{}", { status: 200, headers: { "Content-Type": "application/json" } });
  };

  const handler = createWorkerHandler({
    fetchImpl: mockFetch,
    nowProvider,
    cache: createHybridCache({ useEdgeCache: false, nowProvider: () => FIXED_NOW.getTime() }),
    preferenceStore: createPreferenceStore({ nowProvider })
  });

  const req = new Request("https://worker.test/", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      message: "Compare Amul Taaza milk 500 ml on Zepto, Blinkit, and Instamart for 600001"
    })
  });

  const res = await handler.fetch(req, { Nasha_Assistant: "test-token" });
  assert.equal(res.status, 200);
  assert.equal(res.headers.get("X-Nasha-Cache"), "BYPASS");

  const data = await res.json();
  assert.ok(typeof data.reply === "string" && data.reply.length > 0);
  assert.ok(data.richPayload);
  assert.equal(data.richPayload.priceComparison.domain, "quick_commerce");
  assert.equal(data.richPayload.priceComparison.items.length, 3);
  assert.equal(aiCallCount, 2); // autoTrim skipped!
});

test("redactSecrets redacts newly added partner credentials", () => {
  const env = {
    AMAZON_CREDENTIAL_SECRET: "super-amz-secret",
    FLIPKART_AFFILIATE_TOKEN: "super-fk-token",
    REDBUS_API_KEY: "super-redbus-key"
  };
  const redacted = redactSecrets(
    "Failed with super-amz-secret and super-fk-token and super-redbus-key",
    env
  );
  assert.equal(redacted.includes("super-amz-secret"), false);
  assert.equal(redacted.includes("super-fk-token"), false);
  assert.equal(redacted.includes("super-redbus-key"), false);
});

test("pageInspector collects JSON-LD & meta data without API keys and refuses bot-challenge or private URLs", async () => {
  const sampleHtml = `
    <html>
      <head>
        <title>Samsung Galaxy S24 5G (256 GB)</title>
        <meta property="og:title" content="Samsung Galaxy S24 5G (Onyx Black, 256 GB)" />
        <script type="application/ld+json">
          {
            "@context": "https://schema.org",
            "@type": "Product",
            "name": "Samsung Galaxy S24 5G 256 GB",
            "brand": { "@type": "Brand", "name": "Samsung" },
            "offers": {
              "@type": "Offer",
              "priceCurrency": "INR",
              "price": "62999",
              "availability": "https://schema.org/InStock"
            }
          }
        </script>
      </head>
      <body></body>
    </html>
  `;

  const parsed = extractStructuredDataFromHtml(sampleHtml, "https://www.flipkart.com/s24");
  assert.equal(parsed.ok, true);
  assert.equal(parsed.price, 62999);
  assert.equal(parsed.brand, "Samsung");
  assert.equal(parsed.availability, "In Stock");

  // Bot-challenge HTML must NOT be bypassed
  const blocked = extractStructuredDataFromHtml(
    "<html><title>Just a moment...</title><div>cf-challenge</div></html>",
    "https://www.bookmyshow.com/"
  );
  assert.equal(blocked.ok, false);
  assert.equal(blocked.blocked, true);

  // SSRF protection rejects private/loopback URLs
  const ssrf = await inspectPublicPage("http://127.0.0.1:8080/secret", {
    fetchImpl: async () => new Response("secret", { status: 200 })
  });
  assert.equal(ssrf.ok, false);
  assert.equal(ssrf.reason, "INVALID_OR_UNSAFE_URL");

  // Zero-key shopping comparison inspects returned public product page when snippet has no price
  const mockWebSearch = {
    name: "webSearch",
    function: async ({ query }) => {
      if (query.includes("amazon.in")) {
        return {
          ok: true,
          source: "ZeroKeySearch",
          results: [{ title: "Samsung Galaxy S24 256 GB - Amazon.in", snippet: "Official listing", url: "https://www.amazon.in/dp/B0S24" }]
        };
      }
      return {
        ok: true,
        source: "ZeroKeySearch",
        results: [{ title: "Samsung Galaxy S24 256 GB - Flipkart", snippet: "Official listing", url: "https://www.flipkart.com/s24" }]
      };
    }
  };

  const mockPageFetch = async (url) => {
    const u = String(url);
    if (u.includes("flipkart.com/s24")) {
      return new Response(sampleHtml, {
        status: 200,
        headers: { "Content-Type": "text/html; charset=utf-8" }
      });
    }
    if (u.includes("amazon.in/dp/B0S24")) {
      return new Response(
        `<html><head><meta property="product:price:amount" content="64999" /><meta property="product:availability" content="https://schema.org/InStock" /></head></html>`,
        { status: 200, headers: { "Content-Type": "text/html" } }
      );
    }
    return new Response("Forbidden", { status: 403 });
  };

  const zeroKeyTools = createCommerceTravelTools({
    fetchImpl: mockPageFetch,
    env: {}, // NO API KEYS!
    nowProvider,
    webSearchTool: mockWebSearch,
    preferenceStore: createPreferenceStore({ nowProvider })
  });
  const cmpTool = zeroKeyTools.find((t) => t.name === "compareProductPrices");
  const zeroKeyCmp = await cmpTool.function({ query: "Samsung Galaxy S24 256 GB" });

  assert.equal(zeroKeyCmp.ok, true);
  // Flipkart scraping is disabled without FLIPKART_AFFILIATE_ID/TOKEN; Amazon public page is inspected cleanly
  assert.equal(zeroKeyCmp.lowestVerifiedPrice.platform, "Amazon India");
  assert.equal(zeroKeyCmp.lowestVerifiedPrice.productPrice, 64999);
  const fkItem = zeroKeyCmp.items.find((i) => i.platform === "Flipkart");
  assert.equal(fkItem.productPrice, null);
  assert.match(fkItem.availability, /disabled/i);
  const amzItem = zeroKeyCmp.items.find((i) => i.platform === "Amazon India");
  assert.equal(amzItem.productPrice, 64999);
  assert.equal(amzItem.availability, "In Stock");
});

test("providerRegistry accurately reports all 8 providers and never equates consumer login with API access", () => {
  const withoutEnv = getAllProviderDefinitions({});
  assert.equal(withoutEnv.length, 8);
  const ids = withoutEnv.map((p) => p.provider);
  assert.deepEqual(ids, [
    "amazon",
    "flipkart",
    "blinkit",
    "zepto",
    "swiggy_instamart",
    "bookmyshow",
    "irctc",
    "redbus"
  ]);
  for (const p of withoutEnv) {
    assert.equal(p.capabilities.oauthSupported, false);
    assert.equal(p.capabilities.officialApiSupported, false);
    assert.equal(p.authorizationStatus, AUTHORIZATION_STATUS.AUTHORIZATION_NOT_SUPPORTED);
    assert.equal(p.dataAccessStatus, DATA_ACCESS_STATUS.API_ACCESS_NOT_AVAILABLE);
  }

  const withAmazonPartner = getAllProviderDefinitions({
    AMAZON_CREDENTIAL_ID: "id-1",
    AMAZON_CREDENTIAL_SECRET: "sec-1",
    AMAZON_PARTNER_TAG: "tag-21"
  });
  const amazonWithApi = withAmazonPartner.find((p) => p.provider === "amazon");
  assert.equal(amazonWithApi.capabilities.officialApiSupported, true);
  assert.equal(amazonWithApi.dataAccessStatus, DATA_ACCESS_STATUS.API_ACCESS_AVAILABLE);
  // Consumer OAuth is still not supported even when Creators partner key exists
  assert.equal(amazonWithApi.authorizationStatus, AUTHORIZATION_STATUS.AUTHORIZATION_NOT_SUPPORTED);

  assert.equal(isOfficialProviderUrl("https://www.amazon.in/dp/B0S24", "amazon"), true);
  assert.equal(isOfficialProviderUrl("https://evil.amazon.in.attacker.com/", "amazon"), false);
  assert.equal(isOfficialProviderUrl("http://www.irctc.co.in/", "irctc"), false);
});

test("accountConnectionStore enforces auth isolation, honest login status, expiry, disconnect, and AES-GCM token encryption", async () => {
  let currentNow = new Date("2026-12-08T10:00:00.000Z");
  const kvMap = new Map();
  const mockKv = {
    async get(k, opts) {
      const val = kvMap.get(k);
      if (!val) return null;
      return opts?.type === "json" ? JSON.parse(val) : val;
    },
    async put(k, v) {
      kvMap.set(k, v);
    },
    async delete(k) {
      kvMap.delete(k);
    }
  };

  const encKey = "test-aes-gcm-encryption-secret-key-32bytes!";
  const store = createAccountConnectionStore({
    kv: mockKv,
    env: { ACCOUNT_TOKEN_ENCRYPTION_KEY: encKey },
    nowProvider: () => currentNow
  });

  // Per-user device secret binding
  const auth1 = await store.authenticateUser("user-uuid-111", "device-secret-token-alpha-123");
  assert.equal(auth1.ok, true);
  const authMismatch = await store.authenticateUser("user-uuid-111", "wrong-device-secret-token-999");
  assert.equal(authMismatch.ok, false);
  assert.equal(authMismatch.status, 403);

  // Connect flow: LOGIN_COMPLETED must NOT report API_ACCESS_AVAILABLE
  const started = await store.startConnect("user-uuid-111", "amazon", { state: "csrf-state-1" });
  assert.equal(started.ok, true);
  assert.equal(started.account.connectionStatus, CONNECTION_STATUS.LOGIN_IN_PROGRESS);

  const wrongState = await store.completeConnect("user-uuid-111", "amazon", {
    state: "tampered-state",
    verifiedLogin: true
  });
  assert.equal(wrongState.ok, false);
  assert.equal(wrongState.error, "STATE_MISMATCH");

  const completed = await store.completeConnect("user-uuid-111", "amazon", {
    state: "csrf-state-1",
    verifiedLogin: true,
    sessionTtlMs: 3600_000
  });
  assert.equal(completed.ok, true);
  assert.equal(completed.account.connectionStatus, CONNECTION_STATUS.LOGIN_COMPLETED);
  assert.equal(completed.account.authorizationStatus, AUTHORIZATION_STATUS.AUTHORIZATION_NOT_SUPPORTED);
  assert.equal(completed.account.dataAccessStatus, DATA_ACCESS_STATUS.API_ACCESS_NOT_AVAILABLE);

  // Advance clock past sessionTtlMs -> detects SESSION_EXPIRED
  currentNow = new Date("2026-12-08T12:00:00.000Z");
  const expiredState = await store.getSanitizedAccountState("user-uuid-111", "amazon");
  assert.equal(expiredState.connectionStatus, CONNECTION_STATUS.SESSION_EXPIRED);

  // Disconnect cleans state back to NOT_CONNECTED
  const disconnected = await store.disconnectAccount("user-uuid-111", "amazon");
  assert.equal(disconnected.ok, true);
  assert.equal(disconnected.account.connectionStatus, CONNECTION_STATUS.NOT_CONNECTED);

  // AES-GCM token encryption & PKCE S256 verification
  const verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk-extra-entropy";
  const challenge = await computePkceChallengeS256(verifier);
  assert.equal(await verifyPkceS256(verifier, challenge), true);
  assert.equal(await verifyPkceS256("wrong-verifier-with-sufficient-length-padding-123456", challenge), false);

  const encrypted = await encryptAccountTokenPayload({ accessToken: "tok-secret-999" }, encKey);
  assert.equal(encrypted.includes("tok-secret-999"), false);
  const decrypted = await decryptAccountTokenPayload(encrypted, encKey);
  assert.equal(decrypted.accessToken, "tok-secret-999");

  // Missing encryption key fails safely
  await assert.rejects(() => encryptAccountTokenPayload({ accessToken: "x" }, ""));
});

test("worker handles /accounts GET, connect, disconnect, oauth callback and preserves POST /", async () => {
  const kvMap = new Map();
  const mockKv = {
    async get(k, opts) {
      const val = kvMap.get(k);
      if (!val) return null;
      return opts?.type === "json" ? JSON.parse(val) : val;
    },
    async put(k, v) {
      kvMap.set(k, v);
    },
    async delete(k) {
      kvMap.delete(k);
    }
  };
  const worker = createWorkerHandler({ nowProvider });
  const env = {
    USER_PREFERENCES_KV: mockKv,
    AI: { run: async () => ({ response: "ok" }) }
  };

  // Unauthorized without X-LoveBot-Device-Secret
  const unauthRes = await worker.fetch(
    new Request("https://worker.test/accounts?profileId=p-123", { method: "GET" }),
    env
  );
  assert.equal(unauthRes.status, 401);

  const headers = {
    "Content-Type": "application/json",
    "X-LoveBot-Profile-Id": "user-profile-abc",
    "X-LoveBot-Device-Secret": "device-secret-token-xyz-789"
  };

  const listRes = await worker.fetch(new Request("https://worker.test/accounts", { method: "GET", headers }), env);
  assert.equal(listRes.status, 200);
  const listJson = await listRes.json();
  assert.equal(listJson.providers.length, 8);
  assert.equal(listJson.summary.connectedCount, 0);

  // Connect IRCTC -> LOGIN_COMPLETED but API_ACCESS_NOT_AVAILABLE
  await worker.fetch(
    new Request("https://worker.test/accounts/connect", {
      method: "POST",
      headers,
      body: JSON.stringify({ provider: "irctc", phase: "start", state: "st-irctc-1" })
    }),
    env
  );
  const compRes = await worker.fetch(
    new Request("https://worker.test/accounts/connect", {
      method: "POST",
      headers,
      body: JSON.stringify({ provider: "irctc", phase: "complete", state: "st-irctc-1", verifiedLogin: true })
    }),
    env
  );
  const compJson = await compRes.json();
  assert.equal(compJson.account.connectionStatus, "LOGIN_COMPLETED");
  assert.equal(compJson.account.dataAccessStatus, "API_ACCESS_NOT_AVAILABLE");

  // Disconnect IRCTC
  const discRes = await worker.fetch(
    new Request("https://worker.test/accounts/disconnect", {
      method: "POST",
      headers,
      body: JSON.stringify({ provider: "irctc" })
    }),
    env
  );
  const discJson = await discRes.json();
  assert.equal(discJson.account.connectionStatus, "NOT_CONNECTED");

  // Account query routes deterministically to getConnectedAccounts
  assert.deepEqual(detectClearTier2ToolNames("Which accounts are connected?"), ["getConnectedAccounts"]);
  assert.deepEqual(detectClearTier2ToolNames("Check IRCTC OAuth capabilities"), ["getProviderCapabilities"]);
});

test("alignSpokenReplyWithRichPayload guarantees spoken TTS matches exact UI prices and blocks fabricated guesses", () => {
  const verifiedPayload = {
    priceComparison: {
      query: "Amul Taaza milk 500 ml",
      lowestVerifiedPrice: {
        platform: "Blinkit",
        productName: "Amul Taaza Milk 500 ml",
        productPrice: 29,
        totalEstimatedCost: 29,
        currency: "INR"
      },
      items: [
        { platform: "Blinkit", productPrice: 29, totalEstimatedCost: 29 },
        { platform: "Zepto", productPrice: 28, totalEstimatedCost: 43 }
      ]
    }
  };

  // Correct price stays cleanly aligned
  const okReply = alignSpokenReplyWithRichPayload(
    "Blinkit has Amul Taaza milk 500 ml for 29 INR.",
    verifiedPayload
  );
  assert.match(okReply, /\b29\b/);

  // Fabricated conflicting price from LLM is corrected to exact UI price
  const corrected = alignSpokenReplyWithRichPayload(
    "It costs around 15 rupees on Blinkit.",
    verifiedPayload
  );
  assert.match(corrected, /\b29 INR\b/);
  assert.equal(corrected.includes("15 rupees"), false);

  // Unavailable prices never allow LLM guessed currency amounts
  const unavailablePayload = {
    priceComparison: {
      query: "iPhone 16",
      lowestVerifiedPrice: null,
      items: [{ platform: "Amazon India", productPrice: null, verificationStatus: "UNAVAILABLE" }]
    }
  };
  const blockedGuess = alignSpokenReplyWithRichPayload(
    "The estimated price is ₹79,900 on Amazon.",
    unavailablePayload
  );
  assert.equal(blockedGuess.includes("79,900"), false);
  assert.match(blockedGuess, /could not be verified/i);

  // Encryption secret is redacted
  const leaked = redactSecrets("failed with my-super-secret-enc-key", {
    ACCOUNT_TOKEN_ENCRYPTION_KEY: "my-super-secret-enc-key"
  });
  assert.equal(leaked.includes("my-super-secret-enc-key"), false);
});

test("zero-key pageInspector extracts Flipkart __INITIAL_STATE__ listings, Zomato ItemList restaurants, and rejects Amazon JS stub", async () => {
  const flipkartSearchHtml = `
    <html>
      <head><title>Samsung Galaxy S24 256 GB - Flipkart</title></head>
      <body>
        <script>
          window.__INITIAL_STATE__ = {
            "pageDataV4": {
              "cards": [
                {
                  "titles": { "title": "Samsung Galaxy S24 5G (Onyx Black, 128 GB)" },
                  "pricing": { "finalPrice": { "value": 52999 }, "mrp": { "value": 74999 }, "deliveryCharge": { "value": 0 } },
                  "availability": { "displayState": "IN_STOCK" },
                  "baseUrl": "/samsung-galaxy-s24-5g-onyx-black-128-gb/p/itm128"
                },
                {
                  "titles": { "title": "Samsung Galaxy S24 5G (Onyx Black, 256 GB)" },
                  "pricing": { "finalPrice": { "value": 58999 }, "mrp": { "value": 79999 }, "deliveryCharge": { "value": 49 } },
                  "availability": { "displayState": "IN_STOCK" },
                  "baseUrl": "/samsung-galaxy-s24-5g-onyx-black-256-gb/p/itm256"
                }
              ]
            }
          };
        </script>
      </body>
    </html>
  `;

  const fkParsed = extractStructuredDataFromHtml(
    flipkartSearchHtml,
    "https://www.flipkart.com/search?q=Samsung+Galaxy+S24+256+GB"
  );
  assert.equal(fkParsed.ok, true);
  assert.equal(fkParsed.listings.length, 2);
  assert.equal(fkParsed.listings[1].price, 58999);
  assert.equal(fkParsed.listings[1].mrp, 79999);
  assert.equal(fkParsed.listings[1].deliveryFee, 49);
  assert.equal(
    fkParsed.listings[1].url,
    "https://www.flipkart.com/samsung-galaxy-s24-5g-onyx-black-256-gb/p/itm256"
  );

  // Without FLIPKART_AFFILIATE_ID/TOKEN, shoppingService keeps Flipkart honestly disabled (never scrapes HTML or substitutes Amazon)
  const tools = createCommerceTravelTools({
    fetchImpl: async () => new Response("<html><title>Amazon.in</title><body></body></html>", { status: 200 }),
    env: {},
    nowProvider,
    webSearchTool: { function: async () => ({ ok: true, results: [] }) },
    preferenceStore: createPreferenceStore({ nowProvider })
  });
  const fkTool = tools.find((t) => t.name === "searchFlipkartProducts");
  const fkRes = await fkTool.function({ query: "Samsung Galaxy S24 256 GB" });
  assert.equal(fkRes.ok, true);
  assert.equal(fkRes.disabled, true);
  assert.equal(fkRes.missingProvider, true);
  assert.equal(fkRes.items[0].priceType, "UNAVAILABLE");

  // Zomato ItemList JSON-LD flattening
  const zomatoHtml = `
    <html>
      <head>
        <title>Best Biryani in Chennai - Zomato</title>
        <script type="application/ld+json">
          {
            "@context": "https://schema.org",
            "@type": "ItemList",
            "itemListElement": [
              {
                "@type": "ListItem",
                "position": 1,
                "item": {
                  "@type": "Restaurant",
                  "name": "Dindigul Thalappakatti",
                  "servesCuisine": ["Biryani", "South Indian"],
                  "url": "https://www.zomato.com/chennai/dindigul-thalappakatti-adyar",
                  "aggregateRating": { "@type": "AggregateRating", "ratingValue": "4.3", "ratingCount": "1200" },
                  "address": { "streetAddress": "LB Road", "addressLocality": "Adyar" }
                }
              }
            ]
          }
        </script>
      </head>
      <body></body>
    </html>
  `;
  const zomParsed = extractStructuredDataFromHtml(
    zomatoHtml,
    "https://www.zomato.com/chennai/restaurants?q=biryani"
  );
  assert.equal(zomParsed.ok, true);
  assert.equal(zomParsed.restaurants.length, 1);
  assert.equal(zomParsed.restaurants[0].name, "Dindigul Thalappakatti");
  assert.equal(zomParsed.restaurants[0].rating, 4.3);

  // Small Amazon JS challenge stub (< 6000 bytes, no price meta) must be treated as blocked
  const amzStub = extractStructuredDataFromHtml(
    "<html><head><title>Amazon.in</title></head><body><script>/* challenge */</script></body></html>",
    "https://www.amazon.in/s?k=iphone+16"
  );
  assert.equal(amzStub.ok, false);
  assert.equal(amzStub.blocked, true);
});

test("webSearch parses DuckDuckGo Lite with href-before-class and handles site:domain filters", async () => {
  const ddgLiteHtml = `
    <html>
      <body>
        <table>
          <tr>
            <td><a rel="nofollow" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fwww.amazon.in%2Fdp%2FB0S24" class='result-link'>Samsung Galaxy S24 5G 256 GB : Amazon.in</a></td>
          </tr>
          <tr>
            <td class='result-snippet'>Buy Samsung Galaxy S24 5G 256 GB online at ₹59,999 with free delivery.</td>
          </tr>
        </table>
      </body>
    </html>
  `;

  const mockFetch = async (url) => {
    const u = String(url);
    if (u.includes("lite.duckduckgo.com")) {
      return new Response(ddgLiteHtml, { status: 200, headers: { "Content-Type": "text/html" } });
    }
    if (u.includes("html.duckduckgo.com")) {
      return new Response("challenge", { status: 202 });
    }
    return new Response("{}", { status: 200, headers: { "Content-Type": "application/json" } });
  };

  const advTools = createAdvancedTools({ fetchImpl: mockFetch, nowProvider });
  const webSearch = advTools.find((t) => t.name === "webSearch");
  const res = await webSearch.function({ query: "Samsung Galaxy S24 256 GB site:amazon.in" });

  assert.equal(res.ok, true);
  assert.equal(res.results.length, 1);
  assert.equal(res.results[0].url, "https://www.amazon.in/dp/B0S24");
  assert.match(res.results[0].snippet, /₹59,999/);
});

test("router routes general price-comparison phrases and preserves richPayload in quota fallback", async () => {
  assert.deepEqual(detectClearTier2ToolNames("Compare iPhone 16 prices"), ["compareProductPrices"]);
  assert.deepEqual(
    detectClearTier2ToolNames("Which platform has the lowest price for Samsung Galaxy S24?"),
    ["compareProductPrices"]
  );
  // Existing cosmetic compare and realtime price tests remain untouched
  assert.deepEqual(detectClearTier2ToolNames("Compare two moisturizers for dry skin."), [
    "compareProducts",
    "webSearch"
  ]);
  // A concrete product price is a live product lookup now, not a web guess.
  assert.deepEqual(detectClearTier2ToolNames("Find the latest price of Samsung Galaxy S25 in India."), [
    "searchProductPrices"
  ]);

  // Quota fallback step 2 preserves richPayload + exact aligned price
  const quotaAi = {
    run: async () => {
      const err = new Error("AiError: neuron quota exceeded (4006)");
      err.details = { upstream_status: 400, errors: [{ code: 4006, message: "neuron quota exceeded" }] };
      throw err;
    }
  };
  const basicTools = createBasicTools({ nowProvider });
  const commerceTools = createCommerceTravelTools({
    fetchImpl: async (url) => {
      if (String(url).includes("affiliate-api.flipkart.net")) {
        return new Response(
          JSON.stringify({
            products: [
              {
                productBaseInfoV1: {
                  title: "Apple iPhone 16 128 GB",
                  flipkartSellingPrice: { amount: 69900, currency: "INR" },
                  maximumRetailPrice: { amount: 79900 },
                  inStock: true,
                  productUrl: "https://www.flipkart.com/iphone-16/p/itm1"
                }
              }
            ]
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      return new Response("<html><title>Amazon.in</title></html>", { status: 200 });
    },
    env: { FLIPKART_AFFILIATE_ID: "fk-id", FLIPKART_AFFILIATE_TOKEN: "fk-tok" },
    nowProvider,
    webSearchTool: { function: async () => ({ ok: true, results: [] }) },
    preferenceStore: createPreferenceStore({ nowProvider })
  });
  const advTools = [...createAdvancedTools({ nowProvider }), ...commerceTools];

  const fallbackRes = await runHybridRouter({
    message: "Compare Apple iPhone 16 128 GB on Amazon and Flipkart",
    AI: quotaAi,
    basicTools,
    advancedTools: advTools,
    nowProvider,
    preferenceStore: createPreferenceStore({ nowProvider })
  });

  assert.equal(fallbackRes.routeInfo.isQuotaFallback, true);
  assert.ok(fallbackRes.richPayload?.priceComparison);
  assert.equal(fallbackRes.richPayload.priceComparison.lowestVerifiedPrice.productPrice, 69900);
  assert.match(fallbackRes.reply, /69900/);
});

test("Apify MCP client handles Streamable HTTP JSON-RPC, REST fallback, retry on 503, and redacts APIFY_API_TOKEN", async () => {
  let mcpCalls = 0;
  let restRunCalls = 0;
  const mockFetch = async (url, options = {}) => {
    const u = String(url);
    const authHeader = new Headers(options?.headers || {}).get("Authorization") || "";
    assert.ok(
      authHeader.includes("apify_api_supersecret123"),
      "Authorization header must carry token"
    );
    if (u === "https://mcp.apify.com") {
      mcpCalls++;
      const body = JSON.parse(options.body);
      if (body.params?.name === "search-actors") {
        return Response.json({
          jsonrpc: "2.0",
          id: body.id,
          result: {
            structuredContent: {
              actors: [{ id: "codingfrontend/myntra-product-search-scraper", title: "Myntra" }]
            }
          }
        });
      }
      if (body.params?.name === "call-actor") {
        // Simulate transient 503 on first call-actor attempt (mcpCalls === 2), then return SSE response on retry
        if (mcpCalls === 2) {
          return new Response("upstream temporary busy", { status: 503 });
        }
        const sse = [
          "event: message",
          `data: ${JSON.stringify({
            jsonrpc: "2.0",
            id: body.id,
            result: {
              content: [
                {
                  type: "text",
                  text: JSON.stringify({
                    runId: "run_123",
                    datasetId: "ds_123",
                    items: [{ title: "Roadster Men Cotton Shirt", price: 699, mrp: 1499, discount: "53% off", url: "https://www.myntra.com/shirts/1" }]
                  })
                }
              ]
            }
          })}`
        ].join("\n");
        return new Response(sse, { status: 200, headers: { "Content-Type": "text/event-stream" } });
      }
      if (body.params?.name === "get-dataset-items") {
        return Response.json({
          jsonrpc: "2.0",
          id: body.id,
          result: {
            structuredContent: [
              { title: "Roadster Men Cotton Shirt", price: 699, mrp: 1499, discount: "53% off", url: "https://www.myntra.com/shirts/1" }
            ]
          }
        });
      }
    }
    if (u.includes("api.apify.com/v2/acts/") && u.includes("/run-sync-get-dataset-items")) {
      restRunCalls++;
      return Response.json([{ title: "Meesho Kurta", price: 349, url: "https://www.meesho.com/kurta/1" }]);
    }
    throw new Error(`Unexpected URL ${u}`);
  };

  const client = createApifyClient({
    env: { APIFY_API_TOKEN: "apify_api_supersecret123" },
    fetchImpl: mockFetch,
    sleepFn: async () => {},
    nowProvider
  });

  assert.equal(client.isConfigured(), true);
  const searchRes = await client.searchActors({ search: "myntra" });
  assert.equal(searchRes.ok, true);

  // MCP call retries on 503 and parses SSE payload cleanly
  const myntraRes = await client.runActorAndGetDataset({
    platformKey: "myntra",
    actorId: "codingfrontend/myntra-product-search-scraper",
    actorApiId: "kC006HbqwNy7lgmXG",
    input: { search: "cotton shirt" },
    useMcp: true
  });
  assert.equal(myntraRes.ok, true);
  assert.equal(myntraRes.items.length, 1);
  assert.equal(myntraRes.items[0].price, 699);

  // REST sync dataset path
  const meeshoRes = await client.runActorAndGetDataset({
    platformKey: "meesho",
    actorId: "axlymxp/meesho-search-category-scraper",
    actorApiId: "OUn9fdPuYO07xcr9i",
    input: { search: "kurta" },
    useMcp: false
  });
  assert.equal(meeshoRes.ok, true);
  assert.equal(meeshoRes.items[0].price, 349);
  assert.equal(restRunCalls, 1);

  // Secret redaction removes Apify token even if leaked in error text
  const redacted = redactSecrets(
    "Error calling https://api.apify.com/v2/acts?token=apify_api_supersecret123 with Bearer apify_api_supersecret123",
    { APIFY_API_TOKEN: "apify_api_supersecret123" }
  );
  assert.equal(redacted.includes("apify_api_supersecret123"), false);

  // Unsupported actor & rate-limit handling
  const unsupportedRes = await client.runActorAndGetDataset({ platformKey: "unknown" });
  assert.equal(unsupportedRes.ok, false);
  assert.equal(unsupportedRes.error, "UNSUPPORTED_ACTOR");

  const limitedClient = createApifyClient({
    env: { APIFY_API_TOKEN: "apify_api_supersecret123" },
    fetchImpl: mockFetch,
    sleepFn: async () => {},
    rateLimiter: { check: () => ({ allowed: false, retryAfterMs: 1500 }) },
    nowProvider
  });
  const limitedRes = await limitedClient.runActorAndGetDataset({
    platformKey: "amazon",
    actorId: "automation-lab/amazon-scraper",
    input: { searchQueries: ["phone"] }
  });
  assert.equal(limitedRes.ok, false);
  assert.equal(limitedRes.error, "RATE_LIMITED");
});

test("Primary 8 Actors + modular Partner APIs cover Amazon, Myntra+Meesho, honest QuickCommerce/Flipkart, Google Places, SeatSeller, and Rail API", async () => {
  const actorDatasets = {
    "junglee/free-amazon-product-scraper": [
      { title: "Sony WH-1000XM5 Headphones", asin: "B09XS7JWHH", price: { value: 26990, currency: "₹" }, listPrice: { value: 34990, currency: "₹" }, stars: 4.5, reviewsCount: 1200, inStock: true, url: "https://www.amazon.in/dp/B09XS7JWHH" }
    ],
    "khadinakbar/myntra-product-scraper": [
      { name: "Roadster Cotton Casual Shirt", price: 799, mrp: 1599, rating: 4.3, ratingCount: 510, inStock: true, productUrl: "https://www.myntra.com/shirts/roadster/1" }
    ],
    "krazee_kaushik/meesho-search-results-scraper": [
      {
        name: "Roadster Cotton Casual Shirt",
        price: 549,
        original_price: 999,
        product_id: "976izs",
        slug: "roadster-cotton-casual-shirt",
        catalog_reviews_summary: { average_rating: 4.1, review_count: 180 },
        inStock: true
      }
    ],
    "compass/crawler-google-places": [
      { title: "PVR Grand Mall Velachery", categoryName: "Movie theater", address: "Velachery, Chennai", city: "Chennai", totalScore: 4.4, reviewsCount: 3200, url: "https://maps.google.com/?cid=1" }
    ],
    "apify/google-search-scraper": [
      {
        organicResults: [
          { title: "Viduthalai Part 2 - BookMyShow Chennai", description: "Tamil movie in Chennai", url: "https://in.bookmyshow.com/chennai/movies/viduthalai-2" },
          { title: "12007 Shatabdi Express Chennai to Bangalore Timetable", description: "06:00 10:50", url: "https://www.irctc.co.in/nget/train-search" }
        ]
      }
    ]
  };
  const apiIdToDatasetKey = {
    XVDTQc4a7MDTqSTMJ: "junglee/free-amazon-product-scraper",
    gEADiPFws7HWrXXtW: "khadinakbar/myntra-product-scraper",
    kC006HbqwNy7lgmXG: "khadinakbar/myntra-product-scraper",
    BChHKTwFG4UNupFkt: "krazee_kaushik/meesho-search-results-scraper",
    OUn9fdPuYO07xcr9i: "krazee_kaushik/meesho-search-results-scraper",
    nwua9Gu5YrADL7ZDj: "compass/crawler-google-places",
    nFJndFXA5zjCTuudP: "apify/google-search-scraper"
  };

  const mockFetch = async (url, options = {}) => {
    const u = String(url);
    if (u.includes("affiliate-api.flipkart.net")) {
      return Response.json({
        products: [
          {
            productBaseInfoV1: {
              title: "Sony WH-1000XM5 Headphones",
              flipkartSellingPrice: { amount: 25990, currency: "INR" },
              maximumRetailPrice: { amount: 34990 },
              inStock: true,
              productUrl: "https://www.flipkart.com/sony-wh1000xm5/p/itm1"
            }
          }
        ]
      });
    }
    if (u.includes("redbus.partner.test/availabletrips")) {
      return Response.json({
        availableTrips: [
          { id: "1001", travels: "IntrCity SmartBus", busType: "AC Sleeper (2+1)", departureTime: "1350", arrivalTime: "360", duration: "7h 00m", fares: [899], availableSeats: 16, AC: "true", sleeper: "true", seater: "false" }
        ]
      });
    }
    if (u.includes("rail.partner.test/trains/betweenStations")) {
      return Response.json({
        trains: [
          { trainNumber: "12007", trainName: "Shatabdi Express", from: "MAS", to: "SBC", departureTime: "06:00", arrivalTime: "10:50", duration: "4h 50m", classes: ["CC", "EC"], availabilityStatus: "AVAILABLE 38" }
        ]
      });
    }
    if (u === "https://mcp.apify.com") {
      const body = JSON.parse(options.body);
      if (body.params?.name === "call-actor") {
        const actor = body.params.arguments?.actor;
        const items = actorDatasets[actor] || [];
        return Response.json({
          jsonrpc: "2.0",
          id: body.id,
          result: { structuredContent: { runId: "r1", datasetId: "d1", items } }
        });
      }
    }
    const restMatch = u.match(/api\.apify\.com\/v2\/acts\/([^/]+)\/run-sync-get-dataset-items/);
    if (restMatch) {
      const rawActor = decodeURIComponent(restMatch[1]).replace(/~/g, "/");
      const datasetKey = apiIdToDatasetKey[rawActor] || rawActor;
      return Response.json(actorDatasets[datasetKey] || []);
    }
    throw new Error(`Unexpected fetch URL: ${u}`);
  };

  assert.equal(getApifyPlatformConfig("amazon")?.primary?.actorId, "junglee/free-amazon-product-scraper");
  assert.equal(getApifyPlatformConfig("flipkart")?.disabled, true);
  assert.equal(getApifyPlatformConfig("blinkit")?.disabled, true);
  assert.equal(getApifyPlatformConfig("zepto")?.disabled, true);

  const kvBacking = new Map();
  const mockKv = {
    async get(k, opts) {
      const v = kvBacking.get(k);
      return !v ? null : opts?.type === "json" ? JSON.parse(v) : v;
    },
    async put(k, v) { kvBacking.set(k, v); }
  };

  const tools = createCommerceTravelTools({
    fetchImpl: mockFetch,
    env: {
      APIFY_API_TOKEN: "apify_api_testtoken",
      USER_PREFERENCES_KV: mockKv,
      FLIPKART_AFFILIATE_ID: "fk-id",
      FLIPKART_AFFILIATE_TOKEN: "fk-tok",
      REDBUS_API_URL: "https://redbus.partner.test",
      REDBUS_API_KEY: "rb-key",
      RAIL_API_BASE_URL: "https://rail.partner.test",
      RAIL_API_KEY: "rail-key"
    },
    nowProvider,
    webSearchTool: {
      function: async ({ query = "" }) => {
        if (/myntra/i.test(query)) {
          return {
            ok: true,
            results: [
              {
                title: "Roadster Cotton Casual Shirt - Myntra",
                snippet: "Price ₹799",
                url: "https://www.myntra.com/shirts/roadster/1"
              }
            ]
          };
        }
        if (/meesho/i.test(query)) {
          return {
            ok: true,
            results: [
              {
                title: "Roadster Cotton Casual Shirt - Meesho",
                snippet: "Price ₹549",
                url: "https://www.meesho.com/roadster-cotton-casual-shirt/p/976izs"
              }
            ]
          };
        }
        return { ok: true, results: [] };
      }
    },
    preferenceStore: createPreferenceStore({ nowProvider })
  });
  const byName = new Map(tools.map((t) => [t.name, t]));

  // 1. Amazon (junglee/free-amazon-product-scraper) + Flipkart Affiliate comparison
  const audioCmp = await byName.get("compareProductPrices").function({
    query: "Sony WH-1000XM5 Headphones",
    platforms: ["amazon", "flipkart"]
  });
  assert.equal(audioCmp.ok, true);
  assert.equal(audioCmp.lowestVerifiedPrice.platform, "Flipkart");
  assert.equal(audioCmp.lowestVerifiedPrice.productPrice, 25990);
  assert.equal(audioCmp.highestDiscountOffer.discountPercent, 26);

  // 2. Myntra + Meesho comparison & routing
  assert.deepEqual(detectClearTier2ToolNames("Compare this shirt on Myntra and Meesho"), ["compareProductPrices"]);
  assert.deepEqual(detectClearTier2ToolNames("Search kurta on Myntra"), ["searchMyntraProducts"]);
  assert.deepEqual(detectClearTier2ToolNames("Search sarees on Meesho"), ["searchMeeshoProducts"]);

  const fashionCmp = await byName.get("compareProductPrices").function({
    query: "Roadster Cotton Casual Shirt",
    platforms: ["myntra", "meesho"]
  });
  assert.equal(fashionCmp.ok, true);
  assert.equal(fashionCmp.lowestVerifiedPrice.platform, "Meesho");
  assert.equal(fashionCmp.lowestVerifiedPrice.productPrice, 549);

  // 3. Quick commerce without Partner APIs returns honest missingProvider instead of scraping
  const qcCmp = await byName.get("compareGroceryPrices").function({
    query: "Amul Taaza Milk 500 ml",
    location: "Adyar, Chennai",
    pincode: "600020"
  });
  assert.equal(qcCmp.ok, true);
  assert.equal(qcCmp.missingProvider, true);
  assert.equal(qcCmp.lowestVerifiedPrice, null);

  // 4. Google Places for theatres & Google Search for movie discovery (liveShowtimesSupported: false)
  const moviesRes = await byName.get("searchMovies").function({ city: "Chennai", date: "tomorrow" });
  assert.equal(moviesRes.ok, true);
  assert.equal(moviesRes.liveShowtimesSupported, false);
  assert.equal(moviesRes.movies[0].title, "Viduthalai Part 2");

  const theatresRes = await byName.get("searchTheatres").function({ city: "Chennai", date: "tomorrow" });
  assert.equal(theatresRes.ok, true);
  assert.equal(theatresRes.liveShowtimesSupported, false);
  assert.equal(theatresRes.theatres[0].name, "PVR Grand Mall Velachery");

  // 5. SeatSeller Buses with night departureWindow & AC Sleeper filter
  const busRes = await byName.get("searchBuses").function({
    fromCity: "Chennai",
    toCity: "Bangalore",
    date: "tomorrow",
    busType: "AC Sleeper",
    departureWindow: "night"
  });
  assert.equal(busRes.ok, true);
  assert.equal(busRes.buses.length, 1);
  assert.equal(busRes.buses[0].operator, "IntrCity SmartBus");

  // 6. Rail Partner Trains
  const trainRes = await byName.get("searchTrains").function({
    source: "Chennai",
    destination: "Bangalore",
    date: "tomorrow"
  });
  assert.equal(trainRes.ok, true);
  assert.equal(trainRes.trains[0].trainNumber, "12007");
  assert.equal(trainRes.trains[0].trainName, "Shatabdi Express");
});

test("KV priceHistoryStore enforces hasHistory=false on single snapshot, true on 2+ distinct timestamps, and worker exposes /price-history + scheduled()", async () => {
  const kvBacking = new Map();
  const mockKv = {
    async get(k, opts) {
      const v = kvBacking.get(k);
      return !v ? null : opts?.type === "json" ? JSON.parse(v) : v;
    },
    async put(k, v) { kvBacking.set(k, v); }
  };

  let currentTs = new Date("2026-12-06T10:00:00.000Z");
  const historyStore = createPriceHistoryStore({ kv: mockKv, nowProvider: () => currentTs });

  // Single snapshot -> hasHistory MUST be false
  const snap1 = await historyStore.recordPricePoint({
    query: "iPhone 16 128 GB",
    domain: "shopping",
    platform: "Flipkart",
    price: 72900
  });
  assert.equal(snap1.hasHistory, false);
  assert.equal(snap1.previousPrice, null);
  assert.equal(snap1.currentPrice, 72900);

  // Second snapshot at distinct timestamp -> hasHistory becomes true
  currentTs = new Date("2026-12-07T10:00:00.000Z");
  const snap2 = await historyStore.recordPricePoint({
    query: "iPhone 16 128 GB",
    domain: "shopping",
    platform: "Amazon India",
    price: 69900
  });
  assert.equal(snap2.hasHistory, true);
  assert.equal(snap2.previousPrice, 72900);
  assert.equal(snap2.currentPrice, 69900);
  assert.equal(snap2.priceDifference, -3000);

  // Worker endpoints GET /price-history & POST /price-history/track & scheduled()
  const worker = createWorkerHandler({
    nowProvider: () => currentTs,
    fetchImpl: async (url, options = {}) => {
      const u = String(url);
      if (u === "https://mcp.apify.com") {
        const body = JSON.parse(options.body);
        return Response.json({
          jsonrpc: "2.0",
          id: body.id,
          result: {
            structuredContent: {
              runId: "r-cron",
              datasetId: "d-cron",
              items: [{ title: "iPhone 16 128 GB", price: 68900, inStock: true, url: "https://www.amazon.in/dp/1" }]
            }
          }
        });
      }
      if (u.includes("api.apify.com/v2/acts/") && u.includes("/run-sync-get-dataset-items")) {
        return Response.json([
          {
            title: "iPhone 16 128 GB",
            asin: "B0DGHZWBYB",
            price: { value: 68900, currency: "₹" },
            inStock: true,
            url: "https://www.amazon.in/dp/1"
          }
        ]);
      }
      return new Response("{}", { status: 200 });
    }
  });
  const env = {
    USER_PREFERENCES_KV: mockKv,
    APIFY_API_TOKEN: "apify_api_cron_secret",
    AI: { run: async () => ({ response: "ok" }) }
  };

  const trackRes = await worker.fetch(
    new Request("https://worker.test/price-history/track", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ query: "iPhone 16 128 GB", domain: "shopping", platforms: ["amazon"] })
    }),
    env
  );
  assert.equal(trackRes.status, 200);

  const histRes = await worker.fetch(
    new Request("https://worker.test/price-history?query=iPhone%2016%20128%20GB&domain=shopping"),
    env
  );
  assert.equal(histRes.status, 200);
  const histJson = await histRes.json();
  assert.equal(histJson.hasHistory, true);
  assert.equal(histJson.currentPrice, 69900);

  // Scheduled cron advances snapshot to 68900 via junglee/free-amazon-product-scraper
  currentTs = new Date("2026-12-08T00:00:00.000Z");
  const cronResult = await worker.scheduled({}, env, {});
  assert.equal(cronResult.ok, true);
  assert.equal(cronResult.checked, 1);
  assert.equal(cronResult.updated, 1);

  const afterCron = await (
    await worker.fetch(
      new Request("https://worker.test/price-history?query=iPhone%2016%20128%20GB&domain=shopping"),
      env
    )
  ).json();
  assert.equal(afterCron.points.length, 3);
  assert.equal(afterCron.currentPrice, 68900);

  assert.deepEqual(detectClearTier2ToolNames("Show price history for iPhone 16 128 GB"), ["getPriceHistory"]);
});

test("Model-code matching prevents WH-CH520 skew, quick commerce routes natural queries, and BookMyShow falls back to showtimesActor with city guard", async () => {
  // 1. Model-code matching excludes WH-CH520 and WF-1000XM5 when comparing WH-1000XM5
  const cmp = comparePrices(
    [
      {
        platform: "Amazon India",
        productName: "Sony WH-CH520 Wireless Bluetooth Headphones",
        productPrice: 3899,
        availability: "In Stock",
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
      },
      {
        platform: "Amazon India",
        productName: "Sony WF-1000XM5 Wireless Earbuds",
        productPrice: 19990,
        availability: "In Stock",
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
      },
      {
        platform: "Amazon India",
        productName: "Sony WH-1000XM5/B Wireless Noise Cancelling Headphones",
        productPrice: 26990,
        availability: "In Stock",
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
      },
      {
        platform: "Flipkart",
        productName: "Sony WH-1000XM5 Bluetooth Headset",
        productPrice: 23990,
        availability: "In Stock",
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
      }
    ],
    { query: "Sony WH-1000XM5 headphones", domain: "shopping", nowProvider }
  );
  assert.equal(cmp.lowestVerifiedPrice.platform, "Flipkart");
  assert.equal(cmp.lowestVerifiedPrice.productPrice, 23990);
  assert.equal(cmp.excludedMismatches.length, 2);

  // 2. Quick commerce routing handles natural phrasing without hijacking Zomato or recipes
  assert.deepEqual(
    detectClearTier2ToolNames("Find the cheapest Amul Taaza milk 500ml in Chennai 600020"),
    ["compareGroceryPrices"]
  );
  assert.deepEqual(
    detectClearTier2ToolNames("Find the cheapest milk nearby"),
    ["compareGroceryPrices"]
  );
  assert.deepEqual(
    detectClearTier2ToolNames("Order paneer butter masala on Zomato"),
    ["searchZomatoRestaurants"]
  );
  assert.equal(
    detectClearTier2ToolNames("Find a paneer recipe").includes("compareGroceryPrices"),
    false
  );

  // 3. Google Places finds Chennai cinemas honestly with liveShowtimesSupported=false
  const tools = createCommerceTravelTools({
    fetchImpl: async (url) => {
      const u = String(url);
      if (u.includes("nwua9Gu5YrADL7ZDj")) {
        return Response.json([
          {
            title: "Sathyam Cinemas",
            categoryName: "Cinema",
            address: "Royapettah, Chennai",
            city: "Chennai",
            totalScore: 4.6,
            reviewsCount: 5400,
            url: "https://maps.google.com/?cid=sathyam"
          }
        ]);
      }
      throw new Error(`Unexpected URL: ${u}`);
    },
    env: { APIFY_API_TOKEN: "apify_api_test" },
    nowProvider,
    webSearchTool: { function: async () => ({ ok: true, results: [] }) },
    preferenceStore: createPreferenceStore({ nowProvider })
  });
  const searchTheatresTool = tools.find((t) => t.name === "searchTheatres");
  const theatreRes = await searchTheatresTool.function({ city: "Chennai", date: "today" });
  assert.equal(theatreRes.ok, true);
  assert.equal(theatreRes.source, "compass/crawler-google-places");
  assert.equal(theatreRes.liveShowtimesSupported, false);
  assert.equal(theatreRes.theatres[0].name, "Sathyam Cinemas");

  // 4. Web fallback city guard rejects Mumbai snippets when searching Chennai
  const toolsWithWebFallback = createCommerceTravelTools({
    fetchImpl: async () => new Response("<html><title>BookMyShow</title></html>", { status: 200 }),
    env: {},
    nowProvider,
    webSearchTool: {
      function: async () => ({
        ok: true,
        source: "web",
        results: [
          {
            title: "Latest Movies in Mumbai - BookMyShow",
            snippet: "Book tickets for Mumbai cinemas",
            url: "https://in.bookmyshow.com/explore/movies-mumbai"
          },
          {
            title: "Coolie - BookMyShow Chennai",
            snippet: "Tamil movie tickets in Chennai",
            url: "https://in.bookmyshow.com/chennai/movies/coolie"
          }
        ]
      })
    },
    preferenceStore: createPreferenceStore({ nowProvider })
  });
  const searchMoviesWeb = toolsWithWebFallback.find((t) => t.name === "searchMovies");
  const webRes = await searchMoviesWeb.function({ city: "Chennai", date: "today" });
  assert.equal(webRes.movies.length, 1);
  assert.equal(webRes.movies[0].title, "Coolie");

  // 5. Meesho broken synthetic URLs are sanitized & real slug+product_id URLs constructed; merchant objects extracted
  const normalizedMeesho = normalizeEcommerceActorItems(
    [
      {
        name: "Cotton Kurti",
        price: 299,
        url: "https://www.meesho.com/product/124970818"
      },
      {
        name: "Printed Casual Shirt",
        price: 349,
        product_id: "976izs",
        slug: "printed-casual-shirt"
      }
    ],
    { platformName: "Meesho" }
  );
  assert.equal(
    normalizedMeesho[0].productUrl,
    "https://www.meesho.com/search?q=Cotton%20Kurti"
  );
  assert.equal(
    normalizedMeesho[1].productUrl,
    "https://www.meesho.com/printed-casual-shirt/p/976izs"
  );

  const normalizedAmazonObjSeller = normalizeEcommerceActorItems(
    [
      {
        title: "Apple iPhone 16 128 GB: 5G Mobile Phone",
        price: 76990,
        seller: { name: "Appario Retail" },
        url: "https://www.amazon.in/dp/B0DGHZWBYB"
      }
    ],
    { platformName: "Amazon India" }
  );
  assert.equal(normalizedAmazonObjSeller[0].merchant, "Appario Retail");
  assert.equal(normalizedAmazonObjSeller[0].quantity, null);

  // 6. OUT_OF_STOCK underscore handling, model tier filtering (iPhone 16 vs Pro/Plus), and accessory exclusion
  const iphoneCmp = comparePrices(
    [
      {
        platform: "Amazon India",
        productName: "Apple iPhone 16 128 GB: 5G Mobile Phone",
        productPrice: 76990,
        availability: "In Stock",
        verificationStatus: "LIVE_VERIFIED"
      },
      {
        platform: "Flipkart",
        productName: "Apple iPhone 16 Plus (Black, 128 GB)",
        productPrice: 79900,
        availability: "IN_STOCK",
        verificationStatus: "LIVE_VERIFIED"
      },
      {
        platform: "Flipkart",
        productName: "Apple iPhone 16 Pro (White Titanium, 128 GB)",
        productPrice: 109900,
        availability: "OUT_OF_STOCK",
        verificationStatus: "LIVE_VERIFIED"
      },
      {
        platform: "Flipkart",
        productName: "Back Cover for Apple iPhone 16 128 GB",
        productPrice: 299,
        availability: "IN_STOCK",
        verificationStatus: "LIVE_VERIFIED"
      }
    ],
    { query: "iPhone 16 128 GB" }
  );
  assert.equal(iphoneCmp.items.length, 1);
  assert.equal(iphoneCmp.items[0].productPrice, 76990);
  assert.equal(iphoneCmp.excludedMismatches.length, 3);
  assert.equal(
    iphoneCmp.excludedMismatches.find((m) => m.productName.includes("Pro"))?.inStock,
    false
  );

  // 7. Single-platform Amazon (junglee/free-amazon-product-scraper) & honest missing-provider Blinkit
  const singlePlatTools = createCommerceTravelTools({
    fetchImpl: async (url) => {
      const u = String(url);
      if (u.includes("XVDTQc4a7MDTqSTMJ")) {
        return Response.json([
          {
            title: "Sony WH-1000XM5 Headphones",
            asin: "B09XS7JWHH",
            price: { value: 22999, currency: "₹" },
            listPrice: { value: 34990, currency: "₹" },
            inStock: true,
            url: "https://www.amazon.in/dp/B09XS7JWHH"
          }
        ]);
      }
      throw new Error(`Unexpected URL: ${u}`);
    },
    env: { APIFY_API_TOKEN: "apify_api_test" },
    nowProvider,
    webSearchTool: { function: async () => ({ ok: true, results: [] }) },
    preferenceStore: createPreferenceStore({ nowProvider })
  });
  const singleAmz = await singlePlatTools.find((t) => t.name === "searchAmazonProducts").function({
    query: "Sony WH-1000XM5"
  });
  assert.equal(singleAmz.ok, true);
  assert.ok(singleAmz.richPayload?.priceComparison);
  assert.equal(singleAmz.richPayload.priceComparison.lowestVerifiedPrice.productPrice, 22999);

  const singleBlinkit = await singlePlatTools.find((t) => t.name === "searchBlinkitProducts").function({
    query: "Amul Taaza milk 500 ml",
    location: "Chennai 600020"
  });
  assert.equal(singleBlinkit.ok, true);
  assert.equal(singleBlinkit.missingProvider, true);
  assert.equal(singleBlinkit.verificationStatus, "UNAVAILABLE");

  // 8. Meesho krazee_kaushik min_product_price + IRCTC jungle_synthesizer snake_case + availability array
  const meeshoKrazee = normalizeEcommerceActorItems(
    [
      {
        name: "Women Rayon Alisha Fabulous Kurtis",
        min_product_price: 254,
        min_catalog_price: 254,
        max_product_discount: 12,
        original_price: 288,
        product_id: "531sbx",
        slug: "womens-rayon-gold-printed-straight-kurti"
      }
    ],
    { platformName: "Meesho" }
  );
  assert.equal(meeshoKrazee[0].productPrice, 254);
  assert.equal(meeshoKrazee[0].mrp, 288);
  assert.equal(meeshoKrazee[0].discountPercent, 12);
  assert.equal(meeshoKrazee[0].verificationStatus, "LIVE_VERIFIED");
  assert.equal(
    meeshoKrazee[0].productUrl,
    "https://www.meesho.com/womens-rayon-gold-printed-straight-kurti/p/531sbx"
  );

  const irctcSnake = normalizeTrainActorItems(
    [
      {
        train_number: "12007",
        train_name: "SHATABDI EXPRESS",
        from_code: "MAS",
        to_code: "SBC",
        departure_time: "06:00",
        arrival_time: "10:50",
        duration_minutes: 290,
        classes_available: ["CC", "EC"],
        fare_by_class: { CC: 965, EC: 1850 },
        availability: [
          { travel_class: "CC", quota: "GN", status_display: "Avail 38", fare_inr: 965 },
          { travel_class: "EC", quota: "GN", status_display: "WL 4", fare_inr: 1850 }
        ],
        source_url: "https://erail.in/rail/getTrains.aspx?Station_From=MAS&Station_To=SBC"
      }
    ],
    { source: "MAS", destination: "SBC" }
  );
  assert.equal(irctcSnake[0].departureTime, "06:00");
  assert.equal(irctcSnake[0].arrivalTime, "10:50");
  assert.equal(irctcSnake[0].duration, "4h 50m");
  assert.equal(irctcSnake[0].fare, 965);
  assert.equal(irctcSnake[0].fareRange, "₹965 – ₹1850");
  assert.ok(!irctcSnake[0].availabilityStatus.includes("[object Object]"));
  assert.ok(irctcSnake[0].availabilityStatus.includes("CC: Avail 38"));

  // 9. Brand/model/product-type mismatch guards (Nord CE6 vs iPhone 16, bAot/3BAAN vs boAt Airdopes 141, Fat Spread vs Amul butter)
  const sponsoredPhoneCmp = comparePrices(
    [
      {
        platform: "Amazon India",
        productName: "Nord CE6 | 8GB+128GB | Pitch Black",
        brand: "OnePlus",
        productPrice: 38999,
        availability: "In Stock",
        verificationStatus: "LIVE_VERIFIED"
      },
      {
        platform: "Amazon India",
        productName: "iPhone 16 128 GB: 5G Mobile Phone; Black",
        brand: "Apple",
        productPrice: 76990,
        availability: "In Stock",
        verificationStatus: "LIVE_VERIFIED"
      }
    ],
    { query: "iPhone 16 128 GB" }
  );
  assert.equal(sponsoredPhoneCmp.items.length, 1);
  assert.equal(sponsoredPhoneCmp.lowestVerifiedPrice.productPrice, 76990);
  assert.equal(sponsoredPhoneCmp.excludedMismatches.length, 1);

  const boatCmp = comparePrices(
    [
      {
        platform: "Flipkart",
        productName: "bAot EarBuds Comes with 60 Hours Playtime",
        productPrice: 699,
        availability: "In Stock",
        verificationStatus: "LIVE_VERIFIED"
      },
      {
        platform: "Flipkart",
        productName: "boAt Airdopes 219, 40H Battery",
        productPrice: 899,
        availability: "In Stock",
        verificationStatus: "LIVE_VERIFIED"
      },
      {
        platform: "Flipkart",
        productName: "boAt Airdopes 141 Gen 2, 4 Mics ENx Tech",
        productPrice: 799,
        availability: "In Stock",
        verificationStatus: "LIVE_VERIFIED"
      }
    ],
    { query: "boAt Airdopes 141" }
  );
  assert.equal(boatCmp.items.length, 1);
  assert.equal(boatCmp.lowestVerifiedPrice.productPrice, 799);

  const butterCmp = comparePrices(
    [
      {
        platform: "Zepto",
        brand: "Amul",
        productName: "Delicious Fat Spread - Cholesterol Free",
        quantity: "100 g",
        productPrice: 25,
        availability: "In Stock",
        verificationStatus: "LIVE_VERIFIED"
      },
      {
        platform: "Swiggy Instamart",
        brand: "Amul",
        productName: "Pasteurised Butter",
        quantity: "100 g",
        productPrice: 66,
        availability: "In Stock",
        verificationStatus: "LIVE_VERIFIED"
      }
    ],
    { query: "Amul butter 100g" }
  );
  assert.equal(butterCmp.items.length, 1);
  assert.equal(butterCmp.lowestVerifiedPrice.productPrice, 66);
});





