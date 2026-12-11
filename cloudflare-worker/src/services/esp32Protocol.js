/**
 * Standard display protocol for the physical LoveBot ESP32-S3 robot.
 *
 * One consistent JSON shape for every response type (general chat, grocery,
 * food, electronics, fashion, movies, buses, trains, bookings, reminders):
 *
 * {
 *   "type": "product_results",          // snake_case category
 *   "status": "success" | "empty" | "error" | "loading",
 *   "title": "Available Products",
 *   "requestId": "abc123",
 *   "results": [{ "name": "...", "price": "₹499", "platform": "Amazon",
 *                 "availability": "Available", "detail": "..." }],
 *   "pagination": { "page": 0, "totalPages": 2, "hasMore": true, "nextPage": 1 },
 *   "speech": "I found one product for you.",
 *   "expression": "happy"               // happy|listening|thinking|speaking|idle|sad
 * }
 *
 * Only display-required fields are sent (never HTML, cookies, credentials
 * or session tokens). Strings are truncated for the 320x480 TFT + PSRAM.
 * The Android app mirrors this builder (Esp32DisplayProtocol.kt); the
 * firmware (both sketches) renders exactly this shape.
 */

const MAX_NAME_CHARS = 64;
const MAX_DETAIL_CHARS = 80;
const MAX_PRICE_CHARS = 20;
const MAX_RESULTS = 12;
export const DISPLAY_PAGE_SIZE = 4;

function cleanText(value, maxChars) {
  if (value === null || value === undefined) return null;
  const text = String(value).replace(/[\u0000-\u001f\u007f]+/g, " ").replace(/\s+/g, " ").trim();
  if (!text) return null;
  return text.length > maxChars ? `${text.slice(0, maxChars - 1)}…` : text;
}

export function formatDisplayPrice(value) {
  if (value === null || value === undefined || value === "") return null;
  if (typeof value === "string") {
    const cleaned = cleanText(value, MAX_PRICE_CHARS);
    if (!cleaned) return null;
    return cleaned.startsWith("₹") ? cleaned : `₹${cleaned}`;
  }
  const num = Number(value);
  if (!Number.isFinite(num) || num <= 0) return null;
  return `₹${Number.isInteger(num) ? String(num) : num.toFixed(2)}`;
}

function cleanResult(raw) {
  if (!raw || typeof raw !== "object") return null;
  const name = cleanText(raw.name, MAX_NAME_CHARS);
  if (!name) return null;
  const result = { name };
  const price = raw.price === null || raw.price === undefined ? null : formatDisplayPrice(raw.price) || cleanText(raw.price, MAX_PRICE_CHARS);
  if (price) result.price = price;
  const platform = cleanText(raw.platform, 32);
  if (platform) result.platform = platform;
  const availability = cleanText(raw.availability, 40);
  if (availability) result.availability = availability;
  const detail = cleanText(raw.detail, MAX_DETAIL_CHARS);
  if (detail) result.detail = detail;
  return result;
}

export function paginateResults(results = [], page = 0, pageSize = DISPLAY_PAGE_SIZE) {
  const all = (Array.isArray(results) ? results : []).map(cleanResult).filter(Boolean).slice(0, MAX_RESULTS);
  const totalPages = Math.max(1, Math.ceil(all.length / pageSize));
  const safePage = Math.min(Math.max(0, Number(page) || 0), totalPages - 1);
  return {
    results: all.slice(safePage * pageSize, safePage * pageSize + pageSize),
    totalResults: all.length,
    pagination: {
      page: safePage,
      totalPages,
      hasMore: safePage < totalPages - 1,
      ...(safePage < totalPages - 1 ? { nextPage: safePage + 1 } : {})
    }
  };
}

export function buildDisplayMessage({
  requestId = "",
  type = "general",
  title = "LoveBot",
  results = [],
  speech = "",
  expression = "happy",
  status = null,
  page = 0
} = {}) {
  // Send up to MAX_RESULTS; the ESP32 firmware paginates 4-per-screen locally
  // (GET /display/next|prev), so pagination metadata uses DISPLAY_PAGE_SIZE.
  const { results: pageResults, totalResults } = paginateResults(results, 0, MAX_RESULTS);
  const totalPages = Math.max(1, Math.ceil(totalResults / DISPLAY_PAGE_SIZE));
  const pagination = {
    page: 0,
    totalPages,
    hasMore: totalPages > 1,
    ...(totalPages > 1 ? { nextPage: 1 } : {})
  };
  const resolvedStatus =
    status || (totalResults === 0 && type !== "general" ? "empty" : "success");
  return {
    type,
    status: resolvedStatus,
    title: cleanText(title, 48) || "LoveBot",
    requestId: cleanText(requestId, 40) || "",
    results: pageResults,
    ...(totalResults > pageResults.length || pagination.totalPages > 1 ? { pagination } : {}),
    speech: cleanText(speech, 240) || "",
    expression: cleanText(expression, 16) || "idle"
  };
}

export function buildErrorDisplay({ requestId = "", error = "Something went wrong", speech = "" } = {}) {
  return {
    type: "error",
    status: "error",
    title: "Error",
    requestId: cleanText(requestId, 40) || "",
    results: [],
    speech: cleanText(speech || error, 240) || "Something went wrong",
    expression: "sad",
    error: cleanText(error, 120) || "error"
  };
}

function availabilityOf(item) {
  return item?.availability || item?.availabilityStatus || item?.stock || null;
}

function detailOf(...parts) {
  const joined = parts.map((p) => cleanText(p, MAX_DETAIL_CHARS)).filter(Boolean).join(" • ");
  return joined || null;
}

/**
 * Map an existing richPayload (chat tools) onto the standard display
 * protocol. Priority mirrors the Android cards: price comparison first,
 * then restaurants, movies/theatres/showtimes, trains, buses, booking.
 * Returns null when there is nothing visual to show.
 */
export function buildDisplayFromRichPayload(richPayload, { speech = "", expression = "speaking", requestId = "", page = 0 } = {}) {
  if (!richPayload || typeof richPayload !== "object") return null;

  if (richPayload.cartSummary && Array.isArray(richPayload.cartSummary.items) && richPayload.cartSummary.items.length > 0) {
    return buildDisplayMessage({
      requestId,
      type: "cart_summary",
      title: "Cart Summary",
      expression: "happy",
      speech,
      page,
      results: richPayload.cartSummary.items.map((item) => ({
        name: item.name,
        price: item.price ?? null,
        platform: item.platform || null,
        availability: richPayload.cartSummary.totalText || null,
        detail: richPayload.cartSummary.totalText || null
      }))
    });
  }

  if (richPayload.busSeatMap && Array.isArray(richPayload.busSeatMap.seats) && richPayload.busSeatMap.seats.length > 0) {
    return buildDisplayMessage({
      requestId,
      type: "seat_layout",
      title: "Select Seats",
      expression: "happy",
      speech,
      page,
      results: richPayload.busSeatMap.seats
        .filter((s) => s.status === "AVAILABLE")
        .slice(0, 12)
        .map((s) => ({
          name: `Seat ${s.seatNumber}`,
          price: s.fare ?? null,
          platform: "redBus",
          availability: s.ladiesSeat ? "Ladies" : "Available",
          detail: detailOf(s.deck === "UPPER" ? "Upper deck" : "Lower deck", s.isSleeper ? "Sleeper" : "Seater")
        }))
    });
  }

  if (
    richPayload.bookings &&
    Array.isArray(richPayload.bookings.items) &&
    richPayload.bookings.items.length > 0
  ) {
    return buildDisplayMessage({
      requestId,
      type: "bookings",
      title: `Bookings${richPayload.bookings.platform ? ` • ${richPayload.bookings.platform}` : ""}`,
      expression: "happy",
      speech,
      page,
      results: richPayload.bookings.items.map((b) => ({
        name: b.title || b.ref || "Booking",
        price: null,
        platform: richPayload.bookings.platform || null,
        availability: b.status || null,
        detail: b.ref || null
      }))
    });
  }

  if (richPayload.movieSeatMap && Array.isArray(richPayload.movieSeatMap.seats) && richPayload.movieSeatMap.seats.length > 0) {
    const seatMap = richPayload.movieSeatMap;
    return buildDisplayMessage({
      requestId,
      type: "seat_layout",
      title: seatMap.movieName ? `Seats • ${seatMap.movieName}` : "Select Seats",
      expression: "happy",
      speech,
      page,
      results: seatMap.seats
        .filter((s) => s.status === "AVAILABLE")
        .slice(0, 12)
        .map((s) => ({
          name: `Seat ${s.seatNumber}`,
          price: s.price ?? null,
          platform: seatMap.theatreName || "District",
          availability: s.category || "Available",
          detail: detailOf(seatMap.showtime, s.category)
        }))
    });
  }

  if (
    richPayload.reviews &&
    (Array.isArray(richPayload.reviews.positives) || Array.isArray(richPayload.reviews.negatives))
  ) {
    const all = [
      ...(richPayload.reviews.positives || []).map((r) => ({ r, label: "Positive" })),
      ...(richPayload.reviews.negatives || []).map((r) => ({ r, label: "Negative" }))
    ];
    if (all.length > 0) {
      return buildDisplayMessage({
        requestId,
        type: "product_reviews",
        title: `Reviews${richPayload.reviews.platform ? ` • ${richPayload.reviews.platform}` : ""}`,
        expression: "happy",
        speech,
        page,
        results: all.map(({ r, label }) => ({
          name: r.title || String(r.text || "").slice(0, 48) || "Review",
          price: null,
          platform: richPayload.reviews.platform || null,
          availability: r.rating ? `★${r.rating} ${label}` : label,
          detail: r.text || null
        }))
      });
    }
  }

  const comparison = richPayload.priceComparison;
  if (comparison && Array.isArray(comparison.items) && comparison.items.length > 0) {
    const isQuickCommerce = (comparison.domain || "") === "quick_commerce";
    return buildDisplayMessage({
      requestId,
      type: isQuickCommerce ? "product_results" : "shopping_results",
      title: isQuickCommerce ? "Grocery Prices" : "Shopping Results",
      expression,
      speech,
      page,
      results: comparison.items.map((item) => ({
        name: item.productName || item.name,
        price: item.productPrice ?? item.price ?? null,
        platform: item.platform,
        availability: availabilityOf(item),
        detail: detailOf(item.quantity, item.variant, item.deliveryEstimate)
      }))
    });
  }

  if (Array.isArray(richPayload.restaurants) && richPayload.restaurants.length > 0) {
    return buildDisplayMessage({
      requestId,
      type: "food_results",
      title: "Food Options",
      expression,
      speech,
      page,
      results: richPayload.restaurants.map((r) => ({
        name: r.name,
        price: r.price ?? r.costForTwo ?? null,
        platform: r.platform || "Zomato",
        availability: r.rating ? `★${r.rating}` : null,
        detail: detailOf(r.cuisine, r.locality || r.area)
      }))
    });
  }

  const showtimesByTheatre = new Map();
  if (Array.isArray(richPayload.showtimes)) {
    for (const s of richPayload.showtimes) {
      const key = String(s.theatreId || s.theatreName || "theatre");
      if (!showtimesByTheatre.has(key)) showtimesByTheatre.set(key, []);
      showtimesByTheatre.get(key).push(s.showtime || s.time || "");
    }
  }
  if (Array.isArray(richPayload.theatres) && richPayload.theatres.length > 0) {
    return buildDisplayMessage({
      requestId,
      type: "movie_results",
      title: "Theatres & Shows",
      expression,
      speech,
      page,
      results: richPayload.theatres.map((t) => {
        const own = (t.showtimes || []).filter(Boolean);
        const extra = showtimesByTheatre.get(String(t.theatreId || t.name)) || [];
        const all = [...own, ...extra.filter((x) => x && !own.includes(x))];
        return {
          name: t.name,
          price: t.startingPrice ?? null,
          platform: t.chain || "Cinema",
          availability: all.length ? all.slice(0, 4).join(", ") : null,
          detail: detailOf(t.locality || t.city, t.movieName)
        };
      })
    });
  }
  if (Array.isArray(richPayload.movies) && richPayload.movies.length > 0) {
    return buildDisplayMessage({
      requestId,
      type: "movie_results",
      title: "Movies",
      expression,
      speech,
      page,
      results: richPayload.movies.map((m) => ({
        name: m.title || m.name,
        price: m.startingPrice ?? null,
        platform: m.theatreChain || "Cinema",
        availability: m.showDate || null,
        detail: detailOf(m.language, m.format, m.ageRating)
      }))
    });
  }

  if (Array.isArray(richPayload.trains) && richPayload.trains.length > 0) {
    return buildDisplayMessage({
      requestId,
      type: "train_results",
      title: "Trains",
      expression,
      speech,
      page,
      results: richPayload.trains.map((t) => ({
        name: detailOf(t.trainNumber, t.trainName),
        price: t.fareRange || t.fare || null,
        platform: "IRCTC",
        availability: availabilityOf(t),
        detail: detailOf(
          t.departureTime && t.arrivalTime ? `${t.departureTime} → ${t.arrivalTime}` : t.departureTime,
          Array.isArray(t.availableClasses) ? t.availableClasses.join("/") : null,
          t.duration
        )
      }))
    });
  }

  if (Array.isArray(richPayload.buses) && richPayload.buses.length > 0) {
    return buildDisplayMessage({
      requestId,
      type: "bus_results",
      title: "Buses",
      expression,
      speech,
      page,
      results: richPayload.buses.map((b) => ({
        name: detailOf(b.operator, b.busType),
        price: b.fare ?? b.finalPayableFare ?? null,
        platform: "redBus",
        availability:
          typeof b.availableSeats === "number" ? `${b.availableSeats} seats` : availabilityOf(b),
        detail: detailOf(
          b.departureTime && b.arrivalTime ? `${b.departureTime} → ${b.arrivalTime}` : b.departureTime,
          b.duration,
          b.boardingPoint && b.boardingPoint !== b.fromCity ? `Board: ${b.boardingPoint}` : null
        )
      }))
    });
  }

  if (richPayload.bookingSummary) {
    const b = richPayload.bookingSummary;
    return buildDisplayMessage({
      requestId,
      type: "booking_confirmation",
      title: "Booking",
      expression: "happy",
      speech,
      page,
      results: [
        {
          name: detailOf(b.movieName || b.trainName || b.operator || b.restaurantName, b.title) || "Booking",
          price: b.totalAmount ?? b.fare ?? b.ticketPrice ?? null,
          platform: b.provider || b.platform || null,
          availability: b.status || b.bookingState || null,
          detail: detailOf(b.dateReadable || b.date, b.showtime || b.departureTime, b.seats || b.trainNumber)
        }
      ]
    });
  }

  return null;
}
