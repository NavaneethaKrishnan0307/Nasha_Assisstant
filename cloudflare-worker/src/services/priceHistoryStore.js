import { coerceOptionalNumber, coerceOptionalString } from "../utils.js";
import { createSupabaseClient } from "./supabaseClient.js";
import { DATA_VERIFICATION_STATUS } from "./verification.js";

const HISTORY_KEY_PREFIX = "price_history:";
const WATCHLIST_KEY = "price_watchlist:list";
const MAX_POINTS_PER_ITEM = 60;
const MAX_WATCHLIST_ITEMS = 25;
const HISTORY_TTL_SECONDS = 90 * 24 * 60 * 60;

export function normalizeHistoryKey(query = "", domain = "shopping") {
  const normQuery = String(query || "")
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, "_")
    .replace(/^_+|_+$/g, "")
    .slice(0, 80);
  const normDomain = String(domain || "shopping")
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9_]+/g, "_");
  return `${normDomain}:${normQuery || "unknown"}`;
}

export function buildPriceHistorySummary(points = [], query = "") {
  const validPoints = (Array.isArray(points) ? points : [])
    .filter(
      (p) =>
        p &&
        typeof p.price === "number" &&
        Number.isFinite(p.price) &&
        p.price > 0 &&
        coerceOptionalString(p.timestamp)
    )
    .sort((a, b) => String(a.timestamp).localeCompare(String(b.timestamp)));

  if (validPoints.length === 0) {
    return {
      query,
      hasHistory: false,
      previousPrice: null,
      currentPrice: null,
      priceDifference: null,
      percentageChange: null,
      points: [],
      note: "No recorded price snapshots yet. Price history builds automatically across separate checks."
    };
  }

  const latest = validPoints[validPoints.length - 1];
  const distinctTimestamps = new Set(validPoints.map((p) => p.timestamp));
  // Find most recent point from an earlier timestamp than latest
  const previous = [...validPoints]
    .reverse()
    .find((p) => p.timestamp !== latest.timestamp) || null;

  const hasHistory = distinctTimestamps.size >= 2 && previous !== null;
  const previousPrice = hasHistory ? previous.price : null;
  const currentPrice = latest.price;
  const priceDifference =
    hasHistory && previousPrice !== null
      ? Number((currentPrice - previousPrice).toFixed(2))
      : null;
  const percentageChange =
    hasHistory && previousPrice && previousPrice > 0
      ? Number((((currentPrice - previousPrice) / previousPrice) * 100).toFixed(2))
      : null;

  return {
    query,
    hasHistory,
    previousPrice,
    currentPrice,
    priceDifference,
    percentageChange,
    currency: latest.currency || "INR",
    points: validPoints,
    ...(hasHistory
      ? {}
      : {
          note: "Only a single price snapshot has been recorded so far; historical trend comparison requires at least two separate checks over time."
        })
  };
}

export function createPriceHistoryStore({
  kv = null,
  env = {},
  fetchImpl = fetch,
  nowProvider = () => new Date()
} = {}) {
  const memoryKv = new Map();
  const supabase =
    env?.SUPABASE_URL && (env?.SUPABASE_SECRET_KEY || env?.SUPABASE_PUBLISHABLE_KEY)
      ? createSupabaseClient({ env, fetchImpl, nowProvider })
      : null;

  async function readJson(key) {
    if (kv && typeof kv.get === "function") {
      try {
        const val = await kv.get(key, { type: "json" });
        return val ?? null;
      } catch {
        return null;
      }
    }
    const raw = memoryKv.get(key);
    if (!raw) return null;
    try {
      return JSON.parse(raw);
    } catch {
      return null;
    }
  }

  async function writeJson(key, value, ttlSeconds = HISTORY_TTL_SECONDS) {
    const serialized = JSON.stringify(value);
    if (kv && typeof kv.put === "function") {
      await kv.put(key, serialized, { expirationTtl: ttlSeconds });
      return;
    }
    memoryKv.set(key, serialized);
  }

  async function getHistory({ query, domain = "shopping" } = {}) {
    const cleanQuery = coerceOptionalString(query);
    if (!cleanQuery) {
      return {
        ok: false,
        error: "MISSING_PRODUCT_QUERY",
        message: "Please specify which product's price history you want to inspect."
      };
    }
    const normKey = normalizeHistoryKey(cleanQuery, domain);
    const stored = await readJson(`${HISTORY_KEY_PREFIX}${normKey}`);
    let points = stored?.points || [];

    if (supabase && supabase.isConfigured()) {
      const sbRes = await supabase
        .select("product_price_history", {
          filters: { normalized_key: normKey },
          order: "collected_at.asc",
          limit: MAX_POINTS_PER_ITEM
        })
        .catch(() => null);
      if (sbRes?.ok && Array.isArray(sbRes.rows) && sbRes.rows.length > points.length) {
        points = sbRes.rows.map((r) => ({
          timestamp: r.collected_at,
          price: Number(r.final_payable_price ?? r.selling_price),
          platform: r.platform || "Unknown",
          currency: r.currency || "INR"
        }));
      }
    }

    const summary = buildPriceHistorySummary(points, cleanQuery);
    return {
      ok: true,
      key: normKey,
      domain,
      ...summary
    };
  }

  async function recordPricePoint({
    query,
    domain = "shopping",
    platform,
    price,
    currency = "INR",
    timestamp = null
  } = {}) {
    const cleanQuery = coerceOptionalString(query);
    const numPrice = coerceOptionalNumber(price);
    if (!cleanQuery || numPrice === null || numPrice <= 0) {
      return null;
    }

    const normKey = normalizeHistoryKey(cleanQuery, domain);
    const storageKey = `${HISTORY_KEY_PREFIX}${normKey}`;
    const existing = (await readJson(storageKey)) || {
      query: cleanQuery,
      domain,
      points: []
    };

    const ts = coerceOptionalString(timestamp) || nowProvider().toISOString();
    const prevPoints = Array.isArray(existing.points) ? existing.points : [];

    // Avoid duplicating exact same timestamp + platform + price
    const alreadyExists = prevPoints.some(
      (p) => p.timestamp === ts && p.platform === platform && p.price === numPrice
    );
    if (!alreadyExists) {
      prevPoints.push({
        timestamp: ts,
        price: Number(numPrice),
        platform: coerceOptionalString(platform) || "Unknown",
        currency: coerceOptionalString(currency) || "INR"
      });
    }

    const trimmed = prevPoints.slice(-MAX_POINTS_PER_ITEM);
    await writeJson(storageKey, {
      query: existing.query || cleanQuery,
      domain,
      updatedAt: ts,
      points: trimmed
    });

    if (supabase && supabase.hasSecretKey()) {
      await supabase
        .insert("product_price_history", [
          {
            normalized_key: normKey,
            domain,
            query: cleanQuery,
            platform: coerceOptionalString(platform) || "Unknown",
            selling_price: Number(numPrice),
            final_payable_price: Number(numPrice),
            currency: coerceOptionalString(currency) || "INR",
            price_type: "VERIFIED_LIVE",
            source: "priceHistoryStore",
            collected_at: ts
          }
        ])
        .catch(() => null);
    }

    return buildPriceHistorySummary(trimmed, cleanQuery);
  }

  async function recordComparisonSnapshot({
    query,
    domain = "shopping",
    comparison = null,
    timestamp = null
  } = {}) {
    const cleanQuery = coerceOptionalString(query || comparison?.query);
    if (!cleanQuery || !comparison) return null;

    const lowest = comparison.lowestVerifiedPrice;
    if (
      !lowest ||
      typeof lowest.productPrice !== "number" ||
      lowest.productPrice <= 0 ||
      lowest.verificationStatus === DATA_VERIFICATION_STATUS.UNAVAILABLE
    ) {
      return getHistory({ query: cleanQuery, domain });
    }

    const priceValue = lowest.totalEstimatedCost ?? lowest.productPrice;
    return recordPricePoint({
      query: cleanQuery,
      domain,
      platform: lowest.platform,
      price: priceValue,
      currency: lowest.currency || "INR",
      timestamp: timestamp || comparison.lastCheckedAt || nowProvider().toISOString()
    });
  }

  async function listWatchlist() {
    const stored = await readJson(WATCHLIST_KEY);
    return Array.isArray(stored?.items) ? stored.items : [];
  }

  async function addWatchlistItem({
    query,
    domain = "shopping",
    platforms = [],
    location = ""
  } = {}) {
    const cleanQuery = coerceOptionalString(query);
    if (!cleanQuery) {
      return { ok: false, error: "MISSING_PRODUCT_QUERY", message: "Product query is required to track price." };
    }
    const items = await listWatchlist();
    const key = normalizeHistoryKey(cleanQuery, domain);
    const filtered = items.filter((it) => it.key !== key);
    filtered.unshift({
      key,
      query: cleanQuery,
      domain,
      platforms: Array.isArray(platforms) ? platforms : [],
      location: coerceOptionalString(location) || null,
      addedAt: nowProvider().toISOString()
    });
    const bounded = filtered.slice(0, MAX_WATCHLIST_ITEMS);
    await writeJson(WATCHLIST_KEY, { items: bounded });
    return { ok: true, tracked: bounded[0], totalTracked: bounded.length };
  }

  return {
    getHistory,
    recordPricePoint,
    recordComparisonSnapshot,
    listWatchlist,
    addWatchlistItem
  };
}

export async function runScheduledPriceTracking({
  env = {},
  priceHistoryStore = null,
  shoppingService = null,
  quickCommerceService = null,
  nowProvider = () => new Date()
} = {}) {
  const store =
    priceHistoryStore ||
    createPriceHistoryStore({ kv: env?.USER_PREFERENCES_KV || null, nowProvider });
  const watchlist = await store.listWatchlist();
  if (!Array.isArray(watchlist) || watchlist.length === 0) {
    return { ok: true, checked: 0, updated: 0 };
  }

  let checked = 0;
  let updated = 0;
  for (const item of watchlist.slice(0, 10)) {
    checked++;
    try {
      if (item.domain === "quick_commerce" && quickCommerceService && item.location) {
        const res = await quickCommerceService.compareGroceryPrices({
          query: item.query,
          location: item.location
        });
        if (res?.ok && res?.lowestVerifiedPrice?.productPrice) {
          updated++;
        }
      } else if (shoppingService) {
        const res = await shoppingService.compareProductPrices({
          query: item.query,
          platforms: item.platforms
        });
        if (res?.ok && res?.lowestVerifiedPrice?.productPrice) {
          updated++;
        }
      }
    } catch {
      // Continue tracking remaining items cleanly
    }
  }
  return { ok: true, checked, updated, timestamp: nowProvider().toISOString() };
}
