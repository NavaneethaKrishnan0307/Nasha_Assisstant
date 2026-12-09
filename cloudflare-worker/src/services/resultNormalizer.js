import { coerceOptionalNumber, coerceOptionalString } from "../utils.js";
import { parseProductVariantAttributes } from "./comparisonService.js";
import { isSafePublicHttpUrl } from "./pageInspector.js";
import { DATA_VERIFICATION_STATUS } from "./verification.js";

function parsePriceNumber(value) {
  if (value === null || value === undefined || value === "") return null;
  if (typeof value === "number") return Number.isFinite(value) && value >= 0 ? value : null;
  if (typeof value === "object") {
    return parsePriceNumber(
      value.amount ?? value.value ?? value.sellingPrice ?? value.min ?? value.price
    );
  }
  const cleaned = String(value).replace(/[^\d.]/g, "");
  if (!cleaned) return null;
  const num = Number(cleaned);
  return Number.isFinite(num) && num >= 0 ? num : null;
}

function parseDiscountPercent(rawDiscount, price, mrp) {
  if (typeof rawDiscount === "number" && Number.isFinite(rawDiscount) && rawDiscount > 0) {
    return Math.round(rawDiscount);
  }
  const str = coerceOptionalString(rawDiscount);
  if (str) {
    const m = str.match(/(\d+(?:\.\d+)?)\s*%/);
    if (m) return Math.round(Number(m[1]));
  }
  if (mrp && price && mrp > price) {
    return Math.round(((mrp - price) / mrp) * 100);
  }
  return null;
}

function pickFirstImageUrl(raw) {
  const candidates = [];
  if (typeof raw?.imageUrl === "string") candidates.push(raw.imageUrl);
  if (typeof raw?.image_url === "string") candidates.push(raw.image_url);
  if (typeof raw?.image === "string") candidates.push(raw.image);
  if (typeof raw?.thumbnail === "string") candidates.push(raw.thumbnail);
  if (typeof raw?.thumbnailUrl === "string") candidates.push(raw.thumbnailUrl);
  if (typeof raw?.searchImage === "string") candidates.push(raw.searchImage);
  if (Array.isArray(raw?.images)) {
    for (const img of raw.images) {
      if (typeof img === "string") candidates.push(img);
      else if (img?.url) candidates.push(img.url);
      else if (img?.src) candidates.push(img.src);
    }
  }
  for (const url of candidates) {
    const clean = coerceOptionalString(url);
    if (clean && isSafePublicHttpUrl(clean)) return clean;
  }
  return null;
}

function extractNamedString(val) {
  if (!val) return "";
  if (typeof val === "string") {
    const clean = coerceOptionalString(val);
    return clean && clean !== "[object Object]" ? clean : "";
  }
  if (typeof val === "object") {
    return (
      extractNamedString(val.name) ||
      extractNamedString(val.title) ||
      extractNamedString(val.displayName) ||
      extractNamedString(val.sellerName) ||
      ""
    );
  }
  return "";
}

function normalizeQuickCommercePlatformLabel(rawPlatform, fallbackName) {
  const s = String(rawPlatform || "").trim().toLowerCase();
  if (!s) return fallbackName;
  if (s.includes("blinkit")) return "Blinkit";
  if (s.includes("zepto")) return "Zepto";
  if (s.includes("swiggy") || s.includes("instamart")) return "Swiggy Instamart";
  return fallbackName || coerceOptionalString(rawPlatform);
}

function isBrokenSyntheticMeeshoUrl(url = "") {
  return /^https?:\/\/(?:www\.)?meesho\.com\/product\/\d+(?:[/?#].*)?$/i.test(String(url || "").trim());
}

function resolveProductUrl(raw, { platformName = "", itemName = "", fallbackUrl = null } = {}) {
  const isMeesho = /meesho/i.test(platformName) ||
    isBrokenSyntheticMeeshoUrl(raw?.productUrl || raw?.product_url || raw?.url);

  if (isMeesho) {
    const slug = coerceOptionalString(raw?.slug || raw?.original_slug);
    const pid = coerceOptionalString(raw?.product_id || raw?.productId);
    if (slug && pid && !/^\d+$/.test(pid)) {
      const cleanSlug = slug.replace(/^\/+|\/+$/g, "");
      const constructed = `https://www.meesho.com/${cleanSlug}/p/${pid}`;
      if (isSafePublicHttpUrl(constructed)) return constructed;
    }
    const directCandidates = [
      raw?.share_url,
      raw?.productUrl,
      raw?.product_url,
      raw?.url
    ];
    for (const c of directCandidates) {
      const clean = coerceOptionalString(c);
      if (clean && isSafePublicHttpUrl(clean) && !isBrokenSyntheticMeeshoUrl(clean)) {
        return clean;
      }
    }
    if (itemName) {
      return `https://www.meesho.com/search?q=${encodeURIComponent(itemName)}`;
    }
  }

  return pickSafeUrl(raw, fallbackUrl);
}

function pickSafeUrl(raw, fallbackUrl = null) {
  const candidates = [
    raw?.productUrl,
    raw?.product_url,
    raw?.detailPageURL,
    raw?.landingPageUrl,
    raw?.bookingUrl,
    raw?.booking_url,
    raw?.seatLayoutUrl,
    raw?.seat_layout_url,
    raw?.url,
    fallbackUrl
  ];
  for (const c of candidates) {
    const clean = coerceOptionalString(c);
    if (clean && isSafePublicHttpUrl(clean)) return clean;
  }
  return fallbackUrl && isSafePublicHttpUrl(fallbackUrl) ? fallbackUrl : null;
}

function normalizeAvailabilityLabel(raw, price) {
  if (
    raw?.inStock === false ||
    raw?.in_stock === false ||
    raw?.isAvailable === false ||
    raw?.available === false ||
    raw?.stock === 0 ||
    /^(?:out[\s_-]*of[\s_-]*stock|sold[\s_-]*out|unavailable)$/i.test(
      String(raw?.availability || raw?.stockStatus || raw?.availabilityStatus || "").trim()
    )
  ) {
    return "Out of Stock";
  }
  const str = coerceOptionalString(raw?.availability || raw?.availabilityStatus || raw?.stockStatus);
  if (str && !/^(?:true|false|in_stock|in[\s_-]*stock)$/i.test(str)) return str;
  if (
    raw?.inStock === true ||
    raw?.in_stock === true ||
    raw?.isAvailable === true ||
    raw?.available === true ||
    /^(?:true|in_stock|in[\s_-]*stock)$/i.test(str)
  ) {
    return "In Stock";
  }
  return price !== null ? "In Stock (verify at checkout)" : "Unavailable";
}

function buildCommonRecord({
  platform,
  itemName,
  price = null,
  currency = "INR",
  originalPrice = null,
  discountPercent = null,
  availability = "Unavailable",
  location = null,
  date = null,
  details = {},
  sourceUrl = null,
  retrievedAt,
  dataFreshness = "LIVE"
}) {
  return {
    platform,
    item_name: itemName,
    price,
    currency,
    original_price: originalPrice,
    discount_percent: discountPercent,
    availability,
    location,
    date,
    details,
    source_url: sourceUrl,
    retrieved_at: retrievedAt,
    data_freshness: dataFreshness
  };
}

export function normalizeEcommerceActorItems(
  rawItems = [],
  {
    platformName,
    fallbackSearchUrl = null,
    retrievedAt = new Date().toISOString(),
    dataFreshness = "LIVE",
    verificationStatus = DATA_VERIFICATION_STATUS.LIVE_VERIFIED
  } = {}
) {
  const results = [];
  for (const raw of Array.isArray(rawItems) ? rawItems : []) {
    if (!raw || typeof raw !== "object") continue;
    if (raw.status && raw.status !== "ok") continue;

    const itemName = coerceOptionalString(
      raw.productTitle || raw.productName || raw.name || raw.title
    );
    if (!itemName) continue;

    const price = parsePriceNumber(
      raw.sellingPrice ??
        raw.selling_price ??
        raw.min_product_price ??
        raw.min_catalog_price ??
        raw.discountedPrice ??
        raw.discounted_price ??
        raw.finalPrice ??
        raw.offerPrice ??
        raw.price
    );
    const mrp = parsePriceNumber(
      raw.mrp ?? raw.listPrice ?? raw.originalPrice ?? raw.original_price
    );
    const discountPercent = parseDiscountPercent(
      raw.discountPercent ??
        raw.discount_percent ??
        raw.max_product_discount ??
        raw.discount ??
        raw.discountDisplayLabel,
      price,
      mrp
    );
    const availability = normalizeAvailabilityLabel(raw, price);
    const rating = coerceOptionalNumber(
      raw.rating ?? raw.stars ?? raw.average_rating ?? raw.catalog_reviews_summary?.average_rating
    );
    const reviewCount = coerceOptionalNumber(
      raw.reviewCount ??
        raw.reviewsCount ??
        raw.reviews_count ??
        raw.ratingCount ??
        raw.rating_count ??
        raw.catalog_reviews_summary?.review_count
    );
    const merchant =
      extractNamedString(raw.merchant) ||
      extractNamedString(raw.seller) ||
      extractNamedString(raw.supplier_name) ||
      extractNamedString(raw.brand) ||
      platformName;
    const brand = extractNamedString(raw.brand) || null;
    const imageUrl = pickFirstImageUrl(raw);
    const productUrl = resolveProductUrl(raw, {
      platformName,
      itemName,
      fallbackUrl: fallbackSearchUrl
    });

    const variantFromFields = [
      coerceOptionalString(raw.variant),
      coerceOptionalString(raw.color),
      coerceOptionalString(raw.size),
      Array.isArray(raw.sizes) && raw.sizes.length > 0 ? `Sizes: ${raw.sizes.slice(0, 4).join(", ")}` : ""
    ]
      .filter(Boolean)
      .join(" · ");

    const attrs = parseProductVariantAttributes(`${itemName} ${variantFromFields}`);
    const variant =
      variantFromFields ||
      [attrs.ramLabel, attrs.storageLabel, attrs.color].filter(Boolean).join(" · ") ||
      null;
    const deliveryFee = parsePriceNumber(
      raw.deliveryFee ?? raw.shippingCost ?? raw.shipping?.charges
    );
    const currency = coerceOptionalString(raw.currency) || "INR";

    const normalizedRecord = buildCommonRecord({
      platform: platformName,
      itemName,
      price,
      currency,
      originalPrice: mrp,
      discountPercent,
      availability,
      location: "India",
      date: retrievedAt.slice(0, 10),
      details: {
        brand,
        variant,
        quantity: attrs.quantityLabel,
        rating,
        reviewCount,
        merchant,
        imageUrl,
        deliveryFee
      },
      sourceUrl: productUrl,
      retrievedAt,
      dataFreshness
    });

    results.push({
      platform: platformName,
      productName: itemName,
      brand,
      quantity: attrs.quantityLabel,
      variant,
      productPrice: price,
      mrp,
      discount: discountPercent !== null ? `${discountPercent}% off` : null,
      discountPercent,
      deliveryFee,
      currency,
      availability,
      rating,
      reviewCount,
      merchant,
      imageUrl,
      productUrl,
      lastCheckedAt: retrievedAt,
      verificationStatus:
        price !== null ? verificationStatus : DATA_VERIFICATION_STATUS.UNAVAILABLE,
      normalized: normalizedRecord
    });
  }
  return results;
}

export function normalizeQuickCommerceActorItems(
  rawItems = [],
  {
    platformName,
    location = "",
    fallbackSearchUrl = null,
    retrievedAt = new Date().toISOString(),
    dataFreshness = "LIVE",
    verificationStatus = DATA_VERIFICATION_STATUS.LIVE_VERIFIED
  } = {}
) {
  const results = [];
  for (const raw of Array.isArray(rawItems) ? rawItems : []) {
    if (!raw || typeof raw !== "object") continue;
    if (raw.status && raw.status !== "ok") continue;

    const itemName = coerceOptionalString(
      raw.name || raw.displayName || raw.productName || raw.title
    );
    if (!itemName) continue;

    const effectivePlatform = normalizeQuickCommercePlatformLabel(raw.platform, platformName);
    const defaultPlatformUrl =
      effectivePlatform === "Blinkit"
        ? `https://blinkit.com/s/?q=${encodeURIComponent(itemName)}`
        : effectivePlatform === "Zepto"
          ? `https://www.zeptonow.com/search?query=${encodeURIComponent(itemName)}`
          : effectivePlatform === "Swiggy Instamart"
            ? `https://www.swiggy.com/instamart/search?query=${encodeURIComponent(itemName)}`
            : fallbackSearchUrl;

    const price = parsePriceNumber(
      raw.sellingPrice ?? raw.discountedPrice ?? raw.offerPrice ?? raw.price
    );
    const mrp = parsePriceNumber(raw.mrp ?? raw.originalPrice);
    const discountPercent = parseDiscountPercent(
      raw.discountPercent ?? raw.discount,
      price,
      mrp
    );
    const brand = extractNamedString(raw.brand) || null;
    const rawQty = coerceOptionalString(raw.packSize || raw.packsize || raw.quantity || raw.unit);
    const weightGms = coerceOptionalNumber(raw.weightInGms);
    const unitQty = coerceOptionalNumber(raw.unitQuantity);
    const unitMeasure = coerceOptionalString(raw.unitMeasure);
    const quantity =
      rawQty ||
      (unitQty && unitMeasure ? `${unitQty} ${unitMeasure}` : null) ||
      (weightGms ? `${weightGms} g` : parseProductVariantAttributes(itemName).quantityLabel);
    const availability = normalizeAvailabilityLabel(raw, price);
    const etaMins = coerceOptionalNumber(raw.deliveryEtaMinutes);
    const deliveryEstimate =
      coerceOptionalString(
        raw.deliveryEta || raw.eta || raw.deliveryEstimate || raw.deliveryTime || raw.slaString
      ) ||
      (etaMins !== null && etaMins > 0 ? `${etaMins} mins` : null);
    const storeLocation =
      coerceOptionalString(raw.storeLocation || raw.storeName || raw.location || raw.cityName) ||
      location ||
      null;
    const deliveryFee = parsePriceNumber(raw.deliveryFee);
    const rating = coerceOptionalNumber(raw.rating);
    const reviewCount = coerceOptionalNumber(raw.ratingCount ?? raw.total_ratings ?? raw.reviewCount);
    const imageUrl = pickFirstImageUrl(raw);
    const productUrl = pickSafeUrl(raw, defaultPlatformUrl);

    const normalizedRecord = buildCommonRecord({
      platform: effectivePlatform,
      itemName,
      price,
      currency: coerceOptionalString(raw.currency) || "INR",
      originalPrice: mrp,
      discountPercent,
      availability,
      location: storeLocation,
      date: retrievedAt.slice(0, 10),
      details: {
        brand,
        quantity,
        deliveryEstimate,
        storeLocation,
        rating,
        reviewCount,
        imageUrl,
        deliveryFee
      },
      sourceUrl: productUrl,
      retrievedAt,
      dataFreshness
    });

    results.push({
      platform: effectivePlatform,
      productName: itemName,
      brand,
      quantity,
      productPrice: price,
      mrp,
      discount: discountPercent !== null ? `${discountPercent}% off` : null,
      discountPercent,
      deliveryFee,
      currency: coerceOptionalString(raw.currency) || "INR",
      availability,
      deliveryEstimate,
      rating,
      reviewCount,
      merchant: storeLocation || effectivePlatform,
      imageUrl,
      productUrl,
      lastCheckedAt: retrievedAt,
      verificationStatus:
        price !== null ? verificationStatus : DATA_VERIFICATION_STATUS.UNAVAILABLE,
      normalized: normalizedRecord
    });
  }
  return results;
}

export function normalizeBookMyShowActorItems(
  rawItems = [],
  {
    city = "",
    dateIso = "",
    dateReadable = "",
    fallbackUrl = "https://in.bookmyshow.com/",
    retrievedAt = new Date().toISOString(),
    dataFreshness = "LIVE"
  } = {}
) {
  const movies = [];
  const showtimes = [];
  const seenMovies = new Set();

  for (const raw of Array.isArray(rawItems) ? rawItems : []) {
    if (!raw || typeof raw !== "object") continue;
    if (raw.type === "summary" || raw.recordType === "summary") continue;

    const title = coerceOptionalString(
      raw.eventTitle ||
        raw.event_title ||
        raw.title ||
        raw.movieTitle ||
        raw.movieName ||
        raw.filmName ||
        raw.eventName ||
        raw.name
    );
    if (!title) continue;

    const url = pickSafeUrl(raw, fallbackUrl);
    const languages = Array.isArray(raw.detailLanguages || raw.languages)
      ? (raw.detailLanguages || raw.languages).join(", ")
      : coerceOptionalString(raw.language) || null;
    const format = Array.isArray(raw.formats)
      ? raw.formats.join(", ")
      : coerceOptionalString(raw.eventFormat || raw.format || raw.dimension) || null;
    const venue =
      coerceOptionalString(
        raw.venueName || raw.venue_name || raw.theatreName || raw.venue || raw.theatre || raw.cinemaName
      ) || null;
    const minPrice = parsePriceNumber(
      raw.minPrice ??
        raw.min_price ??
        raw.priceStartingFromInr ??
        raw.showPriceFrom ??
        raw.startingPrice ??
        raw.ticketPrice ??
        raw.price
    );
    const maxPrice = parsePriceNumber(raw.maxPrice ?? raw.max_price ?? raw.showPriceTo);
    const rawPriceClasses = Array.isArray(raw.priceClasses)
      ? raw.priceClasses
      : Array.isArray(raw.price_classes)
        ? raw.price_classes
        : [];
    const priceClasses = rawPriceClasses
      .map((pc) => {
        if (typeof pc === "string") return pc;
        const label = coerceOptionalString(pc?.category || pc?.name || pc?.label);
        const p = parsePriceNumber(pc?.price);
        return label ? (p !== null ? `${label} (₹${p})` : label) : null;
      })
      .filter(Boolean);

    const runtimeVal = coerceOptionalNumber(raw.runtimeMinutes ?? raw.runtime_minutes);
    const duration =
      (runtimeVal ? `${runtimeVal} mins` : null) ||
      coerceOptionalString(raw.duration || raw.durationText) ||
      null;
    const ageRating = coerceOptionalString(
      raw.certification || raw.censorRating || raw.censor || raw.ageRating
    ) || null;

    if (!seenMovies.has(title.toLowerCase())) {
      seenMovies.add(title.toLowerCase());
      movies.push({
        movieId: title.toLowerCase().replace(/[^a-z0-9]+/g, "-"),
        title,
        language: languages,
        format,
        ageRating,
        duration,
        city: coerceOptionalString(raw.venue_city || raw.regionName || raw.region_name || raw.city || raw.cityName) || city,
        theatreChain: venue,
        showDate: coerceOptionalString(raw.dateText) || dateReadable || dateIso || null,
        snippet: Array.isArray(raw.genres) ? raw.genres.join(", ") : coerceOptionalString(raw.genres || raw.eventGenre) || null,
        bookingUrl: url,
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
        normalized: buildCommonRecord({
          platform: "BookMyShow",
          itemName: title,
          price: minPrice,
          currency: "INR",
          availability: coerceOptionalString(raw.sessionStatus || raw.showAvailability) || "Verify showtime seats on BookMyShow",
          location: venue ? `${venue}, ${city}` : city,
          date: dateIso || retrievedAt.slice(0, 10),
          details: {
            languages,
            format,
            venue,
            minPrice,
            maxPrice,
            priceClasses
          },
          sourceUrl: url,
          retrievedAt,
          dataFreshness
        })
      });
    }

    const nestedVenues = Array.isArray(raw.venues) ? raw.venues : [];
    const nestedShows = Array.isArray(raw.shows) ? raw.shows : [];
    for (const v of nestedVenues) {
      const vName = coerceOptionalString(v?.venue_name || v?.venueName || v?.name || v?.theatreName) || venue;
      const vShows = Array.isArray(v?.shows)
        ? v.shows
        : Array.isArray(v?.showtimes)
          ? v.showtimes
          : [];
      if (vShows.length > 0) {
        for (const s of vShows) {
          const st = typeof s === "string"
            ? s
            : coerceOptionalString(s?.show_datetime_ist || s?.timeText || s?.showtime || s?.showTime || s?.time);
          const sMin = typeof s === "object"
            ? parsePriceNumber(s?.min_price ?? s?.minPrice ?? s?.price ?? s?.startingPrice)
            : minPrice;
          const sAvail = typeof s === "object"
            ? coerceOptionalString(s?.sessionStatus || s?.availability_status || s?.seatStatus || s?.status)
            : null;
          showtimes.push({
            showId: (typeof s === "object" && coerceOptionalString(s?.show_id || s?.sessionId)) || `bms-${showtimes.length + 1}`,
            movieTitle: title,
            theatreName: vName,
            showtime: st || "Check BookMyShow",
            language: (typeof s === "object" && coerceOptionalString(s?.language)) || languages,
            format: (typeof s === "object" && coerceOptionalString(s?.format)) || format || "2D",
            categories: priceClasses,
            startingPrice: sMin ?? minPrice,
            maxPrice,
            availabilityStatus: sAvail || "Check live seats on BookMyShow",
            bookingUrl: (typeof s === "object" && pickSafeUrl(s, url)) || url
          });
        }
      } else if (vName) {
        showtimes.push({
          showId: `bms-${showtimes.length + 1}`,
          movieTitle: title,
          theatreName: vName,
          showtime: "Check BookMyShow",
          language: languages,
          format: format || "2D",
          categories: priceClasses,
          startingPrice: minPrice,
          maxPrice,
          availabilityStatus: "Check live seats on BookMyShow",
          bookingUrl: url
        });
      }
    }

    for (const s of nestedShows) {
      const st = typeof s === "string"
        ? s
        : coerceOptionalString(s?.show_datetime_ist || s?.timeText || s?.showtime || s?.showTime || s?.time);
      const sVenue = typeof s === "object"
        ? coerceOptionalString(s?.venue_name || s?.venueName || s?.theatreName) || venue
        : venue;
      const sMin = typeof s === "object"
        ? parsePriceNumber(s?.min_price ?? s?.minPrice ?? s?.price ?? s?.startingPrice)
        : minPrice;
      const sAvail = typeof s === "object"
        ? coerceOptionalString(s?.sessionStatus || s?.availability_status || s?.seatStatus || s?.status)
        : null;
      showtimes.push({
        showId: (typeof s === "object" && coerceOptionalString(s?.show_id || s?.sessionId)) || `bms-${showtimes.length + 1}`,
        movieTitle: title,
        theatreName: sVenue,
        showtime: st || "Check BookMyShow",
        language: (typeof s === "object" && coerceOptionalString(s?.language)) || languages,
        format: (typeof s === "object" && coerceOptionalString(s?.format)) || format || "2D",
        categories: priceClasses,
        startingPrice: sMin ?? minPrice,
        maxPrice,
        availabilityStatus: sAvail || "Check live seats on BookMyShow",
        bookingUrl: (typeof s === "object" && pickSafeUrl(s, url)) || url
      });
    }

    const showDt =
      coerceOptionalString(
        raw.show_datetime_ist || raw.timeText || raw.showtime || raw.showTime || raw.time
      ) ||
      (Array.isArray(raw.showtimes) ? raw.showtimes.filter(Boolean).join(", ") : "");
    if ((showDt || venue) && nestedVenues.length === 0 && nestedShows.length === 0) {
      const explicitSeatsStatus = coerceOptionalString(
        raw.sessionStatus || raw.availability_status || raw.seatStatus || raw.showAvailability
      );
      showtimes.push({
        showId: coerceOptionalString(raw.show_id || raw.sessionId || raw.sessionKey) || `bms-${showtimes.length + 1}`,
        movieTitle: title,
        theatreName: venue,
        showtime: showDt || "Check BookMyShow",
        language: languages,
        format: format || "2D",
        categories: priceClasses,
        startingPrice: minPrice,
        maxPrice,
        availabilityStatus: explicitSeatsStatus || "Check live seats on BookMyShow",
        bookingUrl: url
      });
    }
  }

  return { movies, showtimes };
}

function formatDurationMins(mins) {
  const n = coerceOptionalNumber(mins);
  if (n === null || n <= 0) return null;
  const h = Math.floor(n / 60);
  const m = Math.round(n % 60);
  return h > 0 ? `${h}h ${m}m` : `${m}m`;
}

export function normalizeRedBusActorItems(
  rawItems = [],
  {
    fromCity = "",
    toCity = "",
    dateIso = "",
    dateReadable = "",
    fallbackUrl = "https://www.redbus.in/",
    retrievedAt = new Date().toISOString(),
    dataFreshness = "LIVE"
  } = {}
) {
  const buses = [];
  for (const raw of Array.isArray(rawItems) ? rawItems : []) {
    if (!raw || typeof raw !== "object") continue;
    const operator = coerceOptionalString(raw.travelsName || raw.travels || raw.operator);
    if (!operator) continue;

    const fare = parsePriceNumber(
      Array.isArray(raw.fares) ? raw.fares[0] : raw.fare ?? raw.minFare ?? raw.startingFare
    );
    const dep = coerceOptionalString(raw.departureTime || raw.depTime) || null;
    const arr = coerceOptionalString(raw.arrivalTime || raw.arrTime) || null;
    const duration =
      coerceOptionalString(raw.duration) || formatDurationMins(raw.journeyDurationMin);
    const availableSeats = coerceOptionalNumber(raw.availableSeats ?? raw.seatsAvailable);
    const busType = coerceOptionalString(raw.busType || raw.type) || "Bus";
    const boardingPoint =
      coerceOptionalString(
        Array.isArray(raw.boardingPoints) ? raw.boardingPoints[0]?.name || raw.boardingPoints[0] : raw.boardingPoint
      ) || fromCity;
    const droppingPoint =
      coerceOptionalString(
        Array.isArray(raw.droppingPoints) ? raw.droppingPoints[0]?.name || raw.droppingPoints[0] : raw.droppingPoint
      ) || toCity;
    const bookingUrl = pickSafeUrl(raw, fallbackUrl);

    buses.push({
      tripId: coerceOptionalString(raw.id || raw.routeId) || `rb-${buses.length + 1}`,
      operator,
      busName: busType,
      busType,
      fromCity,
      toCity,
      dateReadable: dateReadable || dateIso || null,
      departureTime: dep,
      arrivalTime: arr,
      duration,
      boardingPoint,
      droppingPoint,
      fare,
      availableSeats,
      bookingUrl,
      verificationStatus:
        fare !== null ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED : DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
      normalized: buildCommonRecord({
        platform: "redBus",
        itemName: `${operator} (${busType})`,
        price: fare,
        currency: "INR",
        availability:
          availableSeats !== null ? `${availableSeats} seats available` : "Check seats on redBus",
        location: `${fromCity} -> ${toCity}`,
        date: dateIso || retrievedAt.slice(0, 10),
        details: {
          operator,
          busType,
          departureTime: dep,
          arrivalTime: arr,
          duration,
          boardingPoint,
          droppingPoint,
          availableSeats
        },
        sourceUrl: bookingUrl,
        retrievedAt,
        dataFreshness
      })
    });
  }
  return buses;
}

function formatTrainAvailabilityEntries(raw) {
  if (Array.isArray(raw?.seat_availability) && raw.seat_availability.length > 0) {
    const clean = raw.seat_availability
      .map((s) => coerceOptionalString(s))
      .filter((s) => s && s !== "[object Object]");
    if (clean.length > 0) return clean.slice(0, 4).join(" · ");
  }
  if (Array.isArray(raw?.availability) && raw.availability.length > 0) {
    const clean = raw.availability
      .map((entry) => {
        if (typeof entry === "string") return coerceOptionalString(entry);
        if (!entry || typeof entry !== "object") return "";
        const cls = coerceOptionalString(entry.travel_class || entry.class || entry.classCode);
        const st = coerceOptionalString(entry.status_display || entry.status || entry.availability);
        const fare = parsePriceNumber(entry.fare_inr ?? entry.fare);
        if (!cls && !st) return "";
        const prefix = cls ? `${cls}: ` : "";
        const suffix = fare !== null ? ` (₹${fare})` : "";
        return `${prefix}${st || "Check IRCTC"}${suffix}`;
      })
      .filter(Boolean);
    if (clean.length > 0) return clean.slice(0, 4).join(" · ");
  }
  if (typeof raw?.availabilityStatus === "string" && raw.availabilityStatus !== "[object Object]") {
    return coerceOptionalString(raw.availabilityStatus);
  }
  if (typeof raw?.availability === "string" && raw.availability !== "[object Object]") {
    return coerceOptionalString(raw.availability);
  }
  if (typeof raw?.status === "string" && raw.status !== "[object Object]") {
    return coerceOptionalString(raw.status);
  }
  return "";
}

export function normalizeTrainActorItems(
  rawItems = [],
  {
    source = "",
    destination = "",
    dateIso = "",
    dateReadable = "",
    fallbackUrl = "https://www.irctc.co.in/nget/train-search",
    retrievedAt = new Date().toISOString(),
    dataFreshness = "LIVE"
  } = {}
) {
  const trains = [];
  for (const raw of Array.isArray(rawItems) ? rawItems : []) {
    if (!raw || typeof raw !== "object") continue;
    const trainNumber = coerceOptionalString(raw.trainNumber || raw.train_number || raw.number);
    const trainName = coerceOptionalString(raw.trainName || raw.train_name || raw.name);
    if (!trainNumber && !trainName) continue;

    const dep =
      coerceOptionalString(
        raw.departure_time || raw.departureTime || raw.fromStd || raw.departure
      ) || null;
    const arr =
      coerceOptionalString(raw.arrival_time || raw.arrivalTime || raw.toSta || raw.arrival) ||
      null;
    const duration =
      coerceOptionalString(raw.duration || raw.travelTime) ||
      formatDurationMins(raw.duration_minutes);

    const rawClasses = Array.isArray(raw.classes_available)
      ? raw.classes_available
      : Array.isArray(raw.classes || raw.availableClasses)
        ? raw.classes || raw.availableClasses
        : Array.isArray(raw.availability)
          ? raw.availability
              .map((a) => coerceOptionalString(a?.travel_class || a?.class))
              .filter(Boolean)
          : [];
    const availableClasses = [...new Set(rawClasses.map((c) => String(c).toUpperCase()))];

    let fare = parsePriceNumber(raw.fare ?? raw.startingFare);
    let fareRange = coerceOptionalString(raw.fareRange) || null;
    const fareByClass = raw.fare_by_class && typeof raw.fare_by_class === "object"
      ? Object.values(raw.fare_by_class).map((v) => parsePriceNumber(v)).filter((v) => v !== null && v > 0)
      : [];
    const availFares = Array.isArray(raw.availability)
      ? raw.availability.map((a) => parsePriceNumber(a?.fare_inr ?? a?.fare)).filter((v) => v !== null && v > 0)
      : [];
    const allFares = [...fareByClass, ...availFares];
    if (fare === null && allFares.length > 0) {
      fare = Math.min(...allFares);
    }
    if (!fareRange && allFares.length > 0) {
      const minF = Math.min(...allFares);
      const maxF = Math.max(...allFares);
      fareRange = minF === maxF ? `₹${minF}` : `₹${minF} – ₹${maxF}`;
    } else if (!fareRange && fare !== null) {
      fareRange = `From ₹${fare}`;
    }

    const formattedAvail = formatTrainAvailabilityEntries(raw);
    const availabilityStatus = formattedAvail || "Check live availability on IRCTC";
    const bookingUrl = pickSafeUrl({ ...raw, url: raw.source_url || raw.url }, fallbackUrl);
    const srcCode =
      coerceOptionalString(raw.from_code || raw.origin_code || raw.origin || raw.fromStation || raw.from) ||
      source;
    const dstCode =
      coerceOptionalString(raw.to_code || raw.destination_code || raw.destination || raw.toStation || raw.to) ||
      destination;

    trains.push({
      trainNumber: trainNumber || "",
      trainName: trainName || `Train ${trainNumber}`,
      sourceStation: srcCode,
      destinationStation: dstCode,
      departureTime: dep,
      arrivalTime: arr,
      duration,
      operatingDays: raw.runs_on || raw.runningDays || raw.operatingDays || null,
      availableClasses,
      fareRange,
      fare,
      availabilityStatus,
      dateReadable: dateReadable || dateIso || null,
      bookingUrl,
      verificationStatus:
        fare !== null || Boolean(formattedAvail)
          ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED
          : DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
      normalized: buildCommonRecord({
        platform: "IRCTC / Indian Railways",
        itemName: [trainNumber, trainName].filter(Boolean).join(" - "),
        price: fare,
        currency: "INR",
        availability: availabilityStatus,
        location: `${srcCode} -> ${dstCode}`,
        date: dateIso || retrievedAt.slice(0, 10),
        details: {
          trainNumber,
          trainName,
          departureTime: dep,
          arrivalTime: arr,
          duration,
          availableClasses,
          fareRange
        },
        sourceUrl: bookingUrl,
        retrievedAt,
        dataFreshness
      })
    });
  }
  return trains;
}

// =============================================================================
// 8-Actor Unified Result Normalizers & Common Schemas (Sections 3, 5 & 7)
// =============================================================================

export const PRICE_TYPES = Object.freeze({
  VERIFIED_LIVE: "VERIFIED_LIVE",
  SEARCH_SNIPPET: "SEARCH_SNIPPET",
  CACHED: "CACHED",
  UNAVAILABLE: "UNAVAILABLE",
  ESTIMATED: "ESTIMATED"
});

const TRUSTWORTHY_NEWS_SOURCES = new Set([
  "reuters",
  "associated press",
  "ap news",
  "bbc",
  "bbc news",
  "the hindu",
  "indian express",
  "the indian express",
  "livemint",
  "mint",
  "economic times",
  "the economic times",
  "ndtv",
  "press trust of india",
  "pti",
  "techcrunch",
  "the verge",
  "ars technica",
  "wired",
  "bloomberg",
  "financial times",
  "nikkei asia",
  "espn",
  "espncricinfo",
  "google",
  "official blog"
]);

/**
 * Section 7 common internal format converter for every Actor result.
 */
export function normalizeToCommonSearchResult({
  query = "",
  intent = "WEB_SEARCH",
  actorId = "",
  title = "",
  description = "",
  sourceUrl = null,
  retrievedAt = new Date().toISOString(),
  verificationStatus = DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
  rawReferenceId = null,
  structuredFields = {},
  score = 0
} = {}) {
  const safeUrl =
    sourceUrl && isSafePublicHttpUrl(String(sourceUrl).trim())
      ? String(sourceUrl).trim()
      : null;

  return {
    query: coerceOptionalString(query) || "",
    intent: coerceOptionalString(intent) || "WEB_SEARCH",
    actor_id: coerceOptionalString(actorId) || "",
    title: coerceOptionalString(title) || "Untitled Result",
    description: coerceOptionalString(description) || "",
    source_url: safeUrl,
    retrieved_at: coerceOptionalString(retrievedAt) || new Date().toISOString(),
    verification_status: coerceOptionalString(verificationStatus) || DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
    raw_reference_id: coerceOptionalString(rawReferenceId) || null,
    structured_fields: structuredFields && typeof structuredFields === "object" ? structuredFields : {},
    score: Number(score) || 0
  };
}

/**
 * Section 5 exact normalized product schema.
 */
export function normalizeToCommonProductSchema({
  platform = "",
  productId = "",
  productName = "",
  brand = "",
  model = "",
  variant = "",
  quantity = "",
  mrp = null,
  sellingPrice = null,
  discount = null,
  currency = "INR",
  availability = "unknown",
  rating = null,
  reviewCount = null,
  productUrl = "",
  imageUrl = "",
  source = "",
  collectedAt = new Date().toISOString(),
  priceVerified = false,
  priceType = PRICE_TYPES.UNAVAILABLE
} = {}) {
  const safePrice = coerceOptionalNumber(sellingPrice);
  const resolvedPriceType =
    safePrice === null || safePrice <= 0
      ? PRICE_TYPES.UNAVAILABLE
      : Object.values(PRICE_TYPES).includes(priceType)
        ? priceType
        : priceVerified
          ? PRICE_TYPES.VERIFIED_LIVE
          : PRICE_TYPES.SEARCH_SNIPPET;

  return {
    platform: coerceOptionalString(platform) || "",
    product_id: coerceOptionalString(productId) || "",
    product_name: coerceOptionalString(productName) || "",
    brand: coerceOptionalString(brand) || "",
    model: coerceOptionalString(model) || "",
    variant: coerceOptionalString(variant) || "",
    quantity: coerceOptionalString(quantity) || "",
    mrp: coerceOptionalNumber(mrp),
    selling_price: safePrice !== null && safePrice > 0 ? safePrice : null,
    discount: discount !== null && discount !== undefined ? discount : null,
    currency: coerceOptionalString(currency) || "INR",
    availability:
      safePrice === null || safePrice <= 0
        ? availability && /out/i.test(availability)
          ? "Out of Stock"
          : "Price Unavailable"
        : coerceOptionalString(availability) || "unknown",
    rating: coerceOptionalNumber(rating),
    review_count: coerceOptionalNumber(reviewCount),
    product_url:
      productUrl && isSafePublicHttpUrl(String(productUrl).trim())
        ? String(productUrl).trim()
        : "",
    image_url:
      imageUrl && isSafePublicHttpUrl(String(imageUrl).trim())
        ? String(imageUrl).trim()
        : "",
    source: coerceOptionalString(source) || "",
    collected_at: coerceOptionalString(collectedAt) || new Date().toISOString(),
    price_verified: Boolean(priceVerified && safePrice !== null && safePrice > 0),
    price_type: resolvedPriceType
  };
}

/**
 * Actor 1: compass/crawler-google-places
 */
export function normalizeGooglePlacesItems(
  rawItems = [],
  {
    query = "",
    intent = "LOCAL_BUSINESS_SEARCH",
    rawReferenceId = null,
    retrievedAt = new Date().toISOString()
  } = {}
) {
  const results = [];
  const seen = new Set();

  for (const raw of Array.isArray(rawItems) ? rawItems : []) {
    if (!raw || typeof raw !== "object") continue;
    const name = coerceOptionalString(raw.title || raw.name);
    if (!name) continue;
    if (raw.permanentlyClosed === true) continue;

    const placeId = coerceOptionalString(raw.placeId || raw.cid) || "";
    const address =
      coerceOptionalString(raw.address) ||
      [raw.street, raw.city, raw.state, raw.postalCode].filter(Boolean).join(", ") ||
      "";
    const mapsUrl = isSafePublicHttpUrl(coerceOptionalString(raw.url) || "")
      ? coerceOptionalString(raw.url)
      : null;

    const dedupKey = placeId || `${name.toLowerCase()}::${address.toLowerCase()}`;
    if (seen.has(dedupKey)) continue;
    seen.add(dedupKey);

    const category =
      coerceOptionalString(raw.categoryName) ||
      (Array.isArray(raw.categories) ? coerceOptionalString(raw.categories[0]) : "") ||
      "Business";
    const rating = coerceOptionalNumber(raw.totalScore ?? raw.rating);
    const reviewCount = coerceOptionalNumber(raw.reviewsCount ?? raw.reviews);
    const phone = coerceOptionalString(raw.phone || raw.phoneUnformatted) || null;
    const website = isSafePublicHttpUrl(coerceOptionalString(raw.website) || "")
      ? coerceOptionalString(raw.website)
      : null;
    const openingHours = Array.isArray(raw.openingHours)
      ? raw.openingHours.map((h) => (h?.day && h?.hours ? `${h.day}: ${h.hours}` : coerceOptionalString(h))).filter(Boolean)
      : [];

    const structured = {
      place_id: placeId,
      business_name: name,
      category,
      categories: Array.isArray(raw.categories) ? raw.categories : [category],
      address,
      city: coerceOptionalString(raw.city) || null,
      state: coerceOptionalString(raw.state) || null,
      phone,
      website,
      rating,
      review_count: reviewCount,
      opening_hours: openingHours,
      maps_url: mapsUrl,
      coordinates:
        raw.location && typeof raw.location === "object"
          ? { lat: coerceOptionalNumber(raw.location.lat), lng: coerceOptionalNumber(raw.location.lng) }
          : null,
      temporarily_closed: Boolean(raw.temporarilyClosed),
      live_booking_inventory_supported: false
    };

    const score = (rating || 0) * 10 + Math.min(50, Math.log10((reviewCount || 0) + 1) * 10);
    results.push(
      normalizeToCommonSearchResult({
        query,
        intent,
        actorId: "compass/crawler-google-places",
        title: name,
        description: [category, address, rating ? `${rating}/5 (${reviewCount || 0} reviews)` : ""]
          .filter(Boolean)
          .join(" · "),
        sourceUrl: mapsUrl || website,
        retrievedAt,
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
        rawReferenceId,
        structuredFields: structured,
        score
      })
    );
  }

  return results.sort((a, b) => b.score - a.score);
}

/**
 * Actor 2: scrape.badger/google-news-scraper
 */
export function normalizeGoogleNewsItems(
  rawItems = [],
  {
    query = "",
    intent = "NEWS_SEARCH",
    rawReferenceId = null,
    retrievedAt = new Date().toISOString()
  } = {}
) {
  const articles = [];
  const seenUrls = new Set();
  const seenTitles = new Set();

  for (const raw of Array.isArray(rawItems) ? rawItems : []) {
    if (!raw || typeof raw !== "object") continue;
    const headline = coerceOptionalString(raw.title || raw.headline);
    const articleUrl = coerceOptionalString(raw.link || raw.url);
    if (!headline || !articleUrl || !isSafePublicHttpUrl(articleUrl)) continue;

    const urlKey = articleUrl.split("?")[0].toLowerCase();
    const titleKey = headline.toLowerCase().replace(/[^a-z0-9]+/g, " ").trim();
    if (seenUrls.has(urlKey) || seenTitles.has(titleKey)) continue;
    seenUrls.add(urlKey);
    seenTitles.add(titleKey);

    const publisher =
      extractNamedString(raw.source) ||
      coerceOptionalString(raw.publisher) ||
      "Unknown publisher";
    const publishedAt = coerceOptionalString(raw.published_at || raw.publishedAt || raw.date) || null;
    const description = coerceOptionalString(raw.snippet || raw.description) || "";
    const imageUrl = isSafePublicHttpUrl(coerceOptionalString(raw.thumbnail || raw.imageUrl) || "")
      ? coerceOptionalString(raw.thumbnail || raw.imageUrl)
      : null;
    const topic = coerceOptionalString(raw.topic) || null;

    const pubMs = publishedAt ? Date.parse(publishedAt) : NaN;
    const recencyScore = Number.isFinite(pubMs)
      ? Math.max(0, 100 - (Date.parse(retrievedAt) - pubMs) / (1000 * 60 * 60 * 6))
      : 10;
    const trustBonus = TRUSTWORTHY_NEWS_SOURCES.has(publisher.toLowerCase()) ? 35 : 0;

    articles.push(
      normalizeToCommonSearchResult({
        query: coerceOptionalString(raw.search_query || query) || "",
        intent,
        actorId: "scrape.badger/google-news-scraper",
        title: headline,
        description,
        sourceUrl: articleUrl,
        retrievedAt,
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
        rawReferenceId,
        structuredFields: {
          headline,
          description,
          publisher,
          published_at: publishedAt,
          article_url: articleUrl,
          image_url: imageUrl,
          topic,
          search_query: query,
          is_trustworthy_publisher: trustBonus > 0
        },
        score: recencyScore + trustBonus
      })
    );
  }

  return articles.sort((a, b) => b.score - a.score);
}

/**
 * Actor 3: junglee/free-amazon-product-scraper
 */
export function normalizeAmazonJungleeItems(
  rawItems = [],
  {
    query = "",
    intent = "AMAZON_PRODUCT_SEARCH",
    rawReferenceId = null,
    fallbackSearchUrl = null,
    retrievedAt = new Date().toISOString(),
    dataFreshness = "LIVE"
  } = {}
) {
  const products = [];
  const seen = new Set();

  for (const raw of Array.isArray(rawItems) ? rawItems : []) {
    if (!raw || typeof raw !== "object") continue;
    const title = coerceOptionalString(raw.title || raw.productTitle || raw.name);
    if (!title) continue;

    const asin = coerceOptionalString(raw.asin || raw.originalAsin) || "";
    const url = pickSafeUrl(
      raw,
      asin ? `https://www.amazon.in/dp/${encodeURIComponent(asin)}` : fallbackSearchUrl
    );
    const dedupKey = asin || (url ? url.toLowerCase() : title.toLowerCase());
    if (seen.has(dedupKey)) continue;
    seen.add(dedupKey);

    const sellingPrice = parsePriceNumber(raw.price);
    const mrp = parsePriceNumber(raw.listPrice ?? raw.mrp);
    const currency =
      coerceOptionalString(raw.price?.currency || raw.listPrice?.currency || raw.currency) ||
      "INR";
    const discountPercent = parseDiscountPercent(raw.discount, sellingPrice, mrp);
    const brand = extractNamedString(raw.brand) || null;
    const attrs = parseProductVariantAttributes(title);

    const variantParts = [];
    if (Array.isArray(raw.variantAttributes)) {
      for (const va of raw.variantAttributes) {
        if (va?.name && va?.value) variantParts.push(`${va.name}: ${va.value}`);
      }
    } else if (raw.attributesMapped && typeof raw.attributesMapped === "object") {
      for (const [k, v] of Object.entries(raw.attributesMapped).slice(0, 4)) {
        if (v) variantParts.push(`${k}: ${v}`);
      }
    }
    const variantStr =
      variantParts.join(" · ") ||
      [attrs.ramLabel, attrs.storageLabel, attrs.color].filter(Boolean).join(" · ") ||
      "";
    const model =
      coerceOptionalString(raw.attributesMapped?.["Model Name"] || raw.attributesMapped?.Model) ||
      (attrs.modelCodes?.[0] ? attrs.modelCodes[0].toUpperCase() : "");

    const priceAvailable = sellingPrice !== null && sellingPrice > 0;
    const availability = !priceAvailable
      ? "Price Unavailable"
      : raw.inStock === false
        ? "Out of Stock"
        : coerceOptionalString(raw.inStockText) || "In Stock";
    const rating = coerceOptionalNumber(raw.stars ?? raw.rating);
    const reviewCount = coerceOptionalNumber(raw.reviewsCount ?? raw.reviewCount);
    const imageUrl =
      pickFirstImageUrl({
        thumbnailUrl: raw.thumbnailImage,
        images: raw.highResolutionImages
      }) || pickFirstImageUrl(raw);
    const deliveryFee = parsePriceNumber(raw.shippingPrice);
    const merchant = extractNamedString(raw.seller) || brand || "Amazon India";

    const schemaProduct = normalizeToCommonProductSchema({
      platform: "Amazon India",
      productId: asin,
      productName: title,
      brand,
      model,
      variant: variantStr,
      quantity: attrs.quantityLabel || "",
      mrp,
      sellingPrice,
      discount: discountPercent !== null ? `${discountPercent}% off` : null,
      currency,
      availability,
      rating,
      reviewCount,
      productUrl: url || "",
      imageUrl: imageUrl || "",
      source: "junglee/free-amazon-product-scraper",
      collectedAt: retrievedAt,
      priceVerified: priceAvailable,
      priceType: priceAvailable ? PRICE_TYPES.VERIFIED_LIVE : PRICE_TYPES.UNAVAILABLE
    });

    products.push({
      platform: "Amazon India",
      productId: asin || null,
      asin: asin || null,
      productName: title,
      brand,
      model: model || null,
      quantity: attrs.quantityLabel,
      variant: variantStr || null,
      productPrice: priceAvailable ? sellingPrice : null,
      mrp,
      discount: discountPercent !== null ? `${discountPercent}% off` : null,
      discountPercent,
      deliveryFee,
      currency,
      availability,
      rating,
      reviewCount,
      merchant,
      deliveryEstimate: coerceOptionalString(raw.fastestDelivery || raw.delivery) || null,
      imageUrl,
      productUrl: url,
      lastCheckedAt: retrievedAt,
      verificationStatus: priceAvailable
        ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED
        : DATA_VERIFICATION_STATUS.UNAVAILABLE,
      priceType: schemaProduct.price_type,
      priceVerified: schemaProduct.price_verified,
      productSchema: schemaProduct,
      commonResult: normalizeToCommonSearchResult({
        query,
        intent,
        actorId: "junglee/free-amazon-product-scraper",
        title,
        description: [
          priceAvailable ? `${currency} ${sellingPrice}` : "Price Unavailable",
          availability,
          rating ? `${rating}★ (${reviewCount || 0})` : ""
        ]
          .filter(Boolean)
          .join(" · "),
        sourceUrl: url,
        retrievedAt,
        verificationStatus: priceAvailable
          ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED
          : DATA_VERIFICATION_STATUS.UNAVAILABLE,
        rawReferenceId,
        structuredFields: schemaProduct,
        score: (priceAvailable ? 50 : 0) + (rating || 0) * 5
      }),
      normalized: buildCommonRecord({
        platform: "Amazon India",
        itemName: title,
        price: priceAvailable ? sellingPrice : null,
        currency,
        originalPrice: mrp,
        discountPercent,
        availability,
        location: "India",
        date: retrievedAt.slice(0, 10),
        details: {
          asin,
          brand,
          model,
          variant: variantStr || null,
          quantity: attrs.quantityLabel,
          rating,
          reviewCount,
          merchant,
          imageUrl,
          deliveryFee
        },
        sourceUrl: url,
        retrievedAt,
        dataFreshness
      })
    });
  }

  return products;
}

/**
 * Actor 4: e-commerce/food-delivery-scraper
 */
export function normalizeFoodDeliveryActorItems(
  rawItems = [],
  {
    query = "",
    location = "",
    intent = "FOOD_DELIVERY_SEARCH",
    rawReferenceId = null,
    retrievedAt = new Date().toISOString()
  } = {}
) {
  const records = [];
  for (const raw of Array.isArray(rawItems) ? rawItems : []) {
    if (!raw || typeof raw !== "object") continue;
    const title = coerceOptionalString(raw.title || raw.name);
    if (!title) continue;

    const offers = raw.offers && typeof raw.offers === "object" ? raw.offers : {};
    const additional =
      raw.additionalDetails && typeof raw.additionalDetails === "object" ? raw.additionalDetails : {};
    const price = parsePriceNumber(offers.price ?? raw.price);
    const currency = coerceOptionalString(offers.priceCurrency || raw.currency) || "INR";
    const restaurant =
      coerceOptionalString(raw.brand || additional.restaurantName || additional.sellerName) || title;
    const rating = coerceOptionalNumber(additional.rating ?? raw.rating);
    const deliveryTime = coerceOptionalString(
      additional.deliveryTime || additional.eta || additional.sla
    );
    const availability = coerceOptionalString(offers.availability || raw.availability) ||
      (price !== null ? "Available" : "Check platform");
    const url = pickSafeUrl(raw, null);
    const imageUrl = pickFirstImageUrl(raw);
    const marketplace =
      url && /swiggy\.com/i.test(url)
        ? "Swiggy"
        : url && /zomato\.com/i.test(url)
          ? "Zomato"
          : url && /ubereats\.com/i.test(url)
            ? "Uber Eats"
            : "Food Delivery";

    const structured = {
      marketplace,
      title,
      restaurant,
      description: coerceOptionalString(raw.description) || "",
      price,
      currency,
      rating,
      delivery_time: deliveryTime || null,
      availability,
      location: location || null,
      image_url: imageUrl,
      url
    };

    records.push({
      platform: marketplace,
      name: title,
      restaurant,
      price,
      currency,
      rating,
      deliveryTime: deliveryTime || null,
      availability,
      url,
      imageUrl,
      verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
      commonResult: normalizeToCommonSearchResult({
        query,
        intent,
        actorId: "e-commerce/food-delivery-scraper",
        title,
        description: [
          restaurant !== title ? restaurant : "",
          price !== null ? `₹${price}` : "",
          rating ? `${rating}★` : "",
          deliveryTime || ""
        ]
          .filter(Boolean)
          .join(" · "),
        sourceUrl: url,
        retrievedAt,
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
        rawReferenceId,
        structuredFields: structured,
        score: (rating || 3) * 10 + (price !== null ? 15 : 0)
      })
    });
  }
  return records;
}

/**
 * Actor 5: apify/google-search-scraper
 */
export function normalizeGoogleSearchItems(
  rawItems = [],
  {
    query = "",
    intent = "WEB_SEARCH",
    rawReferenceId = null,
    retrievedAt = new Date().toISOString()
  } = {}
) {
  const results = [];
  const seenUrls = new Set();

  const pushOrganic = (r, searchTerm = query) => {
    if (!r || typeof r !== "object") return;
    const title = coerceOptionalString(r.title);
    const url = coerceOptionalString(r.url || r.link);
    if (!title || !url || !isSafePublicHttpUrl(url)) return;

    const dedup = url.split("#")[0].toLowerCase();
    if (seenUrls.has(dedup)) return;
    seenUrls.add(dedup);

    const snippet = coerceOptionalString(r.description || r.snippet) || "";
    const displayedDomain = (() => {
      try {
        return new URL(url).hostname.replace(/^www\./, "");
      } catch {
        return coerceOptionalString(r.displayedUrl) || "";
      }
    })();
    const position = coerceOptionalNumber(r.position) ?? results.length + 1;
    const snippetPriceMatch = snippet.match(/(?:₹|Rs\.?|INR)\s*([\d,]+(?:\.\d+)?)/i);
    const snippetPrice = snippetPriceMatch
      ? parsePriceNumber(snippetPriceMatch[1])
      : null;

    const isOfficial = /\.(?:gov\.in|nic\.in|edu\.in|ac\.in|org)$/i.test(displayedDomain);

    results.push(
      normalizeToCommonSearchResult({
        query: searchTerm || query,
        intent,
        actorId: "apify/google-search-scraper",
        title,
        description: snippet,
        sourceUrl: url,
        retrievedAt,
        verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
        rawReferenceId,
        structuredFields: {
          search_query: searchTerm || query,
          title,
          url,
          description: snippet,
          displayed_domain: displayedDomain,
          position,
          date: coerceOptionalString(r.date) || null,
          snippet_price: snippetPrice,
          price_type: snippetPrice !== null ? PRICE_TYPES.SEARCH_SNIPPET : PRICE_TYPES.UNAVAILABLE,
          price_verified: false,
          is_official_domain: isOfficial
        },
        score: Math.max(1, 50 - position) + (isOfficial ? 20 : 0)
      })
    );
  };

  for (const item of Array.isArray(rawItems) ? rawItems : []) {
    if (!item || typeof item !== "object") continue;
    const term = coerceOptionalString(item.searchQuery?.term || item.query) || query;
    if (Array.isArray(item.organicResults)) {
      for (const org of item.organicResults) {
        pushOrganic(org, term);
      }
    } else if (item.title && (item.url || item.link)) {
      pushOrganic(item, term);
    }
  }

  return results;
}

/**
 * Actor 6: streamers/youtube-scraper
 */
export function normalizeYouTubeItems(
  rawItems = [],
  {
    query = "",
    intent = "YOUTUBE_SEARCH",
    rawReferenceId = null,
    retrievedAt = new Date().toISOString()
  } = {}
) {
  const videos = [];
  const seen = new Set();

  for (const raw of Array.isArray(rawItems) ? rawItems : []) {
    if (!raw || typeof raw !== "object") continue;
    const title = coerceOptionalString(raw.title);
    const videoUrl = coerceOptionalString(raw.url) ||
      (coerceOptionalString(raw.id) ? `https://www.youtube.com/watch?v=${encodeURIComponent(raw.id)}` : "");
    if (!title || !videoUrl || !isSafePublicHttpUrl(videoUrl)) continue;

    const vid = coerceOptionalString(raw.id) || videoUrl.toLowerCase();
    if (seen.has(vid)) continue;
    seen.add(vid);

    const channelName = coerceOptionalString(raw.channelName || raw.channelUsername) || "Unknown channel";
    const channelUrl = isSafePublicHttpUrl(coerceOptionalString(raw.channelUrl) || "")
      ? coerceOptionalString(raw.channelUrl)
      : null;
    const publishedAt = coerceOptionalString(raw.date || raw.publishedAt) || null;
    const duration = coerceOptionalString(raw.duration) || null;
    const viewCount = coerceOptionalNumber(raw.viewCount);
    const thumbnailUrl = isSafePublicHttpUrl(coerceOptionalString(raw.thumbnailUrl) || "")
      ? coerceOptionalString(raw.thumbnailUrl)
      : null;
    const description = coerceOptionalString(raw.text || raw.description) || "";

    // Never claim a transcript exists unless subtitles or transcription text/URL was actually retrieved
    const hasSubtitlesArray = Array.isArray(raw.subtitles) && raw.subtitles.length > 0;
    const hasTranscriptText = Boolean(coerceOptionalString(raw.transcript || raw.subtitlesText));
    const transcriptionUrl = isSafePublicHttpUrl(coerceOptionalString(raw.transcriptionUrl) || "")
      ? coerceOptionalString(raw.transcriptionUrl)
      : null;
    const hasTranscript = hasSubtitlesArray || hasTranscriptText || Boolean(transcriptionUrl);

    videos.push(
      normalizeToCommonSearchResult({
        query,
        intent,
        actorId: "streamers/youtube-scraper",
        title,
        description: description.slice(0, 350),
        sourceUrl: videoUrl,
        retrievedAt,
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
        rawReferenceId,
        structuredFields: {
          video_id: coerceOptionalString(raw.id) || "",
          title,
          channel_name: channelName,
          channel_url: channelUrl,
          video_url: videoUrl,
          description: description.slice(0, 500),
          published_at: publishedAt,
          duration,
          view_count: viewCount,
          likes: coerceOptionalNumber(raw.likes),
          comments_count: coerceOptionalNumber(raw.commentsCount),
          thumbnail_url: thumbnailUrl,
          has_transcript: hasTranscript,
          ...(hasSubtitlesArray ? { subtitles: raw.subtitles.slice(0, 3) } : {}),
          ...(transcriptionUrl ? { transcription_url: transcriptionUrl } : {})
        },
        score: Math.min(80, Math.log10((viewCount || 0) + 10) * 12)
      })
    );
  }

  return videos;
}

/**
 * Actor 7: apify/gemini-search-scraper
 */
export function normalizeGeminiSearchItems(
  rawItems = [],
  {
    query = "",
    intent = "AI_RESEARCH",
    rawReferenceId = null,
    retrievedAt = new Date().toISOString()
  } = {}
) {
  const results = [];
  for (const raw of Array.isArray(rawItems) ? rawItems : []) {
    if (!raw || typeof raw !== "object") continue;
    const answerText = coerceOptionalString(raw.text || raw.answer);
    if (!answerText) continue;

    const sources = (Array.isArray(raw.sources) ? raw.sources : [])
      .map((s) => ({
        id: s?.id ?? null,
        title: coerceOptionalString(s?.title) || "",
        url: isSafePublicHttpUrl(coerceOptionalString(s?.url) || "") ? coerceOptionalString(s.url) : null,
        description: coerceOptionalString(s?.description) || "",
        section: coerceOptionalString(s?.section) || null
      }))
      .filter((s) => s.url || s.title);

    results.push(
      normalizeToCommonSearchResult({
        query: coerceOptionalString(raw.query || query) || "",
        intent,
        actorId: "apify/gemini-search-scraper",
        title: `Gemini Research: ${coerceOptionalString(raw.query || query)}`,
        description: answerText,
        sourceUrl: sources[0]?.url || null,
        retrievedAt,
        verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
        rawReferenceId,
        structuredFields: {
          submitted_query: coerceOptionalString(raw.query || query) || "",
          gemini_answer: answerText,
          sources,
          is_authoritative: false,
          requires_primary_verification_for_live_claims: true
        },
        score: 40 + sources.length * 5
      })
    );
  }
  return results;
}

/**
 * Actor 8: hyperbach/ai-search-answers
 */
export function normalizeAiSearchAnswersItems(
  rawItems = [],
  {
    query = "",
    intent = "AI_SEARCH_ANSWERS",
    rawReferenceId = null,
    retrievedAt = new Date().toISOString()
  } = {}
) {
  const results = [];
  for (const raw of Array.isArray(rawItems) ? rawItems : []) {
    if (!raw || typeof raw !== "object") continue;
    const status = String(raw.status || "").toLowerCase();
    const answerMarkdown = coerceOptionalString(raw.answer_markdown || raw.answer);
    if (status && status !== "answered" && !answerMarkdown) continue;
    if (!answerMarkdown) continue;

    const engine = coerceOptionalString(raw.engine_label || raw.engine) || "AI Engine";
    const sources = (Array.isArray(raw.sources) ? raw.sources : [])
      .map((s) => ({
        title: coerceOptionalString(s?.title) || coerceOptionalString(s?.source_name) || "",
        url: isSafePublicHttpUrl(coerceOptionalString(s?.url) || "") ? coerceOptionalString(s.url) : null,
        domain: coerceOptionalString(s?.domain) || "",
        snippet: coerceOptionalString(s?.snippet) || "",
        publication_date: coerceOptionalString(s?.publication_date) || null
      }))
      .filter((s) => s.url || s.title);

    const checkUrl = isSafePublicHttpUrl(coerceOptionalString(raw.check_url) || "")
      ? coerceOptionalString(raw.check_url)
      : null;

    results.push(
      normalizeToCommonSearchResult({
        query: coerceOptionalString(raw.query || query) || "",
        intent,
        actorId: "hyperbach/ai-search-answers",
        title: `${engine} Answer: ${coerceOptionalString(raw.query || query)}`,
        description: answerMarkdown,
        sourceUrl: sources[0]?.url || checkUrl,
        retrievedAt: coerceOptionalString(raw.answered_at || raw.scraped_at) || retrievedAt,
        verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
        rawReferenceId,
        structuredFields: {
          status: status || "answered",
          engine,
          answer_markdown: answerMarkdown,
          sources,
          check_url: checkUrl,
          answered_at: coerceOptionalString(raw.answered_at) || null,
          is_authoritative: false
        },
        score: 35 + sources.length * 4
      })
    );
  }
  return results;
}
