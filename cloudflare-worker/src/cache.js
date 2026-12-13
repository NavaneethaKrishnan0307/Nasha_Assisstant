import { resolveLanguageConfig } from "./services/languageSupport.js";

const DEFAULT_MAX_ENTRIES = 500;
const EDGE_CACHE_ORIGIN = "https://nasha-cache.internal/v1";

export const CACHE_TTLS_MS = {
  STOCK_QUOTE: 2 * 60 * 1000,
  WEATHER: 5 * 60 * 1000,
  SEARCH_AND_FX: 10 * 60 * 1000,
  GOLD_PRICE: 15 * 60 * 1000,
  HOLIDAYS_AND_CALENDAR: 6 * 60 * 60 * 1000,
  STATIC_FAQ: 24 * 60 * 60 * 1000,
  LIFESTYLE_DRESS_COLORS: 30 * 60 * 1000,
  LIFESTYLE_OUTFIT: 30 * 60 * 1000,
  LIFESTYLE_MEALS: 10 * 60 * 1000,
  LIFESTYLE_COSMETICS: 30 * 60 * 1000,
  APIFY_ACTOR_DATASET: 5 * 60 * 1000
};

export const CACHEABLE_LIFESTYLE_TOOLS = new Set([
  "suggestDressColors",
  "recommendOutfit",
  "recommendMeals",
  "recommendCosmetics"
]);

export const UNCACHEABLE_LIFESTYLE_TOOLS = new Set([
  "managePreferences",
  "searchRecipes",
  "compareProducts"
]);

export const UNCACHEABLE_COMMERCE_TRAVEL_TOOLS = new Set([
  "searchMovies",
  "searchTheatres",
  "getMovieShowtimes",
  "getCinemaAvailability",
  "getMovieSeatAvailability",
  "validateMovieSeatSelection",
  "getMovieBookingDetails",
  "openMovieBooking",
  "searchTrains",
  "getTrainSchedule",
  "getTrainFare",
  "getTrainSeatAvailability",
  "getTrainBookingDetails",
  "openTrainBooking",
  "searchChennaiSuburbanTrains",
  "getChennaiTrainRoute",
  "refreshChennaiSuburbanTimetable",
  "searchBuses",
  "getBusSchedule",
  "getBusSeatLayout",
  "getBusSeatAvailability",
  "getBusBookingDetails",
  "openBusBooking",
  "searchAmazonProducts",
  "searchFlipkartProducts",
  "searchMyntraProducts",
  "searchMeeshoProducts",
  "compareProductPrices",
  "getPriceHistory",
  "searchZeptoProducts",
  "searchBlinkitProducts",
  "searchInstamartProducts",
  "compareGroceryPrices",
  "searchZomatoRestaurants",
  "searchZomatoMenu",
  "compareRestaurantOptions",
  "openZomatoRestaurant"
]);

export function normalizeCacheText(text) {
  if (typeof text !== "string") return "";
  return text
    .trim()
    .toLowerCase()
    .replace(/\s+/g, " ")
    .replace(/\s*[?!]+$/g, "")
    .replace(/([a-z0-9]{2,})\.$/i, "$1")
    .trim();
}

export async function sha256Hex(input) {
  const bytes = new TextEncoder().encode(String(input ?? ""));
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function getEdgeCache() {
  try {
    return globalThis.caches?.default || null;
  } catch {
    return null;
  }
}

export function createHybridCache({
  maxEntries = DEFAULT_MAX_ENTRIES,
  useEdgeCache = Boolean(getEdgeCache()),
  nowProvider = () => Date.now()
} = {}) {
  const memoryStore = new Map();

  function getFromMemory(fullKey) {
    const entry = memoryStore.get(fullKey);
    if (!entry) return null;
    if (entry.expiresAt <= nowProvider()) {
      memoryStore.delete(fullKey);
      return null;
    }
    // Refresh LRU order
    memoryStore.delete(fullKey);
    memoryStore.set(fullKey, entry);
    return structuredClone(entry.value);
  }

  function setInMemory(fullKey, value, expiresAt) {
    if (memoryStore.has(fullKey)) {
      memoryStore.delete(fullKey);
    } else if (memoryStore.size >= maxEntries) {
      const oldestKey = memoryStore.keys().next().value;
      if (oldestKey !== undefined) {
        memoryStore.delete(oldestKey);
      }
    }
    memoryStore.set(fullKey, {
      value: structuredClone(value),
      expiresAt
    });
  }

  async function buildEdgeRequest(namespace, key) {
    const hash = await sha256Hex(`${namespace}\0${key}`);
    return new Request(`${EDGE_CACHE_ORIGIN}/${encodeURIComponent(namespace)}/${hash}`, {
      method: "GET"
    });
  }

  return {
    async get(namespace, key) {
      if (!namespace || !key) return null;
      const fullKey = `${namespace}:${key}`;
      const memHit = getFromMemory(fullKey);
      if (memHit !== null) {
        return memHit;
      }

      const edgeCache = useEdgeCache ? getEdgeCache() : null;
      if (!edgeCache) return null;

      try {
        const req = await buildEdgeRequest(namespace, key);
        const res = await edgeCache.match(req);
        if (!res) return null;
        const parsed = await res.json().catch(() => null);
        if (!parsed || typeof parsed.expiresAt !== "number" || parsed.expiresAt <= nowProvider()) {
          return null;
        }
        setInMemory(fullKey, parsed.value, parsed.expiresAt);
        return parsed.value;
      } catch {
        return null;
      }
    },

    async set(namespace, key, value, ttlMs, waitUntilFn = null) {
      if (!namespace || !key || !ttlMs || ttlMs <= 0 || value === undefined) return;
      const now = nowProvider();
      const expiresAt = now + ttlMs;
      const fullKey = `${namespace}:${key}`;
      setInMemory(fullKey, value, expiresAt);

      const edgeCache = useEdgeCache ? getEdgeCache() : null;
      if (!edgeCache) return;

      const writeEdge = async () => {
        try {
          const req = await buildEdgeRequest(namespace, key);
          const maxAgeSec = Math.max(1, Math.floor(ttlMs / 1000));
          const res = new Response(JSON.stringify({ value, expiresAt }), {
            headers: {
              "Content-Type": "application/json",
              "Cache-Control": `public, max-age=${maxAgeSec}`
            }
          });
          await edgeCache.put(req, res);
        } catch {
          // Ignore edge cache write errors so live requests never fail
        }
      };

      const pending = writeEdge();
      if (typeof waitUntilFn === "function") {
        waitUntilFn(pending);
      } else {
        await pending;
      }
    },

    get size() {
      return memoryStore.size;
    }
  };
}

export function withToolCache(
  tool,
  { cache = null, ttlMs = CACHE_TTLS_MS.SEARCH_AND_FX, keyBuilder = null, waitUntil = null } = {}
) {
  if (!cache || !tool || typeof tool.function !== "function" || typeof keyBuilder !== "function") {
    return tool;
  }

  const originalFn = tool.function;
  return {
    ...tool,
    function: async (args) => {
      const cacheKey = keyBuilder(args);
      if (cacheKey) {
        const cached = await cache.get(`tool:${tool.name}`, cacheKey);
        if (cached) {
          return cached;
        }
      }

      const output = await originalFn(args);
      if (cacheKey && output && output.ok === true) {
        await cache.set(`tool:${tool.name}`, cacheKey, output, ttlMs, waitUntil);
      }
      return output;
    }
  };
}

const MEMORY_MUTATION_PATTERN =
  /\b(?:remember\s+(?:this|that|these|my|those)|(?:my|our)\s+(?:name|favourite|favorite|birthday|girlfriend|boyfriend|wife|husband|age|city|job)\s+is|i\s+(?:live|am\s+from|work|like|love)\b|change\s+my\s+(?:favourite|favorite)|update\s+my|forget\s+(?:that|my|this))\b/i;

const CREATIVE_VARIETY_PATTERN =
  /\b(?:tell\s+me\s+(?:a|an|another)\s+(?:joke|story|bedtime\s+story|funny\s+story|riddle)|entertain\s+me|roast\s+me|surprise\s+me)\b/i;

const RELATIVE_MINUTE_REMINDER_PATTERN =
  /\bremind\s+me\s+in\s+\d+\s+(?:sec|second|min|minute|hr|hour)/i;

const CONTEXTUAL_OR_PERSONAL_PATTERN =
  /\b(?:my|mine|me|i|i'm|i've|we|our|us|you|your|this|that|these|those|it|its|they|them|their|he|she|him|her|there|here|earlier|previous|previously|before|last|above|remember|shared|told|repeat|again|more|details|both|either|neither|same)\b/i;

const DATE_SENSITIVE_QUERY_PATTERN =
  /\b(?:today|today's|tomorrow|yesterday|this\s+week|holiday|holidays|latest|recent|news|headlines|price|rate|weather|forecast|gold|stock|etf|current|chief\s+minister|prime\s+minister|governor|president|won|winner|ipl|world\s+cup|cricket|score|results|exchange\s+rate|version|developments)\b/i;

const PREFERENCE_MUTATION_OR_UNCACHEABLE_PATTERN =
  /\b(?:my\s+(?:saved\s+)?preferences|view\s+(?:my\s+)?preferences|show\s+(?:my\s+)?preferences|update\s+(?:my\s+)?preferences|save\s+(?:my\s+)?(?:preferences|skin\s+type|hair\s+type|allerg|diet|budget|favourite\s+colou?r|preferred\s+brands)|delete\s+(?:my\s+)?(?:preferences|allergy|allergies|skin\s+type|hair\s+type|budget)|clear\s+(?:my\s+)?preferences|forget\s+(?:my\s+)?preferences|recipes?|compare\s+(?:these|those|two|three)?\s*(?:products?|moisturi[sz]er|sunscreen|face\s*wash|serum|shampoo))\b/i;

const UNCACHEABLE_COMMERCE_TRAVEL_PATTERN =
  /\b(?:movies?|theatres?|theaters?|cinemas?|showtimes?|bookmyshow|pvr|inox|seat\s+(?:availability|layout|map)|adjacent\s+seats?|trains?|irctc|railway|buses?|redbus|sleeper\s+bus|seater\s+bus|amazon|flipkart|myntra|meesho|zepto|blinkit|instamart|zomato|restaurants?|grocery|groceries|compare\s+prices?|price\s+history|price\s+trend|track\s+price|booking\s+page)\b/i;

export async function buildResponseCacheDescriptor({
  message,
  history = [],
  memory = "",
  profileId = "default",
  personality = "",
  language = "en-US",
  matchedBasicToolNames = [],
  matchedLifestyleToolNames = [],
  prefs = null,
  foodLocation = null,
  explicitFoodLocation = null,
  todayIso
}) {
  const normalizedMessage = normalizeCacheText(message);
  if (!normalizedMessage || message.length > 500) {
    return { cacheable: false, key: null };
  }
  const languageKey = resolveLanguageConfig(language).key;
  // Replies are persona-styled now, so a cached reply must never be served
  // to a different personality (shared scope previously ignored this).
  const personaKey = String(personality ?? "").trim().toLowerCase().slice(0, 32);

  const wordCount = normalizedMessage.split(" ").filter(Boolean).length;
  const lifestyleToolSet = new Set(
    Array.isArray(matchedLifestyleToolNames) ? matchedLifestyleToolNames : []
  );
  const hasUncacheableLifestyle = [...lifestyleToolSet].some(
    (name) => UNCACHEABLE_LIFESTYLE_TOOLS.has(name) || UNCACHEABLE_COMMERCE_TRAVEL_TOOLS.has(name)
  );

  if (
    matchedBasicToolNames.includes("getCurrentDateTime") ||
    hasUncacheableLifestyle ||
    UNCACHEABLE_COMMERCE_TRAVEL_PATTERN.test(normalizedMessage) ||
    PREFERENCE_MUTATION_OR_UNCACHEABLE_PATTERN.test(normalizedMessage) ||
    MEMORY_MUTATION_PATTERN.test(normalizedMessage) ||
    CREATIVE_VARIETY_PATTERN.test(normalizedMessage) ||
    RELATIVE_MINUTE_REMINDER_PATTERN.test(normalizedMessage)
  ) {
    return { cacheable: false, key: null };
  }

  const cacheableLifestyleTools = [...lifestyleToolSet]
    .filter((name) => CACHEABLE_LIFESTYLE_TOOLS.has(name))
    .sort();

  // Single/two-word messages could be location answers like "Tamil Nadu" or "Chennai"
  if (
    wordCount <= 2 &&
    matchedBasicToolNames.length === 0 &&
    cacheableLifestyleTools.length === 0
  ) {
    return { cacheable: false, key: null };
  }

  // Pure personalized lifestyle reply (never mix with live weather/gold/stock)
  if (cacheableLifestyleTools.length > 0 && matchedBasicToolNames.length === 0) {
    const needsFoodLocation = cacheableLifestyleTools.includes("recommendMeals");
    if (needsFoodLocation) {
      // Do not read or write stale cache when location is missing/expired or when changing location
      if (
        !foodLocation ||
        !foodLocation.savedAtMs ||
        (explicitFoodLocation && explicitFoodLocation.location !== foodLocation.location)
      ) {
        return { cacheable: false, key: null, deferPostSaveLifestyleKey: true };
      }
    }

    const lifestyleDigest = await sha256Hex(
      JSON.stringify({
        v: 2,
        language: languageKey,
        personality: personaKey,
        profileId: String(profileId || "default"),
        prefsUpdatedAt: prefs?.updatedAt || "",
        foodLocationSavedAtMs: foodLocation?.savedAtMs || 0,
        tools: cacheableLifestyleTools,
        message: normalizedMessage
      })
    );

    return {
      cacheable: true,
      scope: "lifestyle",
      lifestyleTools: cacheableLifestyleTools,
      key: `lifestyle\0${languageKey}\0${todayIso}\0${lifestyleDigest}`
    };
  }

  const isPureNonCalendarDeviceAction =
    matchedBasicToolNames.length === 1 &&
    matchedBasicToolNames[0] === "executeDeviceAction" &&
    !/\b(?:remind|calendar|event|meeting|appointment|tomorrow|today)\b/i.test(normalizedMessage);

  const hasSessionContext =
    (Array.isArray(history) && history.length > 0) ||
    Boolean(memory && memory.trim()) ||
    cacheableLifestyleTools.length > 0;

  const isStandaloneLengthOrBasic = wordCount >= 4 || matchedBasicToolNames.length > 0;

  const isSharedScope =
    cacheableLifestyleTools.length === 0 &&
    (!hasSessionContext ||
      isPureNonCalendarDeviceAction ||
      (isStandaloneLengthOrBasic && !CONTEXTUAL_OR_PERSONAL_PATTERN.test(normalizedMessage)));

  const needsDateBucket =
    matchedBasicToolNames.some((n) => n !== "executeDeviceAction") ||
    DATE_SENSITIVE_QUERY_PATTERN.test(normalizedMessage) ||
    /\b(?:remind|calendar|event|meeting|appointment|tomorrow)\b/i.test(normalizedMessage);

  const datePart = needsDateBucket ? todayIso : "evergreen";

  if (isSharedScope) {
    return {
      cacheable: true,
      scope: "shared",
      key: `shared\0v5\0${languageKey}\0${personaKey}\0${datePart}\0${normalizedMessage}`
    };
  }

  const sessionDigest = await sha256Hex(
    JSON.stringify({
      language: languageKey,
      personality: personaKey,
      profileId,
      prefsUpdatedAt: prefs?.updatedAt || "",
      foodLocationSavedAtMs: foodLocation?.savedAtMs || 0,
      memory: String(memory || "").trim(),
      history: Array.isArray(history) ? history : []
    })
  );

  return {
    cacheable: true,
    scope: "session",
    key: `session\0v4\0${languageKey}\0${datePart}\0${sessionDigest}\0${normalizedMessage}`
  };
}

function clampLifestyleTtlMs(value, fallbackMs) {
  if (typeof value !== "number" || !Number.isFinite(value)) return fallbackMs;
  return Math.max(10 * 60 * 1000, Math.min(30 * 60 * 1000, Math.round(value)));
}

export function resolveResponseCacheTtlMs({
  matchedBasicToolNames = [],
  routeInfo = null,
  executedTools = [],
  deviceAction = null,
  lifestyleTtls = null
}) {
  if (routeInfo?.isQuotaFallback || routeInfo?.tier === "FOOD_LOCATION_GATE") {
    return 0;
  }

  if (executedTools.some((t) => t && (t.ok === false || t.incomplete === true))) {
    return 0;
  }

  const allToolNames = new Set([
    ...matchedBasicToolNames,
    ...(Array.isArray(routeInfo?.toolNames) ? routeInfo.toolNames : []),
    ...executedTools.map((t) => t?.name).filter(Boolean)
  ]);

  if (
    allToolNames.has("getCurrentDateTime") ||
    allToolNames.has("managePreferences") ||
    allToolNames.has("searchRecipes") ||
    allToolNames.has("compareProducts") ||
    [...allToolNames].some((name) => UNCACHEABLE_COMMERCE_TRAVEL_TOOLS.has(name))
  ) {
    return 0;
  }
  if (allToolNames.has("getStockQuote") || allToolNames.has("analyzeStock")) {
    return CACHE_TTLS_MS.STOCK_QUOTE;
  }
  if (allToolNames.has("getWeather")) {
    return CACHE_TTLS_MS.WEATHER;
  }
  if (allToolNames.has("convertCurrency") || allToolNames.has("fetchWebpage")) {
    return CACHE_TTLS_MS.SEARCH_AND_FX;
  }
  if (allToolNames.has("getGoldPrice")) {
    return CACHE_TTLS_MS.GOLD_PRICE;
  }
  if (allToolNames.has("recommendMeals")) {
    return clampLifestyleTtlMs(lifestyleTtls?.recommendMeals, CACHE_TTLS_MS.LIFESTYLE_MEALS);
  }
  if (allToolNames.has("suggestDressColors")) {
    return clampLifestyleTtlMs(
      lifestyleTtls?.suggestDressColors,
      CACHE_TTLS_MS.LIFESTYLE_DRESS_COLORS
    );
  }
  if (allToolNames.has("recommendOutfit")) {
    return clampLifestyleTtlMs(lifestyleTtls?.recommendOutfit, CACHE_TTLS_MS.LIFESTYLE_OUTFIT);
  }
  if (allToolNames.has("recommendCosmetics")) {
    return clampLifestyleTtlMs(
      lifestyleTtls?.recommendCosmetics,
      CACHE_TTLS_MS.LIFESTYLE_COSMETICS
    );
  }
  if (allToolNames.has("webSearch")) {
    return CACHE_TTLS_MS.SEARCH_AND_FX;
  }
  if (allToolNames.has("getPublicHolidays") || deviceAction?.type === "create_calendar_event") {
    return CACHE_TTLS_MS.HOLIDAYS_AND_CALENDAR;
  }
  return CACHE_TTLS_MS.STATIC_FAQ;
}
