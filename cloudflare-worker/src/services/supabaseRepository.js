import { coerceOptionalNumber, coerceOptionalString, redactSecrets } from "../utils.js";
import { areVariantsCompatible, parseProductVariantAttributes } from "./comparisonService.js";
import { buildPriceHistorySummary, normalizeHistoryKey } from "./priceHistoryStore.js";
import {
  createSupabaseClient,
  REQUIRED_STORAGE_BUCKETS,
  sha256Hex
} from "./supabaseClient.js";

const PLATFORM_KEY_MAP = Object.freeze({
  blinkit: { key: "blinkit", name: "Blinkit", domain: "quick_commerce" },
  zepto: { key: "zepto", name: "Zepto", domain: "quick_commerce" },
  swiggy_instamart: { key: "swiggy_instamart", name: "Swiggy Instamart", domain: "quick_commerce" },
  instamart: { key: "swiggy_instamart", name: "Swiggy Instamart", domain: "quick_commerce" },
  flipkart: { key: "flipkart", name: "Flipkart", domain: "shopping" },
  amazon_india: { key: "amazon_india", name: "Amazon India", domain: "shopping" },
  amazon: { key: "amazon_india", name: "Amazon India", domain: "shopping" },
  myntra: { key: "myntra", name: "Myntra", domain: "shopping" },
  meesho: { key: "meesho", name: "Meesho", domain: "shopping" }
});

const DEFAULT_REFRESH_INTERVALS_MIN = Object.freeze({
  quick_commerce: 120,
  ecommerce: 360,
  cinema: 180,
  bus: 60,
  train_static: 1440
});

function normalizePlatform(rawPlatform = "") {
  const s = String(rawPlatform || "")
    .trim()
    .toLowerCase()
    .replace(/[\s-]+/g, "_");
  if (PLATFORM_KEY_MAP[s]) return PLATFORM_KEY_MAP[s];
  for (const [k, v] of Object.entries(PLATFORM_KEY_MAP)) {
    if (s.includes(k)) return v;
  }
  return {
    key: s || "unknown",
    name: coerceOptionalString(rawPlatform) || "Unknown",
    domain: "shopping"
  };
}

function slugify(value = "") {
  return String(value || "")
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, "-")
    .replace(/^-+|-+$/g, "");
}

function buildCanonicalVariantKey(titleOrQuery = "", extra = {}) {
  const attrs = parseProductVariantAttributes(titleOrQuery);
  const parts = [
    slugify(extra.brand || ""),
    slugify(attrs.quantityLabel || extra.quantity || ""),
    slugify(attrs.ramLabel || ""),
    slugify(attrs.storageLabel || ""),
    slugify(attrs.color || ""),
    `pk${attrs.packCount || 1}`
  ].filter(Boolean);
  return parts.join(":") || slugify(titleOrQuery).slice(0, 80) || "default";
}

function parseCsvLine(line = "") {
  const values = [];
  let cur = "";
  let inQuotes = false;
  for (let i = 0; i < line.length; i++) {
    const ch = line[i];
    if (inQuotes) {
      if (ch === '"' && line[i + 1] === '"') {
        cur += '"';
        i++;
      } else if (ch === '"') {
        inQuotes = false;
      } else {
        cur += ch;
      }
    } else if (ch === '"') {
      inQuotes = true;
    } else if (ch === ",") {
      values.push(cur.trim());
      cur = "";
    } else {
      cur += ch;
    }
  }
  values.push(cur.trim());
  return values;
}

export function parseStructuredDatasetContent({
  format = "json",
  content = null,
  records = null
} = {}) {
  const fmt = String(format || "json").trim().toLowerCase();
  const parsed = [];
  const parseErrors = [];

  if (Array.isArray(records)) {
    return { ok: true, format: fmt, records, parseErrors };
  }

  if (content === null || content === undefined) {
    return {
      ok: false,
      error: "MISSING_DATASET_CONTENT",
      records: [],
      parseErrors: [{ line: 0, error: "Either records array or raw content string is required." }]
    };
  }

  if (typeof content === "object" && !Array.isArray(content)) {
    if (Array.isArray(content.records)) {
      return { ok: true, format: fmt, records: content.records, parseErrors };
    }
    return { ok: true, format: fmt, records: [content], parseErrors };
  }

  const text = String(content).trim();
  if (!text) {
    return { ok: true, format: fmt, records: [], parseErrors };
  }

  if (fmt === "jsonl") {
    const lines = text.split(/\r?\n/);
    lines.forEach((rawLine, idx) => {
      const line = rawLine.trim();
      if (!line) return;
      try {
        parsed.push(JSON.parse(line));
      } catch (err) {
        parseErrors.push({
          line: idx + 1,
          raw: line.slice(0, 200),
          error: `JSONL parse error: ${err?.message || "Invalid JSON line"}`
        });
      }
    });
    return { ok: true, format: fmt, records: parsed, parseErrors };
  }

  if (fmt === "csv") {
    const lines = text.split(/\r?\n/).filter((l) => l.trim().length > 0);
    if (lines.length === 0) return { ok: true, format: fmt, records: [], parseErrors };
    const headers = parseCsvLine(lines[0]).map((h) => h.trim());
    for (let i = 1; i < lines.length; i++) {
      try {
        const cols = parseCsvLine(lines[i]);
        if (cols.length !== headers.length) {
          parseErrors.push({
            line: i + 1,
            raw: lines[i].slice(0, 200),
            error: `CSV column count mismatch (expected ${headers.length}, got ${cols.length})`
          });
          continue;
        }
        const row = {};
        headers.forEach((h, colIdx) => {
          const val = cols[colIdx];
          if (val === "true") row[h] = true;
          else if (val === "false") row[h] = false;
          else row[h] = val;
        });
        parsed.push(row);
      } catch (err) {
        parseErrors.push({
          line: i + 1,
          raw: lines[i].slice(0, 200),
          error: `CSV parse error: ${err?.message || "Malformed row"}`
        });
      }
    }
    return { ok: true, format: fmt, records: parsed, parseErrors };
  }

  if (fmt === "parquet") {
    // Cloud Workers cannot decode binary Apache Parquet without heavy WASM; raw Parquet files
    // are archived directly in Supabase Storage with metadata tracked in dataset_import_jobs.
    return {
      ok: true,
      format: "parquet",
      binaryArchiveOnly: true,
      records: [],
      parseErrors: []
    };
  }

  // Default JSON
  try {
    const data = JSON.parse(text);
    const list = Array.isArray(data)
      ? data
      : Array.isArray(data?.records)
        ? data.records
        : [data];
    return { ok: true, format: "json", records: list, parseErrors };
  } catch (err) {
    return {
      ok: false,
      error: "JSON_PARSE_ERROR",
      records: [],
      parseErrors: [{ line: 1, error: err?.message || "Invalid JSON content" }]
    };
  }
}

export function createSupabaseRepository({
  client = null,
  env = {},
  fetchImpl = fetch,
  nowProvider = () => new Date()
} = {}) {
  const supabase = client || createSupabaseClient({ env, fetchImpl, nowProvider });
  const platformIdCache = new Map();

  async function resolvePlatformId(platformKey) {
    if (!platformKey || !supabase.isConfigured()) return null;
    if (platformIdCache.has(platformKey)) return platformIdCache.get(platformKey);
    try {
      const res = await supabase.select("product_platforms", {
        columns: ["id", "platform_key"],
        filters: { platform_key: platformKey },
        limit: 1
      });
      const id = res?.rows?.[0]?.id || null;
      if (id) platformIdCache.set(platformKey, id);
      return id;
    } catch {
      return null;
    }
  }

  async function persistCollectionLog({
    jobType = "live_collection",
    actorId = null,
    provider = null,
    query = "",
    status = "SUCCEEDED",
    recordsCollected = 0,
    recordsSaved = 0,
    recordsFailed = 0,
    estimatedCostUsd = 0,
    latencyMs = 0,
    errorMessage = null,
    failedPayload = [],
    source = "nasha_backend"
  } = {}) {
    if (!supabase.hasSecretKey()) return { ok: false, skipped: true };
    try {
      return await supabase.insert("data_collection_logs", [
        {
          job_type: String(jobType || "live_collection"),
          actor_id: coerceOptionalString(actorId) || null,
          provider: coerceOptionalString(provider) || null,
          query: coerceOptionalString(query) || null,
          status,
          records_collected: Math.max(0, Number(recordsCollected) || 0),
          records_saved: Math.max(0, Number(recordsSaved) || 0),
          records_failed: Math.max(0, Number(recordsFailed) || 0),
          estimated_cost_usd: Math.max(0, Number(estimatedCostUsd) || 0),
          latency_ms: Math.max(0, Number(latencyMs) || 0),
          error_message: errorMessage ? redactSecrets(errorMessage, env).slice(0, 500) : null,
          failed_payload_json: Array.isArray(failedPayload) ? failedPayload.slice(0, 25) : [],
          source: coerceOptionalString(source) || "nasha_backend",
          collected_at: nowProvider().toISOString()
        }
      ]);
    } catch (err) {
      return { ok: false, error: redactSecrets(err?.message || String(err), env) };
    }
  }

  // ---------------------------------------------------------------------------
  // WRITE-THROUGH PERSISTENCE HELPERS (Product, Cinema, Bus, Train, History)
  // ---------------------------------------------------------------------------

  async function persistProductsBatch(
    items = [],
    { query = "", pincode = "", domain = "shopping", source = "nasha_backend", comparison = null } = {}
  ) {
    if (!supabase.hasSecretKey()) return { ok: false, skipped: true };
    const list = Array.isArray(items) ? items.filter(Boolean) : [];
    if (list.length === 0) return { ok: true, savedCount: 0, failedCount: 0 };

    const nowIso = nowProvider().toISOString();
    const cleanPin = coerceOptionalString(pincode) || "";
    const failed = [];
    let savedCount = 0;

    const productRows = [];
    const seenKeys = new Set();

    for (const raw of list) {
      const plat = normalizePlatform(raw.platform || raw.platformKey || "amazon_india");
      const name = coerceOptionalString(raw.productName || raw.product_name || raw.title || query);
      if (!name) {
        failed.push({ item: raw, error: "Missing product_name" });
        continue;
      }
      const extId =
        coerceOptionalString(raw.asin || raw.external_product_id || raw.externalProductId || raw.productId) ||
        `${plat.key}:${slugify(name).slice(0, 60)}`;
      const dedupeKey = `${plat.key}::${extId}`;
      if (seenKeys.has(dedupeKey)) continue;
      seenKeys.add(dedupeKey);

      const platformId = await resolvePlatformId(plat.key);
      const attrs = parseProductVariantAttributes(`${name} ${raw.variant || ""} ${raw.quantity || ""}`);
      productRows.push({
        ...(platformId ? { platform_id: platformId } : {}),
        platform: plat.name,
        external_product_id: extId,
        asin: coerceOptionalString(raw.asin) || null,
        product_name: name,
        brand: coerceOptionalString(raw.brand) || null,
        category: coerceOptionalString(raw.category) || null,
        variant: coerceOptionalString(raw.variant) || [attrs.ramLabel, attrs.storageLabel, attrs.color].filter(Boolean).join(" ") || null,
        quantity: coerceOptionalString(raw.quantity) || attrs.quantityLabel || null,
        product_url: coerceOptionalString(raw.productUrl || raw.product_url) || null,
        image_url: coerceOptionalString(raw.imageUrl || raw.image_url) || null,
        source: coerceOptionalString(raw.source) || source,
        is_stale: false,
        collected_at: coerceOptionalString(raw.lastCheckedAt || raw.collectedAt) || nowIso,
        _raw: raw,
        _plat: plat,
        _attrs: attrs
      });
    }

    if (productRows.length === 0) {
      return { ok: false, savedCount: 0, failedCount: failed.length, failed };
    }

    const upsertRes = await supabase.upsert(
      "products",
      productRows.map(({ _raw, _plat, _attrs, ...dbRow }) => dbRow),
      { onConflict: "platform,external_product_id" }
    );

    if (Array.isArray(upsertRes.failed) && upsertRes.failed.length > 0) {
      failed.push(...upsertRes.failed);
    }

    const persistedMap = new Map();
    for (const row of upsertRes.inserted || []) {
      if (row?.id && row?.platform && row?.external_product_id) {
        persistedMap.set(`${row.platform}::${row.external_product_id}`, row);
      }
    }

    const variantRows = [];
    const priceRows = [];
    const locationRows = [];
    const historyRows = [];

    for (const entry of productRows) {
      const dbProd = persistedMap.get(`${entry.platform}::${entry.external_product_id}`);
      if (!dbProd?.id) continue;
      savedCount++;

      const raw = entry._raw;
      const attrs = entry._attrs;
      const canonicalKey = buildCanonicalVariantKey(
        `${entry.product_name} ${entry.variant || ""} ${entry.quantity || ""}`,
        { brand: entry.brand, quantity: entry.quantity }
      );

      variantRows.push({
        product_id: dbProd.id,
        canonical_key: canonicalKey,
        brand: entry.brand,
        model: attrs.modelCodes?.[0] || null,
        variant_label: entry.variant,
        quantity_value: attrs.quantityValue,
        quantity_unit: attrs.quantityUnit,
        pack_count: attrs.packCount || 1,
        attributes_json: {
          ramLabel: attrs.ramLabel,
          storageLabel: attrs.storageLabel,
          color: attrs.color,
          modelTier: attrs.modelTier
        }
      });

      const sellingPrice = coerceOptionalNumber(raw.productPrice ?? raw.sellingPrice ?? raw.selling_price);
      const mrp = coerceOptionalNumber(raw.mrp);
      const deliveryFee = coerceOptionalNumber(raw.deliveryFee ?? raw.delivery_charge);
      const taxes = coerceOptionalNumber(raw.taxes) || 0;
      const finalPayable =
        sellingPrice !== null
          ? Number((sellingPrice + (deliveryFee || 0) + taxes).toFixed(2))
          : null;
      const discountAmount =
        mrp !== null && sellingPrice !== null && mrp > sellingPrice
          ? Number((mrp - sellingPrice).toFixed(2))
          : null;
      const discountPercent =
        discountAmount !== null && mrp > 0
          ? Number(((discountAmount / mrp) * 100).toFixed(2))
          : coerceOptionalNumber(raw.discountPercent);
      const availText = coerceOptionalString(raw.availability || raw.stock_status) || "unknown";
      const inStock =
        typeof raw.inStock === "boolean"
          ? raw.inStock
          : sellingPrice !== null && !/out\s*of\s*stock|unavailable/i.test(availText);
      const priceVerified = Boolean(raw.priceVerified || (sellingPrice !== null && raw.priceType === "VERIFIED_LIVE"));

      priceRows.push({
        product_id: dbProd.id,
        platform: entry.platform,
        pincode: cleanPin,
        mrp,
        selling_price: sellingPrice,
        discount_amount: discountAmount,
        discount_percent: discountPercent,
        delivery_fee: deliveryFee,
        taxes,
        final_payable_price: finalPayable,
        currency: coerceOptionalString(raw.currency) || "INR",
        stock_status: availText,
        in_stock: inStock,
        delivery_info: coerceOptionalString(raw.deliveryEstimate || raw.delivery_info) || null,
        price_type: coerceOptionalString(raw.priceType) || (sellingPrice !== null ? "VERIFIED_LIVE" : "UNAVAILABLE"),
        price_verified: priceVerified,
        is_stale: false,
        source: entry.source,
        collected_at: entry.collected_at
      });

      if (cleanPin || coerceOptionalString(raw.location || raw.city || raw.locality)) {
        locationRows.push({
          product_id: dbProd.id,
          platform: entry.platform,
          pincode: cleanPin || "000000",
          city: coerceOptionalString(raw.city) || null,
          locality: coerceOptionalString(raw.locality || raw.location) || null,
          delivery_eta: coerceOptionalString(raw.deliveryEstimate || raw.delivery_eta) || null,
          delivery_charge: deliveryFee,
          in_stock: inStock,
          price_override: sellingPrice,
          is_stale: false,
          source: entry.source,
          collected_at: entry.collected_at
        });
      }

      if (sellingPrice !== null && sellingPrice > 0) {
        historyRows.push({
          product_id: dbProd.id,
          normalized_key: normalizeHistoryKey(query || entry.product_name, entry._plat.domain || domain),
          domain: entry._plat.domain || domain,
          query: query || entry.product_name,
          platform: entry.platform,
          pincode: cleanPin,
          mrp,
          selling_price: sellingPrice,
          final_payable_price: finalPayable,
          currency: coerceOptionalString(raw.currency) || "INR",
          price_type: coerceOptionalString(raw.priceType) || "VERIFIED_LIVE",
          source: entry.source,
          collected_at: entry.collected_at
        });
      }
    }

    await Promise.allSettled([
      variantRows.length > 0
        ? supabase.upsert("product_variants", variantRows, { onConflict: "product_id,canonical_key" })
        : Promise.resolve(),
      priceRows.length > 0
        ? supabase.upsert("product_prices", priceRows, { onConflict: "product_id,platform,pincode" })
        : Promise.resolve(),
      locationRows.length > 0
        ? supabase.upsert("product_locations", locationRows, { onConflict: "product_id,platform,pincode" })
        : Promise.resolve(),
      historyRows.length > 0
        ? supabase.insert("product_price_history", historyRows)
        : Promise.resolve(),
      comparison && query
        ? supabase.insert("price_comparison_history", [
            {
              user_profile_id: "default",
              normalized_key: normalizeHistoryKey(query, domain),
              domain,
              query,
              pincode: cleanPin,
              lowest_platform: comparison.lowestVerifiedPrice?.platform || null,
              lowest_price:
                comparison.lowestVerifiedPrice?.totalEstimatedCost ??
                comparison.lowestVerifiedPrice?.productPrice ??
                null,
              currency: comparison.lowestVerifiedPrice?.currency || "INR",
              offers_json: Array.isArray(comparison.items) ? comparison.items.slice(0, 15) : [],
              unavailable_platforms_json: Array.isArray(comparison.unavailablePlatforms)
                ? comparison.unavailablePlatforms
                : [],
              source,
              collected_at: nowIso
            }
          ])
        : Promise.resolve()
    ]);

    if (failed.length > 0) {
      await persistCollectionLog({
        jobType: "product_batch_persist",
        query,
        status: savedCount > 0 ? "PARTIAL" : "FAILED",
        recordsCollected: list.length,
        recordsSaved: savedCount,
        recordsFailed: failed.length,
        failedPayload: failed,
        source
      });
    }

    return { ok: failed.length === 0, savedCount, failedCount: failed.length, failed };
  }

  async function persistCinemaResults({
    city = "Chennai",
    dateIso = "",
    movies = [],
    theatres = [],
    showtimes = [],
    source = "movieService"
  } = {}) {
    if (!supabase.hasSecretKey()) return { ok: false, skipped: true };
    const nowIso = nowProvider().toISOString();
    const showDate = coerceOptionalString(dateIso) || nowIso.slice(0, 10);

    const movieRows = (Array.isArray(movies) ? movies : [])
      .filter((m) => coerceOptionalString(m?.title))
      .map((m) => ({
        title: m.title,
        slug: slugify(m.movieId || m.title),
        city,
        language: coerceOptionalString(m.language) || null,
        formats_json: m.format ? [m.format] : [],
        provider_movie_id: coerceOptionalString(m.movieId) || null,
        bookmyshow_url: coerceOptionalString(m.bookingUrl) || null,
        source,
        collected_at: nowIso
      }));

    const theatreRows = (Array.isArray(theatres) ? theatres : [])
      .filter((t) => coerceOptionalString(t?.name || t?.theatre_name))
      .map((t) => ({
        theatre_name: coerceOptionalString(t.name || t.theatre_name),
        city: coerceOptionalString(t.city) || city,
        locality: coerceOptionalString(t.locality) || null,
        address: coerceOptionalString(t.address) || null,
        place_id: coerceOptionalString(t.place_id || t.theatreId) || null,
        maps_url: coerceOptionalString(t.mapsUrl || t.maps_url) || null,
        phone: coerceOptionalString(t.phone) || null,
        website: coerceOptionalString(t.website || t.bookingUrl) || null,
        rating: coerceOptionalNumber(t.rating),
        review_count: coerceOptionalNumber(t.reviewCount),
        source,
        collected_at: nowIso
      }));

    const [movRes, thRes] = await Promise.all([
      movieRows.length > 0
        ? supabase.upsert("cinema_movies", movieRows, { onConflict: "slug,city" })
        : Promise.resolve({ inserted: [] }),
      theatreRows.length > 0
        ? supabase.upsert("cinema_theatres", theatreRows, { onConflict: "theatre_name,city" })
        : Promise.resolve({ inserted: [] })
    ]);

    const showRows = (Array.isArray(showtimes) ? showtimes : [])
      .filter((s) => coerceOptionalString(s?.showId || s?.provider_show_id || s?.showtime))
      .map((s) => ({
        movie_id: movRes?.inserted?.[0]?.id || null,
        theatre_id: thRes?.inserted?.[0]?.id || null,
        movie_title: coerceOptionalString(s.movieName || s.movieTitle) || movies?.[0]?.title || "Movie",
        city,
        theatre_name: coerceOptionalString(s.theatreName) || theatres?.[0]?.name || "Theatre",
        language: coerceOptionalString(s.language) || null,
        format: coerceOptionalString(s.format) || "2D",
        show_date: showDate,
        show_time: coerceOptionalString(s.showtime || s.show_time) || "TBD",
        provider_show_id: coerceOptionalString(s.showId || s.provider_show_id) || `${slugify(s.showtime || "show")}`,
        availability_status: coerceOptionalString(s.availabilityStatus) || "UNAVAILABLE",
        live_inventory_supported: Boolean(s.liveShowtimesSupported),
        is_stale: false,
        source,
        collected_at: nowIso
      }));

    if (showRows.length > 0) {
      const shRes = await supabase.upsert("cinema_showtimes", showRows, {
        onConflict: "city,provider_show_id,show_date"
      });
      const showByKey = new Map(
        (shRes?.inserted || []).map((row) => [
          `${row.city}::${row.provider_show_id}::${String(row.show_date).slice(0, 10)}`,
          row
        ])
      );
      const priceRows = [];
      const linkRows = [];
      for (let idx = 0; idx < showRows.length; idx++) {
        const sr = showRows[idx];
        const dbShow = showByKey.get(`${sr.city}::${sr.provider_show_id}::${String(sr.show_date).slice(0, 10)}`);
        const rawShow = showtimes[idx];
        if (!dbShow?.id || !rawShow) continue;
        const startingPrice = coerceOptionalNumber(rawShow.startingPrice ?? rawShow.price);
        if (startingPrice !== null) {
          priceRows.push({
            showtime_id: dbShow.id,
            seat_category: coerceOptionalString(rawShow.seatCategory) || "Standard",
            base_price: startingPrice,
            convenience_fee: coerceOptionalNumber(rawShow.convenienceFee) || 0,
            final_price:
              coerceOptionalNumber(rawShow.finalPrice) ??
              Number((startingPrice + (coerceOptionalNumber(rawShow.convenienceFee) || 0)).toFixed(2)),
            currency: "INR",
            availability_status: coerceOptionalString(rawShow.availabilityStatus) || "AVAILABLE",
            source,
            collected_at: nowIso
          });
        }
        linkRows.push({
          showtime_id: dbShow.id,
          provider: coerceOptionalString(rawShow.provider) || "BookMyShow",
          provider_show_id: dbShow.provider_show_id,
          booking_url: coerceOptionalString(rawShow.bookingUrl) || null,
          url_specificity: rawShow.bookingUrl ? "SHOW_URL" : "PROVIDER_PAGE_ONLY",
          limitation_note: rawShow.bookingUrl ? null : "Open BookMyShow city listing to pick show.",
          source,
          collected_at: nowIso
        });
      }
      await Promise.allSettled([
        priceRows.length > 0
          ? supabase.upsert("cinema_prices", priceRows, { onConflict: "showtime_id,seat_category" })
          : Promise.resolve(),
        linkRows.length > 0
          ? supabase.upsert("cinema_booking_links", linkRows, { onConflict: "showtime_id,provider" })
          : Promise.resolve()
      ]);
    }

    return {
      ok: true,
      moviesSaved: movRes?.inserted?.length || 0,
      theatresSaved: thRes?.inserted?.length || 0,
      showtimesSaved: showRows.length
    };
  }

  async function persistBusResults({
    fromCity = "",
    toCity = "",
    dateIso = "",
    buses = [],
    provider = "redBus",
    source = "busService"
  } = {}) {
    if (!supabase.hasSecretKey()) return { ok: false, skipped: true };
    const list = Array.isArray(buses) ? buses.filter(Boolean) : [];
    if (list.length === 0) return { ok: true, tripsSaved: 0 };

    const nowIso = nowProvider().toISOString();
    const orig = coerceOptionalString(fromCity) || list[0]?.fromCity || "Unknown";
    const dest = coerceOptionalString(toCity) || list[0]?.toCity || "Unknown";
    const jDate = coerceOptionalString(dateIso) || list[0]?.dateIso || nowIso.slice(0, 10);

    const routeRes = await supabase.upsert(
      "bus_routes",
      [
        {
          origin: orig,
          destination: dest,
          origin_normalized: slugify(orig),
          destination_normalized: slugify(dest),
          typical_duration: coerceOptionalString(list[0]?.duration) || null
        }
      ],
      { onConflict: "origin_normalized,destination_normalized" }
    );
    const routeId = routeRes?.inserted?.[0]?.id || null;

    const opMap = new Map();
    const opRows = [];
    for (const b of list) {
      const opName = coerceOptionalString(b.operator) || "Unknown Operator";
      if (!opMap.has(opName)) {
        opMap.set(opName, null);
        opRows.push({
          operator_name: opName,
          provider,
          cancellation_policy: coerceOptionalString(b.cancellationPolicy) || null,
          source,
          collected_at: nowIso
        });
      }
    }
    if (opRows.length > 0) {
      const opRes = await supabase.upsert("bus_operators", opRows, {
        onConflict: "provider,operator_name"
      });
      for (const row of opRes.inserted || []) {
        opMap.set(row.operator_name, row.id);
      }
    }

    const tripRows = list.map((b, i) => ({
      route_id: routeId,
      operator_id: opMap.get(coerceOptionalString(b.operator) || "Unknown Operator") || null,
      provider,
      provider_trip_id: coerceOptionalString(b.tripId || b.providerTripId) || `trip_${slugify(orig)}_${slugify(dest)}_${i}`,
      origin: coerceOptionalString(b.fromCity) || orig,
      destination: coerceOptionalString(b.toCity) || dest,
      journey_date: coerceOptionalString(b.dateIso) || jDate,
      operator_name: coerceOptionalString(b.operator) || "Unknown Operator",
      bus_type: coerceOptionalString(b.busType || b.busName) || null,
      departure_time: coerceOptionalString(b.departureTime) || null,
      arrival_time: coerceOptionalString(b.arrivalTime) || null,
      journey_duration: coerceOptionalString(b.duration) || null,
      boarding_points_json: b.boardingPoint ? [b.boardingPoint] : [],
      dropping_points_json: b.droppingPoint ? [b.droppingPoint] : [],
      seat_availability_count: coerceOptionalNumber(b.availableSeats),
      cancellation_policy: coerceOptionalString(b.cancellationPolicy) || null,
      live_inventory_supported: b.verificationStatus === "LIVE_VERIFIED" || b.priceType === "VERIFIED_LIVE",
      is_stale: false,
      source,
      collected_at: nowIso
    }));

    const tripsRes = await supabase.upsert("bus_trips", tripRows, {
      onConflict: "provider,provider_trip_id,journey_date"
    });
    const tripByKey = new Map(
      (tripsRes?.inserted || []).map((row) => [
        `${row.provider}::${row.provider_trip_id}::${String(row.journey_date).slice(0, 10)}`,
        row
      ])
    );

    const fareRows = [];
    const linkRows = [];
    for (let idx = 0; idx < tripRows.length; idx++) {
      const tr = tripRows[idx];
      const dbTrip = tripByKey.get(`${tr.provider}::${tr.provider_trip_id}::${String(tr.journey_date).slice(0, 10)}`);
      const b = list[idx];
      if (!dbTrip?.id || !b) continue;

      const baseFare = coerceOptionalNumber(b.baseFare ?? b.fare ?? b.finalPayableFare);
      const taxes = coerceOptionalNumber(b.taxes) || 0;
      const fees = coerceOptionalNumber(b.fees ?? b.additionalFees) || 0;
      const discounts = coerceOptionalNumber(b.discounts) || 0;
      const finalPayable =
        coerceOptionalNumber(b.finalPayableFare ?? b.fare) ??
        (baseFare !== null ? Number((baseFare + taxes + fees - discounts).toFixed(2)) : null);

      fareRows.push({
        trip_id: dbTrip.id,
        base_fare: baseFare,
        taxes,
        additional_fees: fees,
        discounts,
        final_payable_fare: finalPayable,
        currency: "INR",
        fare_verified: finalPayable !== null,
        is_stale: false,
        source,
        collected_at: nowIso
      });

      const hasDeep = Boolean(b.tripBookingUrl || b.hasTripSpecificDeepLink);
      linkRows.push({
        trip_id: dbTrip.id,
        provider,
        provider_trip_id: dbTrip.provider_trip_id,
        booking_url: coerceOptionalString(b.tripBookingUrl || b.bookingUrl) || null,
        has_trip_specific_deep_link: hasDeep,
        deep_link_limitation: hasDeep
          ? null
          : `${provider} route search URL only; direct pre-selected trip deep link unavailable.`,
        source,
        collected_at: nowIso
      });
    }

    await Promise.allSettled([
      fareRows.length > 0 ? supabase.upsert("bus_fares", fareRows, { onConflict: "trip_id" }) : Promise.resolve(),
      linkRows.length > 0
        ? supabase.upsert("bus_booking_links", linkRows, { onConflict: "trip_id,provider" })
        : Promise.resolve()
    ]);

    return { ok: true, tripsSaved: tripsRes?.inserted?.length || 0 };
  }

  async function persistBookingSelection(selection = {}) {
    if (!supabase.hasSecretKey()) return { ok: false, skipped: true };
    const nowIso = nowProvider().toISOString();
    return supabase.insert("booking_selection_history", [
      {
        user_profile_id: coerceOptionalString(selection.profileId) || "default",
        domain: coerceOptionalString(selection.domain) || "bus",
        provider: coerceOptionalString(selection.provider) || "redBus",
        entity_id: coerceOptionalString(selection.tripId || selection.entityId) || null,
        route_or_title:
          coerceOptionalString(selection.routeOrTitle) ||
          [selection.fromCity, selection.toCity].filter(Boolean).join(" -> ") ||
          null,
        travel_or_show_date: coerceOptionalString(selection.dateIso) || null,
        selected_url: coerceOptionalString(selection.bookingUrl) || null,
        has_specific_deep_link: Boolean(selection.hasTripSpecificDeepLink),
        deep_link_limitation: coerceOptionalString(selection.deepLinkLimitation) || null,
        fare_rechecked: Boolean(selection.availabilityRechecked),
        rechecked_fare: coerceOptionalNumber(selection.fare ?? selection.recheckedFare),
        booking_confirmed: false,
        booking_state: coerceOptionalString(selection.bookingState) || "AWAITING_USER_CONFIRMATION",
        source: coerceOptionalString(selection.source) || "nasha_backend",
        collected_at: nowIso
      }
    ]);
  }

  async function persistTrainResults({
    trains = [],
    networkType = "intercity_rail",
    source = "trainService"
  } = {}) {
    if (!supabase.hasSecretKey()) return { ok: false, skipped: true };
    const list = Array.isArray(trains) ? trains.filter(Boolean) : [];
    if (list.length === 0) return { ok: true, schedulesSaved: 0 };

    const nowIso = nowProvider().toISOString();
    const todayIso = nowIso.slice(0, 10);
    const scheduleRows = [];
    const seen = new Set();

    for (const t of list) {
      const trainNum = coerceOptionalString(t.trainNumber || t.train_number);
      const orig = coerceOptionalString(t.originCode || t.sourceStation || t.originStationCode) || "UNK";
      const dest = coerceOptionalString(t.destinationCode || t.destinationStation || t.destinationStationCode) || "UNK";
      const opDays = Array.isArray(t.operatingDays)
        ? t.operatingDays.join(",")
        : coerceOptionalString(t.operatingDays) || "DAILY";
      if (!trainNum) continue;
      const key = `${networkType}::${trainNum}::${orig}::${dest}::${opDays}`;
      if (seen.has(key)) continue;
      seen.add(key);

      scheduleRows.push({
        train_number: trainNum,
        train_name: coerceOptionalString(t.trainName || t.train_name) || null,
        network_type: networkType,
        origin_station_code: orig,
        destination_station_code: dest,
        scheduled_departure: coerceOptionalString(t.departureTime || t.scheduledDeparture) || "00:00",
        scheduled_arrival: coerceOptionalString(t.arrivalTime || t.scheduledArrival) || "00:00",
        operating_days: opDays,
        journey_duration: coerceOptionalString(t.duration || t.durationText || t.journeyDuration) || null,
        timetable_source: coerceOptionalString(t.timetableSource) || source,
        last_verified_date: todayIso,
        is_stale: false,
        source,
        collected_at: nowIso
      });
    }

    if (scheduleRows.length === 0) return { ok: true, schedulesSaved: 0 };
    const schedRes = await supabase.upsert("train_schedules", scheduleRows, {
      onConflict: "network_type,train_number,origin_station_code,destination_station_code,operating_days"
    });
    return { ok: true, schedulesSaved: schedRes?.inserted?.length || 0 };
  }

  async function persistSearchHistory({
    profileId = "default",
    query = "",
    intent = "WEB_SEARCH",
    location = "",
    pincode = "",
    actorsUsed = [],
    resultCount = 0,
    rawReferenceId = null,
    missingProviders = [],
    source = "nasha_intent_router"
  } = {}) {
    if (!supabase.hasSecretKey() || !coerceOptionalString(query)) {
      return { ok: false, skipped: true };
    }
    return supabase.insert("search_history", [
      {
        user_profile_id: coerceOptionalString(profileId) || "default",
        query: coerceOptionalString(query),
        intent: coerceOptionalString(intent) || "WEB_SEARCH",
        location: coerceOptionalString(location) || null,
        pincode: coerceOptionalString(pincode) || null,
        actors_used_json: Array.isArray(actorsUsed) ? actorsUsed : [],
        result_count: Number(resultCount) || 0,
        raw_reference_id: coerceOptionalString(rawReferenceId) || null,
        missing_providers_json: Array.isArray(missingProviders) ? missingProviders : [],
        source: coerceOptionalString(source) || "nasha_intent_router",
        collected_at: nowProvider().toISOString()
      }
    ]);
  }

  // ---------------------------------------------------------------------------
  // REQUIRED 15 BACKEND FUNCTIONS (Section 11)
  // ---------------------------------------------------------------------------

  // 1. searchProducts()
  async function searchProducts({
    query = "",
    platform = "",
    brand = "",
    category = "",
    pincode = "",
    includeStale = true,
    limit = 20
  } = {}) {
    if (!supabase.isConfigured()) {
      return { ok: false, error: "SUPABASE_NOT_CONFIGURED", items: [] };
    }
    const cleanQuery = coerceOptionalString(query);
    const filters = {};
    if (platform) filters.platform = normalizePlatform(platform).name;
    if (brand) filters.brand = { op: "ilike", value: `%${brand}%` };
    if (category) filters.category = { op: "ilike", value: `%${category}%` };
    if (!includeStale) filters.is_stale = false;

    const prodRes = await supabase.select("products", {
      filters,
      ...(cleanQuery ? { fts: { column: "search_tsv", operator: "wfts", query: cleanQuery } } : {}),
      order: "collected_at.desc",
      limit
    });

    let products = prodRes.rows || [];
    if (products.length === 0 && cleanQuery) {
      const ilikeRes = await supabase.select("products", {
        filters: { ...filters, product_name: { op: "ilike", value: `%${cleanQuery}%` } },
        order: "collected_at.desc",
        limit
      });
      products = ilikeRes.rows || [];
    }

    if (products.length === 0) {
      return { ok: true, query: cleanQuery, items: [], count: 0 };
    }

    const ids = products.map((p) => p.id);
    const priceFilters = { product_id: ids };
    if (pincode) priceFilters.pincode = coerceOptionalString(pincode);

    const priceRes = await supabase.select("product_prices", {
      filters: priceFilters,
      order: "final_payable_price.asc",
      limit: 100
    });

    const priceByProd = new Map();
    for (const pr of priceRes.rows || []) {
      if (!priceByProd.has(pr.product_id)) priceByProd.set(pr.product_id, pr);
    }

    const items = products.map((p) => {
      const pr = priceByProd.get(p.id) || null;
      return {
        ...p,
        price: pr
      };
    });

    return { ok: true, query: cleanQuery, count: items.length, items };
  }

  // 2. compareProductPrices()
  async function compareProductPrices({
    query = "",
    pincode = "",
    platforms = [],
    includeStale = false,
    limit = 40
  } = {}) {
    const cleanQuery = coerceOptionalString(query);
    if (!cleanQuery) {
      return { ok: false, error: "MISSING_PRODUCT_QUERY", message: "query is required" };
    }
    const candidateSearchQuery =
      cleanQuery
        .replace(
          /\b\d+(?:\.\d+)?\s*(?:ml|l|litre|litres|liter|liters|g|gm|gms|gram|grams|kg|kgs|gb|tb|mb|mah|w|watt|watts|inch|inches|pack|packs|pcs|pieces)\b/gi,
          " "
        )
        .replace(/\s+/g, " ")
        .trim() || cleanQuery;

    const res = await searchProducts({
      query: candidateSearchQuery,
      pincode,
      includeStale,
      limit
    });
    if (!res.ok) return res;

    const allowedPlatforms =
      Array.isArray(platforms) && platforms.length > 0
        ? new Set(platforms.map((p) => normalizePlatform(p).name.toLowerCase()))
        : null;

    const targetAttrs = parseProductVariantAttributes(cleanQuery);
    const compatible = [];
    const excludedMismatches = [];

    for (const item of res.items || []) {
      if (allowedPlatforms && !allowedPlatforms.has(String(item.platform || "").toLowerCase())) {
        continue;
      }
      const candAttrs = parseProductVariantAttributes(
        `${item.product_name} ${item.variant || ""} ${item.quantity || ""}`
      );
      const check = areVariantsCompatible(targetAttrs, candAttrs);
      if (!check.compatible) {
        excludedMismatches.push({
          platform: item.platform,
          productName: item.product_name,
          reason: check.reason
        });
        continue;
      }
      const sellingPrice = coerceOptionalNumber(item.price?.selling_price);
      const deliveryFee = coerceOptionalNumber(item.price?.delivery_fee);
      const finalPayablePrice = coerceOptionalNumber(item.price?.final_payable_price) ?? sellingPrice;
      compatible.push({
        productId: item.id,
        platform: item.platform,
        productName: item.product_name,
        brand: item.brand,
        variant: item.variant,
        quantity: item.quantity,
        sellingPrice,
        mrp: coerceOptionalNumber(item.price?.mrp),
        deliveryFee,
        finalPayablePrice,
        currency: item.price?.currency || "INR",
        inStock: Boolean(item.price?.in_stock),
        stockStatus: item.price?.stock_status || "unknown",
        priceVerified: Boolean(item.price?.price_verified),
        isStale: Boolean(item.is_stale || item.price?.is_stale),
        productUrl: item.product_url,
        collectedAt: item.price?.collected_at || item.collected_at
      });
    }

    compatible.sort(
      (a, b) =>
        (a.finalPayablePrice ?? Number.POSITIVE_INFINITY) -
        (b.finalPayablePrice ?? Number.POSITIVE_INFINITY)
    );
    const lowestVerifiedOffer =
      compatible.find((c) => c.finalPayablePrice !== null && c.inStock) ||
      compatible.find((c) => c.finalPayablePrice !== null) ||
      null;

    return {
      ok: true,
      query: cleanQuery,
      pincode: coerceOptionalString(pincode) || null,
      offers: compatible,
      lowestVerifiedOffer,
      excludedMismatches
    };
  }

  // 3. getProductPriceHistory()
  async function getProductPriceHistory({
    query = "",
    domain = "shopping",
    platform = "",
    pincode = "",
    limit = 60
  } = {}) {
    const cleanQuery = coerceOptionalString(query);
    if (!cleanQuery) {
      return { ok: false, error: "MISSING_PRODUCT_QUERY", message: "query is required" };
    }
    if (!supabase.isConfigured()) {
      return { ok: false, error: "SUPABASE_NOT_CONFIGURED" };
    }
    const normKey = normalizeHistoryKey(cleanQuery, domain);
    const filters = { normalized_key: normKey };
    if (platform) filters.platform = normalizePlatform(platform).name;
    if (pincode) filters.pincode = coerceOptionalString(pincode);

    const res = await supabase.select("product_price_history", {
      filters,
      order: "collected_at.asc",
      limit
    });

    const points = (res.rows || []).map((r) => ({
      timestamp: r.collected_at,
      price: Number(r.final_payable_price ?? r.selling_price),
      sellingPrice: Number(r.selling_price),
      platform: r.platform,
      pincode: r.pincode || null,
      currency: r.currency || "INR"
    }));

    return {
      ok: true,
      normalizedKey: normKey,
      domain,
      ...buildPriceHistorySummary(points, cleanQuery)
    };
  }

  // 4. searchQuickCommerce()
  async function searchQuickCommerce({
    query = "",
    platform = "",
    pincode = "",
    includeStale = false,
    limit = 20
  } = {}) {
    const qcPlatforms = platform
      ? [normalizePlatform(platform).name]
      : ["Blinkit", "Zepto", "Swiggy Instamart"];
    if (!supabase.isConfigured()) {
      return { ok: false, error: "SUPABASE_NOT_CONFIGURED", items: [] };
    }
    const cleanQuery = coerceOptionalString(query);
    const filters = { platform: qcPlatforms };
    if (!includeStale) filters.is_stale = false;
    if (cleanQuery) {
      filters.product_name = { op: "ilike", value: `%${cleanQuery}%` };
    }
    const prodRes = await supabase.select("products", {
      filters,
      order: "collected_at.desc",
      limit
    });
    const products = prodRes.rows || [];
    if (products.length === 0) {
      return { ok: true, query: cleanQuery, pincode: coerceOptionalString(pincode) || null, items: [] };
    }

    const locFilters = { product_id: products.map((p) => p.id) };
    if (pincode) locFilters.pincode = coerceOptionalString(pincode);
    const locRes = await supabase.select("product_locations", { filters: locFilters, limit: 100 });
    const locMap = new Map();
    for (const loc of locRes.rows || []) {
      if (!locMap.has(loc.product_id)) locMap.set(loc.product_id, loc);
    }

    const items = products.map((p) => ({
      ...p,
      locationInfo: locMap.get(p.id) || null
    }));
    return { ok: true, query: cleanQuery, pincode: coerceOptionalString(pincode) || null, items };
  }

  // 5. searchCinemaShows()
  async function searchCinemaShows({
    movie = "",
    city = "Chennai",
    theatre = "",
    showDate = "",
    language = "",
    format = "",
    limit = 30
  } = {}) {
    if (!supabase.isConfigured()) {
      return { ok: false, error: "SUPABASE_NOT_CONFIGURED", shows: [] };
    }
    const filters = {};
    if (city) filters.city = { op: "ilike", value: `%${city}%` };
    if (movie) filters.movie_title = { op: "ilike", value: `%${movie}%` };
    if (theatre) filters.theatre_name = { op: "ilike", value: `%${theatre}%` };
    if (showDate) filters.show_date = showDate;
    if (language) filters.language = { op: "ilike", value: `%${language}%` };
    if (format) filters.format = { op: "ilike", value: `%${format}%` };

    const showRes = await supabase.select("cinema_showtimes", {
      filters,
      order: "show_date.asc",
      limit
    });
    const shows = showRes.rows || [];
    if (shows.length === 0) return { ok: true, city, shows: [] };

    const showIds = shows.map((s) => s.id);
    const [priceRes, linkRes] = await Promise.all([
      supabase.select("cinema_prices", { filters: { showtime_id: showIds }, order: "final_price.asc", limit: 100 }),
      supabase.select("cinema_booking_links", { filters: { showtime_id: showIds }, limit: 100 })
    ]);

    const priceMap = new Map();
    for (const p of priceRes.rows || []) {
      if (!priceMap.has(p.showtime_id)) priceMap.set(p.showtime_id, []);
      priceMap.get(p.showtime_id).push(p);
    }
    const linkMap = new Map();
    for (const l of linkRes.rows || []) {
      if (!linkMap.has(l.showtime_id)) linkMap.set(l.showtime_id, l);
    }

    return {
      ok: true,
      city,
      shows: shows.map((s) => ({
        ...s,
        prices: priceMap.get(s.id) || [],
        bookingLink: linkMap.get(s.id) || null
      }))
    };
  }

  // 6. compareCinemaPrices()
  async function compareCinemaPrices({ movie = "", city = "Chennai", showDate = "", limit = 30 } = {}) {
    const res = await searchCinemaShows({ movie, city, showDate, limit });
    if (!res.ok) return res;

    const options = [];
    for (const show of res.shows || []) {
      for (const p of show.prices || []) {
        options.push({
          showtimeId: show.id,
          providerShowId: show.provider_show_id,
          movieTitle: show.movie_title,
          theatreName: show.theatre_name,
          showDate: show.show_date,
          showTime: show.show_time,
          language: show.language,
          format: show.format,
          seatCategory: p.seat_category,
          basePrice: coerceOptionalNumber(p.base_price),
          convenienceFee: coerceOptionalNumber(p.convenience_fee),
          finalPrice: coerceOptionalNumber(p.final_price),
          availabilityStatus: p.availability_status,
          bookingUrl: show.bookingLink?.booking_url || null
        });
      }
    }
    options.sort(
      (a, b) => (a.finalPrice ?? Number.POSITIVE_INFINITY) - (b.finalPrice ?? Number.POSITIVE_INFINITY)
    );
    return {
      ok: true,
      city,
      movie: movie || null,
      showDate: showDate || null,
      lowestOption: options[0] || null,
      options
    };
  }

  // 7. searchBusTrips()
  async function searchBusTrips({
    origin = "",
    destination = "",
    journeyDate = "",
    operator = "",
    busType = "",
    includeStale = false,
    limit = 30
  } = {}) {
    if (!supabase.isConfigured()) {
      return { ok: false, error: "SUPABASE_NOT_CONFIGURED", trips: [] };
    }
    const filters = {};
    if (origin) filters.origin = { op: "ilike", value: `%${origin}%` };
    if (destination) filters.destination = { op: "ilike", value: `%${destination}%` };
    if (journeyDate) filters.journey_date = journeyDate;
    if (operator) filters.operator_name = { op: "ilike", value: `%${operator}%` };
    if (busType) filters.bus_type = { op: "ilike", value: `%${busType}%` };
    if (!includeStale) filters.is_stale = false;

    const tripRes = await supabase.select("bus_trips", {
      filters,
      order: "collected_at.desc",
      limit
    });
    const trips = tripRes.rows || [];
    if (trips.length === 0) return { ok: true, trips: [] };

    const tripIds = trips.map((t) => t.id);
    const [fareRes, linkRes] = await Promise.all([
      supabase.select("bus_fares", { filters: { trip_id: tripIds }, limit: 100 }),
      supabase.select("bus_booking_links", { filters: { trip_id: tripIds }, limit: 100 })
    ]);

    const fareMap = new Map((fareRes.rows || []).map((f) => [f.trip_id, f]));
    const linkMap = new Map((linkRes.rows || []).map((l) => [l.trip_id, l]));

    const enriched = trips
      .map((t) => ({
        ...t,
        fare: fareMap.get(t.id) || null,
        bookingLink: linkMap.get(t.id) || null
      }))
      .sort(
        (a, b) =>
          (coerceOptionalNumber(a.fare?.final_payable_fare) ?? Number.POSITIVE_INFINITY) -
          (coerceOptionalNumber(b.fare?.final_payable_fare) ?? Number.POSITIVE_INFINITY)
      );

    return { ok: true, count: enriched.length, trips: enriched };
  }

  // 8. getLowestBusFare()
  async function getLowestBusFare({
    origin = "",
    destination = "",
    journeyDate = "",
    includeStale = false
  } = {}) {
    const res = await searchBusTrips({ origin, destination, journeyDate, includeStale, limit: 50 });
    if (!res.ok) return res;
    const withFare = (res.trips || []).filter(
      (t) => coerceOptionalNumber(t.fare?.final_payable_fare) !== null
    );
    const lowest = withFare[0] || null;
    return {
      ok: true,
      origin: origin || null,
      destination: destination || null,
      journeyDate: journeyDate || null,
      lowestTrip: lowest
        ? {
            tripId: lowest.id,
            provider: lowest.provider,
            providerTripId: lowest.provider_trip_id,
            operatorName: lowest.operator_name,
            busType: lowest.bus_type,
            departureTime: lowest.departure_time,
            arrivalTime: lowest.arrival_time,
            baseFare: coerceOptionalNumber(lowest.fare?.base_fare),
            taxes: coerceOptionalNumber(lowest.fare?.taxes),
            additionalFees: coerceOptionalNumber(lowest.fare?.additional_fees),
            finalPayableFare: coerceOptionalNumber(lowest.fare?.final_payable_fare),
            currency: lowest.fare?.currency || "INR",
            availableSeats: lowest.seat_availability_count,
            bookingUrl: lowest.bookingLink?.booking_url || null,
            hasTripSpecificDeepLink: Boolean(lowest.bookingLink?.has_trip_specific_deep_link),
            collectedAt: lowest.fare?.collected_at || lowest.collected_at
          }
        : null,
      totalPricedTrips: withFare.length
    };
  }

  // 9. getBusBookingLink()
  async function getBusBookingLink({ tripId = "", providerTripId = "", provider = "redBus" } = {}) {
    if (!supabase.isConfigured()) {
      return { ok: false, error: "SUPABASE_NOT_CONFIGURED" };
    }
    const filters = { provider };
    if (tripId) filters.trip_id = tripId;
    else if (providerTripId) filters.provider_trip_id = providerTripId;
    else {
      return { ok: false, error: "MISSING_TRIP_ID", message: "tripId or providerTripId is required." };
    }

    const linkRes = await supabase.select("bus_booking_links", { filters, limit: 1 });
    const link = linkRes.rows?.[0] || null;
    if (!link) {
      return {
        ok: true,
        found: false,
        provider,
        providerTripId: providerTripId || null,
        bookingUrl: null,
        hasTripSpecificDeepLink: false,
        limitationNote: "No stored booking link found for this trip; do not fabricate a deep link."
      };
    }

    return {
      ok: true,
      found: true,
      tripId: link.trip_id,
      provider: link.provider,
      providerTripId: link.provider_trip_id,
      bookingUrl: link.booking_url || null,
      hasTripSpecificDeepLink: Boolean(link.has_trip_specific_deep_link),
      limitationNote: link.deep_link_limitation || null,
      collectedAt: link.collected_at
    };
  }

  // 10. searchTrainSchedules() — Static schedules strictly separated from live availability
  async function searchTrainSchedules({
    originCode = "",
    destinationCode = "",
    trainNumber = "",
    networkType = "",
    limit = 40
  } = {}) {
    if (!supabase.isConfigured()) {
      return { ok: false, error: "SUPABASE_NOT_CONFIGURED", schedules: [] };
    }
    const filters = {};
    if (originCode) filters.origin_station_code = originCode.toUpperCase();
    if (destinationCode) filters.destination_station_code = destinationCode.toUpperCase();
    if (trainNumber) filters.train_number = coerceOptionalString(trainNumber);
    if (networkType) filters.network_type = networkType;

    const schedRes = await supabase.select("train_schedules", {
      filters,
      order: "scheduled_departure.asc",
      limit
    });
    const schedules = schedRes.rows || [];
    if (schedules.length === 0) return { ok: true, schedules: [], liveInventoryIncluded: false };

    const stopRes = await supabase.select("train_stops", {
      filters: { schedule_id: schedules.map((s) => s.id) },
      order: "stop_sequence.asc",
      limit: 500
    });
    const stopsBySched = new Map();
    for (const st of stopRes.rows || []) {
      if (!stopsBySched.has(st.schedule_id)) stopsBySched.set(st.schedule_id, []);
      stopsBySched.get(st.schedule_id).push(st);
    }

    return {
      ok: true,
      liveInventoryIncluded: false,
      note: "Static train schedule records only (live fares and PRS seat availability are stored separately).",
      schedules: schedules.map((s) => ({
        ...s,
        stops: stopsBySched.get(s.id) || []
      }))
    };
  }

  // 11. getTrainAvailability() — Live availability/fares strictly separate from static schedules
  async function getTrainAvailability({
    trainNumber = "",
    journeyDate = "",
    travelClass = "",
    quota = "GN"
  } = {}) {
    if (!supabase.isConfigured()) {
      return { ok: false, error: "SUPABASE_NOT_CONFIGURED", availability: [] };
    }
    if (!coerceOptionalString(trainNumber)) {
      return { ok: false, error: "MISSING_TRAIN_NUMBER", message: "trainNumber is required." };
    }
    const filters = { train_number: coerceOptionalString(trainNumber) };
    if (journeyDate) filters.journey_date = journeyDate;
    if (travelClass) filters.travel_class = travelClass.toUpperCase();
    if (quota) filters.quota = quota.toUpperCase();

    const [availRes, fareRes] = await Promise.all([
      supabase.select("train_availability", { filters, order: "collected_at.desc", limit: 20 }),
      supabase.select("train_fares", {
        filters: {
          train_number: coerceOptionalString(trainNumber),
          ...(travelClass ? { travel_class: travelClass.toUpperCase() } : {})
        },
        limit: 20
      })
    ]);

    return {
      ok: true,
      trainNumber,
      journeyDate: journeyDate || null,
      availability: availRes.rows || [],
      fares: fareRes.rows || []
    };
  }

  // 12. saveTrainingDataset()
  async function saveTrainingDataset({
    datasetName = "nasha_training_batch",
    datasetType = "training_examples",
    format = "jsonl",
    records = [],
    uploadToStorage = true,
    bucket = "training-datasets",
    source = "nasha_backend"
  } = {}) {
    const cleanRecords = Array.isArray(records) ? records : [];
    const serialized =
      format === "jsonl"
        ? cleanRecords.map((r) => JSON.stringify(r)).join("\n")
        : JSON.stringify(cleanRecords, null, 2);

    return importDataset({
      datasetName,
      datasetType,
      format,
      content: serialized,
      records: cleanRecords,
      bucket,
      uploadToStorage,
      source
    });
  }

  // 13. importDataset() — Supports JSON, JSONL, CSV, Parquet + duplicate SHA-256 skip + batching + Storage
  async function importDataset({
    datasetName = "nasha_dataset",
    datasetType = "training_examples",
    format = "json",
    content = null,
    records = null,
    bucket = null,
    objectPath = null,
    uploadToStorage = true,
    batchSize = 100,
    source = "nasha_import"
  } = {}) {
    if (!supabase.hasSecretKey()) {
      return {
        ok: false,
        error: "SUPABASE_SECRET_KEY_REQUIRED",
        message: "Backend SUPABASE_SECRET_KEY is required for dataset imports."
      };
    }

    const fmt = String(format || "json").trim().toLowerCase();
    if (!["json", "jsonl", "csv", "parquet"].includes(fmt)) {
      return {
        ok: false,
        error: "UNSUPPORTED_DATASET_FORMAT",
        message: `Unsupported format "${format}". Supported: json, jsonl, csv, parquet.`
      };
    }

    const parsed = parseStructuredDatasetContent({ format: fmt, content, records });
    if (!parsed.ok) {
      return { ok: false, error: parsed.error, parseErrors: parsed.parseErrors };
    }

    const rawString =
      typeof content === "string"
        ? content
        : content !== null && content !== undefined
          ? JSON.stringify(content)
          : JSON.stringify(parsed.records);
    const fileSha256 = await sha256Hex(rawString);

    // Prevent duplicate uploads or duplicate imports
    const existingJob = await supabase
      .select("dataset_import_jobs", {
        filters: { file_sha256: fileSha256 },
        limit: 1
      })
      .catch(() => ({ rows: [] }));

    if (existingJob?.rows?.length > 0 && existingJob.rows[0].status !== "FAILED") {
      return {
        ok: true,
        skippedDuplicate: true,
        status: "SKIPPED_DUPLICATE",
        fileSha256,
        existingJob: existingJob.rows[0],
        message: "Dataset with identical SHA-256 was already imported; skipped duplicate upload."
      };
    }

    const targetBucket =
      coerceOptionalString(bucket) ||
      (datasetType.includes("example") || datasetType.startsWith("training")
        ? "training-datasets"
        : "raw-datasets");
    const safeObjectPath =
      coerceOptionalString(objectPath) ||
      `${slugify(datasetType)}/${slugify(datasetName)}_${fileSha256.slice(0, 12)}.${fmt}`;

    let storageUpload = null;
    if (uploadToStorage && REQUIRED_STORAGE_BUCKETS.includes(targetBucket)) {
      const existingFile = await supabase
        .select("storage_dataset_files", {
          filters: { bucket_name: targetBucket, file_sha256: fileSha256 },
          limit: 1
        })
        .catch(() => ({ rows: [] }));

      if (existingFile?.rows?.length > 0) {
        storageUpload = {
          ok: true,
          skippedDuplicate: true,
          bucket: targetBucket,
          path: existingFile.rows[0].object_path,
          sha256: fileSha256
        };
      } else {
        storageUpload = await supabase.uploadStorageObject(targetBucket, safeObjectPath, rawString, {
          contentType:
            fmt === "csv"
              ? "text/csv"
              : fmt === "jsonl"
                ? "application/x-ndjson"
                : fmt === "parquet"
                  ? "application/octet-stream"
                  : "application/json",
          upsert: true
        });
        await supabase
          .upsert(
            "storage_dataset_files",
            [
              {
                bucket_name: targetBucket,
                object_path: safeObjectPath,
                file_sha256: fileSha256,
                format: fmt,
                byte_size: storageUpload.byteSize || 0,
                record_count: parsed.records.length,
                status: "STORED",
                metadata_json: { datasetName, datasetType, source }
              }
            ],
            { onConflict: "bucket_name,object_path" }
          )
          .catch(() => null);
      }
    }

    const totalRecords = parsed.records.length + parsed.parseErrors.length;
    const jobRes = await supabase.insert("dataset_import_jobs", [
      {
        dataset_name: datasetName,
        dataset_type: datasetType,
        format: fmt,
        storage_bucket: uploadToStorage ? targetBucket : null,
        storage_path: uploadToStorage ? safeObjectPath : null,
        file_sha256: fileSha256,
        total_records: totalRecords,
        imported_records: 0,
        failed_records: parsed.parseErrors.length,
        status: "RUNNING",
        failed_records_json: parsed.parseErrors.slice(0, 50)
      }
    ]);
    const importJobId = jobRes?.inserted?.[0]?.id || null;

    if (parsed.binaryArchiveOnly) {
      await supabase.update(
        "dataset_import_jobs",
        {
          status: "SUCCEEDED",
          completed_at: nowProvider().toISOString()
        },
        { id: importJobId }
      );
      return {
        ok: true,
        importJobId,
        status: "SUCCEEDED",
        binaryArchiveOnly: true,
        storageUpload,
        fileSha256
      };
    }

    // Validate, map, and batch-insert records based on datasetType
    const tableMapping = {
      training_examples: "training_examples",
      product_matching_examples: "product_matching_examples",
      intent_classification_examples: "intent_classification_examples",
      price_comparison_examples: "price_comparison_examples",
      booking_link_examples: "booking_link_examples",
      conversation_examples: "conversation_examples"
    };

    let importedCount = 0;
    const failedRecords = [...parsed.parseErrors];

    if (datasetType === "products") {
      const pRes = await persistProductsBatch(parsed.records, { source });
      importedCount = pRes.savedCount || 0;
      if (Array.isArray(pRes.failed)) failedRecords.push(...pRes.failed);
    } else if (datasetType === "train_schedules") {
      const tRes = await persistTrainResults({
        trains: parsed.records,
        networkType: parsed.records?.[0]?.networkType || "chennai_suburban",
        source
      });
      importedCount = tRes.schedulesSaved || 0;
    } else {
      const targetTable = tableMapping[datasetType] || "training_examples";
      const normalizedRows = [];

      for (let i = 0; i < parsed.records.length; i++) {
        const r = parsed.records[i];
        try {
          if (targetTable === "training_examples") {
            const inputText = coerceOptionalString(r.input_text || r.input || r.prompt || r.query);
            const outputText = coerceOptionalString(r.output_text || r.output || r.response || r.answer);
            if (!inputText || !outputText) {
              throw new Error("training_examples requires input_text and output_text");
            }
            normalizedRows.push({
              category: coerceOptionalString(r.category) || "general",
              input_text: inputText,
              output_text: outputText,
              metadata_json: r.metadata_json || r.metadata || {},
              quality_score: coerceOptionalNumber(r.quality_score),
              source: coerceOptionalString(r.source) || source,
              import_job_id: importJobId
            });
          } else if (targetTable === "product_matching_examples") {
            const q = coerceOptionalString(r.query_text || r.query);
            const cand = coerceOptionalString(r.candidate_title || r.title);
            if (!q || !cand || typeof r.is_match !== "boolean") {
              throw new Error("product_matching_examples requires query_text, candidate_title, and boolean is_match");
            }
            normalizedRows.push({
              query_text: q,
              candidate_title: cand,
              is_match: r.is_match,
              mismatch_reason: coerceOptionalString(r.mismatch_reason) || null,
              variant_attributes_json: r.variant_attributes_json || {},
              source: coerceOptionalString(r.source) || source,
              import_job_id: importJobId
            });
          } else if (targetTable === "intent_classification_examples") {
            const promptText = coerceOptionalString(r.prompt_text || r.prompt || r.query);
            const expectedIntent = coerceOptionalString(r.expected_intent || r.intent);
            if (!promptText || !expectedIntent) {
              throw new Error("intent_classification_examples requires prompt_text and expected_intent");
            }
            normalizedRows.push({
              prompt_text: promptText,
              expected_intent: expectedIntent,
              expected_tools_json: Array.isArray(r.expected_tools_json || r.expected_tools)
                ? r.expected_tools_json || r.expected_tools
                : [],
              expected_actors_json: Array.isArray(r.expected_actors_json || r.expected_actors)
                ? r.expected_actors_json || r.expected_actors
                : [],
              entities_json: r.entities_json || r.entities || {},
              source: coerceOptionalString(r.source) || source,
              import_job_id: importJobId
            });
          } else if (targetTable === "price_comparison_examples") {
            const q = coerceOptionalString(r.query_text || r.query);
            if (!q) throw new Error("price_comparison_examples requires query_text");
            normalizedRows.push({
              query_text: q,
              offers_json: Array.isArray(r.offers_json || r.offers) ? r.offers_json || r.offers : [],
              lowest_verified_offer_json: r.lowest_verified_offer_json || r.lowestVerifiedOffer || null,
              excluded_mismatches_json: Array.isArray(r.excluded_mismatches_json)
                ? r.excluded_mismatches_json
                : [],
              source: coerceOptionalString(r.source) || source,
              import_job_id: importJobId
            });
          } else if (targetTable === "booking_link_examples") {
            const domain = coerceOptionalString(r.domain);
            const provider = coerceOptionalString(r.provider);
            if (!domain || !provider) {
              throw new Error("booking_link_examples requires domain and provider");
            }
            normalizedRows.push({
              domain,
              provider,
              entity_id: coerceOptionalString(r.entity_id || r.tripId) || null,
              booking_url: coerceOptionalString(r.booking_url || r.bookingUrl) || null,
              has_deep_link: Boolean(r.has_deep_link ?? r.hasTripSpecificDeepLink),
              limitation_note: coerceOptionalString(r.limitation_note) || null,
              source: coerceOptionalString(r.source) || source,
              import_job_id: importJobId
            });
          } else if (targetTable === "conversation_examples") {
            const finalReply = coerceOptionalString(r.final_reply || r.reply);
            if (!finalReply) throw new Error("conversation_examples requires final_reply");
            normalizedRows.push({
              session_id: coerceOptionalString(r.session_id) || null,
              messages_json: Array.isArray(r.messages_json || r.messages) ? r.messages_json || r.messages : [],
              final_reply: finalReply,
              rich_payload_json: r.rich_payload_json || null,
              source: coerceOptionalString(r.source) || source,
              import_job_id: importJobId
            });
          }
        } catch (err) {
          failedRecords.push({
            index: i,
            row: r,
            error: err?.message || "Invalid dataset row"
          });
        }
      }

      if (normalizedRows.length > 0) {
        const insRes = await supabase.insert(targetTable, normalizedRows, { batchSize });
        importedCount = insRes.insertedCount || 0;
        if (Array.isArray(insRes.failed) && insRes.failed.length > 0) {
          failedRecords.push(...insRes.failed);
        }
      }
    }

    const finalStatus =
      failedRecords.length === 0
        ? "SUCCEEDED"
        : importedCount > 0
          ? "PARTIAL"
          : "FAILED";

    if (importJobId) {
      await supabase
        .update(
          "dataset_import_jobs",
          {
            imported_records: importedCount,
            failed_records: failedRecords.length,
            status: finalStatus,
            error_summary:
              failedRecords.length > 0
                ? `${failedRecords.length} record(s) failed validation or insert.`
                : null,
            failed_records_json: failedRecords.slice(0, 50),
            completed_at: nowProvider().toISOString()
          },
          { id: importJobId }
        )
        .catch(() => null);
    }

    if (failedRecords.length > 0) {
      await persistCollectionLog({
        jobType: "dataset_import",
        query: datasetName,
        status: finalStatus,
        recordsCollected: totalRecords,
        recordsSaved: importedCount,
        recordsFailed: failedRecords.length,
        errorMessage: `${failedRecords.length} failed records during ${datasetName} import`,
        failedPayload: failedRecords,
        source
      });
    }

    return {
      ok: finalStatus === "SUCCEEDED" || finalStatus === "PARTIAL",
      importJobId,
      datasetName,
      datasetType,
      format: fmt,
      fileSha256,
      status: finalStatus,
      totalRecords,
      importedRecords: importedCount,
      failedRecordsCount: failedRecords.length,
      failedRecords: failedRecords.slice(0, 25),
      storageUpload
    };
  }

  // 14. refreshDataset() — Configurable intervals, stale marking, & optional live callback refresh
  async function refreshDataset({
    domain = "all",
    force = false,
    markStaleOnly = false,
    shoppingService = null,
    quickCommerceService = null,
    chennaiSuburbanService = null,
    watchlistItems = [],
    maxItems = 10
  } = {}) {
    if (!supabase.hasSecretKey()) {
      return { ok: false, error: "SUPABASE_SECRET_KEY_REQUIRED" };
    }
    const now = nowProvider();
    const nowIso = now.toISOString();

    const jobsRes = await supabase
      .select("refresh_job_state", { limit: 20 })
      .catch(() => ({ rows: [] }));
    const stateByKey = new Map((jobsRes.rows || []).map((r) => [r.job_key, r]));

    const targets = [
      { key: "quick_commerce_refresh", domain: "quick_commerce", table: "product_prices" },
      { key: "ecommerce_refresh", domain: "ecommerce", table: "product_prices" },
      { key: "cinema_showtimes_refresh", domain: "cinema", table: "cinema_showtimes" },
      { key: "bus_fares_stale_check", domain: "bus", table: "bus_trips" },
      { key: "train_schedule_revision_check", domain: "train_static", table: "train_schedules" }
    ].filter((t) => domain === "all" || t.domain === domain);

    const report = {};
    for (const target of targets) {
      const state = stateByKey.get(target.key);
      const intervalMin =
        coerceOptionalNumber(state?.interval_minutes) ||
        DEFAULT_REFRESH_INTERVALS_MIN[target.domain] ||
        180;
      const lastRunMs = state?.last_run_at ? Date.parse(state.last_run_at) : 0;
      const due = force || !lastRunMs || now.getTime() - lastRunMs >= intervalMin * 60_000;

      if (!due) {
        report[target.key] = {
          status: "SKIPPED_NOT_DUE",
          intervalMinutes: intervalMin,
          lastRunAt: state?.last_run_at || null
        };
        continue;
      }

      const cutoffIso = new Date(now.getTime() - intervalMin * 60_000).toISOString();
      let markedStale = 0;
      let refreshedCount = 0;
      let errMsg = null;

      try {
        // Mark old unrefreshed records as stale
        const staleRes = await supabase.update(
          target.table,
          { is_stale: true },
          {
            is_stale: false,
            collected_at: { op: "lt", value: cutoffIso }
          }
        );
        markedStale = staleRes?.rows?.length || 0;

        if (target.domain === "ecommerce" || target.domain === "quick_commerce") {
          await supabase
            .update(
              "products",
              { is_stale: true },
              {
                is_stale: false,
                collected_at: { op: "lt", value: cutoffIso }
              }
            )
            .catch(() => null);
        } else if (target.domain === "bus") {
          await supabase
            .update(
              "bus_fares",
              { is_stale: true },
              {
                is_stale: false,
                collected_at: { op: "lt", value: cutoffIso }
              }
            )
            .catch(() => null);
        }

        // Optional live refresh execution when services & watchlist items are supplied
        if (!markStaleOnly) {
          if (target.domain === "train_static" && chennaiSuburbanService) {
            const subRes = await chennaiSuburbanService.refreshChennaiSuburbanTimetable({ force });
            if (subRes?.ok) refreshedCount += 1;
          } else if (
            (target.domain === "ecommerce" || target.domain === "quick_commerce") &&
            Array.isArray(watchlistItems)
          ) {
            const matching = watchlistItems
              .filter((w) =>
                target.domain === "quick_commerce"
                  ? w.domain === "quick_commerce"
                  : w.domain !== "quick_commerce"
              )
              .slice(0, maxItems);
            for (const item of matching) {
              if (target.domain === "quick_commerce" && quickCommerceService && item.location) {
                const r = await quickCommerceService.compareGroceryPrices({
                  query: item.query,
                  location: item.location
                });
                if (r?.ok) refreshedCount++;
              } else if (target.domain === "ecommerce" && shoppingService) {
                const r = await shoppingService.compareProductPrices({
                  query: item.query,
                  platforms: item.platforms
                });
                if (r?.ok) refreshedCount++;
              }
            }
          }
        }
      } catch (err) {
        errMsg = redactSecrets(err?.message || String(err), env);
      }

      const status = errMsg ? "FAILED" : "SUCCEEDED";
      await supabase
        .upsert(
          "refresh_job_state",
          [
            {
              job_key: target.key,
              domain: target.domain,
              interval_minutes: intervalMin,
              last_run_at: nowIso,
              last_status: status,
              last_refreshed_count: refreshedCount + markedStale,
              last_error: errMsg,
              updated_at: nowIso
            }
          ],
          { onConflict: "job_key" }
        )
        .catch(() => null);

      report[target.key] = {
        status,
        intervalMinutes: intervalMin,
        markedStale,
        refreshedCount,
        ...(errMsg ? { error: errMsg } : {})
      };
    }

    await persistCollectionLog({
      jobType: "scheduled_refresh",
      query: domain,
      status: "SUCCEEDED",
      recordsSaved: Object.values(report).reduce(
        (acc, v) => acc + (v.refreshedCount || 0) + (v.markedStale || 0),
        0
      ),
      source: "supabaseRepository.refreshDataset"
    });

    return { ok: true, checkedAt: nowIso, report };
  }

  // 15. getDatasetStatus() — Dashboard & Verification Summary
  async function getDatasetStatus() {
    const conn = await supabase.verifyConnection();
    if (!conn.connected) {
      return {
        ok: false,
        connected: false,
        connection: conn
      };
    }

    if (conn.missingTables && conn.missingTables.length > 0) {
      return {
        ok: true,
        connected: true,
        schemaReady: false,
        connection: conn,
        message: `Connected to Supabase, but ${conn.missingTables.length} table(s) have not been migrated yet. Run supabase/FULL_MIGRATION.sql in Supabase SQL Editor.`
      };
    }

    const platformNames = ["Blinkit", "Zepto", "Swiggy Instamart", "Flipkart", "Amazon India"];
    const [
      totalProducts,
      staleProducts,
      totalPrices,
      cinemaMovies,
      cinemaTheatres,
      cinemaShowtimes,
      busTrips,
      busFares,
      trainSchedules,
      trainAvailability,
      trainingExamples,
      matchingExamples,
      intentExamples,
      priceExamples,
      bookingExamples,
      convExamples,
      failedImports,
      latestImports,
      refreshJobs,
      recentLogs,
      platformCounts,
      bucketStatuses
    ] = await Promise.all([
      supabase.countRows("products").catch(() => ({ count: 0 })),
      supabase.countRows("products", { is_stale: true }).catch(() => ({ count: 0 })),
      supabase.countRows("product_prices").catch(() => ({ count: 0 })),
      supabase.countRows("cinema_movies").catch(() => ({ count: 0 })),
      supabase.countRows("cinema_theatres").catch(() => ({ count: 0 })),
      supabase.countRows("cinema_showtimes").catch(() => ({ count: 0 })),
      supabase.countRows("bus_trips").catch(() => ({ count: 0 })),
      supabase.countRows("bus_fares").catch(() => ({ count: 0 })),
      supabase.countRows("train_schedules").catch(() => ({ count: 0 })),
      supabase.countRows("train_availability").catch(() => ({ count: 0 })),
      supabase.countRows("training_examples").catch(() => ({ count: 0 })),
      supabase.countRows("product_matching_examples").catch(() => ({ count: 0 })),
      supabase.countRows("intent_classification_examples").catch(() => ({ count: 0 })),
      supabase.countRows("price_comparison_examples").catch(() => ({ count: 0 })),
      supabase.countRows("booking_link_examples").catch(() => ({ count: 0 })),
      supabase.countRows("conversation_examples").catch(() => ({ count: 0 })),
      supabase.countRows("dataset_import_jobs", { status: "FAILED" }).catch(() => ({ count: 0 })),
      supabase
        .select("dataset_import_jobs", { order: "created_at.desc", limit: 10 })
        .catch(() => ({ rows: [] })),
      supabase.select("refresh_job_state", { order: "job_key.asc", limit: 20 }).catch(() => ({ rows: [] })),
      supabase
        .select("data_collection_logs", { order: "collected_at.desc", limit: 15 })
        .catch(() => ({ rows: [] })),
      Promise.all(
        platformNames.map(async (name) => ({
          platform: name,
          count: (await supabase.countRows("products", { platform: name }).catch(() => ({ count: 0 }))).count
        }))
      ),
      Promise.all(
        REQUIRED_STORAGE_BUCKETS.map(async (bucketName) => {
          const listRes = await supabase
            .listStorageObjects(bucketName, { limit: 100 })
            .catch(() => ({ ok: false, objects: [] }));
          return {
            bucket: bucketName,
            reachable: Boolean(listRes.ok),
            objectCount: Array.isArray(listRes.objects) ? listRes.objects.length : 0
          };
        })
      )
    ]);

    const totalTrainingExamples =
      (trainingExamples.count || 0) +
      (matchingExamples.count || 0) +
      (intentExamples.count || 0) +
      (priceExamples.count || 0) +
      (bookingExamples.count || 0) +
      (convExamples.count || 0);

    return {
      ok: true,
      connected: true,
      schemaReady: conn.schemaReady,
      connection: conn,
      counts: {
        productsTotal: totalProducts.count || 0,
        productsStale: staleProducts.count || 0,
        productsByPlatform: Object.fromEntries(platformCounts.map((p) => [p.platform, p.count])),
        priceObservations: totalPrices.count || 0,
        cinemaMovies: cinemaMovies.count || 0,
        cinemaTheatres: cinemaTheatres.count || 0,
        cinemaShowtimes: cinemaShowtimes.count || 0,
        busTrips: busTrips.count || 0,
        busFares: busFares.count || 0,
        trainSchedules: trainSchedules.count || 0,
        trainAvailability: trainAvailability.count || 0,
        trainingExamplesTotal: totalTrainingExamples,
        trainingByTable: {
          training_examples: trainingExamples.count || 0,
          product_matching_examples: matchingExamples.count || 0,
          intent_classification_examples: intentExamples.count || 0,
          price_comparison_examples: priceExamples.count || 0,
          booking_link_examples: bookingExamples.count || 0,
          conversation_examples: convExamples.count || 0
        },
        failedImportJobs: failedImports.count || 0
      },
      storage: {
        buckets: bucketStatuses
      },
      lastImport: latestImports.rows?.[0] || null,
      recentImports: latestImports.rows || [],
      refreshJobs: refreshJobs.rows || [],
      recentCollectionLogs: recentLogs.rows || [],
      checkedAt: nowProvider().toISOString()
    };
  }

  // Backup Cloudflare KV keys to Supabase Storage `import-archives` cleanly
  async function backupKvToSupabaseStorage(kv) {
    if (!kv || typeof kv.list !== "function") {
      return { ok: false, error: "KV_NOT_AVAILABLE", message: "Cloudflare KV binding not provided." };
    }
    if (!supabase.hasSecretKey()) {
      return { ok: false, error: "SUPABASE_SECRET_KEY_REQUIRED" };
    }

    const keysList = await kv.list({ limit: 500 });
    const entries = [];
    for (const k of keysList?.keys || []) {
      const val = await kv.get(k.name).catch(() => null);
      if (val !== null) {
        entries.push({
          key: k.name,
          expiration: k.expiration || null,
          value: redactSecrets(val, env)
        });
      }
    }

    const nowIso = nowProvider().toISOString();
    const snapshotJson = JSON.stringify(
      {
        backedUpAt: nowIso,
        keyCount: entries.length,
        entries
      },
      null,
      2
    );

    const objectPath = `kv-backups/nasha_kv_${nowIso.slice(0, 10)}_${(await sha256Hex(snapshotJson)).slice(0, 10)}.json`;
    const uploadRes = await supabase.uploadStorageObject("import-archives", objectPath, snapshotJson, {
      contentType: "application/json",
      upsert: true
    });

    await supabase
      .upsert(
        "storage_dataset_files",
        [
          {
            bucket_name: "import-archives",
            object_path: objectPath,
            file_sha256: uploadRes.sha256,
            format: "json",
            byte_size: uploadRes.byteSize,
            record_count: entries.length,
            status: "STORED",
            metadata_json: { type: "cloudflare_kv_backup", backedUpAt: nowIso }
          }
        ],
        { onConflict: "bucket_name,object_path" }
      )
      .catch(() => null);

    return {
      ok: true,
      backedUpKeys: entries.length,
      storage: uploadRes
    };
  }

  return {
    client: supabase,
    // 15 required domain & dataset functions
    searchProducts,
    compareProductPrices,
    getProductPriceHistory,
    searchQuickCommerce,
    searchCinemaShows,
    compareCinemaPrices,
    searchBusTrips,
    getLowestBusFare,
    getBusBookingLink,
    searchTrainSchedules,
    getTrainAvailability,
    saveTrainingDataset,
    importDataset,
    refreshDataset,
    getDatasetStatus,
    // Write-through persistence & KV backup helpers
    persistProductsBatch,
    persistCinemaResults,
    persistBusResults,
    persistBookingSelection,
    persistTrainResults,
    persistSearchHistory,
    persistCollectionLog,
    backupKvToSupabaseStorage
  };
}
