import {
  coerceOptionalNumber,
  coerceOptionalString,
  fetchJsonWithTimeout
} from "../utils.js";

/**
 * Feed-B client: free local live-price service on the home PC
 * (price-feed-service/, Playwright persistent logged-in profiles).
 *
 * Config (Worker secrets, never committed):
 *   FEED_B_URL      e.g. https://<tunnel-host>/search
 *   FEED_B_API_KEY  shared secret matching PRICE_FEED_API_KEY on the PC
 *
 * Every call fetches live at request time (Feed-B has no caching); the
 * 45s floor timeout accommodates headed-browser fetch latency. Any
 * failure returns null so callers fall through to their next tier —
 * Feed-B problems must never break or fabricate results.
 */
export function getFeedBConfig(env = {}) {
  const baseUrl = coerceOptionalString(env?.FEED_B_URL);
  const apiKey = coerceOptionalString(env?.FEED_B_API_KEY);
  return {
    configured: Boolean(baseUrl && apiKey),
    baseUrl,
    apiKey
  };
}

/**
 * Add an item to the cart inside the logged-in Feed-B browser profile
 * (zepto/blinkit/instamart). Payment is never touched — the user reviews
 * the cart and pays in the platform app. Returns null on any failure.
 */
export async function fetchFeedBCartAdd({
  env = {},
  fetchImpl = fetch,
  platform,
  query = "",
  pincode = "",
  location = "",
  url = "",
  expectPrice = null,
  timeoutMs = 8000
} = {}) {
  const cfg = getFeedBConfig(env);
  if (!cfg.configured || !platform || !(query || url)) return null;
  try {
    const data = await fetchJsonWithTimeout(
      feedBEndpoint(cfg, "cart/add").toString(),
      {
        method: "POST",
        headers: feedBHeaders(cfg),
        body: JSON.stringify({ platform, query, pincode, location, url, expectPrice })
      },
      Math.max(timeoutMs, 240000),
      fetchImpl
    );
    if (!data) return null;
    if (data.ok === false) {
      // The cart add was attempted and refused (wrong variant, price change,
      // login wall). Surface the reason instead of pretending it worked.
      return {
        ok: false,
        error: coerceOptionalString(data.error) || "CART_ADD_FAILED",
        message: coerceOptionalString(data.message) || null,
        expectedPrice: coerceOptionalNumber(data.expectedPrice),
        actualPrice: coerceOptionalNumber(data.actualPrice),
        actualName: coerceOptionalString(data.actualName) || null,
        productUrl: coerceOptionalString(data.productUrl) || null
      };
    }
    return {
      ok: true,
      added: {
        name: coerceOptionalString(data?.added?.name) || query,
        price: coerceOptionalNumber(data?.added?.price),
        imageUrl: coerceOptionalString(data?.added?.imageUrl) || null,
        productUrl: coerceOptionalString(data?.added?.productUrl) || null
      },
      items: Array.isArray(data?.items) ? data.items : [],
      alreadyInCart: data?.alreadyInCart === true,
      totalText: coerceOptionalString(data?.totalText) || null,
      cartUrl: coerceOptionalString(data?.cartUrl) || null,
      collectedAt: coerceOptionalString(data?.collectedAt) || null
    };
  } catch {
    return null;
  }
}

/**
 * Unified live product search across the Feed-B platforms.
 *
 * A named platform searches only that site; otherwise Feed-B fans out to
 * Blinkit, Instamart, Zepto, Amazon and Flipkart in parallel. Each platform
 * reports its own status so one login wall cannot hide the other results.
 * Returns the raw Feed-B item shape (imageUrl/discount/discountPercent/url
 * included) or null when Feed-B is not configured/unreachable.
 */
export async function fetchFeedBSearchAll({
  env = {},
  fetchImpl = fetch,
  query,
  platforms = [],
  pincode = "",
  location = "",
  maxPerPlatform = 0,
  timeoutMs = 8000
} = {}) {
  const cfg = getFeedBConfig(env);
  if (!cfg.configured || !query) return null;
  try {
    const data = await fetchJsonWithTimeout(
      feedBEndpoint(cfg, "search-all").toString(),
      {
        method: "POST",
        headers: feedBHeaders(cfg),
        body: JSON.stringify({
          query,
          platforms,
          pincode,
          location,
          maxPerPlatform
        })
      },
      // A full five-platform browser fan-out is slower than a single search.
      Math.max(timeoutMs, 180000),
      fetchImpl
    );
    if (!data?.ok) return null;
    return {
      items: Array.isArray(data.items) ? data.items : [],
      platforms: Array.isArray(data.platforms) ? data.platforms : [],
      total: coerceOptionalNumber(data.total) || 0,
      hasMore: data.hasMore === true,
      collectedAt: coerceOptionalString(data.collectedAt) || null,
      source: coerceOptionalString(data.source) || "Feed-B (live local browser)"
    };
  } catch {
    return null;
  }
}

/**
 * Live seat layout for one selected bus (redBus): structured seats plus a
 * JPEG screenshot of the actual seat-selection panel from Feed-B.
 */
export async function fetchFeedBSeatmap({
  env = {},
  fetchImpl = fetch,
  platform = "redbus",
  fromStation = "",
  toStation = "",
  date = "",
  operator = "",
  timeoutMs = 8000
} = {}) {
  const cfg = getFeedBConfig(env);
  if (!cfg.configured) return null;
  try {
    const url = new URL(cfg.baseUrl);
    url.pathname = url.pathname.endsWith("/search")
      ? `${url.pathname.slice(0, -"/search".length)}/seatmap`
      : `${url.pathname.replace(/\/$/, "")}/seatmap`;
    url.search = "";
    const data = await fetchJsonWithTimeout(
      url.toString(),
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${cfg.apiKey}`,
          "x-api-key": cfg.apiKey,
          "Content-Type": "application/json",
          Accept: "application/json"
        },
        body: JSON.stringify({
          platform,
          from_station: fromStation,
          to_station: toStation,
          date,
          operator
        })
      },
      Math.max(timeoutMs, 180000),
      fetchImpl
    );
    if (!data?.ok || !Array.isArray(data?.seats) || data.seats.length === 0) return null;
    return {
      operator: coerceOptionalString(data.operator) || operator,
      tripId: coerceOptionalString(data.tripId) || null,
      seats: data.seats,
      screenshotBase64: coerceOptionalString(data.screenshotBase64) || null,
      collectedAt: coerceOptionalString(data.collectedAt) || null
    };
  } catch {
    return null;
  }
}

/**
 * Genuine customer reviews from a live product page via Feed-B
 * (Amazon structured review cards; Flipkart best-effort containers).
 * Returns { positives, negatives, url, collectedAt } or null.
 */
export async function fetchFeedBReviews({
  env = {},
  fetchImpl = fetch,
  platform,
  url,
  timeoutMs = 8000
} = {}) {
  const cfg = getFeedBConfig(env);
  if (!cfg.configured || !platform || !url) return null;
  try {
    const endpoint = new URL(cfg.baseUrl);
    endpoint.pathname = endpoint.pathname.endsWith("/search")
      ? `${endpoint.pathname.slice(0, -"/search".length)}/reviews`
      : `${endpoint.pathname.replace(/\/$/, "")}/reviews`;
    endpoint.search = "";
    const data = await fetchJsonWithTimeout(
      endpoint.toString(),
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${cfg.apiKey}`,
          "x-api-key": cfg.apiKey,
          "Content-Type": "application/json",
          Accept: "application/json"
        },
        body: JSON.stringify({ platform, url })
      },
      Math.max(timeoutMs, 180000),
      fetchImpl
    );
    if (!data?.ok) return null;
    const cleanList = (list) =>
      (Array.isArray(list) ? list : [])
        .map((r) => ({
          rating: coerceOptionalNumber(r?.rating),
          title: coerceOptionalString(r?.title) || null,
          text: coerceOptionalString(r?.text) || ""
        }))
        .filter((r) => r.text);
    return {
      positives: cleanList(data.positives),
      negatives: cleanList(data.negatives),
      url: coerceOptionalString(data.url) || url,
      collectedAt: coerceOptionalString(data.collectedAt) || null
    };
  } catch {
    return null;
  }
}

/**
 * Live District showtimes via Feed-B: theatres for a city with per-movie
 * showtime chips parsed from the real theatre pages. Returns
 * { theatres: [{ theatre, theatreUrl, shows: [{ movie, language, format, times }] }] }
 * or null. BookMyShow automation is Cloudflare-blocked, so District is
 * the working live source; absence is reported, never fabricated.
 */
export async function fetchFeedBShowtimes({
  env = {},
  fetchImpl = fetch,
  city,
  movieName = "",
  date = "",
  timeoutMs = 8000
} = {}) {
  const cfg = getFeedBConfig(env);
  if (!cfg.configured || !city) return null;
  try {
    const endpoint = new URL(cfg.baseUrl);
    endpoint.pathname = endpoint.pathname.endsWith("/search")
      ? `${endpoint.pathname.slice(0, -"/search".length)}/showtimes`
      : `${endpoint.pathname.replace(/\/$/, "")}/showtimes`;
    endpoint.search = "";
    const data = await fetchJsonWithTimeout(
      endpoint.toString(),
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${cfg.apiKey}`,
          "x-api-key": cfg.apiKey,
          "Content-Type": "application/json",
          Accept: "application/json"
        },
        body: JSON.stringify({ platform: "district", city, movieName, date })
      },
      Math.max(timeoutMs, 300000),
      fetchImpl
    );
    if (!data?.ok || !Array.isArray(data?.theatres)) return null;
    return {
      theatres: data.theatres,
      dateApplied: data.dateApplied !== false,
      collectedAt: coerceOptionalString(data.collectedAt) || null
    };
  } catch {
    return null;
  }
}

/**
 * Live District movie seat layout via Feed-B: clicks the real showtime
 * chip on the theatre page, parses structured seats from aria-labels and
 * returns a JPEG screenshot of the actual layout. Returns null on failure.
 */
export async function fetchFeedBMovieSeatmap({
  env = {},
  fetchImpl = fetch,
  theatreUrl,
  movieName = "",
  time,
  timeoutMs = 8000
} = {}) {
  const cfg = getFeedBConfig(env);
  if (!cfg.configured || !theatreUrl || !time) return null;
  try {
    const endpoint = new URL(cfg.baseUrl);
    endpoint.pathname = endpoint.pathname.endsWith("/search")
      ? `${endpoint.pathname.slice(0, -"/search".length)}/movie-seatmap`
      : `${endpoint.pathname.replace(/\/$/, "")}/movie-seatmap`;
    endpoint.search = "";
    const data = await fetchJsonWithTimeout(
      endpoint.toString(),
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${cfg.apiKey}`,
          "x-api-key": cfg.apiKey,
          "Content-Type": "application/json",
          Accept: "application/json"
        },
        body: JSON.stringify({ platform: "district", theatreUrl, movieName, time })
      },
      Math.max(timeoutMs, 180000),
      fetchImpl
    );
    if (!data?.ok || !Array.isArray(data?.seats)) return null;
    return {
      seats: data.seats,
      screenshotBase64: coerceOptionalString(data.screenshotBase64) || null,
      screenshotMime: coerceOptionalString(data.screenshotMime) || "image/jpeg",
      theatreName: coerceOptionalString(data.theatreName) || null,
      movieName: coerceOptionalString(data.movieName) || movieName || null,
      showtime: coerceOptionalString(data.showtime) || time,
      url: coerceOptionalString(data.url) || theatreUrl,
      collectedAt: coerceOptionalString(data.collectedAt) || null
    };
  } catch {
    return null;
  }
}

function feedBEndpoint(cfg, suffix) {
  const endpoint = new URL(cfg.baseUrl);
  endpoint.pathname = endpoint.pathname.endsWith("/search")
    ? `${endpoint.pathname.slice(0, -"/search".length)}/${suffix}`
    : `${endpoint.pathname.replace(/\/$/, "")}/${suffix}`;
  endpoint.search = "";
  return endpoint;
}

function feedBHeaders(cfg) {
  return {
    Authorization: `Bearer ${cfg.apiKey}`,
    "x-api-key": cfg.apiKey,
    "Content-Type": "application/json",
    Accept: "application/json"
  };
}

/**
 * Bookings/orders on the signed-in provider account page via Feed-B.
 * Returns { status: "OK"|"LOGIN_REQUIRED", bookings, loginUrl, ordersUrl }
 * or null when Feed-B is unreachable.
 */
export async function fetchFeedBOrders({ env = {}, fetchImpl = fetch, platform, timeoutMs = 8000 } = {}) {
  const cfg = getFeedBConfig(env);
  if (!cfg.configured || !platform) return null;
  try {
    const data = await fetchJsonWithTimeout(
      feedBEndpoint(cfg, "orders").toString(),
      { method: "POST", headers: feedBHeaders(cfg), body: JSON.stringify({ platform }) },
      Math.max(timeoutMs, 120000),
      fetchImpl
    );
    if (!data) return null;
    return {
      status: coerceOptionalString(data.status) || (data.ok ? "OK" : "UNAVAILABLE"),
      bookings: Array.isArray(data.bookings) ? data.bookings : [],
      loginUrl: coerceOptionalString(data.loginUrl) || null,
      ordersUrl: coerceOptionalString(data.ordersUrl) || null,
      message: coerceOptionalString(data.message) || null
    };
  } catch {
    return null;
  }
}

/**
 * Cancel one booking/order in the signed-in Feed-B profile. The caller
 * MUST have explicit user confirmation (ordersService enforces the gate
 * before this is ever invoked with confirmed intent). Returns the raw
 * status incl. provider confirmation text, or null on transport failure.
 */
export async function fetchFeedBCancel({
  env = {},
  fetchImpl = fetch,
  platform,
  bookingRef = "",
  timeoutMs = 8000
} = {}) {
  const cfg = getFeedBConfig(env);
  if (!cfg.configured || !platform) return null;
  try {
    const data = await fetchJsonWithTimeout(
      feedBEndpoint(cfg, "cancel").toString(),
      {
        method: "POST",
        headers: feedBHeaders(cfg),
        body: JSON.stringify({ platform, bookingRef, confirm: true })
      },
      Math.max(timeoutMs, 180000),
      fetchImpl
    );
    if (!data) return null;
    return {
      status: coerceOptionalString(data.status) || "UNCONFIRMED",
      bookingRef: coerceOptionalString(data.bookingRef) || bookingRef || null,
      confirmationText: coerceOptionalString(data.confirmationText) || null,
      loginUrl: coerceOptionalString(data.loginUrl) || null,
      url: coerceOptionalString(data.url) || null,
      message: coerceOptionalString(data.message) || null
    };
  } catch {
    return null;
  }
}

export async function fetchFeedBItems({
  env = {},
  fetchImpl = fetch,
  platform,
  query = "",
  pincode = "",
  location = "",
  fromStation = "",
  toStation = "",
  date = "",
  timeoutMs = 8000,
  requirePriced = false
} = {}) {
  const cfg = getFeedBConfig(env);
  if (!cfg.configured || !platform) return null;
  try {
    const url = new URL(cfg.baseUrl);
    url.searchParams.set("platform", platform);
    if (query) url.searchParams.set("query", query);
    if (pincode) url.searchParams.set("pincode", pincode);
    if (location) url.searchParams.set("location", location);
    if (fromStation) url.searchParams.set("from_station", fromStation);
    if (toStation) url.searchParams.set("to_station", toStation);
    if (date) url.searchParams.set("date", date);

    const data = await fetchJsonWithTimeout(
      url.toString(),
      {
        headers: {
          Authorization: `Bearer ${cfg.apiKey}`,
          "x-api-key": cfg.apiKey,
          Accept: "application/json"
        }
      },
      Math.max(timeoutMs, 90000),
      fetchImpl
    );

    const rawItems = Array.isArray(data?.items) ? data.items : [];
    const items = rawItems
      .map((item) => {
        if (!item || typeof item !== "object") return null;
        const name = coerceOptionalString(item.name || item.title || item.productName);
        if (!name) return null;
        const price = coerceOptionalNumber(item.price);
        return {
          name,
          price,
          mrp: coerceOptionalNumber(item.mrp),
          discount: coerceOptionalString(item.discount) || null,
          discountPercent: coerceOptionalNumber(item.discountPercent),
          quantity: coerceOptionalString(item.quantity) || null,
          brand: coerceOptionalString(item.brand) || null,
          variant: coerceOptionalString(item.variant) || null,
          url: coerceOptionalString(item.url) || null,
          urlConfidence: coerceOptionalString(item.urlConfidence) || null,
          imageUrl: coerceOptionalString(item.imageUrl) || null,
          matchConfidence: coerceOptionalString(item.matchConfidence) || null,
          inStock: item.inStock !== false
        };
      })
      .filter(Boolean)
      .filter((item) => !requirePriced || item.price !== null);

    if (items.length === 0) return null;
    return {
      items,
      collectedAt: coerceOptionalString(data?.collectedAt) || null,
      source: coerceOptionalString(data?.source) || `Feed-B (${platform} local browser)`
    };
  } catch {
    return null;
  }
}
