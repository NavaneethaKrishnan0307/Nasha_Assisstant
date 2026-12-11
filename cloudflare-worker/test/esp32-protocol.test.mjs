import test from "node:test";
import assert from "node:assert/strict";
import {
  buildDisplayFromRichPayload,
  buildDisplayMessage,
  buildErrorDisplay,
  formatDisplayPrice,
  paginateResults
} from "../src/services/esp32Protocol.js";
import { cleanReplyText } from "../src/utils.js";
import { extractRichPayloadFromToolOutputs } from "../src/services/verification.js";

test("rich payload extractor preserves reviews from tool outputs", () => {
  const extracted = extractRichPayloadFromToolOutputs([
    {
      name: "getProductReviews",
      output: {
        richPayload: {
          reviews: {
            platform: "Amazon India",
            positives: [{ rating: 5, title: "Great", text: "Loved it" }],
            negatives: []
          }
        }
      }
    }
  ]);
  assert.equal(extracted.reviews.platform, "Amazon India");
  assert.equal(extracted.reviews.positives[0].title, "Great");
});

test("rich payload extractor preserves cartSummary from tool outputs", () => {
  const extracted = extractRichPayloadFromToolOutputs([
    {
      name: "prepareQuickCommercePurchase",
      output: {
        richPayload: {
          cartSummary: { items: [{ name: "Amul Gold", price: 38 }], totalText: "To pay ₹38" },
          priceComparison: { items: [] }
        }
      }
    }
  ]);
  assert.equal(extracted.cartSummary.totalText, "To pay ₹38");
  assert.equal(extracted.cartSummary.items[0].name, "Amul Gold");
});

test("cleanReplyText strips channel tokens and HTML from replies", () => {
  assert.equal(
    cleanReplyText("<|channel|>thought <channel|>The price is 800 rupees.<br>Enjoy!"),
    "The price is 800 rupees. Enjoy!"
  );
  assert.equal(cleanReplyText("Hello <b>world</b>"), "Hello world");
});

test("formatDisplayPrice normalizes numbers and strings", () => {
  assert.equal(formatDisplayPrice(499), "₹499");
  assert.equal(formatDisplayPrice(27.5), "₹27.50");
  assert.equal(formatDisplayPrice("₹340"), "₹340");
  assert.equal(formatDisplayPrice("340"), "₹340");
  assert.equal(formatDisplayPrice(null), null);
  assert.equal(formatDisplayPrice(0), null);
});

test("price comparison maps to product_results with pagination", () => {
  const items = Array.from({ length: 9 }, (_, i) => ({
    productName: `Milk ${i}`,
    productPrice: 27 + i,
    mrp: 30 + i,
    platform: "Zepto",
    availability: "In Stock",
    quantity: "500 ml"
  }));
  const display = buildDisplayFromRichPayload(
    { priceComparison: { domain: "quick_commerce", items } },
    { speech: "Found milk", expression: "speaking", requestId: "req-1" }
  );
  assert.equal(display.type, "product_results");
  assert.equal(display.status, "success");
  assert.equal(display.requestId, "req-1");
  assert.equal(display.results.length, 9);
  assert.equal(display.results[0].price, "₹27");
  assert.equal(display.results[0].platform, "Zepto");
  assert.deepEqual(display.pagination, { page: 0, totalPages: 3, hasMore: true, nextPage: 1 });

  const page2 = paginateResults(items.map((i) => ({ name: i.productName, price: i.productPrice })), 2);
  assert.equal(page2.results.length, 1);
  assert.equal(page2.pagination.hasMore, false);
});

test("trains, buses, movies and booking map to their display types", () => {
  const trains = buildDisplayFromRichPayload({
    trains: [{ trainNumber: "12635", trainName: "Vaigai SF Exp", fareRange: "₹340 - ₹900", departureTime: "13:15", arrivalTime: "20:30", availableClasses: ["SL", "3A"], availabilityStatus: "AVL 42" }]
  }, { speech: "trains", requestId: "r2" });
  assert.equal(trains.type, "train_results");
  assert.equal(trains.results[0].name, "12635 • Vaigai SF Exp");
  assert.equal(trains.results[0].price, "₹340 - ₹900");
  assert.match(trains.results[0].detail, /13:15 → 20:30/);

  const buses = buildDisplayFromRichPayload({
    buses: [{ operator: "zingbus plus", busType: "A/C Sleeper", fare: 855, departureTime: "21:40", arrivalTime: "06:30", availableSeats: 10 }]
  }, { speech: "bus", requestId: "r3" });
  assert.equal(buses.type, "bus_results");
  assert.equal(buses.results[0].price, "₹855");
  assert.equal(buses.results[0].availability, "10 seats");

  const movies = buildDisplayFromRichPayload({
    theatres: [{ theatreId: "t1", name: "PVR Phoenix", chain: "PVR", locality: "Velachery", showtimes: ["11:30", "18:00"] }]
  }, { speech: "movies", requestId: "r4" });
  assert.equal(movies.type, "movie_results");
  assert.match(movies.results[0].availability, /11:30/);

  const booking = buildDisplayFromRichPayload({
    bookingSummary: { movieName: "Pushpa 2", provider: "BookMyShow", totalAmount: 600, status: "CONFIRMED" }
  }, { speech: "booked", requestId: "r5" });
  assert.equal(booking.type, "booking_confirmation");
  assert.equal(booking.results[0].price, "₹600");
});

test("empty and error displays carry status + expression, never results", () => {
  const empty = buildDisplayMessage({ type: "product_results", title: "Grocery", results: [], speech: "none", requestId: "r6" });
  assert.equal(empty.status, "empty");
  assert.deepEqual(empty.results, []);

  const err = buildErrorDisplay({ requestId: "r7", error: "network down" });
  assert.equal(err.type, "error");
  assert.equal(err.status, "error");
  assert.equal(err.expression, "sad");
  assert.equal(err.speech, "network down");
});

test("display payload never contains credential-like fields", () => {
  const display = buildDisplayFromRichPayload(
    {
      priceComparison: {
        domain: "shopping",
        items: [{ productName: "Phone", productPrice: 15000, platform: "Amazon", availability: "In Stock", productUrl: "https://example.test/x?token=secret" }]
      }
    },
    { speech: "hi", requestId: "r8" }
  );
  const serialized = JSON.stringify(display);
  assert.ok(!serialized.includes("secret"), "no URLs/tokens should leak into ESP32 payloads");
  assert.ok(!("productUrl" in display.results[0]));
});
