import { coerceOptionalNumber, coerceOptionalString, fetchJsonWithTimeout } from "../utils.js";
import { getApifyPlatformConfig, PRIMARY_EIGHT_ACTORS, validateActorInput } from "./apifyActorRegistry.js";
import { createApifyClient } from "./apifyClient.js";
import { areVariantsCompatible, comparePrices, parseProductVariantAttributes } from "./comparisonService.js";
import { inspectPublicPage, inspectTopCandidateUrls } from "./pageInspector.js";
import { createPriceHistoryStore } from "./priceHistoryStore.js";
import { fetchFeedBItems, fetchFeedBReviews, fetchFeedBCartAdd } from "./feedBClient.js";
import {
  normalizeAmazonJungleeItems,
  normalizeEcommerceActorItems,
  normalizeToCommonProductSchema,
  PRICE_TYPES
} from "./resultNormalizer.js";
import { createSearchStorageStore, STORAGE_AREAS } from "./searchStorageStore.js";
import { createSupabaseRepository } from "./supabaseRepository.js";
import {
  buildVerifiedTimestamp,
  createProviderRateLimiter,
  DATA_VERIFICATION_STATUS
} from "./verification.js";

const shoppingRateLimiter = createProviderRateLimiter({ maxRequests: 25, windowMs: 60_000 });

let cachedAmazonOAuthToken = { token: null, expiresAtMs: 0 };

function extractInrPriceFromText(text = "") {
  const matches = [...String(text || "").matchAll(/(?:₹|Rs\.?|INR)\s*([\d,]+(?:\.\d{1,2})?)/gi)];
  for (const m of matches) {
    const val = Number(m[1].replace(/,/g, ""));
    if (Number.isFinite(val) && val >= 50 && val < 10_000_000) {
      return val;
    }
  }
  return null;
}

function extractPlatformAttributedPrice(text = "", platformKeyword = "amazon") {
  const s = String(text || "");
  const patterns = [
    new RegExp(`${platformKeyword}[^₹\\n]{0,35}(?:₹|Rs\\.?|INR)\\s*([\\d,]+(?:\\.\\d{1,2})?)`, "i"),
    new RegExp(`(?:₹|Rs\\.?|INR)\\s*([\\d,]+(?:\\.\\d{1,2})?)[^.\\n]{0,35}(?:at|on|via)\\s+${platformKeyword}`, "i")
  ];
  for (const re of patterns) {
    const m = s.match(re);
    if (m) {
      const val = Number(m[1].replace(/,/g, ""));
      if (Number.isFinite(val) && val >= 50 && val < 10_000_000) return val;
    }
  }
  return null;
}

async function getAmazonCreatorsAccessToken(env, fetchImpl, timeoutMs) {
  const credId = coerceOptionalString(env?.AMAZON_CREDENTIAL_ID);
  const credSecret = coerceOptionalString(env?.AMAZON_CREDENTIAL_SECRET);
  if (!credId || !credSecret) return null;

  if (cachedAmazonOAuthToken.token && Date.now() < cachedAmazonOAuthToken.expiresAtMs - 60_000) {
    return cachedAmazonOAuthToken.token;
  }

  const tokenEndpoint =
    coerceOptionalString(env?.AMAZON_TOKEN_URL) || "https://api.amazon.co.uk/auth/o2/token";

  const body = new URLSearchParams({
    grant_type: "client_credentials",
    client_id: credId,
    client_secret: credSecret,
    scope: "creatorsapi::default"
  });

  const data = await fetchJsonWithTimeout(
    tokenEndpoint,
    {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: body.toString()
    },
    timeoutMs,
    fetchImpl
  );

  if (data?.access_token) {
    cachedAmazonOAuthToken = {
      token: data.access_token,
      expiresAtMs: Date.now() + (Number(data.expires_in) || 3600) * 1000
    };
    return data.access_token;
  }
  return null;
}

function normalizePlatformList(rawPlatforms, query = "") {
  if (Array.isArray(rawPlatforms) && rawPlatforms.length > 0) {
    const mapped = rawPlatforms
      .map((p) => {
        const key = String(p || "").trim().toLowerCase();
        if (key.includes("amazon")) return "amazon";
        if (key.includes("flipkart")) return "flipkart";
        if (key.includes("myntra")) return "myntra";
        if (key.includes("meesho")) return "meesho";
        return null;
      })
      .filter(Boolean);
    if (mapped.length > 0) return [...new Set(mapped)];
  }
  // Smart default: apparel/fashion items compare Myntra + Meesho + Flipkart/Amazon if specified; otherwise Amazon + Flipkart
  if (/\b(kurti|kurta|saree|lehenga|t-shirt|tshirt|shirt|jeans|dress|top|heels|sandals|sneakers|apparel)\b/i.test(query)) {
    return ["myntra", "meesho"];
  }
  return ["amazon", "flipkart"];
}

export function createShoppingService({
  fetchImpl = fetch,
  env = {},
  nowProvider = () => new Date(),
  timeoutMs = 8000,
  webSearchTool = null,
  apifyClient = null,
  priceHistoryStore = null,
  cache = null,
  waitUntil = null
} = {}) {
  const activeStorage =
    createSearchStorageStore({
      kv: env?.USER_PREFERENCES_KV || null,
      env,
      nowProvider
    });
  const activeApifyClient =
    apifyClient || createApifyClient({ env, fetchImpl, cache, waitUntil, nowProvider, storageStore: activeStorage });
  const activeHistoryStore =
    priceHistoryStore ||
    createPriceHistoryStore({ kv: env?.USER_PREFERENCES_KV || null, env, fetchImpl, nowProvider });
  const activeSupabase =
    env?.SUPABASE_URL && (env?.SUPABASE_SECRET_KEY || env?.SUPABASE_SERVICE_ROLE_KEY)
      ? createSupabaseRepository({ env, fetchImpl, nowProvider })
      : null;

  function buildSinglePlatformResponse({ query, items, source, officialSearchUrl, extras = {} } = {}) {
    const comparison = comparePrices(items, {
      query,
      domain: "shopping",
      nowProvider
    });
    const finalItems = comparison.items.length > 0 ? comparison.items : items;
    const verificationStatus =
      comparison.lowestVerifiedPrice?.verificationStatus ||
      finalItems.find((i) => i.verificationStatus)?.verificationStatus ||
      DATA_VERIFICATION_STATUS.UNAVAILABLE;

    return {
      ok: true,
      source,
      ...extras,
      query,
      items: finalItems,
      ...(comparison.excludedMismatches.length > 0
        ? { excludedMismatches: comparison.excludedMismatches }
        : {}),
      officialSearchUrl,
      richPayload: {
        verificationStatus,
        lastCheckedAt: comparison.lastCheckedLabel,
        priceComparison: comparison
      }
    };
  }

  async function runApifyEcommerceSearch(platformKey, args = {}, fallbackSearchUrl) {
    if (!activeApifyClient?.isConfigured?.()) {
      return { attempted: false, items: [] };
    }
    const cfg = getApifyPlatformConfig(platformKey);
    if (!cfg || cfg.disabled || !cfg.primary) {
      return {
        attempted: false,
        ok: false,
        disabled: true,
        missingProvider: true,
        error: "PROVIDER_DISABLED_OR_UNCONFIGURED",
        message: `${cfg?.platformName || platformKey} is disabled because no authorized API or verified Actor from the 8 approved Actors is configured.`,
        items: []
      };
    }

    const specs = [cfg.primary, cfg.fallback].filter(Boolean);
    let lastErr = null;
    for (let idx = 0; idx < specs.length; idx++) {
      const spec = specs[idx];
      const defaultMax = Math.min(spec.hardMaxResults || 10, Number(args.maxItems) || spec.defaultMaxResults || 8);
      const input = spec.buildInput({ maxItems: defaultMax, ...args });
      const valid = validateActorInput(spec, input);
      if (!valid.ok) {
        lastErr = valid;
        continue;
      }

      const runRes = await activeApifyClient.runActorAndGetDataset({
        platformKey: cfg.platformKey,
        actorId: spec.actorId,
        actorApiId: spec.actorApiId,
        actorSpec: spec,
        input,
        query: args.query,
        maxItems: defaultMax,
        runTimeoutMs: 20_000,
        cacheKey: `apify:${cfg.platformKey}:${JSON.stringify(input)}`
      });

      if (runRes.ok && Array.isArray(runRes.items) && runRes.items.length > 0) {
        const normalized =
          spec.actorId === PRIMARY_EIGHT_ACTORS.AMAZON_PRODUCTS.actorId
            ? normalizeAmazonJungleeItems(runRes.items, {
                query: args.query,
                fallbackSearchUrl,
                retrievedAt: runRes.retrievedAt || nowProvider().toISOString(),
                dataFreshness: runRes.dataFreshness || "LIVE"
              })
            : normalizeEcommerceActorItems(runRes.items, {
                platformName: cfg.platformName,
                fallbackSearchUrl,
                retrievedAt: runRes.retrievedAt || nowProvider().toISOString(),
                dataFreshness: runRes.dataFreshness || "LIVE",
                verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
              });
        if (normalized.length > 0) {
          for (const item of normalized.slice(0, 10)) {
            if (item.productSchema) {
              await activeStorage
                .saveRecord(STORAGE_AREAS.PRODUCT_CATALOGUE, {
                  id: item.asin || item.productId || undefined,
                  ...item.productSchema
                })
                .catch(() => null);
            }
          }
          return {
            attempted: true,
            ok: true,
            source: `Apify (${spec.actorId})`,
            actorId: spec.actorId,
            dataFreshness: runRes.dataFreshness || "LIVE",
            items: normalized
          };
        }
      } else if (!runRes.ok) {
        lastErr = runRes;
        if (
          runRes.errorStatus === 401 ||
          runRes.errorStatus === 402 ||
          runRes.error === "APIFY_AUTH_ERROR" ||
          runRes.error === "APIFY_INSUFFICIENT_CREDITS" ||
          runRes.error === "APIFY_BUDGET_EXCEEDED" ||
          runRes.error === "RATE_LIMITED"
        ) {
          return {
            attempted: true,
            ok: false,
            error: lastErr?.error || "APIFY_RUN_FAILED",
            message: lastErr?.message || `No live results retrieved from ${cfg.platformName}.`,
            items: []
          };
        }
      }
    }

    return {
      attempted: true,
      ok: false,
      error: lastErr?.error || "APIFY_EMPTY_RESULT",
      message: lastErr?.message || `No live results retrieved from ${cfg.platformName}.`,
      items: []
    };
  }

  // Free local Feed-B tier (home-PC headed browser, live page prices).
  // Runs after partner/Apify tiers, before web-discovery fallbacks.
  async function runFeedBShoppingSearch(platformKey, platformName, args = {}, fallbackSearchUrl) {
    const feed = await fetchFeedBItems({
      env,
      fetchImpl,
      platform: platformKey,
      query: args.query,
      timeoutMs,
      requirePriced: true
    });
    if (!feed?.items?.length) return { attempted: false, ok: false, items: [] };
    const normalized = normalizeEcommerceActorItems(
      feed.items.map((it) => ({
        name: it.name,
        price: it.price,
        mrp: it.mrp,
        url: it.url,
        imageUrl: it.imageUrl,
        inStock: it.inStock,
        brand: it.brand
      })),
      {
        platformName,
        fallbackSearchUrl,
        retrievedAt: feed.collectedAt || nowProvider().toISOString(),
        dataFreshness: "LIVE",
        verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
      }
    );
    if (normalized.length === 0) return { attempted: true, ok: false, items: [] };
    for (const item of normalized.slice(0, 10)) {
      if (item.productSchema) {
        await activeStorage
          .saveRecord(STORAGE_AREAS.PRODUCT_CATALOGUE, {
            id: item.asin || item.productId || undefined,
            ...item.productSchema
          })
          .catch(() => null);
      }
    }
    return { attempted: true, ok: true, source: feed.source, items: normalized };
  }

  async function searchAmazonProducts(args = {}) {
    const query = coerceOptionalString(args.query || args.product);
    if (!query) {
      return {
        ok: false,
        error: "MISSING_PRODUCT_QUERY",
        message: "Please tell me which product you want to search on Amazon India."
      };
    }

    const timestamp = buildVerifiedTimestamp(nowProvider);
    const directSearchUrl = `https://www.amazon.in/s?k=${encodeURIComponent(query)}`;
    const partnerTag = coerceOptionalString(env?.AMAZON_PARTNER_TAG);

    // 1. Official Amazon Creators API
    if (env?.AMAZON_CREDENTIAL_ID && env?.AMAZON_CREDENTIAL_SECRET && partnerTag) {
      const rate = shoppingRateLimiter.check("amazon_creators");
      if (rate.allowed) {
        try {
          const token = await getAmazonCreatorsAccessToken(env, fetchImpl, timeoutMs);
          if (token) {
            const payload = {
              keywords: query,
              partnerTag,
              marketplace: "www.amazon.in",
              itemCount: 5,
              resources: [
                "images.primary.medium",
                "itemInfo.title",
                "itemInfo.byLineInfo",
                "offersV2.listings.price",
                "offersV2.listings.availability",
                "offersV2.listings.merchantInfo"
              ]
            };
            const data = await fetchJsonWithTimeout(
              "https://creatorsapi.amazon/catalog/v1/searchItems",
              {
                method: "POST",
                headers: {
                  Authorization: `Bearer ${token}`,
                  "x-marketplace": "www.amazon.in",
                  "Content-Type": "application/json"
                },
                body: JSON.stringify(payload)
              },
              timeoutMs,
              fetchImpl
            );

            const items = (data?.searchResult?.items || []).map((item) => {
              const listing = item?.offersV2?.listings?.[0] || {};
              const priceAmount = coerceOptionalNumber(listing?.price?.money?.amount);
              const savingBase = coerceOptionalNumber(listing?.price?.savingBasis?.money?.amount);
              return {
                platform: "Amazon India",
                productName: item?.itemInfo?.title?.displayValue || query,
                brand: item?.itemInfo?.byLineInfo?.brand?.displayValue || null,
                productPrice: priceAmount,
                mrp: savingBase,
                deliveryFee: null,
                currency: listing?.price?.money?.currency || "INR",
                availability: listing?.availability?.message || "Available on Amazon.in",
                merchant: listing?.merchantInfo?.name || "Amazon.in",
                productUrl: item?.detailPageURL || directSearchUrl,
                imageUrl: item?.images?.primary?.medium?.url || null,
                lastCheckedAt: timestamp.iso,
                verificationStatus:
                  priceAmount !== null
                    ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED
                    : DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
              };
            });

            if (items.length > 0) {
              return {
                ok: true,
                source: "Amazon Creators API",
                query,
                items,
                officialSearchUrl: directSearchUrl
              };
            }
          }
        } catch {
          // Fall through cleanly
        }
      }
    }

    // 2. Apify Actor execution (`automation-lab/amazon-scraper` / fallback)
    const apifyRes = await runApifyEcommerceSearch("amazon", { ...args, query }, directSearchUrl);
    if (apifyRes.ok && apifyRes.items.length > 0) {
      return buildSinglePlatformResponse({
        query,
        items: apifyRes.items.slice(0, 8),
        source: apifyRes.source,
        officialSearchUrl: directSearchUrl,
        extras: {
          actorId: apifyRes.actorId,
          dataFreshness: apifyRes.dataFreshness
        }
      });
    }

    // 2b. Free local Feed-B tier (headed browser on home PC, live Amazon prices)
    const feedRes = await runFeedBShoppingSearch("amazon", "Amazon India", { ...args, query }, directSearchUrl);
    if (feedRes.ok && feedRes.items.length > 0) {
      return buildSinglePlatformResponse({
        query,
        items: feedRes.items.slice(0, 8),
        source: feedRes.source,
        officialSearchUrl: directSearchUrl,
        extras: { dataFreshness: "LIVE" }
      });
    }

    // 3. Permitted live web search + public page inspection fallback
    const items = [];
    if (webSearchTool && typeof webSearchTool.function === "function") {
      const sr = await webSearchTool.function({
        query: `${query} price amazon.in India`,
        maxResults: 6
      });
      if (sr?.ok && Array.isArray(sr.results)) {
        const candidateUrls = sr.results
          .map((r) => coerceOptionalString(r.url))
          .filter((u) => u && /amazon\.in/i.test(u));
        const inspectedMap = await inspectTopCandidateUrls(candidateUrls, {
          fetchImpl,
          timeoutMs: Math.min(timeoutMs, 3500),
          limit: 2
        });

        for (const r of sr.results) {
          const rawUrl = coerceOptionalString(r.url);
          const url = rawUrl || directSearchUrl;
          const isAmazonDomain = /amazon\.in/i.test(rawUrl);
          const isAmazonTitle = /\bamazon(?:\.in)?\b/i.test(r.title || "");
          const combinedText = `${r.title || ""} ${r.snippet || ""}`;
          const isAmazonMention = /\bamazon(?:\.in)?\b/i.test(combinedText);

          if (!isAmazonDomain && !isAmazonTitle && !isAmazonMention) continue;

          const inspected = inspectedMap.get(url);
          const titleText = inspected?.title || coerceOptionalString(r.title);
          const price =
            inspected?.price ??
            (isAmazonDomain || isAmazonTitle
              ? extractInrPriceFromText(combinedText)
              : extractPlatformAttributedPrice(combinedText, "amazon"));
          if (!isAmazonDomain && price === null) continue;

          const attrs = parseProductVariantAttributes(
            `${titleText || ""} ${r.snippet || ""} ${inspected?.description || ""}`
          );
          const avail =
            inspected?.availability ||
            (price !== null ? "Reported on page (verify on Amazon)" : "Check price & stock on Amazon");
          const isInspectedPrice = inspected?.price !== null && inspected?.price !== undefined;
          items.push({
            platform: "Amazon India",
            productName: titleText?.replace(/\s*:\s*Amazon\.in.*$/i, "") || query,
            brand: inspected?.brand || null,
            quantity: attrs.quantityLabel,
            variant: [attrs.ramLabel, attrs.storageLabel, attrs.color].filter(Boolean).join(" · ") || null,
            productPrice: price,
            mrp: inspected?.mrp ?? null,
            deliveryFee: null,
            currency: inspected?.currency || "INR",
            availability: avail,
            productUrl: isAmazonDomain ? url : directSearchUrl,
            imageUrl: inspected?.imageUrl || null,
            lastCheckedAt: timestamp.iso,
            priceType:
              price === null
                ? PRICE_TYPES.UNAVAILABLE
                : isInspectedPrice
                  ? PRICE_TYPES.VERIFIED_LIVE
                  : PRICE_TYPES.SEARCH_SNIPPET,
            priceVerified: Boolean(isInspectedPrice && price !== null),
            verificationStatus:
              price !== null
                ? DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
                : DATA_VERIFICATION_STATUS.UNAVAILABLE
          });
          if (items.length >= 3) break;
        }
      }
    }

    if (items.every((i) => i.productPrice === null)) {
      const directInspect = await inspectPublicPage(directSearchUrl, {
        fetchImpl,
        timeoutMs: Math.min(timeoutMs, 3500)
      });
      if (directInspect?.ok && directInspect.price !== null) {
        items.unshift({
          platform: "Amazon India",
          productName: query,
          productPrice: directInspect.price,
          mrp: directInspect.mrp ?? null,
          deliveryFee: null,
          currency: directInspect.currency || "INR",
          availability: directInspect.availability || "Reported on Amazon.in",
          productUrl: directSearchUrl,
          lastCheckedAt: timestamp.iso,
          verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
        });
      }
    }

    if (items.length === 0) {
      items.push({
        platform: "Amazon India",
        productName: query,
        productPrice: null,
        mrp: null,
        deliveryFee: null,
        currency: "INR",
        availability: apifyRes.attempted && apifyRes.message
          ? `Live fetch unavailable (${apifyRes.error || "unavailable"}); open Amazon.in`
          : "Creators API credentials required for live price; open Amazon.in",
        productUrl: directSearchUrl,
        lastCheckedAt: timestamp.iso,
        verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE
      });
    }

    return buildSinglePlatformResponse({
      query,
      items,
      source: "Amazon India Discovery",
      officialSearchUrl: directSearchUrl
    });
  }

  async function searchFlipkartProducts(args = {}) {
    const query = coerceOptionalString(args.query || args.product);
    if (!query) {
      return {
        ok: false,
        error: "MISSING_PRODUCT_QUERY",
        message: "Please tell me which product you want to search on Flipkart."
      };
    }

    const timestamp = buildVerifiedTimestamp(nowProvider);
    const directSearchUrl = `https://www.flipkart.com/search?q=${encodeURIComponent(query)}`;
    const fkId = coerceOptionalString(env?.FLIPKART_AFFILIATE_ID);
    const fkToken = coerceOptionalString(env?.FLIPKART_AFFILIATE_TOKEN);

    // 1. Official Flipkart Affiliate API 1.0
    if (fkId && fkToken) {
      const rate = shoppingRateLimiter.check("flipkart_affiliate");
      if (rate.allowed) {
        try {
          const url = `https://affiliate-api.flipkart.net/affiliate/1.0/search.json?query=${encodeURIComponent(
            query
          )}&resultCount=5`;
          const data = await fetchJsonWithTimeout(
            url,
            {
              headers: {
                "Fk-Affiliate-Id": fkId,
                "Fk-Affiliate-Token": fkToken,
                Accept: "application/json"
              }
            },
            timeoutMs,
            fetchImpl
          );

          const rawList = Array.isArray(data?.products) ? data.products : [];
          const items = rawList.map((p) => {
            const base = p?.productBaseInfoV1 || {};
            const price = coerceOptionalNumber(
              base?.flipkartSpecialPrice?.amount ?? base?.flipkartSellingPrice?.amount
            );
            const mrp = coerceOptionalNumber(base?.maximumRetailPrice?.amount);
            const inStock = base?.inStock !== false;
            return {
              platform: "Flipkart",
              productName: base?.title || query,
              brand: base?.productBrand || null,
              productPrice: price,
              mrp,
              deliveryFee: null,
              currency: base?.flipkartSellingPrice?.currency || "INR",
              availability: inStock ? "In Stock" : "Out of Stock",
              merchant: "Flipkart",
              productUrl: base?.productUrl || directSearchUrl,
              imageUrl: base?.imageUrls?.["400x400"] || base?.imageUrls?.["200x200"] || null,
              lastCheckedAt: timestamp.iso,
              verificationStatus:
                price !== null
                  ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED
                  : DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
            };
          });

          if (items.length > 0) {
            return {
              ok: true,
              source: "Flipkart Affiliate API 1.0",
              query,
              items,
              officialSearchUrl: directSearchUrl
            };
          }
        } catch {
          // Fall through cleanly
        }
      }
    }

    // 2. Authorized Flipkart Actor ONLY if explicitly enabled in registry (disabled by default per Section 7)
    const fkApifyRes = await runApifyEcommerceSearch("flipkart", { ...args, query }, directSearchUrl);
    if (fkApifyRes.ok && fkApifyRes.items.length > 0) {
      return buildSinglePlatformResponse({
        query,
        items: fkApifyRes.items.slice(0, 8),
        source: fkApifyRes.source,
        officialSearchUrl: directSearchUrl,
        extras: {
          actorId: fkApifyRes.actorId,
          dataFreshness: fkApifyRes.dataFreshness
        }
      });
    }

    // 2b. Free local Feed-B tier (headed browser on home PC, live Flipkart prices)
    const feedRes = await runFeedBShoppingSearch("flipkart", "Flipkart", { ...args, query }, directSearchUrl);
    if (feedRes.ok && feedRes.items.length > 0) {
      return buildSinglePlatformResponse({
        query,
        items: feedRes.items.slice(0, 8),
        source: feedRes.source,
        officialSearchUrl: directSearchUrl,
        extras: { dataFreshness: "LIVE" }
      });
    }

    // 3. Disabled provider interface — NEVER return Amazon data as Flipkart data
    const disabledProduct = normalizeToCommonProductSchema({
      platform: "Flipkart",
      productName: query,
      currency: "INR",
      availability: "Flipkart integration disabled — requires Affiliate API or verified Actor",
      productUrl: directSearchUrl,
      source: "Flipkart Provider Interface (Disabled)",
      collectedAt: timestamp.iso,
      priceVerified: false,
      priceType: PRICE_TYPES.UNAVAILABLE
    });

    return {
      ok: true,
      disabled: true,
      missingProvider: true,
      providerStatus: "DISABLED_REQUIRES_API_OR_VERIFIED_ACTOR",
      source: "Flipkart Provider Interface (Disabled)",
      query,
      items: [
        {
          platform: "Flipkart",
          productName: query,
          productPrice: null,
          mrp: null,
          deliveryFee: null,
          currency: "INR",
          availability: "Flipkart integration disabled — requires Affiliate API or verified Actor",
          productUrl: directSearchUrl,
          lastCheckedAt: timestamp.iso,
          verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
          priceType: PRICE_TYPES.UNAVAILABLE,
          priceVerified: false,
          productSchema: disabledProduct
        }
      ],
      officialSearchUrl: directSearchUrl,
      message:
        "Flipkart product scraping is currently disabled because none of the 8 approved Apify Actors support Flipkart and no Flipkart Affiliate API credentials are configured. Amazon data is never substituted for Flipkart.",
      richPayload: {
        verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
        lastCheckedAt: timestamp.istLabel,
        priceComparison: {
          ok: true,
          domain: "shopping",
          query,
          items: [],
          unavailablePlatforms: ["Flipkart"],
          lastCheckedAt: timestamp.iso,
          lastCheckedLabel: timestamp.istLabel
        }
      }
    };
  }

  async function searchMyntraProducts(args = {}) {
    const query = coerceOptionalString(args.query || args.product);
    if (!query) {
      return {
        ok: false,
        error: "MISSING_PRODUCT_QUERY",
        message: "Please tell me which fashion item or brand you want to search on Myntra."
      };
    }

    const timestamp = buildVerifiedTimestamp(nowProvider);
    const directSearchUrl = `https://www.myntra.com/search?text=${encodeURIComponent(query)}`;

    const apifyRes = await runApifyEcommerceSearch("myntra", { ...args, query }, directSearchUrl);
    if (apifyRes.ok && apifyRes.items.length > 0) {
      return buildSinglePlatformResponse({
        query,
        items: apifyRes.items.slice(0, 8),
        source: apifyRes.source,
        officialSearchUrl: directSearchUrl,
        extras: {
          actorId: apifyRes.actorId,
          dataFreshness: apifyRes.dataFreshness
        }
      });
    }

    // Free local Feed-B tier (headed browser, live Myntra JSON product prices)
    const feedRes = await runFeedBShoppingSearch("myntra", "Myntra", { ...args, query }, directSearchUrl);
    if (feedRes.ok && feedRes.items.length > 0) {
      return buildSinglePlatformResponse({
        query,
        items: feedRes.items.slice(0, 8),
        source: feedRes.source,
        officialSearchUrl: directSearchUrl,
        extras: { dataFreshness: "LIVE" }
      });
    }

    // Permitted web discovery fallback if Apify token not configured or actor unavailable
    const items = [];
    if (webSearchTool && typeof webSearchTool.function === "function") {
      const sr = await webSearchTool.function({
        query: `${query} price myntra.com`,
        maxResults: 5
      }).catch(() => null);
      if (sr?.ok && Array.isArray(sr.results)) {
        for (const r of sr.results) {
          const rawUrl = coerceOptionalString(r.url);
          const url = rawUrl || directSearchUrl;
          if (!/myntra\.com/i.test(rawUrl) && !/\bmyntra\b/i.test(r.title || "")) continue;
          const price = extractInrPriceFromText(`${r.title || ""} ${r.snippet || ""}`);
          items.push({
            platform: "Myntra",
            productName: coerceOptionalString(r.title)?.replace(/\s*[-|]\s*Myntra.*$/i, "") || query,
            productPrice: price,
            mrp: null,
            deliveryFee: null,
            currency: "INR",
            availability: price !== null ? "Reported on Myntra" : "Check live sizes & price on Myntra",
            productUrl: /myntra\.com/i.test(rawUrl) ? rawUrl : directSearchUrl,
            lastCheckedAt: timestamp.iso,
            verificationStatus:
              price !== null
                ? DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
                : DATA_VERIFICATION_STATUS.UNAVAILABLE
          });
          if (items.length >= 3) break;
        }
      }
    }

    if (items.length === 0) {
      items.push({
        platform: "Myntra",
        productName: query,
        productPrice: null,
        mrp: null,
        deliveryFee: null,
        currency: "INR",
        availability: apifyRes.attempted
          ? `Live Myntra fetch unavailable (${apifyRes.error || "unavailable"}); open Myntra`
          : "Open Myntra to browse live fashion prices",
        productUrl: directSearchUrl,
        lastCheckedAt: timestamp.iso,
        verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE
      });
    }

    return buildSinglePlatformResponse({
      query,
      items,
      source: "Myntra Discovery",
      officialSearchUrl: directSearchUrl
    });
  }

  async function searchMeeshoProducts(args = {}) {
    const query = coerceOptionalString(args.query || args.product);
    if (!query) {
      return {
        ok: false,
        error: "MISSING_PRODUCT_QUERY",
        message: "Please tell me which product you want to search on Meesho."
      };
    }

    const timestamp = buildVerifiedTimestamp(nowProvider);
    const directSearchUrl = `https://www.meesho.com/search?q=${encodeURIComponent(query)}`;

    const apifyRes = await runApifyEcommerceSearch("meesho", { ...args, query }, directSearchUrl);
    if (apifyRes.ok && apifyRes.items.length > 0) {
      return buildSinglePlatformResponse({
        query,
        items: apifyRes.items.slice(0, 8),
        source: apifyRes.source,
        officialSearchUrl: directSearchUrl,
        extras: {
          actorId: apifyRes.actorId,
          dataFreshness: apifyRes.dataFreshness
        }
      });
    }

    // Free local Feed-B tier (headed browser, live Meesho prices)
    const feedRes = await runFeedBShoppingSearch("meesho", "Meesho", { ...args, query }, directSearchUrl);
    if (feedRes.ok && feedRes.items.length > 0) {
      return buildSinglePlatformResponse({
        query,
        items: feedRes.items.slice(0, 8),
        source: feedRes.source,
        officialSearchUrl: directSearchUrl,
        extras: { dataFreshness: "LIVE" }
      });
    }

    const items = [];
    if (webSearchTool && typeof webSearchTool.function === "function") {
      const sr = await webSearchTool.function({
        query: `${query} price meesho.com`,
        maxResults: 5
      }).catch(() => null);
      if (sr?.ok && Array.isArray(sr.results)) {
        for (const r of sr.results) {
          const rawUrl = coerceOptionalString(r.url);
          const url = rawUrl || directSearchUrl;
          if (!/meesho\.com/i.test(rawUrl) && !/\bmeesho\b/i.test(r.title || "")) continue;
          const price = extractInrPriceFromText(`${r.title || ""} ${r.snippet || ""}`);
          items.push({
            platform: "Meesho",
            productName: coerceOptionalString(r.title)?.replace(/\s*[-|]\s*Meesho.*$/i, "") || query,
            productPrice: price,
            mrp: null,
            deliveryFee: null,
            currency: "INR",
            availability: price !== null ? "Reported on Meesho" : "Check live price on Meesho",
            productUrl: /meesho\.com/i.test(rawUrl) ? rawUrl : directSearchUrl,
            lastCheckedAt: timestamp.iso,
            verificationStatus:
              price !== null
                ? DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
                : DATA_VERIFICATION_STATUS.UNAVAILABLE
          });
          if (items.length >= 3) break;
        }
      }
    }

    if (items.length === 0) {
      items.push({
        platform: "Meesho",
        productName: query,
        productPrice: null,
        mrp: null,
        deliveryFee: null,
        currency: "INR",
        availability: apifyRes.attempted
          ? `Live Meesho fetch unavailable (${apifyRes.error || "unavailable"}); open Meesho`
          : "Open Meesho to view live seller prices",
        productUrl: directSearchUrl,
        lastCheckedAt: timestamp.iso,
        verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE
      });
    }

    return buildSinglePlatformResponse({
      query,
      items,
      source: "Meesho Discovery",
      officialSearchUrl: directSearchUrl
    });
  }

  async function compareProductPrices(args = {}) {
    const query = coerceOptionalString(args.query || args.product);
    if (!query) {
      return {
        ok: false,
        error: "MISSING_PRODUCT_QUERY",
        message: "Please tell me which product and variant/size you want to compare."
      };
    }

    const platforms = normalizePlatformList(args.platforms, query);
    const searchMap = {
      amazon: searchAmazonProducts,
      flipkart: searchFlipkartProducts,
      myntra: searchMyntraProducts,
      meesho: searchMeeshoProducts
    };

    const settled = await Promise.allSettled(
      platforms.map((key) => searchMap[key]({ ...args, query }))
    );

    const combined = [];
    const partialFailures = [];
    settled.forEach((res, idx) => {
      const key = platforms[idx];
      if (res.status === "fulfilled" && res.value?.ok) {
        combined.push(...(res.value.items || []));
      } else {
        partialFailures.push(key);
      }
    });

    const comparison = comparePrices(combined, {
      query,
      domain: "shopping",
      sortBy: coerceOptionalString(args.sortBy) || "price_asc",
      maxPrice: args.maxPrice,
      inStockOnly: Boolean(args.inStockOnly),
      nowProvider
    });

    const priceHistory = await activeHistoryStore
      .recordComparisonSnapshot({
        query,
        domain: "shopping",
        comparison
      })
      .catch(() => null);

    if (activeSupabase && combined.length > 0) {
      await activeSupabase
        .persistProductsBatch(combined, {
          query,
          domain: "shopping",
          source: "shoppingService.compareProductPrices",
          comparison
        })
        .catch(() => null);
    }

    return {
      ok: true,
      platformsChecked: platforms,
      ...(partialFailures.length > 0 ? { partialFailures } : {}),
      ...comparison,
      ...(priceHistory ? { priceHistory } : {}),
      richPayload: {
        verificationStatus:
          comparison.lowestVerifiedPrice?.verificationStatus || DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
        lastCheckedAt: comparison.lastCheckedLabel,
        priceComparison: {
          ...comparison,
          ...(priceHistory ? { priceHistory } : {})
        }
      }
    };
  }

  async function getPriceHistory(args = {}) {
    const query = coerceOptionalString(args.query || args.product);
    if (!query) {
      return {
        ok: false,
        error: "MISSING_PRODUCT_QUERY",
        message: "Please tell me which product's price history you want to check."
      };
    }
    const domain = coerceOptionalString(args.domain) || "shopping";
    if (args.track === true) {
      await activeHistoryStore.addWatchlistItem({
        query,
        domain,
        platforms: Array.isArray(args.platforms) ? args.platforms : [],
        location: coerceOptionalString(args.location)
      }).catch(() => {});
    }
    const history = await activeHistoryStore.getHistory({ query, domain });
    return {
      ...history,
      richPayload: {
        verificationStatus: history.hasHistory
          ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED
          : DATA_VERIFICATION_STATUS.UNAVAILABLE,
        lastCheckedAt: buildVerifiedTimestamp(nowProvider).istLabel,
        priceComparison: {
          ok: true,
          domain,
          query,
          items: [],
          priceHistory: history
        }
      }
    };
  }

  // Pick the live search candidate whose name best matches the query
  // (sponsored results for a different variant/model rank first often).
  function pickBestProductMatch(candidates, query) {
    const list = Array.isArray(candidates) ? candidates : [];
    if (list.length === 0) return null;
    const tokens = String(query || "")
      .toLowerCase()
      .match(/[a-z0-9]+/g) || [];
    let best = null;
    let bestScore = -1;
    for (const item of list) {
      const name = String(item?.productName || item?.name || "").toLowerCase();
      let score = tokens.filter((t) => t.length < 2 || name.includes(t)).length;
      if (item?.productUrl && /\/(dp|p)\//.test(item.productUrl)) score += 0.5;
      if (score > bestScore) {
        bestScore = score;
        best = item;
      }
    }
    return bestScore > 0 ? best : list[0];
  }

  async function getProductReviews(args = {}) {
    const query = coerceOptionalString(args.query || args.product);
    let platformKey = coerceOptionalString(args.platform).toLowerCase();
    let url = coerceOptionalString(args.url);
    if (url.includes("flipkart.")) platformKey = "flipkart";
    else if (url.includes("amazon.")) platformKey = "amazon";
    if (platformKey !== "amazon" && platformKey !== "flipkart") {
      return {
        ok: false,
        error: "UNSUPPORTED_REVIEW_PLATFORM",
        message: "Reviews are available for Amazon and Flipkart product pages."
      };
    }
    const platformName = platformKey === "amazon" ? "Amazon India" : "Flipkart";
    if (!url && query) {
      const searched =
        platformKey === "amazon"
          ? await searchAmazonProducts({ query })
          : await searchFlipkartProducts({ query });
      const candidates = Array.isArray(searched?.items) ? searched.items : [];
      const first = pickBestProductMatch(candidates, query);
      url = coerceOptionalString(first?.productUrl);
    }
    if (!url) {
      return {
        ok: false,
        error: "MISSING_PRODUCT_URL",
        message: `Tell me which ${platformName} product (or paste its link) to read reviews for.`
      };
    }
    const feed = await fetchFeedBReviews({ env, fetchImpl, platform: platformKey, url, timeoutMs });
    if (!feed) {
      return {
        ok: false,
        error: "REVIEWS_UNAVAILABLE",
        platform: platformName,
        url,
        message: `Could not load live ${platformName} reviews right now — open the product page to read them.`
      };
    }
    const reviews = {
      platform: platformName,
      url: feed.url,
      positives: feed.positives,
      negatives: feed.negatives
    };
    return {
      ok: true,
      source: `Feed-B (${platformName} local browser)`,
      platform: platformName,
      url: feed.url,
      query: query || null,
      positives: feed.positives,
      negatives: feed.negatives,
      verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
      richPayload: {
        verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
        reviews
      }
    };
  }

  async function buyShoppingProduct(args = {}) {
    const query = coerceOptionalString(args.query || args.product);
    let platformKey = coerceOptionalString(args.platform).toLowerCase();
    let productUrl = coerceOptionalString(args.url);
    if (productUrl.includes("flipkart.")) platformKey = "flipkart";
    else if (productUrl.includes("amazon.")) platformKey = "amazon";
    if (platformKey !== "amazon" && platformKey !== "flipkart") {
      return {
        ok: false,
        error: "UNSUPPORTED_CART_PLATFORM",
        message: "Cart adding is available for Amazon and Flipkart products."
      };
    }
    const platformName = platformKey === "amazon" ? "Amazon India" : "Flipkart";
    let product = null;
    if (!productUrl && query) {
      const searched =
        platformKey === "amazon"
          ? await searchAmazonProducts({ query })
          : await searchFlipkartProducts({ query });
      const candidates = Array.isArray(searched?.items) ? searched.items : [];
      product = pickBestProductMatch(candidates, query);
      productUrl = coerceOptionalString(product?.productUrl);
    }
    if (!productUrl) {
      return {
        ok: false,
        error: "PRODUCT_NOT_FOUND",
        message: `Could not find a matching ${platformName} product to add to cart.`
      };
    }
    const cart = await fetchFeedBCartAdd({
      env,
      fetchImpl,
      platform: platformKey,
      query: query || coerceOptionalString(product?.productName) || productUrl,
      url: productUrl,
      timeoutMs
    });
    if (!cart?.added) {
      return {
        ok: false,
        error: "CART_ADD_FAILED",
        platform: platformName,
        productUrl,
        message: `Could not add it to your ${platformName} cart automatically (login may be required). Open the product page to add it manually — payment always happens in the ${platformName} app.`
      };
    }
    const cartSummary = {
      items: [
        {
          name: cart.added.name || coerceOptionalString(product?.productName) || query,
          price: cart.added.price ?? product?.productPrice ?? null,
          platform: platformName
        }
      ],
      totalText: cart.totalText || null,
      cartUrl: cart.cartUrl || productUrl
    };
    return {
      ok: true,
      source: `Feed-B (${platformName} local browser)`,
      platform: platformName,
      productUrl,
      cartSummary,
      message: `Added ${cartSummary.items[0].name} to your ${platformName} cart${cartSummary.totalText ? ` (${cartSummary.totalText})` : ""}. Review and pay in the ${platformName} app — I won't pay on my own.`,
      richPayload: {
        cartSummary,
        providerAction: {
          label: `Review Cart on ${platformName}`,
          url: cartSummary.cartUrl,
          provider: platformName,
          autoOpen: false
        }
      }
    };
  }

  return {
    searchAmazonProducts,
    searchFlipkartProducts,
    searchMyntraProducts,
    searchMeeshoProducts,
    compareProductPrices,
    getPriceHistory,
    getProductReviews,
    buyShoppingProduct
  };
}
