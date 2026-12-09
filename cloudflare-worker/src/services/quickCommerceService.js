import { coerceOptionalNumber, coerceOptionalString, fetchJsonWithTimeout } from "../utils.js";
import { comparePrices, parseProductVariantAttributes } from "./comparisonService.js";
import { createPriceHistoryStore } from "./priceHistoryStore.js";
import { normalizeToCommonProductSchema, PRICE_TYPES } from "./resultNormalizer.js";
import { createSearchStorageStore, STORAGE_AREAS } from "./searchStorageStore.js";
import { createSupabaseRepository } from "./supabaseRepository.js";
import {
  buildVerifiedTimestamp,
  createProviderRateLimiter,
  DATA_VERIFICATION_STATUS
} from "./verification.js";

const qcRateLimiter = createProviderRateLimiter({ maxRequests: 25, windowMs: 60_000 });

const PLATFORM_DEFS = Object.freeze({
  zepto: {
    platformKey: "zepto",
    platformName: "Zepto",
    buildSearchUrl: (q) => `https://www.zeptonow.com/search?query=${encodeURIComponent(q)}`,
    envUrlKey: "ZEPTO_API_URL",
    envApiKey: "ZEPTO_API_KEY",
    rateBucket: "zepto"
  },
  blinkit: {
    platformKey: "blinkit",
    platformName: "Blinkit",
    buildSearchUrl: (q) => `https://blinkit.com/s/?q=${encodeURIComponent(q)}`,
    envUrlKey: "BLINKIT_API_URL",
    envApiKey: "BLINKIT_API_KEY",
    rateBucket: "blinkit"
  },
  swiggy_instamart: {
    platformKey: "swiggy_instamart",
    platformName: "Swiggy Instamart",
    buildSearchUrl: (q) => `https://www.swiggy.com/instamart/search?query=${encodeURIComponent(q)}`,
    envUrlKey: "INSTAMART_API_URL",
    envApiKey: "INSTAMART_API_KEY",
    rateBucket: "instamart"
  }
});

function resolvePlatformDef(platform) {
  const raw = String(platform || "").trim().toLowerCase();
  if (raw.includes("zepto")) return PLATFORM_DEFS.zepto;
  if (raw.includes("blinkit") || raw.includes("grofers")) return PLATFORM_DEFS.blinkit;
  if (raw.includes("instamart") || raw.includes("swiggy")) return PLATFORM_DEFS.swiggy_instamart;
  return null;
}

function extractPincode(text = "") {
  const m = String(text || "").match(/\b([1-9]\d{5})\b/);
  return m ? m[1] : "";
}

async function resolveDeliveryLocation({
  args = {},
  preferenceStore = null,
  profileId = "default"
}) {
  const explicitPincode = coerceOptionalString(args.pincode) || extractPincode(args.location);
  const explicitLocality = coerceOptionalString(args.locality || args.location || args.city);

  if (explicitPincode || explicitLocality) {
    return {
      ok: true,
      pincode: explicitPincode || null,
      locality: explicitLocality || explicitPincode,
      label: [
        explicitLocality,
        explicitPincode && !explicitLocality?.includes(explicitPincode) ? explicitPincode : ""
      ]
        .filter(Boolean)
        .join(", "),
      fromSavedPreference: false
    };
  }

  if (preferenceStore && typeof preferenceStore.getFoodLocation === "function") {
    const saved = await preferenceStore.getFoodLocation(profileId).catch(() => null);
    if (saved?.valid && saved?.record?.displayLocation) {
      return {
        ok: true,
        pincode: null,
        locality: saved.record.displayLocation,
        label: saved.record.displayLocation,
        fromSavedPreference: true
      };
    }
  }

  return {
    ok: false,
    error: "MISSING_DELIVERY_LOCATION",
    message:
      "Please share your delivery pincode or locality (for example, '600001' or 'Adyar, Chennai') so I can check Zepto, Blinkit, and Swiggy Instamart availability."
  };
}

/**
 * Modular Quick-Commerce interface (Section 6).
 * Strictly NEVER assumes e-commerce/food-delivery-scraper supports Blinkit, Zepto, or Swiggy Instamart,
 * and NEVER returns fabricated grocery prices or stock.
 */
export async function searchQuickCommerce(
  platform,
  query,
  location,
  {
    env = {},
    fetchImpl = fetch,
    nowProvider = () => new Date(),
    timeoutMs = 8000,
    preferenceStore = null,
    profileId = "default",
    pincode = ""
  } = {}
) {
  const platformDef = resolvePlatformDef(platform);
  if (!platformDef) {
    return {
      ok: false,
      error: "UNSUPPORTED_QUICK_COMMERCE_PLATFORM",
      message: `Unsupported quick-commerce platform "${platform}". Supported target interfaces: Blinkit, Zepto, Swiggy Instamart.`
    };
  }

  const cleanQuery = coerceOptionalString(query);
  if (!cleanQuery) {
    return {
      ok: false,
      error: "MISSING_GROCERY_QUERY",
      message: `Please tell me which grocery item and quantity you want to check on ${platformDef.platformName}.`
    };
  }

  const loc = await resolveDeliveryLocation({
    args: { location, pincode },
    preferenceStore,
    profileId
  });
  if (!loc.ok) return loc;

  const timestamp = buildVerifiedTimestamp(nowProvider);
  const officialUrl = platformDef.buildSearchUrl(cleanQuery);
  const attrs = parseProductVariantAttributes(cleanQuery);

  // 1. Authorized Partner API ONLY when configured in Worker secrets
  const partnerUrl = coerceOptionalString(env?.[platformDef.envUrlKey]);
  const partnerKey = coerceOptionalString(env?.[platformDef.envApiKey]);
  if (partnerUrl && partnerKey) {
    const rate = qcRateLimiter.check(platformDef.rateBucket);
    if (rate.allowed) {
      try {
        const url = new URL(partnerUrl);
        url.searchParams.set("query", cleanQuery);
        if (loc.pincode) url.searchParams.set("pincode", loc.pincode);
        if (loc.locality) url.searchParams.set("location", loc.locality);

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

        const rawItems = Array.isArray(data?.items)
          ? data.items
          : Array.isArray(data?.products)
            ? data.products
            : [];

        if (rawItems.length > 0) {
          const items = rawItems.slice(0, 6).map((item) => {
            const price = coerceOptionalNumber(item.price ?? item.sellingPrice ?? item.selling_price);
            const mrp = coerceOptionalNumber(item.mrp);
            const deliveryFee = coerceOptionalNumber(item.deliveryFee ?? item.delivery_charge);
            const qty = coerceOptionalString(item.quantity || item.packSize || item.weight) || attrs.quantityLabel;
            const variant = coerceOptionalString(item.variant) || null;
            const brand = coerceOptionalString(item.brand) || null;
            const stock =
              item.inStock === false
                ? "Out of Stock"
                : coerceOptionalString(item.stock || item.availability) || "In Stock";
            const productUrl = coerceOptionalString(item.url || item.productUrl || item.product_url) || officialUrl;

            return {
              platform: platformDef.platformName,
              productName: coerceOptionalString(item.name || item.title || item.product) || cleanQuery,
              brand,
              variant,
              quantity: qty,
              productPrice: price,
              mrp,
              deliveryFee,
              currency: "INR",
              availability: stock,
              deliveryEstimate: coerceOptionalString(item.deliveryEstimate || item.eta) || null,
              productUrl,
              lastCheckedAt: timestamp.iso,
              priceType: price !== null ? PRICE_TYPES.VERIFIED_LIVE : PRICE_TYPES.UNAVAILABLE,
              priceVerified: price !== null,
              verificationStatus:
                price !== null
                  ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED
                  : DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
              productSchema: normalizeToCommonProductSchema({
                platform: platformDef.platformName,
                productName: coerceOptionalString(item.name || item.title) || cleanQuery,
                brand: brand || "",
                variant: variant || "",
                quantity: qty || "",
                mrp,
                sellingPrice: price,
                currency: "INR",
                availability: stock,
                productUrl,
                source: `${platformDef.platformName} Partner API`,
                collectedAt: timestamp.iso,
                priceVerified: price !== null,
                priceType: price !== null ? PRICE_TYPES.VERIFIED_LIVE : PRICE_TYPES.UNAVAILABLE
              })
            };
          });

          const lead = items[0];
          const comparison = comparePrices(items, {
            query: cleanQuery,
            domain: "quick_commerce",
            location: loc.label,
            nowProvider
          });

          return {
            ok: true,
            source: `${platformDef.platformName} Partner API`,
            missingProvider: false,
            platform: platformDef.platformName,
            product: lead.productName,
            brand: lead.brand,
            variant: lead.variant,
            quantity: lead.quantity,
            selling_price: lead.productPrice,
            mrp: lead.mrp,
            stock: lead.availability,
            delivery_location: loc.label,
            delivery_charge: lead.deliveryFee,
            product_url: lead.productUrl,
            collected_at: timestamp.iso,
            query: cleanQuery,
            location: loc.label,
            items: comparison.items.length > 0 ? comparison.items : items,
            officialSearchUrl: officialUrl,
            verificationStatus: lead.verificationStatus,
            richPayload: {
              verificationStatus: lead.verificationStatus,
              lastCheckedAt: comparison.lastCheckedLabel,
              priceComparison: comparison
            }
          };
        }
      } catch {
        // Fall through cleanly to honest missing-provider response
      }
    }
  }

  // 2. Honest missing-integration response (no fabricated prices/stock, no food-delivery-scraper abuse)
  const unavailableNote = `${platformDef.platformName} live inventory & pincode pricing requires an authorized ${platformDef.platformName} API or dedicated verified quick-commerce Actor (e-commerce/food-delivery-scraper does not support ${platformDef.platformName}).`;
  const unavailableItem = {
    platform: platformDef.platformName,
    productName: cleanQuery,
    brand: null,
    variant: null,
    quantity: attrs.quantityLabel,
    productPrice: null,
    mrp: null,
    deliveryFee: null,
    currency: "INR",
    availability: "Unavailable — missing authorized quick-commerce integration",
    deliveryEstimate: null,
    productUrl: officialUrl,
    lastCheckedAt: timestamp.iso,
    priceType: PRICE_TYPES.UNAVAILABLE,
    priceVerified: false,
    verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE
  };

  const comparison = comparePrices([unavailableItem], {
    query: cleanQuery,
    domain: "quick_commerce",
    location: loc.label,
    nowProvider
  });

  return {
    ok: true,
    source: `${platformDef.platformName} Interface (Missing Authorized Integration)`,
    missingProvider: true,
    missingCapabilityReason: unavailableNote,
    platform: platformDef.platformName,
    product: cleanQuery,
    brand: null,
    variant: null,
    quantity: attrs.quantityLabel,
    selling_price: null,
    mrp: null,
    stock: "Unavailable",
    delivery_location: loc.label,
    delivery_charge: null,
    product_url: officialUrl,
    collected_at: timestamp.iso,
    query: cleanQuery,
    location: loc.label,
    items: [unavailableItem],
    officialSearchUrl: officialUrl,
    verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
    message: unavailableNote,
    richPayload: {
      verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
      lastCheckedAt: comparison.lastCheckedLabel,
      priceComparison: comparison
    }
  };
}

export function createQuickCommerceService({
  fetchImpl = fetch,
  env = {},
  nowProvider = () => new Date(),
  timeoutMs = 8000,
  preferenceStore = null,
  profileId = "default",
  priceHistoryStore = null
} = {}) {
  const activeHistoryStore =
    priceHistoryStore ||
    createPriceHistoryStore({ kv: env?.USER_PREFERENCES_KV || null, env, fetchImpl, nowProvider });
  const activeStorage = createSearchStorageStore({
    kv: env?.USER_PREFERENCES_KV || null,
    env,
    nowProvider
  });
  const activeSupabase =
    env?.SUPABASE_URL && (env?.SUPABASE_SECRET_KEY || env?.SUPABASE_SERVICE_ROLE_KEY)
      ? createSupabaseRepository({ env, fetchImpl, nowProvider })
      : null;

  async function runSingle(platformKey, args = {}) {
    const query = coerceOptionalString(args.query || args.product || args.item);
    return searchQuickCommerce(platformKey, query, args.location || args.locality || args.city, {
      env,
      fetchImpl,
      nowProvider,
      timeoutMs,
      preferenceStore,
      profileId,
      pincode: coerceOptionalString(args.pincode)
    });
  }

  return {
    async searchQuickCommerce(platform, query, location, extra = {}) {
      return searchQuickCommerce(platform, query, location, {
        env,
        fetchImpl,
        nowProvider,
        timeoutMs,
        preferenceStore,
        profileId,
        pincode: coerceOptionalString(extra?.pincode)
      });
    },

    async searchZeptoProducts(args = {}) {
      return runSingle("zepto", args);
    },

    async searchBlinkitProducts(args = {}) {
      return runSingle("blinkit", args);
    },

    async searchInstamartProducts(args = {}) {
      return runSingle("swiggy_instamart", args);
    },

    async compareGroceryPrices(args = {}) {
      const query = coerceOptionalString(args.query || args.product || args.item);
      if (!query) {
        return {
          ok: false,
          error: "MISSING_GROCERY_QUERY",
          message:
            "Please tell me which grocery item and pack size (for example, 'Amul Taaza milk 500 ml') you want to compare."
        };
      }

      const loc = await resolveDeliveryLocation({ args, preferenceStore, profileId });
      if (!loc.ok) return loc;

      const results = await Promise.all([
        runSingle("zepto", { ...args, query, location: loc.locality, pincode: loc.pincode }),
        runSingle("blinkit", { ...args, query, location: loc.locality, pincode: loc.pincode }),
        runSingle("swiggy_instamart", { ...args, query, location: loc.locality, pincode: loc.pincode })
      ]);

      const combined = results.flatMap((r) => (Array.isArray(r?.items) ? r.items : []));
      const missingPlatforms = results.filter((r) => r?.missingProvider).map((r) => r.platform);

      const comparison = comparePrices(combined, {
        query,
        domain: "quick_commerce",
        location: loc.label,
        sortBy: coerceOptionalString(args.sortBy) || "price_asc",
        inStockOnly: Boolean(args.inStockOnly),
        nowProvider
      });

      const priceHistory = await activeHistoryStore
        .recordComparisonSnapshot({
          query,
          domain: "quick_commerce",
          comparison
        })
        .catch(() => null);

      await activeStorage
        .saveRecord(STORAGE_AREAS.NORMALIZED_SEARCH_RESULTS, {
          query,
          intent: "QUICK_COMMERCE_SEARCH",
          source: "quickCommerceService",
          location: loc.label,
          missingPlatforms,
          count: comparison.items.length
        })
        .catch(() => null);

      if (activeSupabase && combined.length > 0) {
        await activeSupabase
          .persistProductsBatch(
            combined.map((it) => ({
              ...it,
              locality: loc.locality,
              location: loc.label
            })),
            {
              query,
              pincode: loc.pincode || "",
              domain: "quick_commerce",
              source: "quickCommerceService.compareGroceryPrices",
              comparison
            }
          )
          .catch(() => null);
      }

      return {
        ok: true,
        location: loc.label,
        fromSavedPreference: loc.fromSavedPreference,
        ...(missingPlatforms.length > 0 ? { missingPlatforms, missingProvider: true } : {}),
        ...comparison,
        ...(priceHistory ? { priceHistory } : {}),
        richPayload: {
          verificationStatus:
            comparison.lowestVerifiedPrice?.verificationStatus ||
            DATA_VERIFICATION_STATUS.UNAVAILABLE,
          lastCheckedAt: comparison.lastCheckedLabel,
          priceComparison: {
            ...comparison,
            ...(priceHistory ? { priceHistory } : {})
          }
        }
      };
    }
  };
}
