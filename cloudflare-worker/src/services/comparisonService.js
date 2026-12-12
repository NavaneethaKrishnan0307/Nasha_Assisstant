import { coerceOptionalNumber, coerceOptionalString } from "../utils.js";
import { buildVerifiedTimestamp, DATA_VERIFICATION_STATUS } from "./verification.js";

/**
 * Extracts normalized variant attributes (volume, weight, storage, ram, packCount, modelTokens)
 * so we NEVER compare mismatched quantities or variants (e.g. 250 ml vs 500 ml, 8 GB vs 12 GB).
 */
const MODEL_CODE_IGNORE_PATTERN =
  /^(?:\d+(?:\.\d+)?(?:ml|l|g|gm|gms|kg|mg|gb|tb|mb|mah|w|wh|hz|khz|mhz|ghz|mm|cm|m|inch|in|ft|hrs?|h|mins?|min|days?|yrs?|yr|pcs|pk|ch|st|nd|rd|th)|(?:5g|4g|3g|2g|3d|2d|4k|8k|hd|uhd|fhd|qhd|usb[23c]?|type-?c|bt\d*(?:\.\d+)?|v\d+(?:\.\d+)?|\d+x\d*|x\d+))$/i;

function extractModelCodes(text = "") {
  const tokens = String(text || "")
    .toLowerCase()
    .split(/[\s/(),[\]|]+/)
    .map((t) => t.replace(/^[^a-z0-9]+|[^a-z0-9]+$/g, ""))
    .filter(Boolean);

  const codes = [];
  const seen = new Set();
  for (const tok of tokens) {
    if (!/[a-z]/.test(tok) || !/\d/.test(tok)) continue;
    const compact = tok.replace(/-/g, "");
    if (MODEL_CODE_IGNORE_PATTERN.test(tok) || MODEL_CODE_IGNORE_PATTERN.test(compact)) continue;
    if (compact.length < 2) continue;
    if (!seen.has(compact)) {
      seen.add(compact);
      codes.push(compact);
    }
  }
  return codes;
}

function modelCodeMatches(targetCode, candidateCode) {
  if (targetCode === candidateCode) return true;
  // Allow single trailing color/region letter on long alphanumeric SKUs (e.g. wh1000xm5b -> wh1000xm5)
  if (
    candidateCode.length === targetCode.length + 1 &&
    candidateCode.startsWith(targetCode) &&
    /[a-z]$/.test(candidateCode) &&
    /\d$/.test(targetCode)
  ) {
    return true;
  }
  return false;
}

const QUERY_ACCESSORY_RE =
  /\b(?:case|cover|back\s*cover|tempered|glass|screen\s*(?:guard|protector)|charger|adapter|cable|earpad|ear\s*tip|cushion|strap|band|skin|pouch|stand|holder|mount|stylus|apple\s*care|applecare)\b/i;

const CANDIDATE_ACCESSORY_RE =
  /\b(?:back\s*cover|phone\s*case|mobile\s*case|protective\s*case|silicone\s*case|bumper\s*case|flip\s*cover|leather\s*case|clear\s*case|magsafe\s*case|tempered\s*glass|screen\s*(?:guard|protector)|camera\s*lens\s*protector|replacement\s*earpads?|ear\s*cushions?|charging\s*cable|data\s*cable|watch\s*strap|silicone\s*strap|skin\s*wrap)\b|\b(?:case|cover|strap|cable|charger|adapter|protector|guard|skin)\s+for\b/i;

const CANDIDATE_BUNDLE_RE = /\b(?:with\s+apple\s*care|applecare\+|protection\s+plan)\b/i;

const DEVICE_MODEL_TIER_RE =
  /\b(?:iphone|ipad|galaxy|pixel|oneplus|xiaomi|redmi|poco|vivo|oppo|realme|nothing|moto|motorola|macbook)\s+(?:[a-z]*\d+[a-z]*)(?:\s+(pro\s+max|pro|plus|ultra|mini|lite|fe|se|air|neo|edge))?\b/i;

const REQUIRED_BRAND_OR_LINE_RE =
  /\b(iphone|ipad|macbook|airpods|galaxy|pixel|oneplus|sony|boat|airdopes|rockerz|nirvana|jbl|bose|sennheiser|redmi|xiaomi|poco|realme|vivo|oppo|motorola|nothing|amul|oreo|maggi|cadbury|nescafe|mother\s*dairy|nandini)\b/gi;

const LINE_MODEL_NUMBER_RE =
  /\b(iphone|ipad|pixel|airdopes|rockerz|nord|redmi|poco|realme|oneplus|galaxy|edge|moto)\s+(?:series\s+)?([a-z]?\d{1,4})\b/gi;

export function parseProductVariantAttributes(titleOrQuery = "") {
  const text = String(titleOrQuery || "").toLowerCase();

  // Volume / weight normalization -> base units (ml or g)
  let quantityUnit = null;
  let quantityValue = null;
  let quantityLabel = null;

  const volMatch = text.match(/(\d+(?:\.\d+)?)\s*(ml|l|litre|litres|liter|liters)\b/i);
  if (volMatch) {
    const rawVal = Number(volMatch[1]);
    const unit = volMatch[2].toLowerCase();
    quantityUnit = "ml";
    quantityValue = unit === "ml" ? rawVal : rawVal * 1000;
    quantityLabel = `${volMatch[1]} ${unit === "ml" ? "ml" : "L"}`;
  } else {
    // Require 2+ digits for spaceless `g` (e.g. `100g`) or an explicit space (`5 g`) so `5G` never parses as `5 g`
    const wtMatch = text.match(
      /(\d+(?:\.\d+)?)\s*(kg|gm|gms|gram|grams)\b|(\d{2,}(?:\.\d+)?)\s*g\b|(\d+(?:\.\d+)?)\s+g\b/i
    );
    if (wtMatch) {
      const rawValStr = wtMatch[1] || wtMatch[3] || wtMatch[4];
      const rawVal = Number(rawValStr);
      const unit = (wtMatch[2] || "g").toLowerCase();
      quantityUnit = "g";
      quantityValue = unit === "kg" ? rawVal * 1000 : rawVal;
      quantityLabel = `${rawValStr} ${unit === "kg" ? "kg" : "g"}`;
    }
  }

  // Storage (e.g. 128 GB, 256 GB, 1 TB) and RAM (e.g. 8 GB RAM)
  const storageMatches = [...text.matchAll(/(\d+)\s*(gb|tb)\b/gi)].map((m) => ({
    valueMb: m[2].toLowerCase() === "tb" ? Number(m[1]) * 1024 * 1024 : Number(m[1]) * 1024,
    label: `${m[1]} ${m[2].toUpperCase()}`
  }));

  let ramLabel = null;
  const ramMatch = text.match(/(\d+)\s*gb\s*(?:ram|memory)/i);
  if (ramMatch) {
    ramLabel = `${ramMatch[1]} GB RAM`;
  }

  let storageLabel = null;
  const storageCandidate = storageMatches.find((s) => `${s.label} RAM` !== ramLabel && s.valueMb >= 32 * 1024);
  if (storageCandidate) {
    storageLabel = storageCandidate.label;
  }

  // Pack count
  const packMatch = text.match(/\bpack\s+of\s+(\d+)|(\d+)\s*(?:pack|pcs|pieces|sachets|pouches)\b/i);
  const packCount = packMatch ? Number(packMatch[1] || packMatch[2]) : 1;

  // Color detection for variant awareness
  const colorMatch = text.match(
    /\b(black|white|blue|natural\s+titanium|desert\s+titanium|black\s+titanium|white\s+titanium|ultramarine|teal|pink|green|silver|gold|starlight|midnight|purple|graphite|red)\b/i
  );
  const color = colorMatch ? colorMatch[1].toLowerCase() : null;

  const modelCodes = extractModelCodes(titleOrQuery);

  const tierMatch = text.match(DEVICE_MODEL_TIER_RE);
  // Motorola Edge line: "edge 70 pro" / "moto edge 60" — tier is the suffix
  // after the number (pro/plus/ultra), so plain "Edge 70" != "Edge 70 Pro".
  const edgeTierMatch = text.match(/\b(?:motorola\s+|moto\s+)?edge\s+\d+[a-z]*(?:\s+(pro\s+max|pro|plus|ultra))?\b/i);
  const hasDeviceSeries = Boolean(tierMatch || edgeTierMatch);
  const modelTier = tierMatch?.[1]
    ? tierMatch[1].replace(/\s+/g, " ").toLowerCase()
    : edgeTierMatch?.[1]
      ? edgeTierMatch[1].replace(/\s+/g, " ").toLowerCase()
      : null;

  const brandAndLineTokens = [
    ...new Set(
      [...text.matchAll(REQUIRED_BRAND_OR_LINE_RE)].map((m) =>
        m[1].replace(/\s+/g, " ").toLowerCase()
      )
    )
  ];
  const lineModelNumbers = [
    ...new Set(
      [...text.matchAll(LINE_MODEL_NUMBER_RE)].map(
        (m) => `${m[1].toLowerCase()}:${m[2].toLowerCase()}`
      )
    )
  ];

  return {
    rawText: text,
    quantityUnit,
    quantityValue,
    quantityLabel,
    ramLabel,
    storageLabel,
    packCount,
    color,
    modelCodes,
    hasDeviceSeries,
    modelTier,
    brandAndLineTokens,
    lineModelNumbers,
    isQueryAccessory: QUERY_ACCESSORY_RE.test(text),
    isCandidateAccessory: CANDIDATE_ACCESSORY_RE.test(text),
    isCandidateBundle: CANDIDATE_BUNDLE_RE.test(text)
  };
}

export function areVariantsCompatible(targetAttrs, candidateAttrs) {
  if (!targetAttrs || !candidateAttrs) return { compatible: true };

  // -1. Reject accessories & warranty bundles when user searched for the standalone device/product
  if (!targetAttrs.isQueryAccessory) {
    if (candidateAttrs.isCandidateAccessory) {
      return {
        compatible: false,
        reason: "Accessory mismatch (cover/case/accessory vs main product)"
      };
    }
    if (candidateAttrs.isCandidateBundle) {
      return {
        compatible: false,
        reason: "Bundle mismatch (includes AppleCare/protection plan)"
      };
    }
  }

  // Strong model-line match (e.g. "Edge 70" in the candidate): Amazon
  // titles for Motorola often omit the brand entirely ("Edge 70 Pro 5G…"),
  // so a missing brand token must not veto an exact line+number match.
  const strongLineMatch =
    Array.isArray(targetAttrs.lineModelNumbers) &&
    targetAttrs.lineModelNumbers.length > 0 &&
    candidateAttrs.rawText &&
    targetAttrs.lineModelNumbers.every((pair) => {
      const [line, num] = pair.split(":");
      return new RegExp(`\\b${line}\\b[^\\n]{0,24}\\b${num}\\b`, "i").test(candidateAttrs.rawText);
    });

  // -0.5 Reject sponsored / unrelated brand or product-line mismatches (e.g. Nord CE6 for iPhone 16, 3BAAN/bAot for boAt Airdopes 141)
  if (
    !strongLineMatch &&
    Array.isArray(targetAttrs.brandAndLineTokens) &&
    targetAttrs.brandAndLineTokens.length > 0 &&
    candidateAttrs.rawText
  ) {
    for (const token of targetAttrs.brandAndLineTokens) {
      if (!new RegExp(`\\b${token.replace(/\s+/g, "\\s+")}\\b`, "i").test(candidateAttrs.rawText)) {
        return {
          compatible: false,
          reason: `Product/brand mismatch (missing ${token})`
        };
      }
    }
  }

  if (
    Array.isArray(targetAttrs.lineModelNumbers) &&
    targetAttrs.lineModelNumbers.length > 0 &&
    candidateAttrs.rawText &&
    !strongLineMatch
  ) {
    for (const pair of targetAttrs.lineModelNumbers) {
      const [line, num] = pair.split(":");
      if (!new RegExp(`\\b${line}\\b[^\\n]{0,24}\\b${num}\\b`, "i").test(candidateAttrs.rawText)) {
        return {
          compatible: false,
          reason: `Model mismatch (expected ${line} ${num})`
        };
      }
    }
  }

  // -0.25 Butter vs Fat Spread guard
  if (
    targetAttrs.rawText &&
    candidateAttrs.rawText &&
    /\bbutter\b/i.test(targetAttrs.rawText) &&
    !/\bspread\b/i.test(targetAttrs.rawText) &&
    /\bfat\s+spread\b/i.test(candidateAttrs.rawText) &&
    !/\bbutter\b/i.test(candidateAttrs.rawText)
  ) {
    return {
      compatible: false,
      reason: "Product type mismatch (fat spread vs butter)"
    };
  }

  // 0. Explicit alphanumeric model code check (e.g. WH-1000XM5 vs WH-CH520, S24 vs S23)
  if (
    Array.isArray(targetAttrs.modelCodes) &&
    targetAttrs.modelCodes.length > 0 &&
    Array.isArray(candidateAttrs.modelCodes) &&
    candidateAttrs.modelCodes.length > 0
  ) {
    const anyTargetMatched = targetAttrs.modelCodes.some((tc) =>
      candidateAttrs.modelCodes.some((cc) => modelCodeMatches(tc, cc))
    );
    if (!anyTargetMatched) {
      return {
        compatible: false,
        reason: `Model mismatch (${candidateAttrs.modelCodes.join(", ").toUpperCase()} vs requested ${targetAttrs.modelCodes.join(", ").toUpperCase()})`
      };
    }
  }

  // 0b. Device model tier check (e.g. iPhone 16 vs iPhone 16 Pro / Plus, Galaxy S24 vs S24 Ultra)
  if (targetAttrs.hasDeviceSeries && candidateAttrs.hasDeviceSeries) {
    if ((targetAttrs.modelTier || "") !== (candidateAttrs.modelTier || "")) {
      return {
        compatible: false,
        reason: `Model tier mismatch (${candidateAttrs.modelTier || "standard"} vs requested ${targetAttrs.modelTier || "standard"})`
      };
    }
  }

  // 1. Quantity/size mismatch check (250 ml vs 500 ml, 500 g vs 1 kg)
  if (targetAttrs.quantityUnit && candidateAttrs.quantityUnit) {
    if (
      targetAttrs.quantityUnit !== candidateAttrs.quantityUnit ||
      Math.abs(targetAttrs.quantityValue - candidateAttrs.quantityValue) > 0.01
    ) {
      return {
        compatible: false,
        reason: `Quantity mismatch (${candidateAttrs.quantityLabel} vs requested ${targetAttrs.quantityLabel})`
      };
    }
  }

  // 2. Pack count mismatch
  if (targetAttrs.packCount > 1 || candidateAttrs.packCount > 1) {
    if (targetAttrs.packCount !== candidateAttrs.packCount) {
      return {
        compatible: false,
        reason: `Pack size mismatch (pack of ${candidateAttrs.packCount} vs ${targetAttrs.packCount})`
      };
    }
  }

  // 3. RAM mismatch
  if (targetAttrs.ramLabel && candidateAttrs.ramLabel && targetAttrs.ramLabel !== candidateAttrs.ramLabel) {
    return {
      compatible: false,
      reason: `RAM mismatch (${candidateAttrs.ramLabel} vs ${targetAttrs.ramLabel})`
    };
  }

  // 4. Storage capacity mismatch
  if (
    targetAttrs.storageLabel &&
    candidateAttrs.storageLabel &&
    targetAttrs.storageLabel !== candidateAttrs.storageLabel
  ) {
    return {
      compatible: false,
      reason: `Storage mismatch (${candidateAttrs.storageLabel} vs ${targetAttrs.storageLabel})`
    };
  }

  return { compatible: true };
}

function parseHourMinuteToMinutes(timeStr = "") {
  const m = String(timeStr || "").match(/(\d{1,2}):(\d{2})(?:\s*(AM|PM))?/i);
  if (!m) return null;
  let hours = Number(m[1]);
  const mins = Number(m[2]);
  const ampm = m[3]?.toUpperCase();
  if (ampm === "PM" && hours < 12) hours += 12;
  if (ampm === "AM" && hours === 12) hours = 0;
  return hours * 60 + mins;
}

function matchesDepartureWindow(timeStr, windowName) {
  if (!windowName) return true;
  const mins = parseHourMinuteToMinutes(timeStr);
  if (mins === null) return true;
  const w = String(windowName).toLowerCase();
  if (w.includes("morning")) return mins >= 300 && mins < 720;
  if (w.includes("afternoon")) return mins >= 720 && mins < 1020;
  if (w.includes("evening")) return mins >= 1020 && mins < 1260;
  if (w.includes("night") || w.includes("late")) return mins >= 1260 || mins < 300;
  return true;
}

/**
 * Shared reusable price comparison engine for Shopping (Amazon/Flipkart/Myntra/Meesho)
 * and Quick Commerce (Zepto/Blinkit/Instamart).
 */
export function comparePrices(
  rawItems = [],
  {
    query = "",
    domain = "shopping",
    location = "",
    sortBy = "price_asc",
    maxPrice = null,
    inStockOnly = false,
    platforms = null,
    nowProvider = () => new Date()
  } = {}
) {
  const timestamp = buildVerifiedTimestamp(nowProvider);
  const targetAttrs = parseProductVariantAttributes(query);
  const allowedPlatforms =
    Array.isArray(platforms) && platforms.length > 0
      ? new Set(platforms.map((p) => String(p).trim().toLowerCase()))
      : null;
  const maxPriceNum = coerceOptionalNumber(maxPrice);

  const normalizedItems = [];
  const excludedMismatches = [];

  for (const item of Array.isArray(rawItems) ? rawItems : []) {
    if (!item || typeof item !== "object") continue;

    const productName = coerceOptionalString(item.productName || item.title) || query;
    const platform = coerceOptionalString(item.platform) || "Unknown";
    if (allowedPlatforms) {
      const pLower = platform.toLowerCase();
      const matchedPlat = [...allowedPlatforms].some(
        (allowed) => pLower === allowed || pLower.includes(allowed) || allowed.includes(pLower)
      );
      if (!matchedPlat) continue;
    }

    const candidateAttrs = parseProductVariantAttributes(
      `${coerceOptionalString(item.brand)} ${productName} ${coerceOptionalString(item.quantity)} ${coerceOptionalString(item.variant)}`
    );

    const compat = areVariantsCompatible(targetAttrs, candidateAttrs);
    const productPrice = coerceOptionalNumber(item.productPrice ?? item.price);
    const mrp = coerceOptionalNumber(item.mrp);
    const deliveryFee = coerceOptionalNumber(item.deliveryFee);
    const taxes = coerceOptionalNumber(item.taxes);

    let discountPercent = coerceOptionalNumber(item.discountPercent);
    if (discountPercent === null && mrp && productPrice && mrp > productPrice) {
      discountPercent = Math.round(((mrp - productPrice) / mrp) * 100);
    }

    const rawDiscount = coerceOptionalString(item.discount);
    const computedDiscount =
      rawDiscount || (discountPercent !== null && discountPercent > 0 ? `${discountPercent}% off` : null);

    const status =
      coerceOptionalString(item.verificationStatus) || DATA_VERIFICATION_STATUS.UNAVAILABLE;

    const availability =
      coerceOptionalString(item.availability) ||
      (status === DATA_VERIFICATION_STATUS.UNAVAILABLE ? "Unavailable" : "Check provider page");

    const isOutOfStock =
      /(?:^|[^a-z])(?:out[\s_-]*of[\s_-]*stock|unavailable|sold[\s_-]*out|currently[\s_-]*unavailable)(?:$|[^a-z])/i.test(
        availability
      );
    const inStock = !isOutOfStock && status !== DATA_VERIFICATION_STATUS.UNAVAILABLE;

    if (inStockOnly && !inStock) continue;
    if (maxPriceNum !== null && productPrice !== null && productPrice > maxPriceNum) continue;

    const rawPriceType = coerceOptionalString(item.priceType || item.price_type);
    const priceType =
      productPrice === null || status === DATA_VERIFICATION_STATUS.UNAVAILABLE
        ? "UNAVAILABLE"
        : rawPriceType ||
          (status === DATA_VERIFICATION_STATUS.LIVE_VERIFIED
            ? "VERIFIED_LIVE"
            : status === DATA_VERIFICATION_STATUS.STALE
              ? "CACHED"
              : status === DATA_VERIFICATION_STATUS.ESTIMATED
                ? "ESTIMATED"
                : "VERIFIED_LIVE");

    const unitPricing = computeNormalizedUnitPrice(
      productPrice,
      coerceOptionalString(item.quantity) ||
        candidateAttrs.quantityLabel ||
        targetAttrs.quantityLabel,
      candidateAttrs.packCount || 1
    );

    // Only compute totalEstimatedCost when both item price and delivery fee are verified/known (or deliveryFee is 0)
    const totalEstimatedCost =
      productPrice !== null && deliveryFee !== null
        ? Number((productPrice + deliveryFee + (taxes || 0)).toFixed(2))
        : null;

    const normalized = {
      platform,
      productName,
      brand: coerceOptionalString(item.brand) || null,
      model: coerceOptionalString(item.model) || null,
      quantity:
        coerceOptionalString(item.quantity) ||
        candidateAttrs.quantityLabel ||
        targetAttrs.quantityLabel ||
        null,
      variant:
        coerceOptionalString(item.variant) ||
        [candidateAttrs.ramLabel, candidateAttrs.storageLabel, candidateAttrs.color]
          .filter(Boolean)
          .join(" · ") ||
        null,
      productPrice,
      mrp,
      discount: computedDiscount,
      discountPercent,
      deliveryFee,
      taxes,
      totalEstimatedCost,
      currency: coerceOptionalString(item.currency) || "INR",
      availability,
      inStock,
      rating: coerceOptionalNumber(item.rating),
      reviewCount: coerceOptionalNumber(item.reviewCount),
      merchant: coerceOptionalString(item.merchant) || null,
      deliveryEstimate: coerceOptionalString(item.deliveryEstimate) || null,
      productUrl: coerceOptionalString(item.productUrl || item.url) || null,
      imageUrl: coerceOptionalString(item.imageUrl || item.image) || null,
      urlConfidence: coerceOptionalString(item.urlConfidence) || null,
      lastCheckedAt: coerceOptionalString(item.lastCheckedAt) || timestamp.iso,
      lastCheckedLabel: timestamp.istLabel,
      verificationStatus: status,
      priceType,
      priceVerified: Boolean(
        productPrice !== null &&
          (priceType === "VERIFIED_LIVE" || status === DATA_VERIFICATION_STATUS.LIVE_VERIFIED)
      ),
      ...(unitPricing ? { normalizedUnitPrice: unitPricing } : {}),
      variantMatch: compat.compatible,
      ...(compat.compatible ? {} : { mismatchReason: compat.reason }),
      ...(item.note ? { note: item.note } : {})
    };

    if (!compat.compatible) {
      excludedMismatches.push(normalized);
    } else {
      normalizedItems.push(normalized);
    }
  }

  const priceTypeRank = (pt) => {
    if (pt === "VERIFIED_LIVE") return 0;
    if (pt === "CACHED") return 1;
    if (pt === "ESTIMATED") return 2;
    if (pt === "SEARCH_SNIPPET") return 3;
    return 4;
  };

  // Comparable verified in-stock items sorted by verified tier first, then ascending effective cost
  const comparablePriced = normalizedItems
    .filter(
      (i) =>
        i.productPrice !== null &&
        i.inStock &&
        i.verificationStatus !== DATA_VERIFICATION_STATUS.UNAVAILABLE
    )
    .sort((a, b) => {
      const rankDiff = priceTypeRank(a.priceType) - priceTypeRank(b.priceType);
      if (rankDiff !== 0) return rankDiff;
      const aCost = a.totalEstimatedCost ?? a.productPrice;
      const bCost = b.totalEstimatedCost ?? b.productPrice;
      return aCost - bCost;
    });

  const lowestOffer = comparablePriced[0] || null;
  const highestPriced = comparablePriced[comparablePriced.length - 1] || null;
  const minEffectivePrice = lowestOffer ? (lowestOffer.totalEstimatedCost ?? lowestOffer.productPrice) : null;
  const maxEffectivePrice = highestPriced ? (highestPriced.totalEstimatedCost ?? highestPriced.productPrice) : null;

  if (minEffectivePrice !== null) {
    for (const item of normalizedItems) {
      const eff = item.totalEstimatedCost ?? item.productPrice;
      if (eff !== null && item.inStock) {
        item.priceDifferenceFromLowest = Number((eff - minEffectivePrice).toFixed(2));
      } else {
        item.priceDifferenceFromLowest = null;
      }
    }
  }

  const highestDiscountItem =
    [...comparablePriced]
      .filter((i) => typeof i.discountPercent === "number" && i.discountPercent > 0)
      .sort((a, b) => (b.discountPercent || 0) - (a.discountPercent || 0))[0] || null;

  // Apply user-requested sort order on returned items list
  const sortedItems = [...normalizedItems].sort((a, b) => {
    const aAvail = a.inStock && a.productPrice !== null ? 0 : 1;
    const bAvail = b.inStock && b.productPrice !== null ? 0 : 1;
    if (aAvail !== bAvail) return aAvail - bAvail;
    if (sortBy === "price_desc") {
      return (b.totalEstimatedCost ?? b.productPrice ?? 0) - (a.totalEstimatedCost ?? a.productPrice ?? 0);
    }
    if (sortBy === "discount_desc") {
      return (b.discountPercent ?? -1) - (a.discountPercent ?? -1);
    }
    if (sortBy === "rating_desc") {
      return (b.rating ?? -1) - (a.rating ?? -1);
    }
    return (
      (a.totalEstimatedCost ?? a.productPrice ?? Number.MAX_SAFE_INTEGER) -
      (b.totalEstimatedCost ?? b.productPrice ?? Number.MAX_SAFE_INTEGER)
    );
  });

  // Per-platform summary
  const byPlatform = new Map();
  for (const item of sortedItems) {
    if (!byPlatform.has(item.platform)) {
      byPlatform.set(item.platform, []);
    }
    byPlatform.get(item.platform).push(item);
  }
  const platformSummary = [];
  for (const [plat, list] of byPlatform.entries()) {
    const pricedInStock = list
      .filter((x) => x.inStock && x.productPrice !== null)
      .sort(
        (a, b) =>
          (a.totalEstimatedCost ?? a.productPrice) - (b.totalEstimatedCost ?? b.productPrice)
      );
    platformSummary.push({
      platform: plat,
      itemCount: list.length,
      inStockCount: list.filter((x) => x.inStock).length,
      lowestPrice: pricedInStock[0]?.productPrice ?? null,
      lowestTotalEstimatedCost: pricedInStock[0]?.totalEstimatedCost ?? null,
      highestDiscountPercent:
        Math.max(0, ...list.map((x) => x.discountPercent || 0)) || null
    });
  }

  const unavailablePlatforms = sortedItems
    .filter((i) => !i.inStock || i.verificationStatus === DATA_VERIFICATION_STATUS.UNAVAILABLE)
    .map((i) => i.platform);

  const priceSpread =
    minEffectivePrice !== null && maxEffectivePrice !== null
      ? {
          minPrice: minEffectivePrice,
          maxPrice: maxEffectivePrice,
          difference: Number((maxEffectivePrice - minEffectivePrice).toFixed(2)),
          percentageSavings:
            maxEffectivePrice > 0
              ? Math.round(((maxEffectivePrice - minEffectivePrice) / maxEffectivePrice) * 100)
              : 0
        }
      : null;

  return {
    ok: sortedItems.length > 0,
    domain,
    query,
    ...(location ? { location } : {}),
    requestedAttributes: targetAttrs,
    lastCheckedAt: timestamp.iso,
    lastCheckedLabel: timestamp.istLabel,
    lowestVerifiedPrice: lowestOffer
      ? {
          platform: lowestOffer.platform,
          productName: lowestOffer.productName,
          productPrice: lowestOffer.productPrice,
          deliveryFee: lowestOffer.deliveryFee,
          totalEstimatedCost: lowestOffer.totalEstimatedCost,
          currency: lowestOffer.currency,
          verificationStatus: lowestOffer.verificationStatus,
          productUrl: lowestOffer.productUrl
        }
      : null,
    highestDiscountOffer: highestDiscountItem
      ? {
          platform: highestDiscountItem.platform,
          productName: highestDiscountItem.productName,
          discountPercent: highestDiscountItem.discountPercent,
          discount: highestDiscountItem.discount,
          productPrice: highestDiscountItem.productPrice,
          mrp: highestDiscountItem.mrp,
          currency: highestDiscountItem.currency,
          productUrl: highestDiscountItem.productUrl
        }
      : null,
    priceSpread,
    platformSummary,
    items: sortedItems,
    excludedMismatches,
    unavailablePlatforms
  };
}

export function compareBusRoutes(
  rawBuses = [],
  {
    fromCity = "",
    toCity = "",
    dateReadable = "",
    busType = "",
    operator = "",
    departureWindow = "",
    maxPrice = null,
    sortBy = "fare_asc"
  } = {}
) {
  let list = Array.isArray(rawBuses) ? [...rawBuses] : [];
  const maxFare = coerceOptionalNumber(maxPrice);

  if (operator) {
    const opLower = operator.toLowerCase();
    list = list.filter((b) => String(b.operator || "").toLowerCase().includes(opLower));
  }
  if (busType) {
    const btLower = busType.toLowerCase();
    list = list.filter((b) => {
      const hay = `${b.busType || ""} ${b.busName || ""}`.toLowerCase();
      if (btLower.includes("sleeper") && !hay.includes("sleeper")) return false;
      if (btLower.includes("seater") && !hay.includes("seater")) return false;
      if (/\bnon[- ]ac\b/i.test(btLower) && !/\bnon[- ]ac\b/i.test(hay)) return false;
      if (/\bac\b/i.test(btLower) && !/\bnon[- ]ac\b/i.test(btLower) && /\bnon[- ]ac\b/i.test(hay)) return false;
      return true;
    });
  }
  if (departureWindow) {
    list = list.filter((b) => matchesDepartureWindow(b.departureTime, departureWindow));
  }
  if (maxFare !== null) {
    list = list.filter((b) => b.fare === null || b.fare <= maxFare);
  }

  list.sort((a, b) => {
    if (sortBy === "fare_desc") return (b.fare ?? 0) - (a.fare ?? 0);
    if (sortBy === "departure_asc") {
      return (
        (parseHourMinuteToMinutes(a.departureTime) ?? 9999) -
        (parseHourMinuteToMinutes(b.departureTime) ?? 9999)
      );
    }
    if (sortBy === "seats_desc") {
      return (b.availableSeats ?? -1) - (a.availableSeats ?? -1);
    }
    return (a.fare ?? Number.MAX_SAFE_INTEGER) - (b.fare ?? Number.MAX_SAFE_INTEGER);
  });

  const priced = list.filter((b) => typeof b.fare === "number" && b.fare > 0);
  const cheapestBus = priced[0] || null;
  return {
    fromCity,
    toCity,
    dateReadable,
    totalCount: list.length,
    cheapestBus,
    buses: list
  };
}

export function compareTrainRoutes(
  rawTrains = [],
  { source = "", destination = "", dateReadable = "", travelClass = "", sortBy = "departure_asc" } = {}
) {
  let list = Array.isArray(rawTrains) ? [...rawTrains] : [];
  if (travelClass) {
    const cls = travelClass.toUpperCase();
    const filtered = list.filter(
      (t) =>
        !Array.isArray(t.availableClasses) ||
        t.availableClasses.length === 0 ||
        t.availableClasses.some((c) => String(c).toUpperCase() === cls)
    );
    if (filtered.length > 0) list = filtered;
  }

  list.sort((a, b) => {
    if (sortBy === "fare_asc") {
      return (a.fare ?? Number.MAX_SAFE_INTEGER) - (b.fare ?? Number.MAX_SAFE_INTEGER);
    }
    return (
      (parseHourMinuteToMinutes(a.departureTime) ?? 9999) -
      (parseHourMinuteToMinutes(b.departureTime) ?? 9999)
    );
  });

  return {
    source,
    destination,
    dateReadable,
    totalCount: list.length,
    trains: list
  };
}

export function compareMovieShowtimes(
  rawShowtimes = [],
  { movie = "", city = "", dateReadable = "", maxPrice = null, sortBy = "price_asc" } = {}
) {
  let list = Array.isArray(rawShowtimes) ? [...rawShowtimes] : [];
  const maxP = coerceOptionalNumber(maxPrice);
  if (maxP !== null) {
    list = list.filter((s) => s.startingPrice === null || s.startingPrice <= maxP);
  }
  list.sort((a, b) => {
    if (sortBy === "time_asc") {
      return String(a.showtime || "").localeCompare(String(b.showtime || ""));
    }
    return (
      (a.startingPrice ?? Number.MAX_SAFE_INTEGER) -
      (b.startingPrice ?? Number.MAX_SAFE_INTEGER)
    );
  });
  return {
    movie,
    city,
    dateReadable,
    totalCount: list.length,
    cheapestShowtime: list.find((s) => typeof s.startingPrice === "number") || null,
    showtimes: list
  };
}

/**
 * Computes normalized unit price (per 100 ml, per 100 g, or per piece) so
 * grocery packs of different sizes are never falsely compared raw.
 */
export function computeNormalizedUnitPrice(price, quantityLabel = "", packCount = 1) {
  const numPrice = coerceOptionalNumber(price);
  if (numPrice === null || numPrice <= 0) return null;
  const attrs = parseProductVariantAttributes(quantityLabel);
  const packs = Math.max(1, Number(packCount) || attrs.packCount || 1);

  if (attrs.quantityUnit && attrs.quantityValue && attrs.quantityValue > 0) {
    const totalBaseUnits = attrs.quantityValue * packs;
    const per100 = Number(((numPrice / totalBaseUnits) * 100).toFixed(2));
    return {
      pricePer100Unit: per100,
      unitLabel: `per 100 ${attrs.quantityUnit}`,
      totalBaseUnits,
      baseUnit: attrs.quantityUnit
    };
  }
  if (packs > 1) {
    return {
      pricePer100Unit: Number((numPrice / packs).toFixed(2)),
      unitLabel: "per pack",
      totalBaseUnits: packs,
      baseUnit: "pack"
    };
  }
  return null;
}

export function rankUnifiedSearchResults(results = []) {
  return [...(Array.isArray(results) ? results : [])].sort((a, b) => {
    const verRank = (status) => {
      if (status === DATA_VERIFICATION_STATUS.LIVE_VERIFIED) return 0;
      if (status === DATA_VERIFICATION_STATUS.PROVIDER_REPORTED) return 1;
      if (status === DATA_VERIFICATION_STATUS.ESTIMATED || status === DATA_VERIFICATION_STATUS.STALE) return 2;
      return 3;
    };
    const diff = verRank(a?.verification_status) - verRank(b?.verification_status);
    if (diff !== 0) return diff;
    return (Number(b?.score) || 0) - (Number(a?.score) || 0);
  });
}
