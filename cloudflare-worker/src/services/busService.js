import { coerceOptionalNumber, coerceOptionalString, fetchJsonWithTimeout } from "../utils.js";
import { PRIMARY_EIGHT_ACTORS } from "./apifyActorRegistry.js";
import { createApifyClient } from "./apifyClient.js";
import { fetchFeedBItems, fetchFeedBSeatmap } from "./feedBClient.js";
import { compareBusRoutes } from "./comparisonService.js";
import { formatBusComparisonMarkdown } from "./responseFormatter.js";
import {
  normalizeGooglePlacesItems,
  normalizeGoogleSearchItems,
  PRICE_TYPES
} from "./resultNormalizer.js";
import { createSearchStorageStore, STORAGE_AREAS } from "./searchStorageStore.js";
import { createSupabaseRepository } from "./supabaseRepository.js";
import {
  BOOKING_STATES,
  buildVerifiedTimestamp,
  createProviderRateLimiter,
  DATA_VERIFICATION_STATUS,
  resolveAsiaKolkataDate
} from "./verification.js";

const busRateLimiter = createProviderRateLimiter({ maxRequests: 20, windowMs: 60_000 });

function slugifyCity(city) {
  return String(city || "")
    .trim()
    .toLowerCase()
    .replace(/\s+/g, "-")
    .replace(/[^a-z0-9-]/g, "");
}

function buildOfficialRedBusUrl({ fromCity = "", toCity = "", dateIso = "" } = {}) {
  const fromSlug = slugifyCity(fromCity);
  const toSlug = slugifyCity(toCity);
  if (fromSlug && toSlug) {
    return `https://www.redbus.in/bus-tickets/${fromSlug}-to-${toSlug}${
      dateIso ? `?onward=${encodeURIComponent(dateIso)}` : ""
    }`;
  }
  return "https://www.redbus.in/";
}

function isValidHttpUrl(value) {
  const str = coerceOptionalString(value);
  if (!str) return false;
  try {
    const parsed = new URL(str);
    return parsed.protocol === "http:" || parsed.protocol === "https:";
  } catch {
    return false;
  }
}

function minutesFromMidnightToTime(minutes) {
  const num = coerceOptionalNumber(minutes);
  if (num === null) return null;
  const total = ((Math.round(num) % 1440) + 1440) % 1440;
  const h = Math.floor(total / 60);
  const m = total % 60;
  return `${String(h).padStart(2, "0")}:${String(m).padStart(2, "0")}`;
}

export function normalizeSeatSellerLayout(tripData = {}, tripId = "") {
  const rawSeats = Array.isArray(tripData.seats) ? tripData.seats : [];
  const seats = rawSeats.map((s) => ({
    seatNumber: String(s.name ?? ""),
    row: Number(s.row ?? 0),
    column: Number(s.column ?? 0),
    deck: Number(s.zIndex ?? 0) === 1 ? "UPPER" : "LOWER",
    isSleeper: Number(s.length ?? 1) > 1 || Number(s.width ?? 1) > 1,
    status:
      String(s.available).toLowerCase() === "true" || s.available === true
        ? "AVAILABLE"
        : "OCCUPIED",
    ladiesSeat: String(s.ladiesSeat).toLowerCase() === "true" || s.ladiesSeat === true,
    malesSeat: String(s.malesSeat).toLowerCase() === "true" || s.malesSeat === true,
    fare: coerceOptionalNumber(s.fare),
    baseFare: coerceOptionalNumber(s.baseFare)
  }));

  return {
    tripId,
    seatMapSupported: seats.length > 0,
    maxSeatsPerTicket: coerceOptionalNumber(tripData.maxSeatsPerTicket) || 6,
    availableSeatsCount: seats.filter((s) => s.status === "AVAILABLE").length,
    hasUpperDeck: seats.some((s) => s.deck === "UPPER"),
    seats
  };
}

async function callAuthorizedBusPartner(env, path, params, fetchImpl, timeoutMs) {
  const baseUrl = coerceOptionalString(env?.REDBUS_API_URL);
  const apiKey = coerceOptionalString(env?.REDBUS_API_KEY || env?.REDBUS_CONSUMER_KEY);
  if (!baseUrl || !apiKey) return { configured: false };

  const rate = busRateLimiter.check("redbus_partner");
  if (!rate.allowed) {
    return {
      configured: true,
      ok: false,
      error: "RATE_LIMITED",
      message: "Bus partner API rate limit reached. Please wait a moment."
    };
  }

  const url = new URL(`${baseUrl.replace(/\/+$/, "")}${path}`);
  for (const [k, v] of Object.entries(params || {})) {
    if (v !== undefined && v !== null && String(v).trim() !== "") {
      url.searchParams.set(k, String(v));
    }
  }

  const data = await fetchJsonWithTimeout(
    url.toString(),
    {
      headers: {
        Authorization: `Bearer ${apiKey}`,
        "x-api-key": apiKey,
        Accept: "application/json"
      }
    },
    timeoutMs,
    fetchImpl
  );
  return { configured: true, ok: true, data };
}

/**
 * Exact Section 10 Assisted Bus Booking Handoff:
 * 1. Requires exact tripId.
 * 2. Retrieves provider-supported booking URL without ever fabricating one.
 * 3. Preserves date and route when supported.
 * 4. Returns handoff / confirmation state before opening provider page.
 * 5. Rechecks fare & availability via SeatSeller /tripdetails when configured.
 * 6. Never fabricates a trip-specific deep link if missing.
 * 7. Clearly explains any deep-link limitation.
 * 8. Never claims a seat is booked.
 */
export async function openSelectedBus(
  provider = "redBus",
  tripId = "",
  bookingReference = {},
  {
    fetchImpl = fetch,
    env = {},
    nowProvider = () => new Date(),
    timeoutMs = 8000,
    storageStore = null
  } = {}
) {
  const cleanProvider = coerceOptionalString(provider) || "redBus";
  const cleanTripId = coerceOptionalString(tripId);
  const ref = bookingReference && typeof bookingReference === "object" ? bookingReference : {};
  const timestamp = buildVerifiedTimestamp(nowProvider);

  if (!cleanTripId) {
    return {
      ok: false,
      error: "MISSING_TRIP_ID",
      bookingConfirmed: false,
      message: "An exact tripId is required before opening a selected bus booking handoff."
    };
  }

  const fromCity = coerceOptionalString(ref.fromCity || ref.from || ref.source);
  const toCity = coerceOptionalString(ref.toCity || ref.to || ref.destination);
  const dateRaw = coerceOptionalString(ref.dateIso || ref.date);
  const dateRes = dateRaw ? resolveAsiaKolkataDate(dateRaw, nowProvider) : null;
  const dateIso = dateRes?.ok ? dateRes.isoDate : dateRaw || "";

  let availabilityRechecked = false;
  let recheckedFare = coerceOptionalNumber(ref.finalPayableFare ?? ref.fare);
  let recheckedAvailableSeats = coerceOptionalNumber(ref.availableSeats);
  let partnerDeepLink = isValidHttpUrl(ref.tripBookingUrl)
    ? coerceOptionalString(ref.tripBookingUrl)
    : null;

  // Step 5: Recheck fare & seat availability via authorized partner API if configured
  try {
    const partner = await callAuthorizedBusPartner(
      env,
      "/tripdetails",
      { id: cleanTripId },
      fetchImpl,
      timeoutMs
    );
    if (partner.configured && partner.ok && partner.data) {
      availabilityRechecked = true;
      const layout = normalizeSeatSellerLayout(partner.data, cleanTripId);
      recheckedAvailableSeats = layout.availableSeatsCount;
      const seatFares = layout.seats
        .filter((s) => s.status === "AVAILABLE" && s.fare !== null)
        .map((s) => s.fare);
      if (seatFares.length > 0) {
        recheckedFare = Math.min(...seatFares);
      }
      if (isValidHttpUrl(partner.data.bookingUrl || partner.data.tripBookingUrl)) {
        partnerDeepLink = coerceOptionalString(partner.data.bookingUrl || partner.data.tripBookingUrl);
      }
    }
  } catch {
    // Keep previously known reference values cleanly
  }

  const explicitRefUrl = isValidHttpUrl(ref.bookingUrl) ? coerceOptionalString(ref.bookingUrl) : null;
  const fallbackRouteUrl =
    fromCity && toCity ? buildOfficialRedBusUrl({ fromCity, toCity, dateIso }) : null;

  // Never fabricate a `?tripId=...` URL when provider doesn't supply a trip-specific deep link
  const tripBookingUrl = partnerDeepLink || null;
  const hasTripSpecificDeepLink = Boolean(tripBookingUrl);
  const effectiveOpenUrl = tripBookingUrl || explicitRefUrl || fallbackRouteUrl || null;
  const confirmed = ref.confirmed === true;

  const deepLinkLimitation = hasTripSpecificDeepLink
    ? null
    : effectiveOpenUrl
      ? `${cleanProvider} does not expose a direct pre-selected trip deep link for tripId "${cleanTripId}". Opening the route search page instead; please select operator "${ref.operator || cleanTripId}" and seats directly on ${cleanProvider}.`
      : `No provider-supported booking URL is available for tripId "${cleanTripId}" without an authorized bus partner integration.`;

  const bookingState =
    confirmed && effectiveOpenUrl
      ? BOOKING_STATES.OPENING_PROVIDER
      : BOOKING_STATES.AWAITING_USER_CONFIRMATION;

  const activeStorage =
    storageStore ||
    createSearchStorageStore({
      kv: env?.USER_PREFERENCES_KV || null,
      env,
      nowProvider
    });

  await activeStorage
    .saveRecord(STORAGE_AREAS.BOOKING_REFERENCES, {
      serviceType: "bus",
      provider: cleanProvider,
      tripId: cleanTripId,
      fromCity: fromCity || null,
      toCity: toCity || null,
      dateIso: dateIso || null,
      hasTripSpecificDeepLink,
      tripBookingUrl,
      routeUrl: effectiveOpenUrl,
      availabilityRechecked,
      recheckedFare,
      recheckedAvailableSeats,
      confirmed,
      bookingConfirmed: false,
      source: cleanProvider
    })
    .catch(() => null);

  if (env?.SUPABASE_URL && (env?.SUPABASE_SECRET_KEY || env?.SUPABASE_SERVICE_ROLE_KEY)) {
    const sbRepo = createSupabaseRepository({ env, fetchImpl, nowProvider });
    await sbRepo
      .persistBookingSelection({
        domain: "bus",
        provider: cleanProvider,
        tripId: cleanTripId,
        fromCity,
        toCity,
        dateIso: dateIso || null,
        bookingUrl: effectiveOpenUrl,
        hasTripSpecificDeepLink,
        deepLinkLimitation,
        availabilityRechecked,
        recheckedFare,
        bookingState,
        source: cleanProvider
      })
      .catch(() => null);
  }

  return {
    ok: Boolean(effectiveOpenUrl),
    error: effectiveOpenUrl ? undefined : "BOOKING_URL_UNAVAILABLE",
    provider: cleanProvider,
    tripId: cleanTripId,
    fromCity: fromCity || null,
    toCity: toCity || null,
    dateIso: dateIso || null,
    operator: coerceOptionalString(ref.operator) || null,
    departureTime: coerceOptionalString(ref.departureTime) || null,
    fare: recheckedFare,
    availableSeats: recheckedAvailableSeats,
    availabilityRechecked,
    hasTripSpecificDeepLink,
    tripBookingUrl,
    bookingUrl: effectiveOpenUrl,
    deepLinkLimitation,
    bookingConfirmed: false,
    bookingState,
    lastCheckedAt: timestamp.iso,
    message: deepLinkLimitation
      ? `${deepLinkLimitation} Seat booking is never complete until you finish payment directly with ${cleanProvider}.`
      : confirmed
        ? `Opening ${cleanProvider} for trip ${cleanTripId}. Please complete passenger details and payment directly on ${cleanProvider}. Seat is not booked until you finish checkout.`
        : `Trip ${cleanTripId} ready for handoff on ${cleanProvider}. Please confirm before opening the booking page.`,
    richPayload: {
      bookingState,
      ...(effectiveOpenUrl
        ? {
            providerAction: {
              label: hasTripSpecificDeepLink
                ? `Continue Trip ${cleanTripId} on ${cleanProvider}`
                : `Open Route on ${cleanProvider}`,
              url: effectiveOpenUrl,
              autoOpen: bookingState === BOOKING_STATES.OPENING_PROVIDER,
              provider: cleanProvider
            }
          }
        : {})
    }
  };
}

export function createBusService({
  fetchImpl = fetch,
  env = {},
  nowProvider = () => new Date(),
  timeoutMs = 8000,
  profileId = "default",
  selectionStateStore = null,
  webSearchTool = null,
  apifyClient = null,
  storageStore = null,
  cache = null,
  waitUntil = null
} = {}) {
  const activeStorage =
    storageStore ||
    createSearchStorageStore({
      kv: env?.USER_PREFERENCES_KV || null,
      env,
      nowProvider
    });
  const activeApifyClient =
    apifyClient ||
    createApifyClient({ env, fetchImpl, cache, waitUntil, nowProvider, storageStore: activeStorage });
  const activeSupabase =
    env?.SUPABASE_URL && (env?.SUPABASE_SECRET_KEY || env?.SUPABASE_SERVICE_ROLE_KEY)
      ? createSupabaseRepository({ env, fetchImpl, nowProvider })
      : null;

  const service = {
    async searchBuses(args = {}) {
      const fromCity = coerceOptionalString(args.fromCity || args.from || args.source);
      const toCity = coerceOptionalString(args.toCity || args.to || args.destination);
      if (!fromCity || !toCity) {
        return {
          ok: false,
          error: "MISSING_CITIES",
          message: !fromCity && !toCity
            ? "Please tell me your departure city, destination city, and travel date."
            : !fromCity
              ? "Please tell me the city you are travelling from."
              : "Please tell me your destination city."
        };
      }

      const dateRes = resolveAsiaKolkataDate(args.date, nowProvider);
      if (!dateRes.ok) {
        return { ok: false, error: dateRes.error, message: dateRes.message };
      }

      const passengers = coerceOptionalNumber(args.passengers || args.passengerCount) || 1;
      const busType = coerceOptionalString(args.busType || args.seatType);
      const operator = coerceOptionalString(args.operator);

      // Remember route/date for follow-ups ("Select KPN Travels", "show its seats").
      if (selectionStateStore) {
        await selectionStateStore
          .update(profileId, {
            busContext: { fromCity, toCity, date: dateRes.isoDate, operator: operator || null }
          })
          .catch(() => null);
      }
      const departureWindow = coerceOptionalString(args.departureWindow);
      const maxPrice = coerceOptionalNumber(args.maxPrice);
      const sortBy = coerceOptionalString(args.sortBy) || "fare_asc";
      const timestamp = buildVerifiedTimestamp(nowProvider);
      const redBusUrl = buildOfficialRedBusUrl({ fromCity, toCity, dateIso: dateRes.isoDate });

      // 1. Authorized redBus SeatSeller Partner API (ONLY source of verified live bus inventory & fares)
      try {
        const partner = await callAuthorizedBusPartner(
          env,
          "/availabletrips",
          {
            source: fromCity,
            destination: toCity,
            doj: dateRes.isoDate
          },
          fetchImpl,
          timeoutMs
        );

        if (partner.configured && partner.ok && Array.isArray(partner.data?.availableTrips)) {
          const rawTrips = partner.data.availableTrips.map((t) => {
            const firstFareDetail = Array.isArray(t.fareDetails) ? t.fareDetails[0] : null;
            const baseFare = coerceOptionalNumber(
              firstFareDetail?.baseFare ?? (Array.isArray(t.fares) ? t.fares[0] : t.fare)
            );
            const taxes = coerceOptionalNumber(firstFareDetail?.serviceTaxAbsolute ?? t.serviceTax ?? 0) || 0;
            const fees = coerceOptionalNumber(firstFareDetail?.operatorServiceChargeAbsolute ?? t.fees ?? 0) || 0;
            const discounts = coerceOptionalNumber(firstFareDetail?.discount ?? t.discount ?? 0) || 0;
            const totalFareFromApi = coerceOptionalNumber(firstFareDetail?.totalFare);
            const finalPayableFare =
              totalFareFromApi !== null
                ? totalFareFromApi
                : baseFare !== null
                  ? Number((baseFare + taxes + fees - discounts).toFixed(2))
                  : null;

            return {
              tripId: String(t.id),
              operator: coerceOptionalString(t.travels),
              busName: coerceOptionalString(t.busType),
              busType: coerceOptionalString(t.busType),
              fromCity,
              toCity,
              dateIso: dateRes.isoDate,
              dateReadable: dateRes.readableDate,
              departureTime: minutesFromMidnightToTime(t.departureTime),
              arrivalTime: minutesFromMidnightToTime(t.arrivalTime),
              duration: coerceOptionalString(t.duration) || null,
              boardingPoint: t.boardingTimes?.[0]?.bpName || fromCity,
              droppingPoint: t.droppingTimes?.[0]?.bpName || toCity,
              baseFare,
              taxes,
              fees,
              discounts,
              finalPayableFare,
              fare: finalPayableFare,
              cancellationPolicy:
                coerceOptionalString(t.cancellationPolicy || t.cancellationCalculationTimestamp) ||
                "See provider policy",
              availableSeats: coerceOptionalNumber(t.availableSeats),
              ac: String(t.AC).toLowerCase() === "true",
              sleeper: String(t.sleeper).toLowerCase() === "true",
              seater: String(t.seater).toLowerCase() === "true",
              tripBookingUrl: isValidHttpUrl(t.bookingUrl) ? t.bookingUrl : null,
              bookingUrl: isValidHttpUrl(t.bookingUrl) ? t.bookingUrl : redBusUrl,
              priceType: PRICE_TYPES.VERIFIED_LIVE,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
            };
          });

          const compared = compareBusRoutes(rawTrips, {
            fromCity,
            toCity,
            dateReadable: dateRes.readableDate,
            busType,
            operator,
            departureWindow,
            maxPrice,
            sortBy
          });
          const finalBuses = (compared.buses.length > 0 ? compared.buses : rawTrips).sort(
            (a, b) =>
              (a.finalPayableFare ?? Number.POSITIVE_INFINITY) -
              (b.finalPayableFare ?? Number.POSITIVE_INFINITY)
          );

          await activeStorage
            .saveRecord(STORAGE_AREAS.BUS_RESULTS, {
              fromCity,
              toCity,
              dateIso: dateRes.isoDate,
              source: "redBus SeatSeller",
              liveInventorySupported: true,
              buses: finalBuses.slice(0, 12)
            })
            .catch(() => null);

          if (activeSupabase && finalBuses.length > 0) {
            await activeSupabase
              .persistBusResults({
                fromCity,
                toCity,
                dateIso: dateRes.isoDate,
                buses: finalBuses.slice(0, 12),
                provider: "redBus",
                source: "redBus SeatSeller"
              })
              .catch(() => null);
          }

          return {
            ok: true,
            source: "redBus SeatSeller",
            verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
            liveInventorySupported: true,
            lastCheckedAt: timestamp.iso,
            fromCity,
            toCity,
            dateIso: dateRes.isoDate,
            dateReadable: dateRes.readableDate,
            passengers,
            cheapestBus: finalBuses[0] || compared.cheapestBus,
            buses: finalBuses.slice(0, 12),
            officialBookingUrl: redBusUrl,
            formattedMarkdown: formatBusComparisonMarkdown(
              { fromCity, toCity, buses: finalBuses.slice(0, 10) },
              { source: "redBus SeatSeller", collectedAt: timestamp.iso }
            ),
            richPayload: {
              bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
              lastCheckedAt: timestamp.istLabel,
              buses: finalBuses.slice(0, 12),
              providerAction: {
                label: "Open on redBus",
                url: redBusUrl,
                provider: "redBus"
              }
            }
          };
        }
      } catch {
        // Fall through cleanly
      }

      // 1b. Free local Feed-B tier (headed redBus browser on home PC, live fares)
      const feed = await fetchFeedBItems({
        env,
        fetchImpl,
        platform: "redbus",
        query: `${fromCity} to ${toCity}`,
        fromStation: fromCity,
        toStation: toCity,
        date: dateRes.isoDate,
        timeoutMs,
        requirePriced: true
      });
      if (feed?.items?.length) {
        const toMinutes = (hhmm) => {
          const m = String(hhmm || "").match(/^(\d{1,2}):(\d{2})$/);
          return m ? Number(m[1]) * 60 + Number(m[2]) : null;
        };
        const rawTrips = feed.items.map((it, idx) => {
          const timeParts = String(it.variant || "").split(/\s*-\s*|\s*—\s*/);
          const depMin = toMinutes(timeParts[0]);
          const arrMin = toMinutes(timeParts[1]);
          let duration = null;
          if (depMin !== null && arrMin !== null) {
            let diff = arrMin - depMin;
            if (diff <= 0) diff += 24 * 60;
            duration = `${Math.floor(diff / 60)}h ${diff % 60}m`;
          }
          return {
          tripId: `feedb-${idx + 1}`,
          operator: it.name,
          busName: null,
          busType: null,
          fromCity,
          toCity,
          dateIso: dateRes.isoDate,
          dateReadable: dateRes.readableDate,
          departureTime: depMin !== null ? timeParts[0] : null,
          arrivalTime: arrMin !== null ? timeParts[1] : null,
          duration,
          boardingPoint: fromCity,
          droppingPoint: toCity,
          baseFare: it.price,
          taxes: 0,
          fees: 0,
          discounts: 0,
          finalPayableFare: it.price,
          fare: it.price,
          cancellationPolicy: "See provider policy",
          availableSeats: null,
          ac: false,
          sleeper: false,
          seater: false,
          tripBookingUrl: it.url || redBusUrl,
          bookingUrl: it.url || redBusUrl,
          priceType: PRICE_TYPES.VERIFIED_LIVE,
          verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
          };
        });
        const compared = compareBusRoutes(rawTrips, {
          fromCity,
          toCity,
          dateReadable: dateRes.readableDate,
          busType,
          operator,
          departureWindow,
          maxPrice,
          sortBy
        });
        const finalBuses = (compared.buses.length > 0 ? compared.buses : rawTrips).sort(
          (a, b) =>
            (a.finalPayableFare ?? Number.POSITIVE_INFINITY) -
            (b.finalPayableFare ?? Number.POSITIVE_INFINITY)
        );
        return {
          ok: true,
          source: "Feed-B (redBus local browser)",
          verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
          liveInventorySupported: false,
          lastCheckedAt: feed.collectedAt || timestamp.iso,
          fromCity,
          toCity,
          dateIso: dateRes.isoDate,
          dateReadable: dateRes.readableDate,
          passengers,
          cheapestBus: finalBuses[0] || compared.cheapestBus,
          buses: finalBuses.slice(0, 12),
          officialBookingUrl: redBusUrl,
          formattedMarkdown: formatBusComparisonMarkdown(
            { fromCity, toCity, buses: finalBuses.slice(0, 10) },
            { source: "Feed-B (redBus local browser)", collectedAt: feed.collectedAt || timestamp.iso }
          ),
          richPayload: {
            bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
            verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
            lastCheckedAt: timestamp.istLabel,
            buses: finalBuses.slice(0, 12),
            providerAction: {
              label: "Open on redBus",
              url: redBusUrl,
              provider: "redBus"
            }
          }
        };
      }

      // 2. Without SeatSeller credentials: use Google Places (bus terminals) and/or Google Search (booking portals)
      // NEVER claim snippets or Google Places prove live bus ticket inventory or fares!
      const terminals = [];
      const bookingProviders = [];
      let discoverySource = null;

      if (activeApifyClient?.isConfigured?.()) {
        const gpSpec = PRIMARY_EIGHT_ACTORS.GOOGLE_PLACES;
        const gsSpec = PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH;

        const [placesRun, searchRun] = await Promise.all([
          activeApifyClient
            .runActorAndGetDataset({
              platformKey: "google_places",
              actorId: gpSpec.actorId,
              actorApiId: gpSpec.actorApiId,
              actorSpec: gpSpec,
              input: gpSpec.buildInput({
                query: "bus terminus bus stand",
                location: fromCity,
                city: fromCity,
                maxResults: 4
              }),
              query: `bus terminus ${fromCity}`,
              maxItems: 4
            })
            .catch(() => null),
          activeApifyClient
            .runActorAndGetDataset({
              platformKey: "google_search",
              actorId: gsSpec.actorId,
              actorApiId: gsSpec.actorApiId,
              actorSpec: gsSpec,
              input: gsSpec.buildInput({
                query: `${fromCity} to ${toCity} bus booking redbus abhibus tnstc`,
                maxResults: 5
              }),
              query: `${fromCity} to ${toCity} bus booking`,
              maxItems: 3
            })
            .catch(() => null)
        ]);

        if (placesRun?.ok && Array.isArray(placesRun.items) && placesRun.items.length > 0) {
          discoverySource = gpSpec.actorId;
          const normalizedPlaces = normalizeGooglePlacesItems(placesRun.items, {
            query: `bus terminus ${fromCity}`,
            intent: "BUS_TICKET_SEARCH",
            retrievedAt: placesRun.retrievedAt || timestamp.iso
          });
          for (const p of normalizedPlaces) {
            terminals.push(p.structured_fields);
            await activeStorage
              .saveRecord(STORAGE_AREAS.BUSINESS_CATALOGUE, {
                id: p.structured_fields.place_id || undefined,
                source: gpSpec.actorId,
                ...p.structured_fields
              })
              .catch(() => null);
          }
        }

        if (searchRun?.ok && Array.isArray(searchRun.items) && searchRun.items.length > 0) {
          discoverySource = discoverySource
            ? `${discoverySource} + ${gsSpec.actorId}`
            : gsSpec.actorId;
          const normalizedSearch = normalizeGoogleSearchItems(searchRun.items, {
            query: `${fromCity} to ${toCity} bus booking`,
            intent: "BUS_TICKET_SEARCH",
            retrievedAt: searchRun.retrievedAt || timestamp.iso
          });
          for (const r of normalizedSearch.slice(0, 5)) {
            bookingProviders.push({
              title: r.title,
              url: r.source_url,
              snippet: r.description,
              priceType: PRICE_TYPES.SEARCH_SNIPPET
            });
          }
        }
      } else if (webSearchTool && typeof webSearchTool.function === "function") {
        const sr = await webSearchTool.function({
          query: `${fromCity} to ${toCity} bus booking redbus`,
          maxResults: 4
        });
        if (sr?.ok && Array.isArray(sr.results)) {
          discoverySource = sr.source || "Web Search Discovery";
          for (const r of sr.results.slice(0, 4)) {
            bookingProviders.push({
              title: r.title,
              url: r.url,
              snippet: r.snippet,
              priceType: PRICE_TYPES.SEARCH_SNIPPET
            });
          }
        }
      }

      await activeStorage
        .saveRecord(STORAGE_AREAS.BUS_RESULTS, {
          fromCity,
          toCity,
          dateIso: dateRes.isoDate,
          source: discoverySource || "Official Provider Discovery",
          liveInventorySupported: false,
          missingLiveInventory: true,
          terminalsCount: terminals.length,
          bookingProviders: bookingProviders.slice(0, 5)
        })
        .catch(() => null);

      return {
        ok: true,
        source: discoverySource || "Official redBus Handoff",
        verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
        liveInventorySupported: false,
        missingLiveInventory: true,
        missingProvider: true,
        lastCheckedAt: timestamp.iso,
        fromCity,
        toCity,
        dateIso: dateRes.isoDate,
        dateReadable: dateRes.readableDate,
        passengers,
        busType: busType || null,
        buses: [],
        busTerminals: terminals,
        bookingProviders,
        officialBookingUrl: redBusUrl,
        note:
          "Live bus schedules, seat counts, and final payable fares require an authorized redBus SeatSeller partner credential (REDBUS_API_URL / REDBUS_API_KEY). Google Places and Google Search only discover bus terminals and booking portals—they never prove live ticket inventory.",
        formattedMarkdown: formatBusComparisonMarkdown(
          { fromCity, toCity, buses: [] },
          { source: discoverySource || "Official redBus Handoff", collectedAt: timestamp.iso }
        ),
        richPayload: {
          bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
          verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
          lastCheckedAt: timestamp.istLabel,
          buses: [],
          providerAction: {
            label: "Browse Live Buses on redBus",
            url: redBusUrl,
            provider: "redBus"
          }
        }
      };
    },

    async getBusSchedule(args = {}) {
      return service.searchBuses(args);
    },

    async getBusSeatLayout(args = {}) {
      const tripId = coerceOptionalString(args.tripId);
      let fromCity = coerceOptionalString(args.fromCity || args.from);
      let toCity = coerceOptionalString(args.toCity || args.to);
      let operator = coerceOptionalString(args.operator || args.operatorName);
      // Conversation context: fill route/operator/date from the last bus search.
      if (selectionStateStore && (!operator || !fromCity || !toCity)) {
        const state = await selectionStateStore.get(profileId).catch(() => null);
        const ctx = state?.busContext;
        if (ctx) {
          operator = operator || coerceOptionalString(ctx.operator);
          fromCity = fromCity || coerceOptionalString(ctx.fromCity);
          toCity = toCity || coerceOptionalString(ctx.toCity);
          if (!args.date && ctx.date) args = { ...args, date: ctx.date };
        }
      }
      const redBusUrl =
        coerceOptionalString(args.bookingUrl) || buildOfficialRedBusUrl({ fromCity, toCity });
      const timestamp = buildVerifiedTimestamp(nowProvider);
      if (!tripId && !(fromCity && toCity && operator)) {
        return {
          ok: false,
          error: "MISSING_TRIP_ID",
          message: "Please select a specific bus trip first to inspect its seat layout."
        };
      }

      try {
        const partner = await callAuthorizedBusPartner(
          env,
          "/tripdetails",
          { id: tripId },
          fetchImpl,
          timeoutMs
        );
        if (partner.configured && partner.ok && Array.isArray(partner.data?.seats)) {
          const layout = normalizeSeatSellerLayout(partner.data, tripId);
          return {
            ok: true,
            verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
            lastCheckedAt: timestamp.iso,
            seatMapSupported: layout.seatMapSupported,
            seatLayout: layout,
            bookingUrl: redBusUrl,
            richPayload: {
              bookingState: BOOKING_STATES.SELECTION_MADE,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
              lastCheckedAt: timestamp.istLabel,
              busSeatMap: layout
            }
          };
        }
      } catch {
        // Fall through cleanly
      }

      // Free local Feed-B tier: live redBus seat layout + screenshot from the
      // logged-in home-PC browser (exact operator card -> View seats).
      if (fromCity && toCity && operator) {
        const seatDateRes = args.date ? resolveAsiaKolkataDate(args.date, nowProvider) : null;
        const feed = await fetchFeedBSeatmap({
          env,
          fetchImpl,
          platform: "redbus",
          fromStation: fromCity,
          toStation: toCity,
          date: seatDateRes?.ok ? seatDateRes.isoDate : coerceOptionalString(args.date) || "",
          operator,
          timeoutMs
        });
        if (feed?.seats?.length) {
          const layout = {
            tripId: feed.tripId || tripId || `feedb-${operator.toLowerCase().replace(/[^a-z0-9]+/g, "-")}`,
            seatMapSupported: true,
            maxSeatsPerTicket: 6,
            availableSeatsCount: feed.seats.filter((s) => s.status === "AVAILABLE").length,
            hasUpperDeck: feed.seats.some((s) => s.deck === "UPPER"),
            seats: feed.seats.map((s) => ({
              seatNumber: s.seatNumber,
              row: s.row ?? 0,
              column: s.column ?? 0,
              deck: s.deck || "LOWER",
              isSleeper: Boolean(s.isSleeper),
              ladiesSeat: Boolean(s.ladiesSeat),
              status: s.status || "OCCUPIED",
              fare: s.price ?? null
            })),
            screenshotBase64: feed.screenshotBase64 || null
          };
          return {
            ok: true,
            source: "Feed-B (redBus local browser)",
            verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
            lastCheckedAt: feed.collectedAt || timestamp.iso,
            tripId: layout.tripId,
            seatMapSupported: true,
            seatLayout: layout,
            bookingUrl: redBusUrl,
            richPayload: {
              bookingState: BOOKING_STATES.SELECTION_MADE,
              verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
              lastCheckedAt: timestamp.istLabel,
              busSeatMap: layout
            }
          };
        }
      }

      return {
        ok: true,
        verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
        lastCheckedAt: timestamp.iso,
        tripId,
        seatMapSupported: false,
        missingProvider: true,
        seatLayout: null,
        bookingUrl: redBusUrl,
        message:
          "Live bus seat layouts require an authorized redBus SeatSeller OAuth 1.0 partner account. Please open redBus to view available sleeper/seater berths and select seats.",
        richPayload: {
          bookingState: BOOKING_STATES.AWAITING_USER_CONFIRMATION,
          verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
          lastCheckedAt: timestamp.istLabel,
          providerAction: {
            label: "Select Bus Seats on redBus",
            url: redBusUrl,
            provider: "redBus"
          }
        }
      };
    },

    async getBusSeatAvailability(args = {}) {
      return service.getBusSeatLayout(args);
    },

    async getBusBookingDetails(args = {}) {
      const fromCity = coerceOptionalString(args.fromCity || args.from);
      const toCity = coerceOptionalString(args.toCity || args.to);
      const operator = coerceOptionalString(args.operator) || "Selected operator";
      const busType = coerceOptionalString(args.busType) || "Bus";
      const dateRes = resolveAsiaKolkataDate(args.date, nowProvider);
      const departureTime = coerceOptionalString(args.departureTime) || null;
      const passengers = coerceOptionalNumber(args.passengers || args.passengerCount) || 1;
      const seats = Array.isArray(args.seats)
        ? args.seats.map((s) => coerceOptionalString(s)).filter(Boolean)
        : [];
      const farePerSeat = coerceOptionalNumber(args.fare);
      const taxes = coerceOptionalNumber(args.taxes);
      const totalAmount =
        farePerSeat !== null
          ? Number((farePerSeat * passengers + (taxes || 0)).toFixed(2))
          : null;
      const bookingUrl =
        coerceOptionalString(args.bookingUrl) ||
        buildOfficialRedBusUrl({ fromCity, toCity, dateIso: dateRes.ok ? dateRes.isoDate : "" });
      const timestamp = buildVerifiedTimestamp(nowProvider);

      const summary = {
        serviceType: "bus",
        provider: "redBus",
        tripId: coerceOptionalString(args.tripId) || null,
        operator,
        busType,
        fromCity,
        toCity,
        date: dateRes.ok ? dateRes.readableDate : coerceOptionalString(args.date),
        departureTime: departureTime || "Select on redBus",
        passengers,
        seats,
        ticketPrice: farePerSeat,
        taxes,
        totalAmount,
        currency: "INR",
        verificationStatus:
          farePerSeat !== null
            ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED
            : DATA_VERIFICATION_STATUS.UNAVAILABLE,
        bookingUrl,
        bookingState: BOOKING_STATES.AWAITING_USER_CONFIRMATION,
        confirmationPrompt: "Would you like me to continue to the official redBus booking page?"
      };

      return {
        ok: true,
        bookingSummary: summary,
        richPayload: {
          bookingState: BOOKING_STATES.AWAITING_USER_CONFIRMATION,
          verificationStatus: summary.verificationStatus,
          lastCheckedAt: timestamp.istLabel,
          bookingSummary: summary
        }
      };
    },

    async openSelectedBus(providerOrArgs = "redBus", tripIdArg = "", bookingReferenceArg = {}) {
      if (providerOrArgs && typeof providerOrArgs === "object" && !Array.isArray(providerOrArgs)) {
        const a = providerOrArgs;
        return openSelectedBus(
          a.provider || "redBus",
          a.tripId || "",
          { ...(a.bookingReference || {}), ...a },
          { fetchImpl, env, nowProvider, timeoutMs, storageStore: activeStorage }
        );
      }
      return openSelectedBus(providerOrArgs, tripIdArg, bookingReferenceArg, {
        fetchImpl,
        env,
        nowProvider,
        timeoutMs,
        storageStore: activeStorage
      });
    },

    async openBusBooking(args = {}) {
      if (args.tripId) {
        return service.openSelectedBus(args);
      }
      if (args.confirmed !== true) {
        return {
          ok: false,
          error: "CONFIRMATION_REQUIRED",
          bookingState: BOOKING_STATES.AWAITING_USER_CONFIRMATION,
          bookingConfirmed: false,
          message: "Would you like me to continue to the official redBus booking page?"
        };
      }
      const bookingUrl =
        coerceOptionalString(args.bookingUrl) ||
        buildOfficialRedBusUrl({
          fromCity: coerceOptionalString(args.fromCity || args.from),
          toCity: coerceOptionalString(args.toCity || args.to)
        });

      return {
        ok: true,
        bookingState: BOOKING_STATES.OPENING_PROVIDER,
        bookingConfirmed: false,
        provider: "redBus",
        bookingUrl,
        message:
          "Opening the official redBus booking page. Complete seat selection, passenger details, and payment on redBus.",
        richPayload: {
          bookingState: BOOKING_STATES.OPENING_PROVIDER,
          providerAction: {
            label: "Continue to Official redBus",
            url: bookingUrl,
            autoOpen: true,
            provider: "redBus"
          }
        }
      };
    }
  };
  return service;
}
