import test from "node:test";
import assert from "node:assert/strict";
import { createPreferenceStore } from "../src/preferenceStore.js";
import { fetchFeedBItems, getFeedBConfig } from "../src/services/feedBClient.js";
import { createCommerceTravelTools } from "../src/tools/commerceTravelTools.js";
import { buildFallbackToolArgs, detectClearTier2ToolNames } from "../src/router.js";

const nowProvider = () => new Date("2026-12-11T10:00:00.000Z");

const FEED_ITEMS = {
  amazon: [{ name: "Test Earbuds Pro", price: 1099, mrp: 1999, url: "https://www.amazon.in/dp/x", inStock: true }],
  flipkart: [{ name: "Test Earbuds Pro", price: 999, mrp: 1999, url: "https://www.flipkart.com/p/x", inStock: true }],
  meesho: [{ name: "Test Kurti", price: 249, mrp: 499, url: "https://www.meesho.com/p/x", inStock: true }],
  myntra: [{ name: "Test Brand T-shirt", price: 592, mrp: 1799, url: "https://www.myntra.com/p/x", inStock: true }],
  zomato: [{ name: "As Is Cafe", price: 1100, variant: "Cafe, Continental", url: "https://www.zomato.com/x", inStock: true }],
  redbus: [{ name: "zingbus plus", price: 855, variant: "21:40 - 06:30", url: "https://www.redbus.in/x", inStock: true }],
  irctc: [{ name: "VAIGAI SF EXP (12635)", price: null, variant: "13:15 | CHENNAI EGMORE", url: "https://www.irctc.co.in/nget/train-search", inStock: true }],
  district: [{ name: "Pushpa 2", price: null, url: "https://www.district.in/movies/pushpa-2", inStock: true }],
  swiggy: [{ name: "Chicken Biriyani", price: 330, url: "https://www.swiggy.com/search?query=chicken+biryani", inStock: true }],
  zepto: [{ name: "Amul Gold Special Fresh Milk | Pouch", price: 38, quantity: "500 ml", url: "https://zepto.com/search?query=x", inStock: true }]
};

function mockFetch(url, opts = {}) {
  const u = String(url);
  if (u.includes("feed.test/reviews")) {
    return Promise.resolve(
      new Response(
        JSON.stringify({
          ok: true,
          positives: [{ rating: 5, title: "Great sound", text: "Loved the earbuds" }],
          negatives: [{ rating: 1, title: "Poor battery", text: "Battery drains fast" }],
          url: "https://www.amazon.in/dp/B0TEST",
          collectedAt: "2026-12-11T10:00:00.000Z"
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      )
    );
  }
  if (u.includes("feed.test/orders")) {
    let platform = "redbus";
    try {
      platform = JSON.parse(opts.body || "{}").platform || platform;
    } catch {}
    if (platform === "amazon") {
      return Promise.resolve(
        new Response(
          JSON.stringify({
            ok: false,
            status: "LOGIN_REQUIRED",
            message: "Please sign in to Amazon India once in the Feed-B browser (py login.py amazon), then I can list your bookings.",
            loginUrl: "https://www.amazon.in/ap/signin"
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        )
      );
    }
    return Promise.resolve(
      new Response(
        JSON.stringify({
          ok: true,
          status: "OK",
          bookings: [
            { ref: "TB12345678", title: "ATS Travels Chennai to Salem", status: "Upcoming", cancelAvailable: true }
          ],
          ordersUrl: "https://www.redbus.in/mybookings"
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      )
    );
  }
  if (u.includes("feed.test/cancel")) {
    let ref = "TB12345678";
    try {
      ref = JSON.parse(opts.body || "{}").bookingRef || ref;
    } catch {}
    return Promise.resolve(
      new Response(
        JSON.stringify({
          ok: true,
          status: "CANCELLED",
          bookingRef: ref,
          confirmationText: "Your booking has been cancelled successfully. Refund initiated."
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      )
    );
  }
  if (u.includes("feed.test/showtimes")) {
    return Promise.resolve(
      new Response(
        JSON.stringify({
          ok: true,
          theatres: [
            {
              theatre: "PVR Sathyam, Royapettah, Chennai",
              theatreUrl: "https://www.district.in/movies/pvr-sathyam-CD1",
              shows: [
                { movie: "Makkal Kaavalan", language: "Tamil", format: "2D", times: ["09:00 AM", "12:50 PM"] }
              ]
            }
          ],
          collectedAt: "2026-12-11T10:00:00.000Z"
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      )
    );
  }
  if (u.includes("feed.test/movie-seatmap")) {
    return Promise.resolve(
      new Response(
        JSON.stringify({
          ok: true,
          seats: [
            { row: "L", seatNumber: "L3", column: 3, category: "Executive", price: 183, status: "AVAILABLE" },
            { row: "L", seatNumber: "L5", column: 5, category: "Executive", price: 183, status: "OCCUPIED" }
          ],
          screenshotBase64: "ZmFrZS1zaG90",
          screenshotMime: "image/jpeg",
          theatreName: "PVR Sathyam, Royapettah, Chennai",
          movieName: "Makkal Kaavalan",
          showtime: "09:00 AM",
          url: "https://www.district.in/movies/seat-layout/x",
          collectedAt: "2026-12-11T10:00:00.000Z"
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      )
    );
  }
  if (u.includes("feed.test/seatmap")) {
    return Promise.resolve(
      new Response(
        JSON.stringify({
          ok: true,
          operator: "ATS Travels",
          tripId: "55986709",
          seats: [
            { seatNumber: "4W", deck: "LOWER", isSleeper: false, ladiesSeat: false, price: 450, status: "AVAILABLE", row: 0, column: 1 },
            { seatNumber: "2W", deck: "LOWER", isSleeper: false, ladiesSeat: false, price: 450, status: "OCCUPIED", row: 0, column: 0 }
          ],
          screenshotBase64: "ZmFrZS1zY3JlZW5zaG90",
          screenshotMime: "image/jpeg",
          collectedAt: "2026-12-11T10:00:00.000Z"
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      )
    );
  }
  if (u.includes("feed.test/cart/add")) {
    let platform = "zepto";
    try {
      platform = JSON.parse(opts.body || "{}").platform || platform;
    } catch {}
    const addedByPlatform = {
      amazon: { name: "Test Earbuds Pro", price: 1099 },
      zepto: { name: "Amul Gold Special Fresh Milk | Pouch", price: 38 }
    };
    const added = addedByPlatform[platform] || addedByPlatform.zepto;
    return Promise.resolve(
      new Response(
        JSON.stringify({
          ok: true,
          added,
          totalText: platform === "amazon" ? "Cart subtotal: ₹1,099.00" : "To pay ₹38",
          cartUrl: platform === "amazon" ? "https://www.amazon.in/cart" : "https://zepto.com/cart",
          collectedAt: "2026-12-11T10:00:00.000Z"
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      )
    );
  }
  if (u.includes("feed.test/search")) {
    const platform = new URL(u).searchParams.get("platform");
    const items = FEED_ITEMS[platform] || [];
    return Promise.resolve(
      new Response(JSON.stringify({ ok: true, items, collectedAt: "2026-12-11T10:00:00.000Z" }), {
        status: 200,
        headers: { "Content-Type": "application/json" }
      })
    );
  }
  return Promise.reject(new Error(`Unexpected URL: ${u}`));
}

function buildTools() {
  const tools = createCommerceTravelTools({
    fetchImpl: mockFetch,
    env: {
      FEED_B_URL: "https://feed.test/search",
      FEED_B_API_KEY: "test-feed-key"
    },
    nowProvider,
    preferenceStore: createPreferenceStore({ nowProvider })
  });
  return new Map(tools.map((t) => [t.name, t]));
}

test("Feed-B client is inert without config", async () => {
  assert.equal(getFeedBConfig({}).configured, false);
  let calls = 0;
  const res = await fetchFeedBItems({
    env: {},
    fetchImpl: async () => {
      calls++;
      throw new Error("must not be called");
    },
    platform: "zepto",
    query: "milk"
  });
  assert.equal(res, null);
  assert.equal(calls, 0);
});

test("shopping searches fall through to Feed-B live prices when no partner/Apify configured", async () => {
  const byName = buildTools();

  const amazon = await byName.get("searchAmazonProducts").function({ query: "wireless earbuds" });
  assert.equal(amazon.ok, true);
  assert.match(amazon.source, /Feed-B/);
  assert.equal(amazon.items[0].productPrice, 1099);

  const flipkart = await byName.get("searchFlipkartProducts").function({ query: "wireless earbuds" });
  assert.equal(flipkart.ok, true);
  assert.match(flipkart.source, /Feed-B/);
  assert.equal(flipkart.items[0].productPrice, 999);

  const meesho = await byName.get("searchMeeshoProducts").function({ query: "kurti" });
  assert.equal(meesho.items[0].productPrice, 249);

  const myntra = await byName.get("searchMyntraProducts").function({ query: "tshirt" });
  assert.equal(myntra.items[0].productPrice, 592);
});

test("zomato search uses Feed-B listings with cost-for-two kept honest", async () => {
  const byName = buildTools();
  const res = await byName.get("searchZomatoRestaurants").function({
    query: "chicken biryani",
    location: "Adyar"
  });
  assert.equal(res.ok, true);
  assert.match(res.source, /Feed-B/);
  assert.equal(res.restaurants[0].name, "As Is Cafe");
  assert.equal(res.restaurants[0].costForTwo, 1100);
  assert.equal(res.restaurants[0].dishPrice, null);
});

test("bus and train searches use Feed-B live results", async () => {
  const byName = buildTools();

  const bus = await byName.get("searchBuses").function({
    fromCity: "Chennai",
    toCity: "Madurai",
    date: "2026-12-12"
  });
  assert.equal(bus.ok, true);
  assert.match(bus.source, /Feed-B/);
  assert.equal(bus.buses[0].operator, "zingbus plus");
  assert.equal(bus.buses[0].fare, 855);
  assert.equal(bus.buses[0].departureTime, "21:40");
  assert.equal(bus.buses[0].arrivalTime, "06:30");
  assert.equal(bus.buses[0].duration, "8h 50m");

  const train = await byName.get("searchTrains").function({
    source: "Chennai Egmore",
    destination: "Madurai",
    date: "2026-12-12"
  });
  assert.equal(train.ok, true);
  assert.match(train.source, /Feed-B/);
  assert.equal(train.trains[0].trainNumber, "12635");
  assert.match(train.trains[0].trainName, /Vaigai/i);
});

test("swiggy menu search uses Feed-B dish prices", async () => {
  const byName = buildTools();
  const res = await byName.get("searchZomatoMenu").function({
    restaurantName: "Althaf Food Court",
    dish: "chicken biryani",
    location: "Adyar"
  });
  assert.equal(res.ok, true);
  assert.match(res.source, /Feed-B/);
  assert.equal(res.menuItems[0].title, "Chicken Biriyani");
  assert.equal(res.menuItems[0].reportedPrice, 330);
});

test("composed movie tool lists District theatres/showtimes via Feed-B tier", async () => {
  const byName = buildTools();
  const res = await byName.get("listMovieTheatresAndShowtimes").function({
    movieName: "Pushpa 2",
    city: "Chennai",
    date: "2026-12-13"
  });
  assert.equal(res.ok, true);
  // No partner feed configured: live District tier supplies real showtimes.
  assert.equal(res.liveShowtimesSupported, true);
  assert.equal(res.theatres[0].name, "PVR Sathyam, Royapettah, Chennai");

  assert.deepEqual(detectClearTier2ToolNames("Book two tickets for Pushpa 2 in Chennai today"), [
    "listMovieTheatresAndShowtimes"
  ]);
});

test("prepare purchase with addToCart returns cart summary and keeps payment manual", async () => {
  const byName = buildTools();
  const res = await byName.get("prepareQuickCommercePurchase").function({
    platform: "zepto",
    query: "Amul Gold Special Fresh Milk 500 ml",
    pincode: "600100",
    addToCart: true
  });
  assert.equal(res.ok, true);
  assert.equal(res.paymentHandoff.cartAdded, true);
  assert.equal(res.paymentHandoff.botCompletesPayment, false);
  assert.match(res.paymentHandoff.steps[0], /Added/);
  assert.equal(res.richPayload.cartSummary.totalText, "To pay ₹38");
  assert.equal(res.richPayload.cartSummary.items[0].price, 38);
  assert.match(res.message, /Added/);
});

test("bus seat layout uses Feed-B live seatmap with screenshot", async () => {
  const byName = buildTools();
  const res = await byName.get("getBusSeatLayout").function({
    operator: "ATS Travels",
    fromCity: "Chennai",
    toCity: "Salem",
    date: "2026-12-12"
  });
  assert.equal(res.ok, true);
  assert.match(res.source, /Feed-B/);
  assert.equal(res.seatLayout.seatMapSupported, true);
  assert.equal(res.seatLayout.seats[0].seatNumber, "4W");
  assert.equal(res.seatLayout.seats[0].status, "AVAILABLE");
  assert.equal(res.seatLayout.seats[1].status, "OCCUPIED");
  assert.equal(res.richPayload.busSeatMap.screenshotBase64, "ZmFrZS1zY3JlZW5zaG90");
});

test("selection state: bus search context fills seat-layout follow-up", async () => {
  const byName = buildTools();
  const search = await byName.get("searchBuses").function({
    fromCity: "Chennai",
    toCity: "Salem",
    date: "2026-12-12"
  });
  assert.equal(search.ok, true);
  // Follow-up with only the operator: route/date come from selection state.
  const seat = await byName.get("getBusSeatLayout").function({ operator: "ATS Travels" });
  assert.equal(seat.ok, true);
  assert.equal(seat.seatLayout.seats[0].seatNumber, "4W");
});

test("product reviews come from Feed-B live product page", async () => {
  const byName = buildTools();
  const res = await byName.get("getProductReviews").function({
    platform: "amazon",
    url: "https://www.amazon.in/dp/B0TEST"
  });
  assert.equal(res.ok, true);
  assert.match(res.source, /Feed-B/);
  assert.equal(res.positives[0].title, "Great sound");
  assert.equal(res.negatives[0].rating, 1);
  assert.equal(res.richPayload.reviews.platform, "Amazon India");
});

test("buyShoppingProduct adds Amazon item to cart via Feed-B and keeps payment manual", async () => {
  const byName = buildTools();
  const res = await byName.get("buyShoppingProduct").function({
    platform: "amazon",
    query: "wireless earbuds"
  });
  assert.equal(res.ok, true);
  assert.match(res.message, /Added/);
  assert.equal(res.cartSummary.items[0].price, 1099);
  assert.equal(res.cartSummary.totalText, "Cart subtotal: ₹1,099.00");
});

test("seat-layout direct args extract the full operator name", () => {
  assert.equal(
    buildFallbackToolArgs("getBusSeatLayout", "Show seats for ATS Travels").operator,
    "ATS Travels"
  );
  assert.equal(
    buildFallbackToolArgs("getBusSeatLayout", "Select KPN Travels").operator,
    "KPN Travels"
  );
  const routed = buildFallbackToolArgs(
    "getBusSeatLayout",
    "Show seat layout for ATS Travels bus from Chennai to Salem tomorrow"
  );
  assert.equal(routed.operator, "ATS Travels");
  assert.equal(routed.fromCity, "Chennai");
  assert.equal(routed.toCity, "Salem");
});

test("District showtimes tier lists theatres with encoded showIds", async () => {
  const byName = buildTools();
  const res = await byName.get("listMovieTheatresAndShowtimes").function({
    city: "Chennai",
    movieName: "Makkal Kaavalan",
    date: "2026-12-13"
  });
  assert.equal(res.ok, true);
  assert.match(res.source, /Feed-B/);
  assert.equal(res.liveShowtimesSupported, true);
  assert.equal(res.theatres[0].name, "PVR Sathyam, Royapettah, Chennai");
  assert.deepEqual(res.theatres[0].showtimes, ["09:00 AM", "12:50 PM"]);
  assert.match(res.showtimes[0].showId, /district\|09:00 AM\|Makkal Kaavalan\|https:\/\/www\.district\.in/);
});

test("District movie seatmap tier loads live seats + screenshot from encoded showId", async () => {
  const byName = buildTools();
  const res = await byName.get("getMovieSeatAvailability").function({
    showId: "district|09:00 AM|Makkal Kaavalan|https://www.district.in/movies/pvr-sathyam-CD1"
  });
  assert.equal(res.ok, true);
  assert.equal(res.seatMapSupported, true);
  assert.equal(res.seatMap.seats[0].seatNumber, "L3");
  assert.equal(res.seatMap.availableSeatsCount, 1);
  assert.equal(res.seatMap.screenshotBase64, "ZmFrZS1zaG90");
  assert.equal(res.richPayload.movieSeatMap.seats.length, 2);
});

test("router direct args decode District showId from app seat-check message", () => {
  const args = buildFallbackToolArgs(
    "getMovieSeatAvailability",
    "Check seats for show district|09:00 AM|Makkal Kaavalan|https://www.district.in/movies/pvr-sathyam-CD1 at 09:00 AM"
  );
  assert.equal(args.showtime, "09:00 AM");
  assert.equal(args.movieName, "Makkal Kaavalan");
  assert.equal(args.theatreUrl, "https://www.district.in/movies/pvr-sathyam-CD1");
});

test("orders: login-required is honest, bookings list from account page", async () => {
  const byName = buildTools();
  const amazon = await byName.get("listMyBookings").function({ platform: "amazon" });
  assert.equal(amazon.ok, false);
  assert.equal(amazon.error, "LOGIN_REQUIRED");

  const redbus = await byName.get("listMyBookings").function({ platform: "redbus" });
  assert.equal(redbus.ok, true);
  assert.equal(redbus.bookings[0].ref, "TB12345678");
  assert.equal(redbus.richPayload.bookings.items[0].status, "Upcoming");
});

test("cancel: confirmation gate first, provider-confirmed cancel second", async () => {
  const byName = buildTools();
  const gated = await byName.get("cancelBooking").function({ platform: "redbus", bookingRef: "TB12345678" });
  assert.equal(gated.ok, false);
  assert.equal(gated.error, "CONFIRMATION_REQUIRED");
  assert.equal(gated.booking.ref, "TB12345678");

  const done = await byName.get("cancelBooking").function({
    platform: "redbus",
    bookingRef: "TB12345678",
    confirmed: true
  });
  assert.equal(done.ok, true);
  assert.equal(done.status, "CANCELLED");
  assert.match(done.message, /confirmed the cancellation/);
});

test("router direct args for cancel extract platform/ref/confirmation", () => {
  const args = buildFallbackToolArgs("cancelBooking", "cancel my bus ticket TB12345678, confirm");
  assert.equal(args.platform, "redbus");
  assert.equal(args.bookingRef, "TB12345678");
  assert.equal(args.confirmed, true);
  const unconfirmed = buildFallbackToolArgs("cancelBooking", "cancel my bus ticket TB12345678");
  assert.equal(unconfirmed.confirmed, false);
});

test("motorola edge listings without brand in title stay compatible; redmi rejected", async () => {
  const { comparePrices, parseProductVariantAttributes, areVariantsCompatible } = await import(
    "../src/services/comparisonService.js"
  );
  const target = parseProductVariantAttributes("motorola edge 70 pro");
  const edge = parseProductVariantAttributes("Edge 70 Pro 5G (Satin-Luxe Pantone Tea Green, 12GB RAM, 256GB Storage)");
  assert.equal(areVariantsCompatible(target, edge).compatible, true);
  const redmi = parseProductVariantAttributes("Redmi Note 17 Pro 5G (Stealth Black, 8GB RAM, 128GB ROM)");
  assert.equal(areVariantsCompatible(target, redmi).compatible, false);
  // Plain Edge 70 (non-Pro) must not satisfy an Edge 70 Pro query.
  const plainEdge = parseProductVariantAttributes("Edge 70 (Pantone Bronze Green, 8GB RAM, 256GB Storage)");
  assert.equal(areVariantsCompatible(target, plainEdge).compatible, false);
  const comparison = comparePrices(
    [
      { platform: "Amazon India", productName: "Edge 70 Pro 5G (Tea Green, 12GB RAM, 256GB)", productPrice: 46950, verificationStatus: "LIVE_VERIFIED" },
      { platform: "Amazon India", productName: "Redmi Note 17 Pro 5G", productPrice: 40999, verificationStatus: "LIVE_VERIFIED" }
    ],
    { query: "motorola edge 70 pro", domain: "shopping", nowProvider }
  );
  const names = JSON.stringify(comparison.items || comparison.comparableItems || []);
  assert.match(names, /Edge 70 Pro/);
});

test("router routes grocery oats compare to quick commerce, seat-check to seat tools", () => {
  assert.deepEqual(
    detectClearTier2ToolNames("Compare Yoga Bar protein oats 1 kg prices in Chennai"),
    ["compareGroceryPrices"]
  );
  assert.deepEqual(
    detectClearTier2ToolNames(
      "Check seats for show district|11:30 AM|Makkal Kaavalan|https://www.district.in/movies/idream-CD1 at 11:30 AM"
    ),
    ["getMovieSeatAvailability", "validateMovieSeatSelection"]
  );
});

test("query guard replaces hallucinated model numbers with the user's", async () => {
  const tools = createCommerceTravelTools({
    fetchImpl: mockFetch,
    env: { FEED_B_URL: "https://feed.test/search", FEED_B_API_KEY: "test-feed-key" },
    nowProvider,
    preferenceStore: createPreferenceStore({ nowProvider }),
    directArgsProvider: () => ({ query: "motorola edge 70 pro" })
  });
  const byName = new Map(tools.map((t) => [t.name, t]));
  const res = await byName.get("compareProductPrices").function({ query: "Motorola Edge 50 Pro" });
  assert.equal(res.query, "motorola edge 70 pro");
  // Matching numbers pass through untouched.
  const res2 = await byName.get("searchAmazonProducts").function({ query: "motorola edge 70 pro" });
  assert.equal(res2.ok, true);
});

test("router routes seat-layout requests to the seat tools", () => {
  assert.deepEqual(
    detectClearTier2ToolNames("Show seat layout for ATS Travels bus from Chennai to Salem on 2026-12-12"),
    ["getBusSeatLayout", "getBusSeatAvailability"]
  );
});

test("movie search uses Feed-B District listings", async () => {
  const byName = buildTools();
  const res = await byName.get("searchMovies").function({
    movieName: "Pushpa 2",
    city: "Chennai",
    date: "2026-12-12"
  });
  assert.equal(res.ok, true);
  assert.match(res.source, /Feed-B/);
  assert.equal(res.movies[0].title, "Pushpa 2");
  assert.equal(res.liveShowtimesSupported, false);
});
