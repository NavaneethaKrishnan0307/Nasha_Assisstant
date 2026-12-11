import { coerceOptionalNumber, coerceOptionalString, fetchJsonWithTimeout } from "../utils.js";
import {
  FOOD_DELIVERY_SUPPORTED_MARKETPLACES,
  PRIMARY_EIGHT_ACTORS,
  validateActorInput
} from "./apifyActorRegistry.js";
import { createApifyClient } from "./apifyClient.js";
import { fetchFeedBItems } from "./feedBClient.js";
import { inspectTopCandidateUrls } from "./pageInspector.js";
import { normalizeFoodDeliveryActorItems } from "./resultNormalizer.js";
import { createSearchStorageStore, STORAGE_AREAS } from "./searchStorageStore.js";
import {
  BOOKING_STATES,
  buildVerifiedTimestamp,
  createProviderRateLimiter,
  DATA_VERIFICATION_STATUS
} from "./verification.js";

const zomatoRateLimiter = createProviderRateLimiter({ maxRequests: 20, windowMs: 60_000 });
const QUICK_COMMERCE_GROCERY_GUARD = /\b(?:blinkit|zepto|instamart|swiggy\s+instamart)\b/i;

function slugify(value) {
  return String(value || "")
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, "-")
    .replace(/^-+|-+$/g, "");
}

function extractInrPriceFromText(text = "") {
  const matches = [...String(text || "").matchAll(/(?:₹|Rs\.?|INR)\s*([\d,]+(?:\.\d{1,2})?)/gi)];
  for (const m of matches) {
    const val = Number(m[1].replace(/,/g, ""));
    if (Number.isFinite(val) && val > 10 && val < 50_000) {
      return val;
    }
  }
  return null;
}

function buildOfficialZomatoUrl({ city = "", query = "" } = {}) {
  const citySlug = slugify(city);
  if (citySlug && query) {
    return `https://www.zomato.com/${citySlug}/restaurants?q=${encodeURIComponent(query)}`;
  }
  if (citySlug) {
    return `https://www.zomato.com/${citySlug}`;
  }
  if (query) {
    return `https://www.zomato.com/search?q=${encodeURIComponent(query)}`;
  }
  return "https://www.zomato.com/";
}

async function resolveLocality({ args = {}, preferenceStore = null, profileId = "default" }) {
  const explicit = coerceOptionalString(args.location || args.locality || args.city);
  if (explicit) {
    return { ok: true, locality: explicit, fromSavedPreference: false };
  }
  if (preferenceStore && typeof preferenceStore.getFoodLocation === "function") {
    const saved = await preferenceStore.getFoodLocation(profileId).catch(() => null);
    if (saved?.valid && saved?.record?.displayLocation) {
      return { ok: true, locality: saved.record.displayLocation, fromSavedPreference: true };
    }
  }
  return {
    ok: false,
    error: "MISSING_DELIVERY_LOCATION",
    message:
      "Please tell me your city or locality (for example, 'T. Nagar, Chennai') so I can find restaurants on Zomato."
  };
}

export function createFoodDeliveryService({
  fetchImpl = fetch,
  env = {},
  nowProvider = () => new Date(),
  timeoutMs = 8000,
  webSearchTool = null,
  preferenceStore = null,
  profileId = "default",
  apifyClient = null,
  cache = null,
  waitUntil = null
} = {}) {
  const activeStorage = createSearchStorageStore({
    kv: env?.USER_PREFERENCES_KV || null,
    env,
    nowProvider
  });
  const activeApifyClient =
    apifyClient ||
    createApifyClient({
      env,
      fetchImpl,
      cache,
      waitUntil,
      nowProvider,
      storageStore: activeStorage
    });

  async function searchZomatoRestaurants(args = {}) {
    const query = coerceOptionalString(args.query || args.dish || args.cuisine || args.restaurantName);
    const maxBudget = coerceOptionalNumber(args.maxPrice || args.budget);
    const dietary = coerceOptionalString(args.dietary);

    if (QUICK_COMMERCE_GROCERY_GUARD.test(`${query} ${coerceOptionalString(args.platform)}`)) {
      return {
        ok: false,
        error: "UNSUPPORTED_QUICK_COMMERCE_PLATFORM",
        missingProvider: true,
        unsupportedPlatforms: ["Blinkit", "Zepto", "Swiggy Instamart"],
        message:
          "Food Delivery Scraper (e-commerce/food-delivery-scraper) supports restaurant food delivery (Swiggy Restaurants, Zomato) and does NOT support Blinkit, Zepto, or Swiggy Instamart grocery inventory."
      };
    }

    const loc = await resolveLocality({ args, preferenceStore, profileId });
    if (!loc.ok) return loc;

    const timestamp = buildVerifiedTimestamp(nowProvider);
    const officialUrl = buildOfficialZomatoUrl({ city: loc.locality, query });

    // 1. Optional authorized restaurant/delivery partner endpoint
    const partnerUrl = coerceOptionalString(env?.ZOMATO_PARTNER_API_URL);
    const partnerKey = coerceOptionalString(env?.ZOMATO_PARTNER_API_KEY);
    if (partnerUrl && partnerKey) {
      const rate = zomatoRateLimiter.check("zomato_partner");
      if (rate.allowed) {
        try {
          const url = new URL(partnerUrl);
          if (query) url.searchParams.set("query", query);
          url.searchParams.set("location", loc.locality);
          if (maxBudget) url.searchParams.set("maxBudget", String(maxBudget));

          const data = await fetchJsonWithTimeout(
            url.toString(),
            {
              headers: {
                Authorization: `Bearer ${partnerKey}`,
                "x-api-key": partnerKey,
                Accept: "application/json"
              }
            },
            timeoutMs,
            fetchImpl
          );
          const list = Array.isArray(data?.restaurants) ? data.restaurants : [];
          if (list.length > 0) {
            const restaurants = list.slice(0, 8).map((r) => ({
              restaurantId: coerceOptionalString(r.id) || slugify(r.name),
              name: coerceOptionalString(r.name),
              locality: coerceOptionalString(r.locality) || loc.locality,
              cuisines: Array.isArray(r.cuisines) ? r.cuisines.join(", ") : coerceOptionalString(r.cuisine),
              rating: coerceOptionalNumber(r.rating),
              matchingDish: coerceOptionalString(r.matchingDish) || query || null,
              dishPrice: coerceOptionalNumber(r.dishPrice),
              deliveryCharge: coerceOptionalNumber(r.deliveryCharge),
              deliveryEta: coerceOptionalString(r.deliveryEta) || null,
              availability: coerceOptionalString(r.availability) || "Open",
              zomatoUrl: coerceOptionalString(r.zomatoUrl) || officialUrl,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
            }));

            return {
              ok: true,
              source: "Authorized Restaurant Partner API",
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
              lastCheckedAt: timestamp.iso,
              location: loc.locality,
              query: query || null,
              restaurants,
              officialUrl,
              richPayload: {
                bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
                verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
                lastCheckedAt: timestamp.istLabel,
                restaurants,
                providerAction: {
                  label: "Open on Zomato",
                  url: officialUrl,
                  provider: "Zomato"
                }
              }
            };
          }
        } catch {
          // Fall through cleanly
        }
      }
    }

    // 1b. Free local Feed-B tier (headed browser on home PC, live Zomato listings)
    const feed = await fetchFeedBItems({
      env,
      fetchImpl,
      platform: "zomato",
      query: query || "restaurants",
      location: loc.locality,
      timeoutMs,
      requirePriced: false
    });
    if (feed?.items?.length) {
      const restaurants = feed.items.slice(0, 8).map((it) => ({
        restaurantId: slugify(it.name),
        name: it.name,
        locality: loc.locality,
        cuisines: it.variant || null,
        rating: null,
        matchingDish: query || null,
        dishPrice: null,
        costForTwo: it.price ?? null,
        deliveryCharge: null,
        deliveryEta: null,
        availability: it.inStock === false ? "Closed" : "Open",
        zomatoUrl: it.url || officialUrl,
        verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
      }));
      return {
        ok: true,
        source: "Feed-B (Zomato local browser)",
        verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
        lastCheckedAt: feed.collectedAt || timestamp.iso,
        location: loc.locality,
        query: query || null,
        restaurants,
        officialUrl,
        richPayload: {
          bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
          verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
          lastCheckedAt: timestamp.istLabel,
          restaurants,
          providerAction: {
            label: "Open on Zomato",
            url: officialUrl,
            provider: "Zomato"
          }
        }
      };
    }

    // 2. Confirmed Primary Actor 4 (`e-commerce/food-delivery-scraper`) for supported restaurant marketplaces ONLY
    if (activeApifyClient?.isConfigured?.()) {
      const fdSpec = PRIMARY_EIGHT_ACTORS.FOOD_DELIVERY;
      const requestedMarkets = Array.isArray(args.marketplaces)
        ? args.marketplaces.filter((m) => FOOD_DELIVERY_SUPPORTED_MARKETPLACES.includes(m))
        : ["www.swiggy.com", "www.zomato.com"];
      const input = fdSpec.buildInput({
        keywordDelivery: query || "biryani",
        addressDelivery: loc.locality,
        marketplacesDelivery: requestedMarkets,
        scrapeModeDelivery: args.scrapeMode || "Restaurants (sellers)",
        maxResults: 6
      });
      if (validateActorInput(fdSpec, input).ok) {
        const runRes = await activeApifyClient.runActorAndGetDataset({
          platformKey: "food_delivery",
          actorId: fdSpec.actorId,
          actorApiId: fdSpec.actorApiId,
          actorSpec: fdSpec,
          input,
          query: [query, loc.locality].filter(Boolean).join(" "),
          maxItems: 6
        });
        if (runRes.ok && Array.isArray(runRes.items) && runRes.items.length > 0) {
          const normalized = normalizeFoodDeliveryActorItems(runRes.items, {
            query,
            location: loc.locality,
            retrievedAt: runRes.retrievedAt || timestamp.iso
          });
          const restaurants = normalized
            .filter((item) => maxBudget === null || item.price === null || item.price <= maxBudget)
            .map((item) => ({
              restaurantId: slugify(item.restaurant || item.name),
              name: item.restaurant || item.name,
              locality: loc.locality,
              cuisines: item.commonResult?.structured_fields?.description || null,
              rating: item.rating,
              matchingDish: item.name || query || null,
              dishPrice: item.price,
              deliveryCharge: null,
              deliveryEta: item.deliveryTime || null,
              availability: item.availability,
              platform: item.platform,
              zomatoUrl: item.url || officialUrl,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
            }));

          if (restaurants.length > 0) {
            await activeStorage
              .saveRecord(STORAGE_AREAS.NORMALIZED_SEARCH_RESULTS, {
                query: [query, loc.locality].filter(Boolean).join(" "),
                intent: "FOOD_DELIVERY_SEARCH",
                actor_id: fdSpec.actorId,
                source: fdSpec.actorId,
                count: restaurants.length,
                results: normalized.map((i) => i.commonResult)
              })
              .catch(() => null);

            return {
              ok: true,
              source: `Apify (${fdSpec.actorId})`,
              actorId: fdSpec.actorId,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
              lastCheckedAt: timestamp.iso,
              location: loc.locality,
              query: query || null,
              restaurants: restaurants.slice(0, 8),
              officialUrl,
              richPayload: {
                bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
                verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
                lastCheckedAt: timestamp.istLabel,
                restaurants: restaurants.slice(0, 8),
                providerAction: {
                  label: "Open on Zomato",
                  url: officialUrl,
                  provider: "Zomato"
                }
              }
            };
          }
        }
      }
    }

    // 3. Permitted live web search + public Zomato page inspection
    const restaurants = [];
    const seen = new Set();
    const searchQ = [
      query || "best restaurants",
      dietary || "",
      loc.locality,
      "zomato menu rating"
    ]
      .filter(Boolean)
      .join(" ");

    const [directInspectMap, sr] = await Promise.all([
      inspectTopCandidateUrls([officialUrl], {
        fetchImpl,
        timeoutMs: Math.min(timeoutMs, 3600),
        limit: 1
      }).catch(() => new Map()),
      webSearchTool && typeof webSearchTool.function === "function"
        ? webSearchTool.function({ query: searchQ, maxResults: 7 }).catch(() => null)
        : Promise.resolve(null)
    ]);

    const directZomatoPage = directInspectMap.get(officialUrl);
    for (const jr of directZomatoPage?.restaurants || []) {
      const cleanedName = coerceOptionalString(jr.name);
      if (!cleanedName || seen.has(cleanedName.toLowerCase())) continue;
      seen.add(cleanedName.toLowerCase());
      restaurants.push({
        restaurantId: slugify(cleanedName),
        name: cleanedName,
        locality: jr.address || loc.locality,
        cuisines: jr.cuisines || null,
        rating: jr.rating ?? null,
        matchingDish: query || null,
        dishPrice: null,
        deliveryCharge: null,
        deliveryEta: null,
        availability: "Verify live availability & delivery fee on Zomato",
        zomatoUrl: jr.url || officialUrl,
        verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
      });
      if (restaurants.length >= 6) break;
    }

    if (restaurants.length < 6 && sr?.ok && Array.isArray(sr.results)) {
      const candidateUrls = sr.results
        .map((r) => coerceOptionalString(r.url))
        .filter((u) => u && /zomato\.com/i.test(u) && u !== officialUrl);
      const inspectedMap = await inspectTopCandidateUrls(candidateUrls, {
        fetchImpl,
        timeoutMs: Math.min(timeoutMs, 3000),
        limit: 2
      });

      for (const r of sr.results) {
        const title = coerceOptionalString(r.title);
        const snippet = coerceOptionalString(r.snippet);
        const url = coerceOptionalString(r.url) || officialUrl;
        if (!title) continue;

        const inspected = inspectedMap.get(url);
        const cleanedName = (inspected?.title || title)
          .replace(/\s*[-|,]\s*Zomato.*$/i, "")
          .replace(/\s*(?:Order Online|Menu|Reviews|Delivery).*$/i, "")
          .trim();
        if (!cleanedName || seen.has(cleanedName.toLowerCase())) continue;
        seen.add(cleanedName.toLowerCase());

        const ratingMatch = `${title} ${snippet}`.match(/\b([3-5]\.\d)\s*(?:\/\s*5|★|stars?|rating)?\b/i);
        const price =
          inspected?.price ?? extractInrPriceFromText(`${title} ${snippet}`);
        if (maxBudget !== null && price !== null && price > maxBudget) {
          continue;
        }

        restaurants.push({
          restaurantId: slugify(cleanedName),
          name: cleanedName,
          locality: inspected?.address || loc.locality,
          cuisines: inspected?.cuisines || coerceOptionalString(snippet)?.slice(0, 90) || null,
          rating: inspected?.rating ?? (ratingMatch ? Number(ratingMatch[1]) : null),
          matchingDish: query || null,
          dishPrice: price,
          deliveryCharge: null,
          deliveryEta: null,
          availability: "Verify live availability & delivery fee on Zomato",
          zomatoUrl: /zomato\.com/i.test(url) ? url : officialUrl,
          verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
        });
        if (restaurants.length >= 6) break;
      }
    }

    return {
      ok: true,
      source: "Zomato Discovery",
      verificationStatus:
        restaurants.length > 0
          ? DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
          : DATA_VERIFICATION_STATUS.UNAVAILABLE,
      lastCheckedAt: timestamp.iso,
      location: loc.locality,
      query: query || null,
      restaurants,
      officialUrl,
      note: "Zomato does not provide a public consumer menu/delivery-fee API. Verify live dish pricing, delivery fee, and ETA directly on Zomato before ordering.",
      richPayload: {
        bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
        verificationStatus:
          restaurants.length > 0
            ? DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
            : DATA_VERIFICATION_STATUS.UNAVAILABLE,
        lastCheckedAt: timestamp.istLabel,
        restaurants,
        providerAction: {
          label: "Browse on Zomato",
          url: officialUrl,
          provider: "Zomato"
        }
      }
    };
  }

  async function searchZomatoMenu(args = {}) {
    const restaurantName = coerceOptionalString(args.restaurantName || args.restaurant);
    const dish = coerceOptionalString(args.dish || args.query);
    if (!restaurantName) {
      return {
        ok: false,
        error: "MISSING_RESTAURANT_NAME",
        message: "Please specify which restaurant's menu you would like to check on Zomato."
      };
    }

    const loc = await resolveLocality({ args, preferenceStore, profileId });
    const locality = loc.ok ? loc.locality : "";
    const timestamp = buildVerifiedTimestamp(nowProvider);
    const zomatoUrl =
      coerceOptionalString(args.zomatoUrl) ||
      buildOfficialZomatoUrl({ city: locality, query: `${restaurantName} ${dish}`.trim() });

    if (activeApifyClient?.isConfigured?.()) {
      const fdSpec = PRIMARY_EIGHT_ACTORS.FOOD_DELIVERY;
      const input = fdSpec.buildInput({
        keywordDelivery: dish || restaurantName,
        addressDelivery: locality,
        marketplacesDelivery: ["www.swiggy.com", "www.zomato.com"],
        scrapeModeDelivery: "Menu items",
        maxResults: 6
      });
      if (validateActorInput(fdSpec, input).ok) {
        const runRes = await activeApifyClient.runActorAndGetDataset({
          platformKey: "food_delivery",
          actorId: fdSpec.actorId,
          actorApiId: fdSpec.actorApiId,
          actorSpec: fdSpec,
          input,
          query: `${restaurantName} ${dish}`.trim(),
          maxItems: 6
        });
        if (runRes.ok && Array.isArray(runRes.items) && runRes.items.length > 0) {
          const items = normalizeFoodDeliveryActorItems(runRes.items, {
            query: dish || restaurantName,
            location: locality,
            retrievedAt: runRes.retrievedAt || timestamp.iso
          });
          if (items.length > 0) {
            return {
              ok: true,
              source: `Apify (${fdSpec.actorId})`,
              restaurantName,
              locality: locality || null,
              dish: dish || null,
              lastCheckedAt: timestamp.iso,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
              menuItems: items.map((m) => ({
                title: m.name,
                restaurant: m.restaurant,
                reportedPrice: m.price,
                currency: m.currency,
                url: m.url || zomatoUrl,
                verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
              })),
              zomatoUrl
            };
          }
        }
      }
    }

    // Free local Feed-B tier (Swiggy dish prices via headed home-PC browser)
    const feedMenu = await fetchFeedBItems({
      env,
      fetchImpl,
      platform: "swiggy",
      query: dish || restaurantName,
      location: locality,
      timeoutMs,
      requirePriced: true
    });
    if (feedMenu?.items?.length) {
      return {
        ok: true,
        source: "Feed-B (Swiggy local browser)",
        restaurantName,
        locality: locality || null,
        dish: dish || null,
        lastCheckedAt: feedMenu.collectedAt || timestamp.iso,
        verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
        menuItems: feedMenu.items.slice(0, 6).map((it) => ({
          title: it.name,
          restaurant: restaurantName,
          reportedPrice: it.price,
          currency: "INR",
          url: it.url || zomatoUrl,
          verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
        })),
        zomatoUrl
      };
    }

    let menuItems = [];
    if (webSearchTool && typeof webSearchTool.function === "function") {
      const sr = await webSearchTool.function({
        query: `${restaurantName} ${locality} ${dish} zomato menu price`.trim(),
        maxResults: 5
      });
      if (sr?.ok && Array.isArray(sr.results)) {
        menuItems = sr.results.slice(0, 4).map((r) => ({
          title: coerceOptionalString(r.title),
          snippet: coerceOptionalString(r.snippet),
          reportedPrice: extractInrPriceFromText(`${r.title || ""} ${r.snippet || ""}`),
          url: /zomato\.com/i.test(r.url || "") ? r.url : zomatoUrl,
          verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
        }));
      }
    }

    return {
      ok: true,
      restaurantName,
      locality: locality || null,
      dish: dish || null,
      lastCheckedAt: timestamp.iso,
      verificationStatus:
        menuItems.length > 0
          ? DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
          : DATA_VERIFICATION_STATUS.UNAVAILABLE,
      menuItems,
      zomatoUrl,
      note: "Exact live menu item prices and customization charges must be confirmed on the Zomato restaurant page."
    };
  }

  async function compareRestaurantOptions(args = {}) {
    const res = await searchZomatoRestaurants(args);
    if (!res.ok) return res;

    const sorted = [...(res.restaurants || [])].sort((a, b) => {
      if (a.dishPrice !== null && b.dishPrice !== null) return a.dishPrice - b.dishPrice;
      if (a.dishPrice !== null) return -1;
      if (b.dishPrice !== null) return 1;
      return (b.rating || 0) - (a.rating || 0);
    });

    return {
      ...res,
      restaurants: sorted,
      richPayload: {
        ...res.richPayload,
        restaurants: sorted
      }
    };
  }

  async function openZomatoRestaurant(args = {}) {
    if (args.confirmed !== true) {
      return {
        ok: false,
        error: "CONFIRMATION_REQUIRED",
        bookingState: BOOKING_STATES.AWAITING_USER_CONFIRMATION,
        message: "Would you like me to open this restaurant on Zomato?"
      };
    }

    const restaurantName = coerceOptionalString(args.restaurantName || args.restaurant);
    const city = coerceOptionalString(args.location || args.city);
    const targetUrl =
      coerceOptionalString(args.zomatoUrl || args.url) ||
      buildOfficialZomatoUrl({ city, query: restaurantName });

    return {
      ok: true,
      bookingState: BOOKING_STATES.OPENING_PROVIDER,
      provider: "Zomato",
      zomatoUrl: targetUrl,
      message: "Opening Zomato so you can review the live menu, delivery fee, and complete your order.",
      richPayload: {
        bookingState: BOOKING_STATES.OPENING_PROVIDER,
        providerAction: {
          label: restaurantName ? `Open ${restaurantName} on Zomato` : "Open on Zomato",
          url: targetUrl,
          autoOpen: true,
          provider: "Zomato"
        }
      }
    };
  }

  return {
    searchZomatoRestaurants,
    searchZomatoMenu,
    compareRestaurantOptions,
    openZomatoRestaurant
  };
}
