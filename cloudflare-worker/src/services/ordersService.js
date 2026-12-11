import { coerceOptionalString } from "../utils.js";
import { fetchFeedBOrders, fetchFeedBCancel } from "./feedBClient.js";
import {
  DATA_VERIFICATION_STATUS,
  buildVerifiedTimestamp
} from "./verification.js";

const PLATFORM_NAMES = {
  redbus: "redBus",
  amazon: "Amazon India",
  flipkart: "Flipkart",
  irctc: "IRCTC"
};

function resolvePlatformKey(raw) {
  const text = String(raw || "").toLowerCase();
  if (/redbus|bus/.test(text)) return "redbus";
  if (/amazon/.test(text)) return "amazon";
  if (/flipkart/.test(text)) return "flipkart";
  if (/irctc|train/.test(text)) return "irctc";
  return "";
}

/**
 * Account bookings/orders + cancellation via the signed-in Feed-B
 * browser profiles (spec §8). Cancellation is gated: without
 * confirmed=true this only ever reads and asks for explicit user
 * confirmation. Success is reported only when the provider page itself
 * confirms the cancellation — never assumed.
 */
export function createOrdersService({
  fetchImpl = fetch,
  env = {},
  nowProvider = () => new Date(),
  timeoutMs = 8000
} = {}) {
  function platformName(key) {
    return PLATFORM_NAMES[key] || key;
  }

  function normalizeBookings(list) {
    return (Array.isArray(list) ? list : [])
      .map((b) => ({
        ref: coerceOptionalString(b?.ref) || null,
        title: coerceOptionalString(b?.title) || null,
        status: coerceOptionalString(b?.status) || null,
        cancelAvailable: b?.cancelAvailable === true
      }))
      .filter((b) => b.ref || b.title);
  }

  async function listMyBookings(args = {}) {
    const platformKey = resolvePlatformKey(args.platform || args.provider || "");
    const timestamp = buildVerifiedTimestamp(nowProvider);
    if (!platformKey) {
      return {
        ok: false,
        error: "MISSING_PLATFORM",
        message:
          "Which provider's bookings should I check — redBus, Amazon, Flipkart or IRCTC?"
      };
    }
    const name = platformName(platformKey);
    const feed = await fetchFeedBOrders({ env, fetchImpl, platform: platformKey, timeoutMs });
    if (!feed) {
      return {
        ok: false,
        error: "ORDERS_UNAVAILABLE",
        platform: name,
        message: `I couldn't reach your ${name} account page right now. Open the ${name} app to view your bookings.`
      };
    }
    if (feed.status === "LOGIN_REQUIRED") {
      return {
        ok: false,
        error: "LOGIN_REQUIRED",
        platform: name,
        loginUrl: feed.loginUrl || null,
        message:
          feed.message ||
          `Please sign in to ${name} once (py login.py ${platformKey}) in the browser profile, then I can list your bookings. I haven't signed in for you or touched any credentials.`,
        richPayload: {
          verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
          lastCheckedAt: timestamp.istLabel,
          providerAction: feed.loginUrl
            ? { label: `Sign in to ${name}`, url: feed.loginUrl, provider: name, autoOpen: false }
            : undefined
        }
      };
    }
    const bookings = normalizeBookings(feed.bookings);
    return {
      ok: true,
      source: `Feed-B (${name} local browser)`,
      platform: name,
      bookings,
      message:
        bookings.length > 0
          ? `Found ${bookings.length} booking(s) on your ${name} account.`
          : `No bookings were listed on your ${name} account page right now.`,
      richPayload: {
        verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
        lastCheckedAt: timestamp.istLabel,
        bookings: {
          platform: name,
          ordersUrl: feed.ordersUrl || null,
          items: bookings
        }
      }
    };
  }

  async function cancelBooking(args = {}) {
    const platformKey = resolvePlatformKey(args.platform || args.provider || "");
    const bookingRef = coerceOptionalString(args.bookingRef || args.ref || args.bookingId);
    const confirmed = args.confirmed === true;
    const timestamp = buildVerifiedTimestamp(nowProvider);
    if (!platformKey) {
      return {
        ok: false,
        error: "MISSING_PLATFORM",
        message:
          "Which provider's booking should I cancel — redBus, Amazon, Flipkart or IRCTC?"
      };
    }
    const name = platformName(platformKey);

    if (!confirmed) {
      // Read-only first step: identify the booking and ask explicitly.
      const listed = await listMyBookings({ platform: platformKey });
      const items = Array.isArray(listed?.bookings) ? listed.bookings : [];
      const target = bookingRef
        ? items.find((b) => b.ref && b.ref.toLowerCase() === bookingRef.toLowerCase()) || null
        : items.find((b) => b.cancelAvailable) || items[0] || null;
      return {
        ok: false,
        error: "CONFIRMATION_REQUIRED",
        platform: name,
        booking: target,
        bookings: items,
        message: target
          ? `I found ${(target.title || "your booking")}${target.ref ? ` (${target.ref})` : ""} on your ${name} account${target.status ? ` — status: ${target.status}` : ""}. Cancellation charges and refunds follow ${name}'s policy shown on its page. Reply "confirm cancel" and I'll cancel it for real — I won't cancel anything without your explicit confirmation.`
          : `I couldn't positively identify the booking to cancel on your ${name} account${bookingRef ? ` (ref ${bookingRef})` : ""}. Tell me the booking/order reference from your ${name} bookings page, or say "show my ${name} bookings" first. Nothing has been cancelled.`,
        richPayload: {
          verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
          lastCheckedAt: timestamp.istLabel,
          bookings: {
            platform: name,
            ordersUrl: listed?.richPayload?.bookings?.ordersUrl || null,
            items
          }
        }
      };
    }

    const feed = await fetchFeedBCancel({
      env,
      fetchImpl,
      platform: platformKey,
      bookingRef,
      timeoutMs
    });
    if (!feed) {
      return {
        ok: false,
        error: "CANCEL_UNAVAILABLE",
        platform: name,
        message: `I couldn't complete the ${name} cancellation flow (browser unreachable or timed out). Nothing is confirmed cancelled — please check your ${name} bookings page.`
      };
    }
    if (feed.status === "LOGIN_REQUIRED") {
      return {
        ok: false,
        error: "LOGIN_REQUIRED",
        platform: name,
        loginUrl: feed.loginUrl || null,
        message:
          feed.message ||
          `Please sign in to ${name} once in the browser profile (py login.py ${platformKey}); I can't manage bookings while signed out, and I never handle your password.`
      };
    }
    if (feed.status === "CANCELLED") {
      return {
        ok: true,
        platform: name,
        bookingRef: feed.bookingRef || bookingRef || null,
        status: "CANCELLED",
        confirmationText: feed.confirmationText || null,
        message: `${name} confirmed the cancellation${feed.bookingRef || bookingRef ? ` for ${feed.bookingRef || bookingRef}` : ""}. ${feed.confirmationText ? `Provider said: ${feed.confirmationText}` : ""}`.trim(),
        richPayload: {
          verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
          lastCheckedAt: timestamp.istLabel,
          bookings: {
            platform: name,
            ordersUrl: feed.url || null,
            items: [
              {
                ref: feed.bookingRef || bookingRef || null,
                title: "Cancelled booking",
                status: "Cancelled",
                cancelAvailable: false
              }
            ]
          }
        }
      };
    }
    return {
      ok: false,
      error: feed.status || "CANCEL_UNCONFIRMED",
      platform: name,
      message:
        feed.message ||
        `I did not get a cancellation confirmation from ${name}, so I have NOT cancelled anything. Please finish it on your ${name} bookings page.`
    };
  }

  return { listMyBookings, cancelBooking };
}
