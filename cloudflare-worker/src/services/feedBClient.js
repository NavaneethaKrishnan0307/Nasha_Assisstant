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
          quantity: coerceOptionalString(item.quantity) || null,
          brand: coerceOptionalString(item.brand) || null,
          variant: coerceOptionalString(item.variant) || null,
          url: coerceOptionalString(item.url) || null,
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
