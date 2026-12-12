import { coerceOptionalNumber, coerceOptionalString } from "../utils.js";
import { comparePrices } from "./comparisonService.js";
import { fetchFeedBCartAdd, fetchFeedBSearchAll, getFeedBConfig } from "./feedBClient.js";
import { DATA_VERIFICATION_STATUS } from "./verification.js";

/**
 * Unified live product search + purchase preparation.
 *
 * Data rules (non-negotiable):
 *  - Prices, discounts, images and product links come from the live provider
 *    page via Feed-B. Nothing is synthesized.
 *  - "Place the order" means ADD TO CART. Payment always happens on the
 *    provider's own checkout page for the account that holds the cart.
 *  - A confirmation is explicit: prepare -> summary -> confirmed:true ->
 *    official cart URL. The bot never pays and never claims a payment.
 */

export const PRODUCT_PLATFORM_LABELS = Object.freeze({
  blinkit: "Blinkit",
  instamart: "Swiggy Instamart",
  zepto: "Zepto",
  amazon: "Amazon India",
  flipkart: "Flipkart"
});

export const ALL_PRODUCT_PLATFORMS = Object.freeze([
  "blinkit",
  "instamart",
  "zepto",
  "amazon",
  "flipkart"
]);

const SEARCH_URLS = Object.freeze({
  blinkit: (q) => `https://blinkit.com/s/?q=${encodeURIComponent(q)}`,
  instamart: (q) => `https://instamart.in/search?query=${encodeURIComponent(q)}`,
  zepto: (q) => `https://zepto.com/search?query=${encodeURIComponent(q)}`,
  amazon: (q) => `https://www.amazon.in/s?k=${encodeURIComponent(q)}`,
  flipkart: (q) => `https://www.flipkart.com/search?q=${encodeURIComponent(q)}`
});

const CART_URLS = Object.freeze({
  blinkit: "https://blinkit.com/cart",
  instamart: "https://instamart.in/cart",
  zepto: "https://zepto.com/cart",
  amazon: "https://www.amazon.in/gp/cart/view.html",
  flipkart: "https://www.flipkart.com/viewcart"
});

export function normalizeProductPlatformKey(value) {
  const raw = String(value || "").trim().toLowerCase();
  if (!raw) return "";
  if (raw.includes("blinkit") || raw.includes("grofers")) return "blinkit";
  if (raw.includes("instamart") || raw.includes("swiggy")) return "instamart";
  if (raw.includes("zepto")) return "zepto";
  if (raw.includes("amazon")) return "amazon";
  if (raw.includes("flipkart")) return "flipkart";
  return "";
}

export function detectNamedProductPlatforms(text = "") {
  const raw = String(text || "");
  const found = [];
  for (const key of ALL_PRODUCT_PLATFORMS) {
    const pattern =
      key === "instamart"
        ? /\b(?:instamart|swiggy\s+instamart)\b/i
        : key === "amazon"
          ? /\bamazon(?:\.in)?\b/i
          : key === "flipkart"
            ? /\bflipkart\b/i
            : new RegExp(`\\b${key}\\b`, "i");
    if (pattern.test(raw)) found.push(key);
  }
  return found;
}

/**
 * The user's words, minus the request scaffolding. "what is the price of
 * pintola protein oats" -> "pintola protein oats".
 */
export function cleanProductQuery(value) {
  let text = coerceOptionalString(value) || "";
  text = text
    .replace(/^(?:please\s+|can\s+you\s+|could\s+you\s+)?(?:tell\s+me\s+)?/i, "")
    // "Find the latest price of X", "what's the cost of X": keep only X.
    .replace(/^.*?\b(?:price|cost|mrp|rate)\s+(?:of|for|on)\s+/i, "")
    .replace(/^how\s+much\s+(?:is|does|do|for)\s+/i, "")
    .replace(/^(?:find|check|get|show(?:\s+me)?|search(?:\s+for)?|look\s+up)\s+/i, "")
    .replace(
      /\b(?:on|in|at|across|from)\s+(?:blinkit|instamart|swiggy(?:\s+instamart)?|zepto|amazon(?:\.in)?|flipkart|india)\b/gi,
      ""
    )
    .replace(/\s+(?:cost|costs|price|prices)\s*$/i, "")
    .replace(/[?.!]+$/g, "")
    .replace(/\s+/g, " ")
    .trim();
  return text;
}

function normalizeVariantQuantity(item, fallbackQuery) {
  return (
    coerceOptionalString(item?.quantity || item?.packSize || item?.weight) ||
    coerceOptionalString(item?.variant) ||
    ""
  );
}

function statusMessage(platformReports = [], query = "") {
  if (!Array.isArray(platformReports) || platformReports.length === 0) return null;
  const blocked = platformReports.filter((p) => p.status === "BLOCKED");
  const login = platformReports.filter((p) => p.status === "LOGIN_REQUIRED");
  const timeouts = platformReports.filter((p) => p.status === "TIMEOUT");
  const empty = platformReports.filter((p) => p.status === "EMPTY");
  const parts = [];
  if (blocked.length) {
    parts.push(
      `${blocked.map((p) => p.platform).join(", ")} blocked the live browser; open the official site directly for ${query}`
    );
  }
  if (login.length) {
    parts.push(
      `${login.map((p) => p.platform).join(", ")} needs a one-time sign-in on the paired PC before live results appear`
    );
  }
  if (timeouts.length) {
    parts.push(`${timeouts.map((p) => p.platform).join(", ")} timed out`);
  }
  if (empty.length) {
    parts.push(`${empty.map((p) => p.platform).join(", ")} returned no exact match`);
  }
  return parts.length ? parts.join("; ") : null;
}

function normalizeCartSummaryItems(cart = {}) {
  const snapshot = Array.isArray(cart.items) ? cart.items : [];
  if (snapshot.length > 0) {
    return snapshot
      .map((item) => {
        const name = coerceOptionalString(item?.name);
        const price = coerceOptionalNumber(item?.price);
        if (!name) return null;
        return {
          name,
          price,
          mrp: coerceOptionalNumber(item?.mrp),
          discount: coerceOptionalString(item?.discount) || null,
          discountPercent: coerceOptionalNumber(item?.discountPercent),
          quantity: coerceOptionalString(item?.quantity) || null,
          imageUrl: coerceOptionalString(item?.imageUrl) || null,
          productUrl: coerceOptionalString(item?.url || item?.productUrl) || null
        };
      })
      .filter(Boolean);
  }
  const added = cart.added || {};
  const name = coerceOptionalString(added.name);
  if (!name) return [];
  return [
    {
      name,
      price: coerceOptionalNumber(added.price),
      mrp: coerceOptionalNumber(added.mrp),
      discount: coerceOptionalString(added.discount) || null,
      discountPercent: coerceOptionalNumber(added.discountPercent),
      quantity: coerceOptionalString(added.quantity) || null,
      imageUrl: coerceOptionalString(added.imageUrl) || null,
      productUrl: coerceOptionalString(added.productUrl) || null
    }
  ];
}

export function createProductSearchService({
  env = {},
  fetchImpl = fetch,
  timeoutMs = 8000,
  nowProvider = () => new Date(),
  profileId = "default"
} = {}) {
  const kv = env?.USER_PREFERENCES_KV || null;

  async function searchProductPrices(rawArgs = {}) {
    const args = rawArgs && typeof rawArgs === "object" ? rawArgs : {};
    const query = cleanProductQuery(args.query || args.product || args.productName);
    if (!query) {
      return {
        ok: false,
        error: "MISSING_PRODUCT_QUERY",
        message: "Tell me the exact product name (brand + product), for example 'Pintola protein oats'."
      };
    }

    const requested = (
      Array.isArray(args.platforms) && args.platforms.length
        ? args.platforms
        : [args.platform]
    )
      .map(normalizeProductPlatformKey)
      .filter(Boolean);
    const platforms = [...new Set(requested)];
    const namedPlatform = platforms.length === 1 ? platforms[0] : null;

    const cfg = getFeedBConfig(env);
    if (!cfg.configured) {
      return {
        ok: false,
        error: "LIVE_PRODUCT_SEARCH_UNAVAILABLE",
        query,
        message:
          "The live Feed-B browser service is not configured on this Worker, so I cannot read prices right now.",
        officialSearchUrls: (platforms.length ? platforms : ALL_PRODUCT_PLATFORMS).map((key) => ({
          platform: PRODUCT_PLATFORM_LABELS[key],
          url: SEARCH_URLS[key](query)
        }))
      };
    }

    const data = await fetchFeedBSearchAll({
      env,
      fetchImpl,
      query,
      platforms,
      pincode: coerceOptionalString(args.pincode) || "",
      location: coerceOptionalString(args.location || args.locality || args.city) || "",
      maxPerPlatform: coerceOptionalNumber(args.maxPerPlatform) || 0,
      timeoutMs
    });

    if (!data) {
      return {
        ok: false,
        error: "LIVE_PRODUCT_SEARCH_FAILED",
        query,
        message:
          "The live price browser did not answer in time. Nothing is shown rather than showing a stale or invented price.",
        officialSearchUrls: (platforms.length ? platforms : ALL_PRODUCT_PLATFORMS).map((key) => ({
          platform: PRODUCT_PLATFORM_LABELS[key],
          url: SEARCH_URLS[key](query)
        }))
      };
    }

    // Feed-B's item shape uses `name`/`price`/`url`; comparison expects the
    // normalized product shape. Map explicitly so nothing is lost (and so
    // the requested brand never becomes the displayed product name).
    const mappedItems = (data.items || [])
      .map((item) => {
        const price = coerceOptionalNumber(item?.price ?? item?.productPrice);
        const name = coerceOptionalString(item?.name || item?.productName || item?.title);
        if (!name) return null;
        return {
          platform: coerceOptionalString(item?.platform || item?.platformKey) || "Unknown",
          platformKey: coerceOptionalString(item?.platformKey) || null,
          productName: name,
          brand: coerceOptionalString(item?.brand) || null,
          quantity: coerceOptionalString(item?.quantity) || null,
          variant: coerceOptionalString(item?.variant) || null,
          productPrice: price,
          mrp: coerceOptionalNumber(item?.mrp),
          discount: coerceOptionalString(item?.discount) || null,
          discountPercent: coerceOptionalNumber(item?.discountPercent),
          imageUrl: coerceOptionalString(item?.imageUrl) || null,
          productUrl: coerceOptionalString(item?.url || item?.productUrl) || null,
          urlConfidence: coerceOptionalString(item?.urlConfidence) || null,
          matchConfidence: coerceOptionalString(item?.matchConfidence) || null,
          availability: item?.inStock === false ? "Out of Stock" : "In Stock",
          inStock: item?.inStock !== false,
          verificationStatus:
            price !== null
              ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED
              : DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
        };
      })
      .filter(Boolean);

    // Comparison normalizes fields and preserves imageUrl/productUrl/discount.
    const comparison = comparePrices(mappedItems, {
      query,
      domain: "shopping",
      location: coerceOptionalString(args.location) || "",
      sortBy: coerceOptionalString(args.sortBy) || "price_asc",
      maxPrice: coerceOptionalNumber(args.maxPrice),
      inStockOnly: args.inStockOnly === true,
      nowProvider
    });

    // Keep only this product. comparePrices already filters variant/size
    // conflicts; Feed-B applies strict brand+type token matching first.
    const items = comparison.items;

    const resolvedPlatformKeys = platforms.length
      ? platforms
      : (data.platforms || []).map((p) => normalizeProductPlatformKey(p?.platformKey)).filter(Boolean);

    const officialSearchUrls = (resolvedPlatformKeys.length ? resolvedPlatformKeys : ALL_PRODUCT_PLATFORMS).map(
      (key) => ({
        platform: PRODUCT_PLATFORM_LABELS[key] || key,
        url: SEARCH_URLS[key](query)
      })
    );

    const note = statusMessage(data.platforms, query);
    const partial = (data.platforms || []).some((p) => p.status && p.status !== "OK");
    if (items.length === 0) {
      return {
        ok: true,
        query,
        platform: namedPlatform ? PRODUCT_PLATFORM_LABELS[namedPlatform] : null,
        platformKeys: resolvedPlatformKeys,
        items: [],
        total: 0,
        hasMore: false,
        platforms: data.platforms || [],
        officialSearchUrls,
        collectedAt: data.collectedAt,
        source: data.source,
        missingProvider: true,
        message: note
          ? `No exact live match for "${query}". ${note}.`
          : `No exact live match for "${query}" on the selected platforms right now. Nothing is substituted.`
      };
    }

    // Remember what the user can select next. Capped to keep KV small; the
    // full list is in this response.
    if (kv) {
      try {
        await kv.put(
          `productSelection:${profileId}`,
          JSON.stringify({
            query,
            items: items.slice(0, 20).map((item) => ({
              platform: item.platform,
              platformKey: normalizeProductPlatformKey(item.platform),
              productName: item.productName,
              price: item.productPrice,
              mrp: item.mrp,
              discount: item.discount,
              discountPercent: item.discountPercent,
              imageUrl: item.imageUrl,
              productUrl: item.productUrl,
              quantity: item.quantity
            })),
            collectedAt: data.collectedAt || nowProvider().toISOString()
          }),
          { expirationTtl: 60 * 60 * 24 }
        );
      } catch {
        // Selection memory is an optimization; search still succeeds.
      }
    }

    return {
      ok: true,
      query,
      platform: namedPlatform ? PRODUCT_PLATFORM_LABELS[namedPlatform] : null,
      platformKeys: resolvedPlatformKeys,
      total: items.length,
      hasMore: data.hasMore === true,
      platforms: data.platforms || [],
      items,
      pagination: {
        returned: items.length,
        platformCount: resolvedPlatformKeys.length,
        hasMore: data.hasMore === true
      },
      officialSearchUrls,
      collectedAt: data.collectedAt,
      source: data.source,
      verificationStatus: comparison.verificationStatus,
      // Drives the Android comparison card (image / MRP / discount / Open).
      richPayload: {
        priceComparison: { ...comparison, query },
        lastCheckedAt: comparison.lastCheckedAt
      },
      message:
        `${items.length} live exact match${items.length === 1 ? "" : "es"} for "${query}"` +
        `${namedPlatform ? ` on ${PRODUCT_PLATFORM_LABELS[namedPlatform]}` : " across the product platforms"}` +
        `${partial && note ? `. ${note}` : ""}`
    };
  }

  async function loadSelection() {
    if (!kv) return null;
    try {
      const raw = await kv.get(`productSelection:${profileId}`);
      if (!raw) return null;
      const parsed = typeof raw === "string" ? JSON.parse(raw) : raw;
      return parsed && Array.isArray(parsed.items) ? parsed : null;
    } catch {
      return null;
    }
  }

  /**
   * Add the selected product to the real cart and return the cart summary.
   * The response always asks for explicit confirmation before a payment URL
   * is produced.
   */
  async function prepareProductPurchase(rawArgs = {}) {
    const args = rawArgs && typeof rawArgs === "object" ? rawArgs : {};
    let platform = normalizeProductPlatformKey(args.platform);
    let url = coerceOptionalString(args.url || args.productUrl);
    let query = cleanProductQuery(args.query || args.product || args.productName);
    let expectPrice = coerceOptionalNumber(args.price ?? args.expectPrice);

    const selection = await loadSelection();
    if (selection) {
      const index = Math.max(0, Math.min(selection.items.length - 1, Number(args.selectionIndex) || 0));
      const chosen =
        (url && selection.items.find((item) => item.productUrl === url)) ||
        (args.productName &&
          selection.items.find(
            (item) => String(item.productName || "").toLowerCase() === String(args.productName).toLowerCase()
          )) ||
        selection.items[index];
      if (chosen) {
        platform = platform || normalizeProductPlatformKey(chosen.platformKey || chosen.platform);
        url = url || coerceOptionalString(chosen.productUrl);
        query = query || cleanProductQuery(chosen.productName);
        if (expectPrice === null) expectPrice = coerceOptionalNumber(chosen.price);
      }
    }

    if (!platform || !["blinkit", "instamart", "zepto", "amazon", "flipkart"].includes(platform)) {
      return {
        ok: false,
        error: "SELECT_PRODUCT_REQUIRED",
        message: "Which product should I add? Search first, then tell me the product (or open it and choose)."
      };
    }
    if (!url && !query) {
      return {
        ok: false,
        error: "SELECT_PRODUCT_REQUIRED",
        message: "Which product should I add? I need the exact product link or name."
      };
    }

    const cart = await fetchFeedBCartAdd({
      env,
      fetchImpl,
      platform,
      query,
      url,
      expectPrice: expectPrice ?? null,
      pincode: coerceOptionalString(args.pincode) || "",
      location: coerceOptionalString(args.location) || "",
      timeoutMs
    });

    if (!cart) {
      return {
        ok: false,
        error: "CART_ADD_UNAVAILABLE",
        message:
          "I could not reach the live cart browser, so nothing was added. Open the product page and add it yourself if you prefer."
      };
    }
    if (cart.ok === false) {
      return {
        ok: false,
        error: cart.error,
        message: cart.message,
        expectedPrice: cart.expectedPrice,
        actualPrice: cart.actualPrice,
        productUrl: cart.productUrl || url || null,
        platform: PRODUCT_PLATFORM_LABELS[platform],
        nothingAdded: true
      };
    }

    const purchaseId = `pur_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 8)}`;
    const cartUrl = cart.cartUrl || CART_URLS[platform];
    // Cart rows may be unreadable (drawer shells); when the provider only
    // confirmed via its cart badge, fill MRP/discount from the exact item the
    // user selected in the live search. Never invent values.
    const selectedOffer = selection?.items?.find(
      (item) => url && item.productUrl && item.productUrl === url
    );
    const enrichedAdded = cart.added
      ? {
          ...cart.added,
          mrp: cart.added.mrp ?? selectedOffer?.mrp ?? null,
          discount: cart.added.discount ?? selectedOffer?.discount ?? null,
          discountPercent: cart.added.discountPercent ?? selectedOffer?.discountPercent ?? null,
          quantity: cart.added.quantity ?? selectedOffer?.quantity ?? null
        }
      : null;
    const cartForSummary = { ...cart, added: enrichedAdded };
    const record = {
      purchaseId,
      profileId,
      platform,
      platformLabel: PRODUCT_PLATFORM_LABELS[platform],
      query: query || enrichedAdded?.name || "",
      productUrl: enrichedAdded?.productUrl || url || null,
      price: enrichedAdded?.price ?? expectPrice,
      cartUrl,
      totalText: cart.totalText || null,
      createdAt: nowProvider().toISOString()
    };
    if (kv) {
      try {
        await kv.put(`purchase:${profileId}:${purchaseId}`, JSON.stringify(record), {
          expirationTtl: 15 * 60
        });
        // Pointer so a plain "yes" in the next turn can find this cart.
        await kv.put(`purchasePending:${profileId}`, purchaseId, { expirationTtl: 15 * 60 });
      } catch {
        // Confirmation still works for this response; it just cannot be
        // resumed later.
      }
    }

    return {
      ok: true,
      stage: "AWAITING_USER_CONFIRMATION",
      platform: PRODUCT_PLATFORM_LABELS[platform],
      platformKey: platform,
      alreadyInCart: cart.alreadyInCart === true,
      added: enrichedAdded,
      cartSummary: {
        items: normalizeCartSummaryItems(cartForSummary),
        totalText: cart.totalText || null,
        cartUrl,
        alreadyInCart: cart.alreadyInCart === true,
        provider: PRODUCT_PLATFORM_LABELS[platform],
        note: "Prices are as shown by the provider's live cart page."
      },
      purchaseConfirmation: {
        purchaseId,
        prompt: `Add ${enrichedAdded?.name || query || "this item"} to the ${PRODUCT_PLATFORM_LABELS[platform]} cart? Reply Yes to continue to payment.`,
        confirmAction: "confirmProductPurchase"
      },
      paymentUrl: null,
      paymentHandoff: {
        stage: "AWAITING_USER_CONFIRMATION",
        botCompletesPayment: false,
        note: `Payment is completed on ${PRODUCT_PLATFORM_LABELS[platform]}. LoveBot never pays for you.`
      },
      // Rich payload: the cart card + the explicit confirmation prompt.
      richPayload: {
        cartSummary: {
          items: normalizeCartSummaryItems(cartForSummary).map((item) => ({
            ...item,
            platform: PRODUCT_PLATFORM_LABELS[platform]
          })),
          totalText: cart.totalText || null,
          cartUrl,
          purchaseId,
          alreadyInCart: cart.alreadyInCart === true,
          provider: PRODUCT_PLATFORM_LABELS[platform]
        },
        providerAction: {
          label: `Open ${PRODUCT_PLATFORM_LABELS[platform]} cart`,
          url: cartUrl,
          provider: PRODUCT_PLATFORM_LABELS[platform],
          autoOpen: false
        }
      },
      collectedAt: cart.collectedAt || nowProvider().toISOString(),
      message: `Added to the ${PRODUCT_PLATFORM_LABELS[platform]} cart. Review the summary and say Yes to open the official checkout page.`
    };
  }

  async function confirmProductPurchase(rawArgs = {}) {
    const args = rawArgs && typeof rawArgs === "object" ? rawArgs : {};
    if (args.confirmed !== true) {
      return {
        ok: false,
        error: "CONFIRMATION_REQUIRED",
        message: "Nothing has been paid. Say Yes only when you are ready to open the provider's payment page."
      };
    }
    const readRecord = async (id) => {
      if (!kv || !id) return null;
      try {
        const raw = await kv.get(`purchase:${profileId}:${id}`);
        return raw ? (typeof raw === "string" ? JSON.parse(raw) : raw) : null;
      } catch {
        return null;
      }
    };
    let purchaseId = coerceOptionalString(args.purchaseId);
    let record = await readRecord(purchaseId);
    // Models sometimes invent an id like "ZEPTO_CART_269". The pending pointer
    // written by prepareProductPurchase is the authoritative handle, so use it
    // whenever the supplied id does not resolve to a real record.
    if (!record && kv) {
      try {
        const pending = coerceOptionalString(await kv.get(`purchasePending:${profileId}`));
        if (pending && pending !== purchaseId) {
          purchaseId = pending;
          record = await readRecord(pending);
        }
      } catch {
        // Fall through to the honest "expired" response below.
      }
    }
    if (!record) {
      return {
        ok: false,
        error: "PURCHASE_NOT_FOUND",
        message:
          "That cart summary has expired. Add the item again, then confirm the new summary (the cart itself is unchanged)."
      };
    }
    return {
      ok: true,
      stage: "PAYMENT_URL_READY",
      platform: record.platformLabel,
      platformKey: record.platform,
      paymentUrl: record.cartUrl,
      items: [],
      totalText: record.totalText,
      paymentHandoff: {
        stage: "USER_COMPLETES_PAYMENT_ON_PROVIDER",
        botCompletesPayment: false,
        steps: [
          `Opening the official ${record.platformLabel} cart`,
          `Check the item and delivery address`,
          `Tap Checkout and pay in ${record.platformLabel}`
        ],
        note: `${record.platformLabel} generates its own payment page. LoveBot never pays and cannot confirm a payment it did not see.`
      },
      // Android opens this in a Custom Tab only after the explicit Yes.
      richPayload: {
        providerAction: {
          label: `Open ${record.platformLabel} checkout`,
          url: record.cartUrl,
          provider: record.platformLabel,
          autoOpen: false
        }
      },
      message: `Open the official ${record.platformLabel} cart to complete payment.`
    };
  }

  return {
    searchProductPrices,
    prepareProductPurchase,
    confirmProductPurchase
  };
}
