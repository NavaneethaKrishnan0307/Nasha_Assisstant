import { coerceOptionalNumber, coerceOptionalString } from "../utils.js";
import {
  FOOD_DELIVERY_SUPPORTED_MARKETPLACES,
  getActorSpec,
  getMissingProviderReport,
  PRIMARY_EIGHT_ACTORS
} from "./apifyActorRegistry.js";
import { createApifyClient } from "./apifyClient.js";
import { rankUnifiedSearchResults } from "./comparisonService.js";
import {
  formatNewsListMarkdown,
  formatPlacesListMarkdown,
  formatProductComparisonMarkdown,
  formatYouTubeListMarkdown
} from "./responseFormatter.js";
import {
  normalizeAiSearchAnswersItems,
  normalizeAmazonJungleeItems,
  normalizeFoodDeliveryActorItems,
  normalizeGeminiSearchItems,
  normalizeGoogleNewsItems,
  normalizeGooglePlacesItems,
  normalizeGoogleSearchItems,
  normalizeYouTubeItems
} from "./resultNormalizer.js";
import { createSearchStorageStore, STORAGE_AREAS } from "./searchStorageStore.js";
import { createSupabaseRepository } from "./supabaseRepository.js";
import { buildVerifiedTimestamp, DATA_VERIFICATION_STATUS } from "./verification.js";

const QUICK_COMMERCE_GROCERY_GUARD = /\b(?:blinkit|zepto|instamart|swiggy\s+instamart)\b/i;

export function createEightActorsService({
  fetchImpl = fetch,
  env = {},
  nowProvider = () => new Date(),
  timeoutMs = 20_000,
  apifyClient = null,
  storageStore = null,
  cache = null,
  waitUntil = null
} = {}) {
  const activeStorage =
    storageStore ||
    createSearchStorageStore({
      kv: env?.USER_PREFERENCES_KV || null,
      env,
      nowProvider
    });
  const activeSupabase =
    env?.SUPABASE_URL && (env?.SUPABASE_SECRET_KEY || env?.SUPABASE_SERVICE_ROLE_KEY)
      ? createSupabaseRepository({ env, fetchImpl, nowProvider })
      : null;

  const activeApifyClient =
    apifyClient ||
    createApifyClient({
      env,
      fetchImpl,
      cache,
      waitUntil,
      timeoutMs,
      nowProvider,
      storageStore: activeStorage
    });

  async function saveRawAndNormalized({ actorId, query, intent, rawItems, normalizedResults }) {
    const rawSaved = await activeStorage
      .saveRawActorResult({
        actorId,
        query,
        rawItems: rawItems.slice(0, 25),
        source: actorId
      })
      .catch(() => null);

    if (Array.isArray(normalizedResults) && normalizedResults.length > 0) {
      await activeStorage
        .saveRecord(STORAGE_AREAS.NORMALIZED_SEARCH_RESULTS, {
          id: rawSaved?.id ? `norm_${rawSaved.id}` : undefined,
          query,
          intent,
          actor_id: actorId,
          raw_reference_id: rawSaved?.id || null,
          source: actorId,
          count: normalizedResults.length,
          results: normalizedResults.slice(0, 15)
        })
        .catch(() => null);
    }

    return rawSaved?.id || null;
  }

  async function searchLocalPlaces({
    query = "",
    location = "",
    city = "",
    category = "",
    maxResults = 6
  } = {}) {
    const cleanQuery = coerceOptionalString(query) || coerceOptionalString(category);
    const cleanLocation = coerceOptionalString(location || city);
    if (!cleanQuery && !cleanLocation) {
      return {
        ok: false,
        error: "MISSING_LOCAL_QUERY",
        message: "Please tell me what kind of place you are looking for and the city or locality."
      };
    }

    const spec = PRIMARY_EIGHT_ACTORS.GOOGLE_PLACES;
    const effectiveMax = Math.max(1, Math.min(spec.hardMaxResults, Number(maxResults) || spec.defaultMaxResults));
    const searchQuery = [cleanQuery, cleanLocation ? `near ${cleanLocation}` : ""].filter(Boolean).join(" ");
    const input = spec.buildInput({
      query: cleanQuery || cleanLocation,
      location: cleanLocation,
      city: coerceOptionalString(city) || cleanLocation,
      maxResults: effectiveMax
    });

    const timestamp = buildVerifiedTimestamp(nowProvider);
    const runRes = await activeApifyClient.runActorAndGetDataset({
      platformKey: "google_places",
      actorId: spec.actorId,
      actorApiId: spec.actorApiId,
      actorSpec: spec,
      input,
      query: searchQuery,
      maxItems: effectiveMax
    });

    if (!runRes.ok) {
      return {
        ok: false,
        actorId: spec.actorId,
        error: runRes.error || "APIFY_RUN_FAILED",
        message: runRes.message || "Google Places search could not be completed right now.",
        results: []
      };
    }

    const rawId = await saveRawAndNormalized({
      actorId: spec.actorId,
      query: searchQuery,
      intent: "LOCAL_BUSINESS_SEARCH",
      rawItems: runRes.items || [],
      normalizedResults: []
    });

    const results = normalizeGooglePlacesItems(runRes.items || [], {
      query: searchQuery,
      intent: "LOCAL_BUSINESS_SEARCH",
      rawReferenceId: rawId,
      retrievedAt: runRes.retrievedAt || timestamp.iso
    });

    for (const r of results.slice(0, 12)) {
      await activeStorage
        .saveRecord(STORAGE_AREAS.BUSINESS_CATALOGUE, {
          id: r.structured_fields.place_id || undefined,
          source: spec.actorId,
          ...r.structured_fields
        })
        .catch(() => null);
    }

    await activeStorage
      .saveRecord(STORAGE_AREAS.NORMALIZED_SEARCH_RESULTS, {
        query: searchQuery,
        intent: "LOCAL_BUSINESS_SEARCH",
        actor_id: spec.actorId,
        raw_reference_id: rawId,
        source: spec.actorId,
        count: results.length,
        results: results.slice(0, 10)
      })
      .catch(() => null);

    return {
      ok: true,
      source: spec.actorId,
      actorId: spec.actorId,
      query: searchQuery,
      location: cleanLocation || null,
      collectedAt: runRes.retrievedAt || timestamp.iso,
      verificationStatus:
        results.length > 0 ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED : DATA_VERIFICATION_STATUS.UNAVAILABLE,
      results,
      liveBookingInventoryNote:
        "Google Places provides business locations, ratings, addresses, phones, websites, hours, and Google Maps links—not live cinema showtimes, ticket inventory, or bus ticket availability.",
      formattedMarkdown: formatPlacesListMarkdown(results, {
        source: spec.actorId,
        collectedAt: runRes.retrievedAt || timestamp.iso
      })
    };
  }

  async function searchNews({
    query = "",
    topic = "",
    mode = "Search",
    gl = "IN",
    maxResults = 8,
    verifyWithGoogleSearch = false
  } = {}) {
    const cleanQuery = coerceOptionalString(query);
    const cleanTopic = coerceOptionalString(topic).toUpperCase();
    if (!cleanQuery && !cleanTopic && mode !== "Trending") {
      return {
        ok: false,
        error: "MISSING_NEWS_QUERY",
        message: "Please specify a news topic or search query."
      };
    }

    const spec = PRIMARY_EIGHT_ACTORS.GOOGLE_NEWS;
    const effectiveMax = Math.max(1, Math.min(spec.hardMaxResults, Number(maxResults) || spec.defaultMaxResults));
    const input = spec.buildInput({
      query: cleanQuery,
      topic: cleanTopic,
      mode: cleanQuery ? "Search" : cleanTopic ? "Topic Feed" : mode,
      gl,
      maxResults: effectiveMax
    });

    const timestamp = buildVerifiedTimestamp(nowProvider);
    const runRes = await activeApifyClient.runActorAndGetDataset({
      platformKey: "google_news",
      actorId: spec.actorId,
      actorApiId: spec.actorApiId,
      actorSpec: spec,
      input,
      query: cleanQuery || cleanTopic || "Trending",
      maxItems: effectiveMax
    });

    if (!runRes.ok) {
      return {
        ok: false,
        actorId: spec.actorId,
        error: runRes.error || "APIFY_RUN_FAILED",
        message: runRes.message || "Google News fetch failed.",
        articles: []
      };
    }

    const rawId = await saveRawAndNormalized({
      actorId: spec.actorId,
      query: cleanQuery || cleanTopic || "Trending",
      intent: "NEWS_SEARCH",
      rawItems: runRes.items || [],
      normalizedResults: []
    });

    const articles = normalizeGoogleNewsItems(runRes.items || [], {
      query: cleanQuery || cleanTopic || "Trending",
      intent: "NEWS_SEARCH",
      rawReferenceId: rawId,
      retrievedAt: runRes.retrievedAt || timestamp.iso
    });

    for (const a of articles.slice(0, 15)) {
      await activeStorage
        .saveRecord(STORAGE_AREAS.NEWS_ARTICLES, {
          source: spec.actorId,
          ...a.structured_fields
        })
        .catch(() => null);
    }

    await activeStorage
      .saveRecord(STORAGE_AREAS.NORMALIZED_SEARCH_RESULTS, {
        query: cleanQuery || cleanTopic || "Trending",
        intent: "NEWS_SEARCH",
        actor_id: spec.actorId,
        raw_reference_id: rawId,
        source: spec.actorId,
        count: articles.length,
        results: articles.slice(0, 10)
      })
      .catch(() => null);

    let verificationResults = [];
    if (verifyWithGoogleSearch && cleanQuery) {
      const verifyRes = await searchWebGoogle({ query: cleanQuery, maxResults: 5 }).catch(() => null);
      if (verifyRes?.ok) {
        verificationResults = verifyRes.results || [];
      }
    }

    return {
      ok: true,
      source: spec.actorId,
      actorId: spec.actorId,
      query: cleanQuery || cleanTopic || "Trending",
      collectedAt: runRes.retrievedAt || timestamp.iso,
      verificationStatus:
        articles.length > 0 ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED : DATA_VERIFICATION_STATUS.UNAVAILABLE,
      articles,
      ...(verificationResults.length > 0 ? { verificationResults } : {}),
      formattedMarkdown: formatNewsListMarkdown(articles, {
        source: spec.actorId,
        collectedAt: runRes.retrievedAt || timestamp.iso
      })
    };
  }

  async function searchWebGoogle({
    query = "",
    site = "",
    quickDateRange = "",
    maxResults = 10
  } = {}) {
    const cleanQuery = coerceOptionalString(query);
    if (!cleanQuery) {
      return {
        ok: false,
        error: "MISSING_SEARCH_QUERY",
        message: "Please tell me what you want to search on Google."
      };
    }

    const spec = PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH;
    const effectiveMax = Math.max(1, Math.min(spec.hardMaxResults, Number(maxResults) || spec.defaultMaxResults));
    const input = spec.buildInput({
      query: cleanQuery,
      site,
      quickDateRange,
      maxResults: effectiveMax
    });

    const timestamp = buildVerifiedTimestamp(nowProvider);
    const runRes = await activeApifyClient.runActorAndGetDataset({
      platformKey: "google_search",
      actorId: spec.actorId,
      actorApiId: spec.actorApiId,
      actorSpec: spec,
      input,
      query: cleanQuery,
      maxItems: 5 // google-search-scraper outputs 1 page item containing organicResults[]
    });

    if (!runRes.ok) {
      return {
        ok: false,
        actorId: spec.actorId,
        error: runRes.error || "APIFY_RUN_FAILED",
        message: runRes.message || "Google Search could not be completed.",
        results: []
      };
    }

    const results = normalizeGoogleSearchItems(runRes.items || [], {
      query: cleanQuery,
      intent: "WEB_SEARCH",
      retrievedAt: runRes.retrievedAt || timestamp.iso
    }).slice(0, effectiveMax);

    await saveRawAndNormalized({
      actorId: spec.actorId,
      query: cleanQuery,
      intent: "WEB_SEARCH",
      rawItems: runRes.items || [],
      normalizedResults: results
    });

    return {
      ok: true,
      source: spec.actorId,
      actorId: spec.actorId,
      query: cleanQuery,
      collectedAt: runRes.retrievedAt || timestamp.iso,
      verificationStatus:
        results.length > 0 ? DATA_VERIFICATION_STATUS.PROVIDER_REPORTED : DATA_VERIFICATION_STATUS.UNAVAILABLE,
      results
    };
  }

  async function verifyClaimOrNews({ query = "", maxResults = 5 } = {}) {
    const cleanQuery = coerceOptionalString(query);
    if (!cleanQuery) {
      return { ok: false, error: "MISSING_QUERY", message: "Please provide a claim or topic to verify." };
    }

    const [newsRes, webRes] = await Promise.all([
      searchNews({ query: cleanQuery, maxResults }),
      searchWebGoogle({ query: cleanQuery, maxResults })
    ]);

    const combined = rankUnifiedSearchResults([
      ...(newsRes.ok ? newsRes.articles || [] : []),
      ...(webRes.ok ? webRes.results || [] : [])
    ]);

    return {
      ok: newsRes.ok || webRes.ok,
      source: `${PRIMARY_EIGHT_ACTORS.GOOGLE_NEWS.actorId} + ${PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH.actorId}`,
      query: cleanQuery,
      collectedAt: nowProvider().toISOString(),
      newsCount: (newsRes.articles || []).length,
      webCount: (webRes.results || []).length,
      results: combined
    };
  }

  async function searchAmazon({ query = "", asin = "", maxResults = 8 } = {}) {
    const cleanQuery = coerceOptionalString(query);
    const cleanAsin = coerceOptionalString(asin);
    if (!cleanQuery && !cleanAsin) {
      return {
        ok: false,
        error: "MISSING_PRODUCT_QUERY",
        message: "Please provide a product name or ASIN to search on Amazon India."
      };
    }

    const spec = PRIMARY_EIGHT_ACTORS.AMAZON_PRODUCTS;
    const effectiveMax = Math.max(1, Math.min(spec.hardMaxResults, Number(maxResults) || spec.defaultMaxResults));
    const input = spec.buildInput({
      query: cleanQuery,
      asin: cleanAsin,
      maxResults: effectiveMax,
      scrapeProductDetails: true
    });

    const timestamp = buildVerifiedTimestamp(nowProvider);
    const fallbackUrl = cleanAsin
      ? `https://www.amazon.in/dp/${encodeURIComponent(cleanAsin)}`
      : `https://www.amazon.in/s?k=${encodeURIComponent(cleanQuery)}`;

    const runRes = await activeApifyClient.runActorAndGetDataset({
      platformKey: "amazon",
      actorId: spec.actorId,
      actorApiId: spec.actorApiId,
      actorSpec: spec,
      input,
      query: cleanQuery || cleanAsin,
      maxItems: effectiveMax
    });

    if (!runRes.ok) {
      return {
        ok: false,
        actorId: spec.actorId,
        error: runRes.error || "APIFY_RUN_FAILED",
        message: runRes.message || "Amazon product search failed.",
        items: []
      };
    }

    const items = normalizeAmazonJungleeItems(runRes.items || [], {
      query: cleanQuery || cleanAsin,
      intent: "AMAZON_PRODUCT_SEARCH",
      fallbackSearchUrl: fallbackUrl,
      retrievedAt: runRes.retrievedAt || timestamp.iso,
      dataFreshness: runRes.dataFreshness || "LIVE"
    });

    await saveRawAndNormalized({
      actorId: spec.actorId,
      query: cleanQuery || cleanAsin,
      intent: "AMAZON_PRODUCT_SEARCH",
      rawItems: runRes.items || [],
      normalizedResults: items.map((i) => i.commonResult).filter(Boolean)
    });

    for (const item of items.slice(0, 10)) {
      if (item.productSchema) {
        await activeStorage
          .saveRecord(STORAGE_AREAS.PRODUCT_CATALOGUE, {
            id: item.asin || undefined,
            ...item.productSchema
          })
          .catch(() => null);
        if (item.productPrice !== null) {
          await activeStorage
            .saveRecord(STORAGE_AREAS.PRODUCT_PRICE_HISTORY, {
              product_id: item.asin || item.productName,
              platform: "Amazon India",
              product_name: item.productName,
              selling_price: item.productPrice,
              mrp: item.mrp,
              currency: item.currency,
              source: spec.actorId
            })
            .catch(() => null);
        }
      }
    }

    if (activeSupabase && items.length > 0) {
      await activeSupabase
        .persistProductsBatch(items.slice(0, 10), {
          query: cleanQuery || cleanAsin,
          domain: "shopping",
          source: spec.actorId
        })
        .catch(() => null);
    }

    return {
      ok: true,
      source: spec.actorId,
      actorId: spec.actorId,
      query: cleanQuery || cleanAsin,
      collectedAt: runRes.retrievedAt || timestamp.iso,
      items,
      formattedMarkdown: formatProductComparisonMarkdown(
        {
          query: cleanQuery || cleanAsin,
          items,
          lastCheckedAt: runRes.retrievedAt || timestamp.iso
        },
        {
          source: spec.actorId,
          collectedAt: runRes.retrievedAt || timestamp.iso
        }
      )
    };
  }

  async function searchFoodDelivery({
    query = "",
    location = "",
    marketplaces = ["www.swiggy.com", "www.zomato.com"],
    scrapeMode = "Restaurants (sellers)",
    maxResults = 6
  } = {}) {
    const cleanQuery = coerceOptionalString(query);
    const cleanLoc = coerceOptionalString(location);

    // Explicitly guard against assuming food-delivery-scraper supports Indian quick-commerce groceries
    if (QUICK_COMMERCE_GROCERY_GUARD.test(`${cleanQuery} ${(marketplaces || []).join(" ")}`)) {
      return {
        ok: false,
        error: "UNSUPPORTED_QUICK_COMMERCE_PLATFORM",
        missingProvider: true,
        unsupportedPlatforms: ["Blinkit", "Zepto", "Swiggy Instamart"],
        message:
          "e-commerce/food-delivery-scraper supports restaurant food delivery (Swiggy Restaurants, Zomato, Uber Eats, etc.) and does NOT support Indian quick-commerce grocery inventory (Blinkit, Zepto, Swiggy Instamart). Configure dedicated quick-commerce APIs/Actors first.",
        results: []
      };
    }

    const allowedMarkets = (Array.isArray(marketplaces) ? marketplaces : [marketplaces])
      .map((m) => String(m || "").trim().toLowerCase())
      .filter((m) => FOOD_DELIVERY_SUPPORTED_MARKETPLACES.includes(m));
    if (allowedMarkets.length === 0) {
      return {
        ok: false,
        error: "UNSUPPORTED_FOOD_MARKETPLACE",
        supportedMarketplaces: FOOD_DELIVERY_SUPPORTED_MARKETPLACES,
        message:
          "Requested food marketplace is not in the confirmed schema for e-commerce/food-delivery-scraper."
      };
    }

    const spec = PRIMARY_EIGHT_ACTORS.FOOD_DELIVERY;
    const effectiveMax = Math.max(1, Math.min(spec.hardMaxResults, Number(maxResults) || spec.defaultMaxResults));
    const input = spec.buildInput({
      keywordDelivery: cleanQuery,
      addressDelivery: cleanLoc,
      marketplacesDelivery: allowedMarkets,
      scrapeModeDelivery: scrapeMode,
      maxResults: effectiveMax
    });

    const timestamp = buildVerifiedTimestamp(nowProvider);
    const runRes = await activeApifyClient.runActorAndGetDataset({
      platformKey: "food_delivery",
      actorId: spec.actorId,
      actorApiId: spec.actorApiId,
      actorSpec: spec,
      input,
      query: [cleanQuery, cleanLoc].filter(Boolean).join(" "),
      maxItems: effectiveMax
    });

    if (!runRes.ok) {
      return {
        ok: false,
        actorId: spec.actorId,
        error: runRes.error || "APIFY_RUN_FAILED",
        message: runRes.message || "Food delivery search failed.",
        results: []
      };
    }

    const items = normalizeFoodDeliveryActorItems(runRes.items || [], {
      query: cleanQuery,
      location: cleanLoc,
      retrievedAt: runRes.retrievedAt || timestamp.iso
    });

    await saveRawAndNormalized({
      actorId: spec.actorId,
      query: [cleanQuery, cleanLoc].filter(Boolean).join(" "),
      intent: "FOOD_DELIVERY_SEARCH",
      rawItems: runRes.items || [],
      normalizedResults: items.map((i) => i.commonResult)
    });

    return {
      ok: true,
      source: spec.actorId,
      actorId: spec.actorId,
      query: cleanQuery,
      location: cleanLoc || null,
      collectedAt: runRes.retrievedAt || timestamp.iso,
      items
    };
  }

  async function searchYouTube({
    query = "",
    includeSubtitles = false,
    sortingOrder = "relevance",
    dateFilter = "",
    maxResults = 5
  } = {}) {
    const cleanQuery = coerceOptionalString(query);
    if (!cleanQuery) {
      return {
        ok: false,
        error: "MISSING_YOUTUBE_QUERY",
        message: "Please tell me what YouTube videos or tutorials you are looking for."
      };
    }

    const spec = PRIMARY_EIGHT_ACTORS.YOUTUBE;
    const effectiveMax = Math.max(1, Math.min(spec.hardMaxResults, Number(maxResults) || spec.defaultMaxResults));
    const input = spec.buildInput({
      query: cleanQuery,
      includeSubtitles: Boolean(includeSubtitles),
      sortingOrder,
      dateFilter,
      maxResults: effectiveMax
    });

    const timestamp = buildVerifiedTimestamp(nowProvider);
    const runRes = await activeApifyClient.runActorAndGetDataset({
      platformKey: "youtube",
      actorId: spec.actorId,
      actorApiId: spec.actorApiId,
      actorSpec: spec,
      input,
      query: cleanQuery,
      maxItems: effectiveMax
    });

    if (!runRes.ok) {
      return {
        ok: false,
        actorId: spec.actorId,
        error: runRes.error || "APIFY_RUN_FAILED",
        message: runRes.message || "YouTube search failed.",
        videos: []
      };
    }

    const rawId = await saveRawAndNormalized({
      actorId: spec.actorId,
      query: cleanQuery,
      intent: "YOUTUBE_SEARCH",
      rawItems: runRes.items || [],
      normalizedResults: []
    });

    const videos = normalizeYouTubeItems(runRes.items || [], {
      query: cleanQuery,
      intent: "YOUTUBE_SEARCH",
      rawReferenceId: rawId,
      retrievedAt: runRes.retrievedAt || timestamp.iso
    });

    for (const v of videos.slice(0, 12)) {
      await activeStorage
        .saveRecord(STORAGE_AREAS.YOUTUBE_VIDEOS, {
          id: v.structured_fields.video_id || undefined,
          source: spec.actorId,
          ...v.structured_fields
        })
        .catch(() => null);
    }

    await activeStorage
      .saveRecord(STORAGE_AREAS.NORMALIZED_SEARCH_RESULTS, {
        query: cleanQuery,
        intent: "YOUTUBE_SEARCH",
        actor_id: spec.actorId,
        raw_reference_id: rawId,
        source: spec.actorId,
        count: videos.length,
        results: videos.slice(0, 10)
      })
      .catch(() => null);

    return {
      ok: true,
      source: spec.actorId,
      actorId: spec.actorId,
      query: cleanQuery,
      collectedAt: runRes.retrievedAt || timestamp.iso,
      videos,
      formattedMarkdown: formatYouTubeListMarkdown(videos, {
        source: spec.actorId,
        collectedAt: runRes.retrievedAt || timestamp.iso
      })
    };
  }

  async function researchWithGemini({
    query = "",
    countryCode = "in",
    verifyPrimarySources = true
  } = {}) {
    const cleanQuery = coerceOptionalString(query);
    if (!cleanQuery) {
      return {
        ok: false,
        error: "MISSING_RESEARCH_QUERY",
        message: "Please tell me what topic or question you would like me to research."
      };
    }

    const spec = PRIMARY_EIGHT_ACTORS.GEMINI_SEARCH;
    const input = spec.buildInput({ query: cleanQuery, countryCode });
    const timestamp = buildVerifiedTimestamp(nowProvider);

    const tasks = [
      activeApifyClient.runActorAndGetDataset({
        platformKey: "gemini_search",
        actorId: spec.actorId,
        actorApiId: spec.actorApiId,
        actorSpec: spec,
        input,
        query: cleanQuery,
        maxItems: 2
      })
    ];
    if (verifyPrimarySources) {
      tasks.push(searchWebGoogle({ query: cleanQuery, maxResults: 5 }).catch(() => null));
    }

    const [geminiRes, googleVerifyRes] = await Promise.all(tasks);
    if (!geminiRes.ok) {
      // Fallback to Google Search alone if Gemini Search failed or hit budget
      if (googleVerifyRes?.ok && googleVerifyRes.results?.length > 0) {
        return {
          ok: true,
          source: PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH.actorId,
          degradedFrom: spec.actorId,
          degradedReason: geminiRes.error,
          query: cleanQuery,
          collectedAt: timestamp.iso,
          answers: [],
          verificationResults: googleVerifyRes.results,
          note: "Gemini research was unavailable; showing Google Search primary web sources instead."
        };
      }
      return {
        ok: false,
        actorId: spec.actorId,
        error: geminiRes.error || "APIFY_RUN_FAILED",
        message: geminiRes.message || "Gemini research failed.",
        answers: []
      };
    }

    const answers = normalizeGeminiSearchItems(geminiRes.items || [], {
      query: cleanQuery,
      intent: "AI_RESEARCH",
      retrievedAt: geminiRes.retrievedAt || timestamp.iso
    });

    await saveRawAndNormalized({
      actorId: spec.actorId,
      query: cleanQuery,
      intent: "AI_RESEARCH",
      rawItems: geminiRes.items || [],
      normalizedResults: answers
    });

    for (const ans of answers) {
      await activeStorage
        .saveRecord(STORAGE_AREAS.RESEARCH_ANSWERS, {
          source: spec.actorId,
          query: cleanQuery,
          ...ans.structured_fields
        })
        .catch(() => null);
    }

    return {
      ok: true,
      source: spec.actorId,
      actorId: spec.actorId,
      query: cleanQuery,
      collectedAt: geminiRes.retrievedAt || timestamp.iso,
      answers,
      verificationResults: googleVerifyRes?.ok ? googleVerifyRes.results || [] : [],
      verificationDisclaimer:
        "Gemini synthesis is cross-checked against Google Search sources; verify live prices, dates, and bookings on primary pages."
    };
  }

  async function getAiSearchAnswers({
    query = "",
    engines = ["perplexity"],
    country = "IN",
    readMode = "auto",
    maxItems = 3
  } = {}) {
    const cleanQuery = coerceOptionalString(query);
    if (!cleanQuery) {
      return {
        ok: false,
        error: "MISSING_QUERY",
        message: "Please provide a query for AI Search Answers."
      };
    }

    const spec = PRIMARY_EIGHT_ACTORS.AI_SEARCH_ANSWERS;
    const requestedEngines = Array.isArray(engines) ? engines : [engines];
    const supportedSet = new Set(spec.supportedEngines);
    const validEngines = requestedEngines
      .map((e) => String(e || "").trim().toLowerCase())
      .filter((e) => supportedSet.has(e));

    if (validEngines.length === 0) {
      return {
        ok: false,
        error: "UNSUPPORTED_AI_ENGINE",
        supportedEngines: spec.supportedEngines,
        message: `Requested engine is not supported by ${spec.actorId}. Supported engines: ${spec.supportedEngines.join(", ")}.`
      };
    }

    const input = spec.buildInput({
      query: cleanQuery,
      engines: validEngines,
      country,
      readMode,
      maxItems
    });
    const timestamp = buildVerifiedTimestamp(nowProvider);

    const runRes = await activeApifyClient.runActorAndGetDataset({
      platformKey: "ai_search_answers",
      actorId: spec.actorId,
      actorApiId: spec.actorApiId,
      actorSpec: spec,
      input,
      query: cleanQuery,
      maxItems
    });

    if (!runRes.ok) {
      return {
        ok: false,
        actorId: spec.actorId,
        error: runRes.error || "APIFY_RUN_FAILED",
        message: runRes.message || "AI Search Answers failed.",
        answers: []
      };
    }

    const answers = normalizeAiSearchAnswersItems(runRes.items || [], {
      query: cleanQuery,
      intent: "AI_SEARCH_ANSWERS",
      retrievedAt: runRes.retrievedAt || timestamp.iso
    });

    await saveRawAndNormalized({
      actorId: spec.actorId,
      query: cleanQuery,
      intent: "AI_SEARCH_ANSWERS",
      rawItems: runRes.items || [],
      normalizedResults: answers
    });

    for (const ans of answers) {
      await activeStorage
        .saveRecord(STORAGE_AREAS.RESEARCH_ANSWERS, {
          source: spec.actorId,
          query: cleanQuery,
          ...ans.structured_fields
        })
        .catch(() => null);
    }

    return {
      ok: true,
      source: spec.actorId,
      actorId: spec.actorId,
      query: cleanQuery,
      engines: validEngines,
      collectedAt: runRes.retrievedAt || timestamp.iso,
      answers
    };
  }

  async function searchProductReviews({
    query = "",
    product = "",
    includeAmazon = false,
    maxResults = 5
  } = {}) {
    const cleanProduct = coerceOptionalString(product || query);
    if (!cleanProduct) {
      return {
        ok: false,
        error: "MISSING_PRODUCT",
        message: "Please tell me which product you want reviews for."
      };
    }

    const tasks = [
      searchYouTube({ query: `${cleanProduct} review`, maxResults }),
      searchWebGoogle({ query: `${cleanProduct} review specs pros cons`, maxResults })
    ];
    if (includeAmazon) {
      tasks.push(searchAmazon({ query: cleanProduct, maxResults: 3 }));
    }

    const [ytRes, webRes, amzRes] = await Promise.all(tasks);
    return {
      ok: Boolean(ytRes?.ok || webRes?.ok || amzRes?.ok),
      product: cleanProduct,
      collectedAt: nowProvider().toISOString(),
      videos: ytRes?.videos || [],
      webReviews: webRes?.results || [],
      ...(amzRes ? { amazonProducts: amzRes.items || [] } : {}),
      formattedMarkdown: ytRes?.videos?.length
        ? ytRes.formattedMarkdown
        : `Fetched web review sources for ${cleanProduct}.`
    };
  }

  async function executeUnifiedSearch({
    intent = "WEB_SEARCH",
    entities = {},
    query = "",
    location = "",
    maxResults = 6
  } = {}) {
    const cleanQuery = coerceOptionalString(entities?.query || query);
    const cleanLoc = coerceOptionalString(entities?.location || location);

    let result;
    switch (intent) {
      case "LOCAL_BUSINESS_SEARCH":
        result = await searchLocalPlaces({ query: cleanQuery, location: cleanLoc, maxResults });
        break;
      case "NEWS_SEARCH":
        result = await searchNews({ query: cleanQuery, maxResults });
        break;
      case "SOURCE_VERIFICATION":
        result = await verifyClaimOrNews({ query: cleanQuery, maxResults });
        break;
      case "AMAZON_PRODUCT_SEARCH":
        result = await searchAmazon({ query: cleanQuery, maxResults });
        break;
      case "FOOD_DELIVERY_SEARCH":
        result = await searchFoodDelivery({ query: cleanQuery, location: cleanLoc, maxResults });
        break;
      case "YOUTUBE_SEARCH":
        result = await searchYouTube({ query: cleanQuery, maxResults });
        break;
      case "PRODUCT_REVIEWS":
        result = await searchProductReviews({ query: cleanQuery, maxResults });
        break;
      case "AI_RESEARCH":
        // Cheaper Google Search first; Gemini Research adds multi-source synthesis + verification
        result = await researchWithGemini({ query: cleanQuery, verifyPrimarySources: true });
        break;
      case "AI_SEARCH_ANSWERS":
        result = await getAiSearchAnswers({ query: cleanQuery, maxItems: 3 });
        break;
      default:
        result = await searchWebGoogle({ query: cleanQuery, maxResults });
        break;
    }

    await activeStorage
      .saveRecord(STORAGE_AREAS.SEARCH_HISTORY, {
        query: cleanQuery,
        intent,
        location: cleanLoc || null,
        ok: Boolean(result?.ok),
        source: result?.source || "eightActorsService"
      })
      .catch(() => null);

    if (activeSupabase && cleanQuery) {
      await activeSupabase
        .persistSearchHistory({
          query: cleanQuery,
          intent,
          location: cleanLoc || null,
          actorsUsed: result?.actorId ? [result.actorId] : [],
          resultCount:
            result?.results?.length ??
            result?.articles?.length ??
            result?.items?.length ??
            result?.videos?.length ??
            0,
          source: result?.source || "eightActorsService"
        })
        .catch(() => null);
    }

    return {
      ...result,
      intent,
      missingProviders: getMissingProviderReport(env)
    };
  }

  return {
    apifyClient: activeApifyClient,
    storageStore: activeStorage,
    searchLocalPlaces,
    searchNews,
    verifyClaimOrNews,
    searchWebGoogle,
    searchAmazon,
    searchFoodDelivery,
    searchYouTube,
    researchWithGemini,
    getAiSearchAnswers,
    searchProductReviews,
    executeUnifiedSearch
  };
}
