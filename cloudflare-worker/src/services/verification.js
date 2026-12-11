import { coerceOptionalString } from "../utils.js";

export const DATA_VERIFICATION_STATUS = Object.freeze({
  LIVE_VERIFIED: "LIVE_VERIFIED",
  PROVIDER_REPORTED: "PROVIDER_REPORTED",
  ESTIMATED: "ESTIMATED",
  UNAVAILABLE: "UNAVAILABLE",
  STALE: "STALE",
  MOCK_TEST_DATA: "MOCK_TEST_DATA"
});

export const BOOKING_STATES = Object.freeze({
  SEARCHING: "SEARCHING",
  RESULTS_AVAILABLE: "RESULTS_AVAILABLE",
  SELECTION_MADE: "SELECTION_MADE",
  AVAILABILITY_RECHECKED: "AVAILABILITY_RECHECKED",
  AWAITING_USER_CONFIRMATION: "AWAITING_USER_CONFIRMATION",
  OPENING_PROVIDER: "OPENING_PROVIDER",
  USER_COMPLETING_CHECKOUT: "USER_COMPLETING_CHECKOUT",
  BOOKING_NOT_VERIFIED: "BOOKING_NOT_VERIFIED",
  BOOKING_CONFIRMED: "BOOKING_CONFIRMED"
});

const MONTH_MAP = {
  jan: 1,
  january: 1,
  feb: 2,
  february: 2,
  mar: 3,
  march: 3,
  apr: 4,
  april: 4,
  may: 5,
  jun: 6,
  june: 6,
  jul: 7,
  july: 7,
  aug: 8,
  august: 8,
  sep: 9,
  sept: 9,
  september: 9,
  oct: 10,
  october: 10,
  nov: 11,
  november: 11,
  dec: 12,
  december: 12
};

export function getIstDateParts(now = new Date()) {
  const formatter = new Intl.DateTimeFormat("en-CA", {
    timeZone: "Asia/Kolkata",
    year: "numeric",
    month: "2-digit",
    day: "2-digit"
  });
  const iso = formatter.format(now);
  const [yearStr, monthStr, dayStr] = iso.split("-");
  return {
    iso,
    year: Number(yearStr),
    month: Number(monthStr),
    day: Number(dayStr)
  };
}

export function formatReadableIstDate(isoDate) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(String(isoDate || ""))) {
    return String(isoDate || "");
  }
  const [y, m, d] = isoDate.split("-").map(Number);
  const utc = new Date(Date.UTC(y, m - 1, d, 12, 0, 0));
  return new Intl.DateTimeFormat("en-IN", {
    timeZone: "Asia/Kolkata",
    day: "numeric",
    month: "long",
    year: "numeric"
  }).format(utc);
}

function addDaysIso(isoDate, deltaDays) {
  const [y, m, d] = isoDate.split("-").map(Number);
  const utc = new Date(Date.UTC(y, m - 1, d + deltaDays));
  return utc.toISOString().slice(0, 10);
}

function isValidCalendarDate(year, month, day) {
  const dt = new Date(Date.UTC(year, month - 1, day));
  return (
    dt.getUTCFullYear() === year &&
    dt.getUTCMonth() === month - 1 &&
    dt.getUTCDate() === day
  );
}

/**
 * Resolves natural-language dates relative to Asia/Kolkata.
 * Returns { ok: true, isoDate, readableDate } or { ok: false, error, message }.
 */
export function resolveAsiaKolkataDate(rawDate, nowProvider = () => new Date()) {
  const today = getIstDateParts(nowProvider());
  const raw = coerceOptionalString(rawDate);

  if (!raw) {
    return {
      ok: true,
      isoDate: today.iso,
      readableDate: formatReadableIstDate(today.iso),
      inferred: true
    };
  }

  const lower = raw.toLowerCase().replace(/(\d+)(?:st|nd|rd|th)\b/gi, "$1").trim();

  if (lower === "today" || lower === "tonight") {
    return {
      ok: true,
      isoDate: today.iso,
      readableDate: formatReadableIstDate(today.iso),
      inferred: false
    };
  }

  if (lower === "tomorrow" || lower === "tmrw") {
    const tmrw = addDaysIso(today.iso, 1);
    return {
      ok: true,
      isoDate: tmrw,
      readableDate: formatReadableIstDate(tmrw),
      inferred: false
    };
  }

  if (lower === "day after tomorrow") {
    const dayAfter = addDaysIso(today.iso, 2);
    return {
      ok: true,
      isoDate: dayAfter,
      readableDate: formatReadableIstDate(dayAfter),
      inferred: false
    };
  }

  if (lower === "yesterday") {
    return {
      ok: false,
      error: "PAST_DATE",
      isoDate: addDaysIso(today.iso, -1),
      message: "That date has already passed. Please choose today or an upcoming date."
    };
  }

  // ISO format YYYY-MM-DD
  const isoMatch = lower.match(/^(\d{4})-(\d{1,2})-(\d{1,2})$/);
  if (isoMatch) {
    const y = Number(isoMatch[1]);
    const m = Number(isoMatch[2]);
    const d = Number(isoMatch[3]);
    if (!isValidCalendarDate(y, m, d)) {
      return {
        ok: false,
        error: "INVALID_DATE",
        message: `"${raw}" is not a valid calendar date. Please provide a valid date.`
      };
    }
    const iso = `${String(y).padStart(4, "0")}-${String(m).padStart(2, "0")}-${String(d).padStart(2, "0")}`;
    if (iso < today.iso) {
      return {
        ok: false,
        error: "PAST_DATE",
        isoDate: iso,
        message: `${formatReadableIstDate(iso)} has already passed. Please choose another upcoming date.`
      };
    }
    return { ok: true, isoDate: iso, readableDate: formatReadableIstDate(iso), inferred: false };
  }

  // DD/MM/YYYY or DD-MM-YYYY
  const dmyMatch = lower.match(/^(\d{1,2})[/-](\d{1,2})(?:[/-](\d{2,4}))?$/);
  if (dmyMatch) {
    const d = Number(dmyMatch[1]);
    const m = Number(dmyMatch[2]);
    let y = dmyMatch[3] ? Number(dmyMatch[3]) : today.year;
    if (y < 100) y += 2000;
    if (!isValidCalendarDate(y, m, d)) {
      return {
        ok: false,
        error: "INVALID_DATE",
        message: `"${raw}" is not a valid calendar date.`
      };
    }
    let iso = `${String(y).padStart(4, "0")}-${String(m).padStart(2, "0")}-${String(d).padStart(2, "0")}`;
    if (!dmyMatch[3] && iso < today.iso) {
      y += 1;
      iso = `${String(y).padStart(4, "0")}-${String(m).padStart(2, "0")}-${String(d).padStart(2, "0")}`;
    } else if (iso < today.iso) {
      return {
        ok: false,
        error: "PAST_DATE",
        isoDate: iso,
        message: `${formatReadableIstDate(iso)} has already passed. Please choose another upcoming date.`
      };
    }
    return { ok: true, isoDate: iso, readableDate: formatReadableIstDate(iso), inferred: false };
  }

  // "8 December", "8 December 2026", "December 8", "Dec 8, 2026"
  const dayFirst = lower.match(/^(\d{1,2})\s+([a-z]+)(?:\s*,?\s*(\d{4}))?$/);
  const monthFirst = lower.match(/^([a-z]+)\s+(\d{1,2})(?:\s*,?\s*(\d{4}))?$/);
  const matched = dayFirst || monthFirst;
  if (matched) {
    const day = Number(dayFirst ? dayFirst[1] : monthFirst[2]);
    const monthName = dayFirst ? dayFirst[2] : monthFirst[1];
    const month = MONTH_MAP[monthName];
    const explicitYear = (dayFirst ? dayFirst[3] : monthFirst[3])
      ? Number(dayFirst ? dayFirst[3] : monthFirst[3])
      : null;

    if (month && day >= 1 && day <= 31) {
      let year = explicitYear || today.year;
      if (!isValidCalendarDate(year, month, day)) {
        return {
          ok: false,
          error: "INVALID_DATE",
          message: `"${raw}" is not a valid calendar date.`
        };
      }
      let iso = `${String(year).padStart(4, "0")}-${String(month).padStart(2, "0")}-${String(day).padStart(2, "0")}`;
      if (!explicitYear && iso < today.iso) {
        // Next upcoming occurrence of month/day
        year += 1;
        if (!isValidCalendarDate(year, month, day)) {
          return {
            ok: false,
            error: "INVALID_DATE",
            message: `"${raw}" is not a valid calendar date in ${year}.`
          };
        }
        iso = `${String(year).padStart(4, "0")}-${String(month).padStart(2, "0")}-${String(day).padStart(2, "0")}`;
      } else if (explicitYear && iso < today.iso) {
        return {
          ok: false,
          error: "PAST_DATE",
          isoDate: iso,
          message: `${formatReadableIstDate(iso)} has already passed. Please choose another upcoming date.`
        };
      }
      return {
        ok: true,
        isoDate: iso,
        readableDate: formatReadableIstDate(iso),
        inferred: false
      };
    }
  }

  return {
    ok: false,
    error: "UNRECOGNIZED_DATE",
    message: `Could not understand the date "${raw}". Please state a date like "8 December" or "tomorrow".`
  };
}

/**
 * Simple sliding-window per-provider rate limiter inside the Worker isolate.
 */
export function createProviderRateLimiter({ maxRequests = 15, windowMs = 60_000 } = {}) {
  const buckets = new Map();
  return {
    check(providerKey, nowMs = Date.now()) {
      const key = String(providerKey || "default");
      const list = (buckets.get(key) || []).filter((ts) => nowMs - ts < windowMs);
      if (list.length >= maxRequests) {
        buckets.set(key, list);
        return { allowed: false, retryAfterMs: Math.max(1000, windowMs - (nowMs - list[0])) };
      }
      list.push(nowMs);
      buckets.set(key, list);
      return { allowed: true, remaining: maxRequests - list.length };
    }
  };
}

export function buildVerifiedTimestamp(nowProvider = () => new Date()) {
  const now = nowProvider();
  return {
    iso: now.toISOString(),
    istLabel: new Intl.DateTimeFormat("en-IN", {
      timeZone: "Asia/Kolkata",
      day: "numeric",
      month: "short",
      hour: "numeric",
      minute: "2-digit",
      hour12: true
    }).format(now)
  };
}

/**
 * Aggregates structured UI cards & assisted-booking payloads from executed tools
 * without modifying existing plain-text `reply` or `deviceAction` fields.
 */
export function extractRichPayloadFromToolOutputs(executedToolOutputs = []) {
  if (!Array.isArray(executedToolOutputs) || executedToolOutputs.length === 0) {
    return null;
  }

  const payload = {};
  let hasContent = false;

  for (const entry of executedToolOutputs) {
    const out = entry?.output;
    if (!out || typeof out !== "object") continue;

    if (out.cartSummary && typeof out.cartSummary === "object") {
      payload.cartSummary = out.cartSummary;
      hasContent = true;
    }
    if (out.richPayload && typeof out.richPayload === "object") {
      const rp = out.richPayload;
      if (Array.isArray(rp.movies) && rp.movies.length > 0) {
        payload.movies = rp.movies;
        hasContent = true;
      }
      if (Array.isArray(rp.theatres) && rp.theatres.length > 0) {
        payload.theatres = rp.theatres;
        hasContent = true;
      }
      if (Array.isArray(rp.showtimes) && rp.showtimes.length > 0) {
        payload.showtimes = rp.showtimes;
        hasContent = true;
      }
      if (rp.movieSeatMap && typeof rp.movieSeatMap === "object") {
        payload.movieSeatMap = rp.movieSeatMap;
        hasContent = true;
      }
      if (Array.isArray(rp.trains) && rp.trains.length > 0) {
        payload.trains = rp.trains;
        hasContent = true;
      }
      if (Array.isArray(rp.buses) && rp.buses.length > 0) {
        payload.buses = rp.buses;
        hasContent = true;
      }
      if (rp.busSeatMap && typeof rp.busSeatMap === "object") {
        payload.busSeatMap = rp.busSeatMap;
        hasContent = true;
      }
      if (rp.priceComparison && typeof rp.priceComparison === "object") {
        payload.priceComparison = rp.priceComparison;
        hasContent = true;
      }
      if (Array.isArray(rp.restaurants) && rp.restaurants.length > 0) {
        payload.restaurants = rp.restaurants;
        hasContent = true;
      }
      if (rp.bookingSummary && typeof rp.bookingSummary === "object") {
        payload.bookingSummary = rp.bookingSummary;
        hasContent = true;
      }
      if (rp.providerAction && typeof rp.providerAction === "object") {
        payload.providerAction = rp.providerAction;
        hasContent = true;
      }
      if (rp.bookingState) {
        payload.bookingState = rp.bookingState;
        hasContent = true;
      }
      if (rp.cartSummary && typeof rp.cartSummary === "object") {
        payload.cartSummary = rp.cartSummary;
        hasContent = true;
      }
      if (rp.bookings && typeof rp.bookings === "object") {
        payload.bookings = rp.bookings;
        hasContent = true;
      }
      if (rp.reviews && typeof rp.reviews === "object") {
        payload.reviews = rp.reviews;
        hasContent = true;
      }
      if (rp.verificationStatus) {
        payload.verificationStatus = rp.verificationStatus;
      }
      if (rp.lastCheckedAt) {
        payload.lastCheckedAt = rp.lastCheckedAt;
      }
    }
  }

  return hasContent ? payload : null;
}

/**
 * Ensures the spoken TTS reply NEVER contradicts or fabricates numeric prices/availability
 * relative to the structured richPayload shown on the Android UI.
 */
export function alignSpokenReplyWithRichPayload(replyText, richPayload) {
  const cleanReply = String(replyText || "").trim();
  if (!cleanReply || !richPayload || typeof richPayload !== "object") {
    return cleanReply;
  }

  // 1. Price comparison & price history alignment (Shopping / Quick Commerce)
  const cmp = richPayload.priceComparison;
  if (cmp && typeof cmp === "object") {
    const history = cmp.priceHistory;
    const historyAmounts = history?.hasHistory
      ? [
          history.previousPrice,
          history.currentPrice,
          ...(Array.isArray(history.points) ? history.points.map((p) => p?.price) : [])
        ]
      : [];
    const verifiedAmounts = new Set(
      [
        ...(cmp.items || []).flatMap((it) => [it.productPrice, it.totalEstimatedCost]),
        ...historyAmounts
      ]
        .filter((v) => typeof v === "number" && Number.isFinite(v) && v > 0)
        .map((v) => String(v))
    );

    const hasCurrencyClaim = /(?:₹|Rs\.?|INR)\s*\d+|\b\d+(?:,\d+)*(?:\.\d+)?\s*(?:rupees|inr)\b/i.test(
      cleanReply
    );

    if ((!cmp.lowestVerifiedPrice || verifiedAmounts.size === 0) && !history?.hasHistory) {
      if (hasCurrencyClaim) {
        return `Live prices could not be verified across the checked platforms for ${
          cmp.query || "this item"
        }. Check the comparison card on screen to open the official store pages.`;
      }
      return cleanReply;
    }

    if (history?.hasHistory && (!cmp.lowestVerifiedPrice || (cmp.items || []).length === 0)) {
      const currency = history.currency || "INR";
      const claimedMatches = [
        ...cleanReply.matchAll(/(?:₹|Rs\.?|INR)\s*([\d,]+(?:\.\d+)?)|\b([\d,]+(?:\.\d+)?)\s*(?:rupees|inr)\b/gi)
      ].map((m) => String(m[1] || m[2] || "").replace(/,/g, ""));
      const hasUnverifiedPriceClaim = claimedMatches.some(
        (numStr) => numStr && !verifiedAmounts.has(numStr)
      );
      if (hasUnverifiedPriceClaim || !new RegExp(`\\b${String(history.currentPrice).replace(".", "\\.")}\\b`).test(cleanReply)) {
        const diff = history.priceDifference;
        const pct = history.percentageChange;
        const trendText =
          typeof diff === "number" && diff !== 0
            ? `${diff < 0 ? "dropped" : "increased"} by ${Math.abs(diff)} ${currency} (${Math.abs(pct || 0)} percent)`
            : "remained unchanged";
        return `Recorded price history for ${cmp.query || history.query}: previously ${history.previousPrice} ${currency}, currently ${history.currentPrice} ${currency} (${trendText}).`;
      }
      return cleanReply;
    }

    const lp = cmp.lowestVerifiedPrice;
    const exactPrice = lp.totalEstimatedCost ?? lp.productPrice;
    if (typeof exactPrice === "number" && Number.isFinite(exactPrice)) {
      const exactStr = String(exactPrice);
      const exactPattern = new RegExp(`\\b${exactStr.replace(".", "\\.")}\\b`);
      const currency = lp.currency || "INR";

      // Check if AI emitted a fabricated price not matching any verified item price
      const claimedMatches = [
        ...cleanReply.matchAll(/(?:₹|Rs\.?|INR)\s*([\d,]+(?:\.\d+)?)|\b([\d,]+(?:\.\d+)?)\s*(?:rupees|inr)\b/gi)
      ].map((m) => String(m[1] || m[2] || "").replace(/,/g, ""));

      const hasUnverifiedPriceClaim = claimedMatches.some(
        (numStr) => numStr && !verifiedAmounts.has(numStr)
      );

      if (hasUnverifiedPriceClaim) {
        return `For ${cmp.query || lp.productName}, the lowest verified price is ${exactStr} ${currency} on ${lp.platform}. Check the comparison card on screen for the full breakdown.`;
      }

      if (!exactPattern.test(cleanReply)) {
        const base = cleanReply.replace(/[.!?]+\s*$/, "");
        return `${base}. Lowest verified price on ${lp.platform} is ${exactStr} ${currency}.`;
      }
    }
  }

  // 2. Assisted booking summary alignment
  const summary = richPayload.bookingSummary;
  if (summary && typeof summary === "object") {
    if (typeof summary.totalAmount === "number" && Number.isFinite(summary.totalAmount)) {
      const totalStr = String(summary.totalAmount);
      const totalPattern = new RegExp(`\\b${totalStr.replace(".", "\\.")}\\b`);
      if (!totalPattern.test(cleanReply)) {
        const base = cleanReply.replace(/[.!?]+\s*$/, "");
        return `${base}. Total verified amount is ${totalStr} ${summary.currency || "INR"}.`;
      }
    }
  }

  return cleanReply;
}
