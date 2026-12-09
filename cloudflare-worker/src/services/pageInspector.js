import { coerceOptionalNumber, coerceOptionalString } from "../utils.js";

const BLOCKED_MARKERS_RE =
  /\b(?:cf-challenge|just\s+a\s+moment|robot\s+check|enter\s+the\s+characters\s+you\s+see\s+below|verify\s+you\s+are\s+human|attention\s+required!\s*\|\s*cloudflare|access\s+denied)\b/i;

export const BROWSER_HEADERS = Object.freeze({
  Accept: "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
  "Accept-Language": "en-IN,en;q=0.9",
  "Cache-Control": "no-cache",
  "User-Agent":
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
});

function isPrivateOrUnsafeHost(hostname = "") {
  const h = String(hostname || "").toLowerCase();
  if (!h) return true;
  if (
    h === "localhost" ||
    h === "::1" ||
    h === "[::1]" ||
    h.endsWith(".local") ||
    h === "metadata.google.internal"
  ) {
    return true;
  }
  if (/^(127\.|10\.|192\.168\.|169\.254\.|0\.)/.test(h)) return true;
  if (/^172\.(1[6-9]|2\d|3[0-1])\./.test(h)) return true;
  return false;
}

export function isSafePublicHttpUrl(rawUrl) {
  try {
    const u = new URL(String(rawUrl || "").trim());
    if (u.protocol !== "https:" && u.protocol !== "http:") return false;
    if (isPrivateOrUnsafeHost(u.hostname)) return false;
    return true;
  } catch {
    return false;
  }
}

function decodeBasicEntities(str = "") {
  return String(str || "")
    .replace(/&amp;/g, "&")
    .replace(/&quot;/g, '"')
    .replace(/&#39;|&apos;/g, "'")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&#8377;|&#x20B9;/gi, "₹")
    .replace(/&nbsp;/g, " ")
    .trim();
}

function extractMetaMap(html = "") {
  const map = new Map();
  const metaTags = html.match(/<meta\b[^>]*>/gi) || [];
  for (const tag of metaTags) {
    const keyMatch =
      tag.match(/\b(?:property|name|itemprop)\s*=\s*["']([^"']+)["']/i);
    const contentMatch = tag.match(/\bcontent\s*=\s*["']([^"']*)["']/i);
    if (keyMatch && contentMatch) {
      const key = keyMatch[1].trim().toLowerCase();
      const val = decodeBasicEntities(contentMatch[1]);
      if (key && val && !map.has(key)) {
        map.set(key, val);
      }
    }
  }
  return map;
}

function extractTitle(html = "") {
  const m = html.match(/<title[^>]*>([\s\S]*?)<\/title>/i);
  return m ? decodeBasicEntities(m[1].replace(/\s+/g, " ")) : null;
}

function extractJsonLdBlocks(html = "") {
  const blocks = [];
  const scriptRe =
    /<script\b[^>]*type\s*=\s*["']application\/ld\+json["'][^>]*>([\s\S]*?)<\/script>/gi;
  let match;
  while ((match = scriptRe.exec(html)) !== null) {
    const raw = match[1]?.trim();
    if (!raw) continue;
    try {
      const parsed = JSON.parse(raw);
      blocks.push(parsed);
    } catch {
      // Ignore malformed JSON-LD block
    }
    if (blocks.length >= 16) break;
  }
  return blocks;
}

function flattenJsonLdNodes(node, out = [], depth = 0) {
  if (!node || depth > 7 || out.length >= 100) return out;
  if (Array.isArray(node)) {
    for (const item of node) flattenJsonLdNodes(item, out, depth + 1);
    return out;
  }
  if (typeof node === "object") {
    out.push(node);
    if (Array.isArray(node["@graph"])) {
      flattenJsonLdNodes(node["@graph"], out, depth + 1);
    }
    if (Array.isArray(node.itemListElement)) {
      for (const el of node.itemListElement) {
        if (el?.item && typeof el.item === "object") {
          flattenJsonLdNodes(el.item, out, depth + 1);
        } else if (el && typeof el === "object") {
          flattenJsonLdNodes(el, out, depth + 1);
        }
      }
    }
  }
  return out;
}

function normalizeAvailabilityUrl(rawAvail = "") {
  const s = String(rawAvail || "").toLowerCase();
  if (!s) return null;
  if (s.includes("outofstock") || s.includes("soldout") || s.includes("discontinued")) {
    return "Out of Stock";
  }
  if (s.includes("instock") || s.includes("limitedavailability") || s.includes("onlineonly")) {
    return "In Stock";
  }
  if (s.includes("preorder")) return "Pre-order";
  return null;
}

function extractInrFromText(text = "") {
  const matches = [
    ...String(text || "").matchAll(/(?:₹|Rs\.?|INR)\s*([\d,]+(?:\.\d{1,2})?)/gi)
  ];
  for (const m of matches) {
    const n = Number(m[1].replace(/,/g, ""));
    if (Number.isFinite(n) && n >= 10 && n <= 500_000) {
      return n;
    }
  }
  return null;
}

function parseIsoDuration(iso = "") {
  const m = String(iso || "").match(/^PT(?:(\d+)H)?(?:(\d+)M)?/i);
  if (!m) return null;
  const h = m[1] ? `${m[1]}h ` : "";
  const min = m[2] ? `${m[2]}m` : "";
  return `${h}${min}`.trim() || null;
}

function extractFlipkartSearchListings(html = "", sourceUrl = "") {
  const listings = [];
  if (!/flipkart\.com/i.test(sourceUrl) && !/"finalPrice"\s*:\s*\{/.test(html)) {
    return listings;
  }

  // Flipkart embeds product cards in window.__INITIAL_STATE__ with "titles":{"title":...},
  // "pricing":{"finalPrice":{"value":...}, "mrp":{"value":...}, "deliveryCharge":{"value":...}}, "baseUrl":"/..."
  const pricingRe = /"pricing"\s*:\s*\{[\s\S]{0,900}?"finalPrice"\s*:\s*\{[^}]*"value"\s*:\s*(\d+(?:\.\d+)?)/g;
  const seen = new Set();
  let match;
  while ((match = pricingRe.exec(html)) !== null) {
    const price = coerceOptionalNumber(match[1]);
    if (price === null || price <= 0 || price > 1_000_000) continue;

    const beforeSlice = html.slice(Math.max(0, match.index - 1800), match.index);
    const afterRaw = html.slice(match.index, Math.min(html.length, match.index + 1200));
    const nextPricingIdx = afterRaw.slice(10).search(/"pricing"\s*:\s*\{/);
    const afterSlice = nextPricingIdx > 0 ? afterRaw.slice(0, nextPricingIdx + 10) : afterRaw;
    const pricingSlice = afterSlice.slice(0, Math.min(afterSlice.length, match[0].length + 450));

    const beforeTitles = [
      ...beforeSlice.matchAll(/"titles"\s*:\s*\{[^}]*"title"\s*:\s*"([^"\\]*(?:\\.[^"\\]*)*)"/g)
    ];
    const beforeFallbackTitles =
      beforeTitles.length === 0
        ? [...beforeSlice.matchAll(/"title"\s*:\s*"([^"\\]{6,180})"[^}]*"subtitle"/g)]
        : [];
    const titleMatch =
      beforeTitles[beforeTitles.length - 1] ||
      beforeFallbackTitles[beforeFallbackTitles.length - 1] ||
      afterSlice.match(/"titles"\s*:\s*\{[^}]*"title"\s*:\s*"([^"\\]*(?:\\.[^"\\]*)*)"/) ||
      afterSlice.match(/"title"\s*:\s*"([^"\\]{6,180})"[^}]*"subtitle"/);
    if (!titleMatch) continue;

    let title;
    try {
      title = JSON.parse(`"${titleMatch[1]}"`);
    } catch {
      title = titleMatch[1];
    }
    title = coerceOptionalString(decodeBasicEntities(title));
    if (!title || seen.has(title.toLowerCase())) continue;

    const beforeUrls = [...beforeSlice.matchAll(/"baseUrl"\s*:\s*"(\/[^"]+)"/g)];
    const urlMatch =
      afterSlice.match(/"baseUrl"\s*:\s*"(\/[^"]+)"/) || beforeUrls[beforeUrls.length - 1];
    const mrpMatch = pricingSlice.match(/"mrp"\s*:\s*\{[^}]*"value"\s*:\s*(\d+(?:\.\d+)?)/);
    const delMatch = pricingSlice.match(/"deliveryCharge"\s*:\s*\{[^}]*"value"\s*:\s*(\d+(?:\.\d+)?)/);
    const beforeOos = [...beforeSlice.matchAll(/"availability"\s*:\s*\{[^}]*"displayState"\s*:\s*"([^"]+)"/g)];
    const oosMatch =
      afterSlice.match(/"availability"\s*:\s*\{[^}]*"displayState"\s*:\s*"([^"]+)"/) ||
      beforeOos[beforeOos.length - 1];

    const rawBaseUrl = urlMatch ? urlMatch[1].replace(/\\u002F/gi, "/") : null;
    const productUrl = rawBaseUrl
      ? `https://www.flipkart.com${rawBaseUrl.startsWith("/") ? "" : "/"}${rawBaseUrl}`
      : sourceUrl;

    const availability = oosMatch && /out\s*of\s*stock|sold\s*out/i.test(oosMatch[1])
      ? "Out of Stock"
      : "In Stock";

    seen.add(title.toLowerCase());
    listings.push({
      title,
      price,
      mrp: mrpMatch ? coerceOptionalNumber(mrpMatch[1]) : null,
      deliveryFee: delMatch ? coerceOptionalNumber(delMatch[1]) : null,
      availability,
      url: productUrl
    });

    if (listings.length >= 8) break;
  }

  return listings;
}

function extractAmazonDomPrice(html = "") {
  // Only extracts explicit Amazon price DOM elements from full non-blocked HTML
  const offscreen = html.match(
    /id\s*=\s*["']corePriceDisplay_desktop_feature_div["'][\s\S]{0,2500}?class\s*=\s*["'][^"']*a-offscreen[^"']*["'][^>]*>\s*₹?\s*([\d,]+(?:\.\d{1,2})?)/i
  );
  if (offscreen) {
    const val = coerceOptionalNumber(offscreen[1]);
    if (val !== null && val > 0) return val;
  }
  const whole = html.match(
    /class\s*=\s*["'][^"']*a-price-whole[^"']*["'][^>]*>\s*([\d,]+)/i
  );
  if (whole) {
    const val = coerceOptionalNumber(whole[1]);
    if (val !== null && val > 0) return val;
  }
  const jsonPrice = html.match(/"priceAmount"\s*:\s*(\d+(?:\.\d{1,2})?)/);
  if (jsonPrice) {
    const val = coerceOptionalNumber(jsonPrice[1]);
    if (val !== null && val > 0) return val;
  }
  return null;
}

function extractEmbeddedJsonOffer(html = "") {
  const priceMatch = html.match(
    /"(?:finalPrice|sellingPrice|offerPrice|specialPrice)"\s*:\s*(?:\{[^}]*"value"\s*:\s*)?(\d+(?:\.\d{1,2})?)/i
  );
  const mrpMatch = html.match(
    /"(?:mrp|maximumRetailPrice)"\s*:\s*(?:\{[^}]*"value"\s*:\s*)?(\d+(?:\.\d{1,2})?)/i
  );
  const price = priceMatch ? coerceOptionalNumber(priceMatch[1]) : null;
  const mrp = mrpMatch ? coerceOptionalNumber(mrpMatch[1]) : null;
  return {
    price: price !== null && price >= 10 && price <= 1_000_000 ? price : null,
    mrp: mrp !== null && mrp >= 10 && mrp <= 1_500_000 ? mrp : null
  };
}

export function extractStructuredDataFromHtml(html = "", sourceUrl = "") {
  const rawHtml = String(html || "");
  if (!rawHtml || BLOCKED_MARKERS_RE.test(rawHtml.slice(0, 12000))) {
    return { ok: false, blocked: true, reason: "BOT_CHALLENGE_OR_EMPTY" };
  }

  const meta = extractMetaMap(rawHtml);
  const pageTitle = meta.get("og:title") || extractTitle(rawHtml);
  const description = meta.get("og:description") || meta.get("description") || null;
  const imageUrl = meta.get("og:image") || null;

  // Detect minimal JS-challenge stubs (e.g., <title>Amazon.in</title> with < 6 KB body and no metadata)
  if (
    rawHtml.length < 6000 &&
    /amazon\.in/i.test(sourceUrl) &&
    /^amazon\.in$/i.test(String(pageTitle || "").trim()) &&
    !meta.get("product:price:amount")
  ) {
    return { ok: false, blocked: true, reason: "BOT_CHALLENGE_OR_EMPTY" };
  }

  const jsonLdNodes = [];
  for (const block of extractJsonLdBlocks(rawHtml)) {
    flattenJsonLdNodes(block, jsonLdNodes);
  }

  let title = pageTitle;
  let brand = null;
  let price = coerceOptionalNumber(
    meta.get("product:price:amount") || meta.get("og:price:amount") || meta.get("price")
  );
  let mrp = null;
  let currency = coerceOptionalString(
    meta.get("product:price:currency") || meta.get("og:price:currency")
  ) || "INR";
  let availability = normalizeAvailabilityUrl(meta.get("product:availability") || meta.get("availability"));
  let rating = null;
  let reviewCount = null;
  let cuisines = null;
  let duration = null;
  let contentRating = null;
  let inLanguage = null;
  let address = null;
  const showtimes = [];
  const restaurants = [];
  const movies = [];

  for (const node of jsonLdNodes) {
    const rawType = Array.isArray(node["@type"]) ? node["@type"].join(" ") : String(node["@type"] || "");

    if (/Product/i.test(rawType)) {
      title = coerceOptionalString(node.name) || title;
      brand =
        coerceOptionalString(typeof node.brand === "object" ? node.brand?.name : node.brand) ||
        brand;
    }

    if (/Movie|ScreeningEvent/i.test(rawType)) {
      const mTitle = coerceOptionalString(node.name);
      title = mTitle || title;
      const mDuration = parseIsoDuration(node.duration) || coerceOptionalString(node.duration);
      duration = mDuration || duration;
      const mRating = coerceOptionalString(node.contentRating);
      contentRating = mRating || contentRating;
      const mLang = Array.isArray(node.inLanguage)
        ? node.inLanguage.join(", ")
        : coerceOptionalString(node.inLanguage);
      inLanguage = mLang || inLanguage;
      if (node.startDate) {
        showtimes.push(String(node.startDate));
      }
      if (mTitle) {
        movies.push({
          title: mTitle,
          duration: mDuration || null,
          ageRating: mRating || null,
          language: mLang || null,
          url: coerceOptionalString(node.url) || sourceUrl
        });
      }
    }

    if (/Restaurant|FoodEstablishment|LocalBusiness/i.test(rawType)) {
      const rName = coerceOptionalString(node.name);
      title = rName || title;
      const rCuisines = Array.isArray(node.servesCuisine)
        ? node.servesCuisine.join(", ")
        : coerceOptionalString(node.servesCuisine);
      cuisines = rCuisines || cuisines;

      let rAddress = null;
      if (node.address && typeof node.address === "object") {
        rAddress =
          [node.address.streetAddress, node.address.addressLocality, node.address.addressRegion]
            .filter(Boolean)
            .join(", ") || null;
      } else if (typeof node.address === "string") {
        rAddress = node.address;
      }
      address = rAddress || address;

      const rRating = node.aggregateRating
        ? coerceOptionalNumber(node.aggregateRating.ratingValue)
        : null;

      if (rName && /Restaurant|FoodEstablishment/i.test(rawType)) {
        restaurants.push({
          name: rName,
          cuisines: rCuisines || null,
          address: rAddress || null,
          rating: rRating,
          url: coerceOptionalString(node.url) || sourceUrl
        });
      }
    }

    if (node.aggregateRating && typeof node.aggregateRating === "object") {
      rating = coerceOptionalNumber(node.aggregateRating.ratingValue) ?? rating;
      reviewCount = coerceOptionalNumber(node.aggregateRating.reviewCount ?? node.aggregateRating.ratingCount) ?? reviewCount;
    } else if (/AggregateRating/i.test(rawType)) {
      rating = coerceOptionalNumber(node.ratingValue) ?? rating;
      reviewCount = coerceOptionalNumber(node.reviewCount ?? node.ratingCount) ?? reviewCount;
    }

    const offers = node.offers
      ? Array.isArray(node.offers)
        ? node.offers
        : [node.offers]
      : /Offer|AggregateOffer/i.test(rawType)
        ? [node]
        : [];

    for (const offer of offers) {
      if (!offer || typeof offer !== "object") continue;
      const offerCurr = coerceOptionalString(offer.priceCurrency);
      if (offerCurr) currency = offerCurr;
      const offerPrice = coerceOptionalNumber(offer.price ?? offer.lowPrice);
      if (offerPrice !== null && offerPrice > 0 && price === null) {
        price = offerPrice;
      }
      const high = coerceOptionalNumber(offer.highPrice);
      if (high !== null && price !== null && high > price && mrp === null) {
        mrp = high;
      }
      const avail = normalizeAvailabilityUrl(offer.availability);
      if (avail && !availability) {
        availability = avail;
      }
    }
  }

  // Extract SSR search/product listings (Flipkart __INITIAL_STATE__ etc.)
  const listings = extractFlipkartSearchListings(rawHtml, sourceUrl);
  if (price === null && listings.length > 0 && /\/p\//i.test(sourceUrl)) {
    price = listings[0].price;
    if (mrp === null && listings[0].mrp) mrp = listings[0].mrp;
    if (!availability && listings[0].availability) availability = listings[0].availability;
  }

  // Amazon DOM price fallback on full non-blocked HTML
  if (price === null && /amazon\.in/i.test(sourceUrl)) {
    price = extractAmazonDomPrice(rawHtml);
  }

  // Embedded SSR JSON price fallback for single-product pages
  if (price === null && listings.length === 0) {
    const embedded = extractEmbeddedJsonOffer(rawHtml);
    if (embedded.price !== null) {
      price = embedded.price;
      if (mrp === null && embedded.mrp && embedded.mrp > embedded.price) {
        mrp = embedded.mrp;
      }
    }
  }

  // Safe fallback to page title / meta description only when structured parsers didn't find price
  if (price === null) {
    price = extractInrFromText(`${title || ""} ${description || ""}`);
  }
  if (rating === null && description) {
    const rm = description.match(/\b([3-5]\.\d)\s*(?:\/\s*5|★|stars?|rating)\b/i);
    if (rm) rating = Number(rm[1]);
  }

  const hasUsefulData =
    price !== null ||
    availability !== null ||
    rating !== null ||
    cuisines !== null ||
    duration !== null ||
    address !== null ||
    showtimes.length > 0 ||
    listings.length > 0 ||
    restaurants.length > 0 ||
    movies.length > 0;

  return {
    ok: true,
    hasUsefulData,
    url: sourceUrl,
    title,
    description,
    brand,
    price,
    mrp,
    currency,
    availability,
    rating,
    reviewCount,
    cuisines,
    duration,
    contentRating,
    inLanguage,
    address,
    showtimes,
    listings,
    restaurants,
    movies,
    imageUrl
  };
}

export async function inspectPublicPage(
  rawUrl,
  { fetchImpl = fetch, timeoutMs = 4500, maxBytes = 1_200_000 } = {}
) {
  if (!isSafePublicHttpUrl(rawUrl) || typeof fetchImpl !== "function") {
    return { ok: false, reason: "INVALID_OR_UNSAFE_URL" };
  }

  const controller = typeof AbortController !== "undefined" ? new AbortController() : null;
  const timer = controller
    ? setTimeout(() => {
        try {
          controller.abort();
        } catch {
          // Ignore
        }
      }, timeoutMs)
    : null;

  try {
    const res = await fetchImpl(rawUrl, {
      method: "GET",
      redirect: "follow",
      headers: BROWSER_HEADERS,
      ...(controller ? { signal: controller.signal } : {})
    });

    if (!res || !res.ok) {
      return {
        ok: false,
        blocked: res?.status === 403 || res?.status === 429 || res?.status === 503,
        status: res?.status || 0,
        reason: `HTTP_${res?.status || 0}`
      };
    }

    const contentType =
      typeof res.headers?.get === "function"
        ? String(res.headers.get("content-type") || "").toLowerCase()
        : "text/html";
    if (contentType && !contentType.includes("html") && !contentType.includes("xhtml")) {
      return { ok: false, reason: "NON_HTML_CONTENT" };
    }

    const text = typeof res.text === "function" ? await res.text() : "";
    const sliced = text.length > maxBytes ? text.slice(0, maxBytes) : text;
    return extractStructuredDataFromHtml(sliced, rawUrl);
  } catch (err) {
    return { ok: false, reason: err?.name === "AbortError" ? "TIMEOUT" : "FETCH_FAILED" };
  } finally {
    if (timer) clearTimeout(timer);
  }
}

export async function inspectTopCandidateUrls(
  urls = [],
  { fetchImpl = fetch, timeoutMs = 4200, limit = 2 } = {}
) {
  const unique = [];
  const seen = new Set();
  for (const u of Array.isArray(urls) ? urls : []) {
    const clean = coerceOptionalString(u);
    if (!clean || seen.has(clean) || !isSafePublicHttpUrl(clean)) continue;
    seen.add(clean);
    unique.push(clean);
    if (unique.length >= limit) break;
  }

  const results = await Promise.all(
    unique.map((u) => inspectPublicPage(u, { fetchImpl, timeoutMs }))
  );

  const map = new Map();
  unique.forEach((u, i) => {
    if (results[i]?.ok) {
      map.set(u, results[i]);
    }
  });
  return map;
}
