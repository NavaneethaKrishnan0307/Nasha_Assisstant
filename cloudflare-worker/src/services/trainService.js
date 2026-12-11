import { coerceOptionalNumber, coerceOptionalString, fetchJsonWithTimeout } from "../utils.js";
import { PRIMARY_EIGHT_ACTORS } from "./apifyActorRegistry.js";
import { createApifyClient } from "./apifyClient.js";
import { fetchFeedBItems } from "./feedBClient.js";
import { inspectTopCandidateUrls } from "./pageInspector.js";
import { normalizeGoogleSearchItems, PRICE_TYPES } from "./resultNormalizer.js";
import { createSearchStorageStore, STORAGE_AREAS } from "./searchStorageStore.js";
import { createSupabaseRepository } from "./supabaseRepository.js";
import {
  BOOKING_STATES,
  buildVerifiedTimestamp,
  createProviderRateLimiter,
  DATA_VERIFICATION_STATUS,
  resolveAsiaKolkataDate
} from "./verification.js";

const trainRateLimiter = createProviderRateLimiter({ maxRequests: 20, windowMs: 60_000 });

const STATION_CODE_ALIASES = {
  chennai: "MAS",
  "chennai central": "MAS",
  "chennai egmore": "MS",
  coimbatore: "CBE",
  bengaluru: "SBC",
  bangalore: "SBC",
  "bengaluru cantt": "BNC",
  yesvantpur: "YPR",
  madurai: "MDU",
  trichy: "TPJ",
  tiruchirappalli: "TPJ",
  salem: "SA",
  mumbai: "CSMT",
  delhi: "NDLS",
  "new delhi": "NDLS",
  hyderabad: "HYB",
  secunderabad: "SC",
  kochi: "ERS",
  ernakulam: "ERS",
  kolkata: "HWH",
  howrah: "HWH",
  pune: "PUNE",
  vijayawada: "BZA",
  visakhapatnam: "VSKP"
};

export function resolveStationCode(input) {
  const cleaned = coerceOptionalString(input);
  if (!cleaned) return "";
  const lower = cleaned.toLowerCase();
  if (STATION_CODE_ALIASES[lower]) return STATION_CODE_ALIASES[lower];
  if (/^[a-z]{2,5}$/i.test(cleaned)) return cleaned.toUpperCase();
  return cleaned;
}

function buildOfficialIrctcUrl({ source = "", destination = "", dateIso = "" } = {}) {
  return {
    irctcUrl: "https://www.irctc.co.in/nget/train-search",
    enquiryUrl:
      source && destination
        ? `https://www.confirmtkt.com/rbooking-d/trains/from-${encodeURIComponent(
            resolveStationCode(source)
          )}-to-${encodeURIComponent(resolveStationCode(destination))}/${encodeURIComponent(dateIso)}`
        : "https://www.indianrail.gov.in/enquiry/SEAT/SeatAvailability.html"
  };
}

async function callAuthorizedRailPartner(env, path, params, fetchImpl, timeoutMs) {
  const baseUrl = coerceOptionalString(env?.RAIL_API_BASE_URL);
  const apiKey = coerceOptionalString(env?.RAIL_API_KEY);
  if (!baseUrl || !apiKey) return { configured: false };

  const rate = trainRateLimiter.check("rail_api");
  if (!rate.allowed) {
    return {
      configured: true,
      ok: false,
      error: "RATE_LIMITED",
      message: "Railway enquiry rate limit reached. Please wait a moment."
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
        "x-api-key": apiKey,
        Authorization: `Bearer ${apiKey}`,
        Accept: "application/json"
      }
    },
    timeoutMs,
    fetchImpl
  );
  return { configured: true, ok: true, data };
}

function extractTrainsFromTexts(texts = [], { source, destination, dateReadable, urls }) {
  const trains = [];
  const seen = new Set();

  const patterns = [
    /\b(1\d{4}|2\d{4}|0\d{4})\s*[-–:]?\s*([A-Z][A-Za-z0-9\s-]{2,34}?(?:Express|Exp|Superfast|SF|Mail|Shatabdi|Vande\s+Bharat|Intercity|Duronto|Rajdhani|Garib\s+Rath|Jan\s+Shatabdi))/gi,
    /\b([A-Z][A-Za-z0-9\s-]{2,34}?(?:Express|Exp|Superfast|SF|Mail|Shatabdi|Vande\s+Bharat|Intercity))\s*\(\s*(1\d{4}|2\d{4}|0\d{4})\s*\)/gi
  ];

  for (const raw of texts) {
    const combined = String(raw || "");
    if (!combined) continue;
    const timeMatches = [...combined.matchAll(/\b(\d{1,2}:\d{2})\b/g)].map((t) => t[1]);

    for (let pIdx = 0; pIdx < patterns.length; pIdx++) {
      const re = new RegExp(patterns[pIdx].source, "gi");
      let m;
      while ((m = re.exec(combined)) !== null) {
        const trainNumber = pIdx === 0 ? m[1] : m[2];
        const trainName = (pIdx === 0 ? m[2] : m[1]).replace(/\s+/g, " ").trim();
        if (!trainNumber || seen.has(trainNumber)) continue;
        seen.add(trainNumber);

        trains.push({
          trainNumber,
          trainName,
          sourceStation: resolveStationCode(source),
          destinationStation: resolveStationCode(destination),
          departureTime: timeMatches[0] || null,
          arrivalTime: timeMatches[1] || null,
          duration: null,
          operatingDays: null,
          availableClasses: [],
          fareRange: null,
          availabilityStatus: "Check live on IRCTC",
          dateReadable,
          bookingUrl: urls.irctcUrl,
          priceType: PRICE_TYPES.SEARCH_SNIPPET,
          verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
        });
        if (trains.length >= 6) break;
      }
      if (trains.length >= 6) break;
    }
    if (trains.length >= 6) break;
  }

  return trains;
}

function extractTrainsFromSearchResults(results = [], opts) {
  const texts = results.map((r) => `${coerceOptionalString(r?.title)} ${coerceOptionalString(r?.snippet)}`);
  return extractTrainsFromTexts(texts, opts);
}

export function createTrainService({
  fetchImpl = fetch,
  env = {},
  nowProvider = () => new Date(),
  timeoutMs = 8000,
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

  return {
    async searchTrains(args = {}) {
      const source = coerceOptionalString(args.source || args.from);
      const destination = coerceOptionalString(args.destination || args.to);
      if (!source || !destination) {
        return {
          ok: false,
          error: "MISSING_STATIONS",
          message: !source && !destination
            ? "Please tell me your source station, destination station, and journey date."
            : !source
              ? "Please tell me your boarding source station."
              : "Please tell me your destination station."
        };
      }

      const dateRes = resolveAsiaKolkataDate(args.date, nowProvider);
      if (!dateRes.ok) {
        return { ok: false, error: dateRes.error, message: dateRes.message };
      }

      const passengers = coerceOptionalNumber(args.passengers || args.passengerCount) || 1;
      const travelClass = coerceOptionalString(args.travelClass || args.className);
      const timestamp = buildVerifiedTimestamp(nowProvider);
      const urls = buildOfficialIrctcUrl({ source, destination, dateIso: dateRes.isoDate });
      const fromCode = resolveStationCode(source);
      const toCode = resolveStationCode(destination);

      // 1. Authorized Rail Partner API (ONLY source of live IRCTC inventory, fares, and seat availability)
      try {
        const partner = await callAuthorizedRailPartner(
          env,
          "/trains/betweenStations",
          {
            fromStationCode: fromCode,
            toStationCode: toCode,
            dateOfJourney: dateRes.isoDate
          },
          fetchImpl,
          timeoutMs
        );
        if (partner.configured && partner.ok && Array.isArray(partner.data?.trains)) {
          const trains = partner.data.trains.map((t) => ({
            trainNumber: coerceOptionalString(t.trainNumber || t.train_number),
            trainName: coerceOptionalString(t.trainName || t.train_name),
            sourceStation: coerceOptionalString(t.from || fromCode),
            destinationStation: coerceOptionalString(t.to || toCode),
            departureTime: coerceOptionalString(t.departureTime || t.from_std),
            arrivalTime: coerceOptionalString(t.arrivalTime || t.to_sta),
            duration: coerceOptionalString(t.duration),
            operatingDays: t.runningDays || t.operatingDays || null,
            availableClasses: Array.isArray(t.classes) ? t.classes : [],
            fareRange: coerceOptionalString(t.fareRange) || null,
            availabilityStatus: coerceOptionalString(t.availabilityStatus) || "Verified via Rail API",
            bookingUrl: urls.irctcUrl,
            verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
          }));

          await activeStorage
            .saveRecord(STORAGE_AREAS.TRAIN_SCHEDULES, {
              fromCode,
              toCode,
              dateIso: dateRes.isoDate,
              source: "Authorized Rail API",
              liveInventorySupported: true,
              trains: trains.slice(0, 10)
            })
            .catch(() => null);

          if (activeSupabase && trains.length > 0) {
            await activeSupabase
              .persistTrainResults({
                trains: trains.slice(0, 10),
                networkType: "intercity_rail",
                source: "Authorized Rail API"
              })
              .catch(() => null);
          }

          return {
            ok: true,
            source: "Authorized Rail API",
            verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
            liveInventorySupported: true,
            lastCheckedAt: timestamp.iso,
            fromStation: fromCode,
            toStation: toCode,
            dateIso: dateRes.isoDate,
            dateReadable: dateRes.readableDate,
            passengers,
            travelClass: travelClass || null,
            trains,
            officialUrls: urls,
            richPayload: {
              bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
              lastCheckedAt: timestamp.istLabel,
              trains,
              providerAction: {
                label: "Open Official IRCTC",
                url: urls.irctcUrl,
                provider: "IRCTC"
              }
            }
          };
        }
      } catch {
        // Fall through cleanly
      }

      // 1b. Free local Feed-B tier (headed IRCTC browser on home PC, live trains)
      const feed = await fetchFeedBItems({
        env,
        fetchImpl,
        platform: "irctc",
        query: `${source} to ${destination}`,
        fromStation: source,
        toStation: destination,
        date: dateRes.isoDate,
        timeoutMs,
        requirePriced: false
      });
      if (feed?.items?.length) {
        const trains = feed.items
          .map((it) => {
            const numMatch = String(it.name).match(/\b\d{5}\b/);
            const trainNumber = numMatch ? numMatch[0] : "";
            const trainName =
              String(it.name).replace(/\(\d{5}\)/, "").replace(/\s+/g, " ").trim() || it.name;
            const depTime =
              (String(it.variant || "").match(/\b\d{1,2}:\d{2}\b/) || [])[0] || null;
            return {
              trainNumber,
              trainName,
              sourceStation: fromCode,
              destinationStation: toCode,
              departureTime: depTime,
              arrivalTime: null,
              duration: null,
              operatingDays: null,
              availableClasses: [],
              fareRange: it.price !== null ? `₹${it.price}` : null,
              availabilityStatus: "Provider Reported (Feed-B)",
              bookingUrl: urls.irctcUrl,
              verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
            };
          })
          .filter((t) => t.trainNumber || t.trainName);
        if (trains.length > 0) {
          return {
            ok: true,
            source: "Feed-B (IRCTC local browser)",
            verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
            timetableDiscoveryOnly: true,
            liveInventorySupported: false,
            missingLiveInventory: true,
            lastCheckedAt: feed.collectedAt || timestamp.iso,
            fromStation: fromCode,
            toStation: toCode,
            dateIso: dateRes.isoDate,
            dateReadable: dateRes.readableDate,
            passengers,
            travelClass: travelClass || null,
            trains,
            officialUrls: urls,
            note: "Live train list from IRCTC via Feed-B. Exact fares and seat availability are shown on IRCTC after class selection/login.",
            richPayload: {
              bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
              verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
              lastCheckedAt: timestamp.istLabel,
              trains,
              providerAction: {
                label: "Check Live Availability on IRCTC",
                url: urls.irctcUrl,
                provider: "IRCTC"
              }
            }
          };
        }
      }

      // 2. Primary Apify Google Search (`apify/google-search-scraper`) strictly for scheduled timetable discovery
      // NEVER claims to supply live IRCTC inventory, fares, or seat availability!
      let searchResults = [];
      let searchSource = null;
      const query = `trains from ${source} to ${destination} schedule timings timetable`;

      if (activeApifyClient?.isConfigured?.()) {
        const gsSpec = PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH;
        const input = gsSpec.buildInput({ query, maxResults: 8 });
        const runRes = await activeApifyClient.runActorAndGetDataset({
          platformKey: "google_search",
          actorId: gsSpec.actorId,
          actorApiId: gsSpec.actorApiId,
          actorSpec: gsSpec,
          input,
          query,
          maxItems: 5
        });

        if (runRes.ok && Array.isArray(runRes.items) && runRes.items.length > 0) {
          searchSource = gsSpec.actorId;
          searchResults = normalizeGoogleSearchItems(runRes.items, {
            query,
            intent: "TRAIN_SEARCH",
            retrievedAt: runRes.retrievedAt || timestamp.iso
          }).map((n) => ({
            title: n.title,
            snippet: n.description,
            url: n.source_url
          }));
        }
      }

      // 3. Permitted web search fallback
      if (searchResults.length === 0 && webSearchTool && typeof webSearchTool.function === "function") {
        const sr = await webSearchTool.function({ query, maxResults: 6 });
        if (sr?.ok && Array.isArray(sr.results)) {
          searchSource = sr.source;
          searchResults = sr.results;
        }
      }

      let trains = extractTrainsFromSearchResults(searchResults, {
        source,
        destination,
        dateReadable: dateRes.readableDate,
        urls
      });

      if (trains.length === 0 && searchResults.length > 0) {
        const candidateUrls = searchResults.map((r) => coerceOptionalString(r.url)).filter(Boolean);
        const inspectedMap = await inspectTopCandidateUrls(candidateUrls, {
          fetchImpl,
          timeoutMs: Math.min(timeoutMs, 3200),
          limit: 2
        });
        const inspectedTexts = [];
        for (const page of inspectedMap.values()) {
          inspectedTexts.push(`${page.title || ""} ${page.description || ""}`);
        }
        trains = extractTrainsFromTexts(inspectedTexts, {
          source,
          destination,
          dateReadable: dateRes.readableDate,
          urls
        });
      }

      await activeStorage
        .saveRecord(STORAGE_AREAS.TRAIN_SCHEDULES, {
          fromCode,
          toCode,
          dateIso: dateRes.isoDate,
          source: searchSource || "Official Railway Enquiry Handoff",
          timetableDiscoveryOnly: true,
          liveInventorySupported: false,
          trains: trains.slice(0, 10)
        })
        .catch(() => null);

      if (activeSupabase && trains.length > 0) {
        await activeSupabase
          .persistTrainResults({
            trains: trains.slice(0, 10),
            networkType: "intercity_rail",
            source: searchSource || "Official Railway Enquiry Handoff"
          })
          .catch(() => null);
      }

      return {
        ok: true,
        source: searchSource || "Official Railway Enquiry Handoff",
        verificationStatus:
          trains.length > 0
            ? DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
            : DATA_VERIFICATION_STATUS.UNAVAILABLE,
        timetableDiscoveryOnly: true,
        liveInventorySupported: false,
        missingLiveInventory: true,
        lastCheckedAt: timestamp.iso,
        fromStation: fromCode,
        toStation: toCode,
        dateIso: dateRes.isoDate,
        dateReadable: dateRes.readableDate,
        passengers,
        travelClass: travelClass || null,
        trains,
        officialUrls: urls,
        note:
          "Static timetable discovery only. Live IRCTC PRS seat availability, fares, and ticket booking require an authorized Rail API (RAIL_API_BASE_URL / RAIL_API_KEY) or opening IRCTC directly.",
        richPayload: {
          bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
          verificationStatus:
            trains.length > 0
              ? DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
              : DATA_VERIFICATION_STATUS.UNAVAILABLE,
          lastCheckedAt: timestamp.istLabel,
          trains,
          providerAction: {
            label: "Check Live Availability on IRCTC",
            url: urls.irctcUrl,
            provider: "IRCTC"
          }
        }
      };
    },

    async getTrainSchedule(args = {}) {
      const trainNumber = coerceOptionalString(args.trainNumber);
      if (!trainNumber) {
        return {
          ok: false,
          error: "MISSING_TRAIN_NUMBER",
          message: "Please provide the 5-digit train number to look up its schedule."
        };
      }
      const timestamp = buildVerifiedTimestamp(nowProvider);

      try {
        const partner = await callAuthorizedRailPartner(
          env,
          "/trains/schedule",
          { trainNo: trainNumber },
          fetchImpl,
          timeoutMs
        );
        if (partner.configured && partner.ok && partner.data) {
          return {
            ok: true,
            verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
            lastCheckedAt: timestamp.iso,
            trainNumber,
            schedule: partner.data
          };
        }
      } catch {
        // Fall through
      }

      if (activeApifyClient?.isConfigured?.()) {
        const gsSpec = PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH;
        const query = `${trainNumber} train route schedule timings indian railways`;
        const runRes = await activeApifyClient.runActorAndGetDataset({
          platformKey: "google_search",
          actorId: gsSpec.actorId,
          actorApiId: gsSpec.actorApiId,
          actorSpec: gsSpec,
          input: gsSpec.buildInput({ query, maxResults: 5 }),
          query,
          maxItems: 3
        });

        if (runRes.ok && Array.isArray(runRes.items) && runRes.items.length > 0) {
          const results = normalizeGoogleSearchItems(runRes.items, {
            query,
            intent: "TRAIN_SEARCH",
            retrievedAt: runRes.retrievedAt || timestamp.iso
          }).map((n) => ({
            title: n.title,
            snippet: n.description,
            url: n.source_url
          }));

          if (results.length > 0) {
            return {
              ok: true,
              source: gsSpec.actorId,
              verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
              timetableDiscoveryOnly: true,
              liveInventorySupported: false,
              lastCheckedAt: timestamp.iso,
              trainNumber,
              results,
              bookingUrl: "https://www.irctc.co.in/nget/train-search"
            };
          }
        }
      }

      if (webSearchTool && typeof webSearchTool.function === "function") {
        const sr = await webSearchTool.function({
          query: `${trainNumber} train route schedule timings`,
          maxResults: 4
        });
        if (sr?.ok && Array.isArray(sr.results) && sr.results.length > 0) {
          return {
            ok: true,
            verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
            timetableDiscoveryOnly: true,
            liveInventorySupported: false,
            lastCheckedAt: timestamp.iso,
            trainNumber,
            results: sr.results,
            bookingUrl: "https://www.irctc.co.in/nget/train-search"
          };
        }
      }

      return {
        ok: false,
        error: "SCHEDULE_UNAVAILABLE",
        verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
        message: `Live schedule for train ${trainNumber} could not be verified right now.`
      };
    },

    async getTrainFare(args = {}) {
      const trainNumber = coerceOptionalString(args.trainNumber);
      const source = resolveStationCode(args.source || args.from);
      const destination = resolveStationCode(args.destination || args.to);
      const travelClass = coerceOptionalString(args.travelClass || args.className) || "SL";
      const timestamp = buildVerifiedTimestamp(nowProvider);

      if (!trainNumber || !source || !destination) {
        return {
          ok: false,
          error: "MISSING_FARE_PARAMS",
          message: "Please provide train number, source station, and destination station to check fare."
        };
      }

      try {
        const partner = await callAuthorizedRailPartner(
          env,
          "/trains/fare",
          { trainNo: trainNumber, fromStationCode: source, toStationCode: destination, classType: travelClass },
          fetchImpl,
          timeoutMs
        );
        if (partner.configured && partner.ok && partner.data) {
          return {
            ok: true,
            verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
            lastCheckedAt: timestamp.iso,
            trainNumber,
            source,
            destination,
            travelClass,
            fare: partner.data
          };
        }
      } catch {
        // Fall through
      }

      return {
        ok: true,
        verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
        missingProvider: true,
        lastCheckedAt: timestamp.iso,
        trainNumber,
        source,
        destination,
        travelClass,
        message:
          "Live IRCTC PRS fare cannot be verified without an authorized IRCTC enquiry partner key. Please check the exact fare on IRCTC.",
        bookingUrl: "https://www.irctc.co.in/nget/train-search"
      };
    },

    async getTrainSeatAvailability(args = {}) {
      const trainNumber = coerceOptionalString(args.trainNumber);
      const source = resolveStationCode(args.source || args.from);
      const destination = resolveStationCode(args.destination || args.to);
      const travelClass = coerceOptionalString(args.travelClass || args.className) || "SL";
      const quota = coerceOptionalString(args.quota) || "GN";
      const dateRes = resolveAsiaKolkataDate(args.date, nowProvider);
      if (!dateRes.ok) {
        return { ok: false, error: dateRes.error, message: dateRes.message };
      }

      const timestamp = buildVerifiedTimestamp(nowProvider);
      if (!trainNumber || !source || !destination) {
        return {
          ok: false,
          error: "MISSING_AVAILABILITY_PARAMS",
          message: "Please specify train number, source, destination, date, and class."
        };
      }

      try {
        const partner = await callAuthorizedRailPartner(
          env,
          "/trains/availability",
          {
            trainNo: trainNumber,
            fromStationCode: source,
            toStationCode: destination,
            date: dateRes.isoDate,
            classType: travelClass,
            quota
          },
          fetchImpl,
          timeoutMs
        );
        if (partner.configured && partner.ok && partner.data) {
          return {
            ok: true,
            verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
            lastCheckedAt: timestamp.iso,
            trainNumber,
            source,
            destination,
            dateIso: dateRes.isoDate,
            dateReadable: dateRes.readableDate,
            travelClass,
            quota,
            availability: partner.data
          };
        }
      } catch {
        // Fall through
      }

      return {
        ok: true,
        verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
        missingProvider: true,
        lastCheckedAt: timestamp.iso,
        trainNumber,
        source,
        destination,
        dateIso: dateRes.isoDate,
        dateReadable: dateRes.readableDate,
        travelClass,
        quota,
        message:
          "Live Confirmed/RAC/Waitlist status requires an authorized IRCTC PRS enquiry partner API. I will not fabricate seat availability. Please check live availability on IRCTC.",
        bookingUrl: "https://www.irctc.co.in/nget/train-search"
      };
    },

    async getTrainBookingDetails(args = {}) {
      const trainNumber = coerceOptionalString(args.trainNumber);
      const trainName = coerceOptionalString(args.trainName);
      const source = resolveStationCode(args.source || args.from);
      const destination = resolveStationCode(args.destination || args.to);
      const dateRes = resolveAsiaKolkataDate(args.date, nowProvider);
      const travelClass = coerceOptionalString(args.travelClass || args.className) || "SL";
      const passengers = coerceOptionalNumber(args.passengers || args.passengerCount) || 1;
      const farePerPassenger = coerceOptionalNumber(args.fare);
      const availabilityStatus =
        coerceOptionalString(args.availabilityStatus) || "Verify live on IRCTC";
      const timestamp = buildVerifiedTimestamp(nowProvider);

      const bookingUrl =
        coerceOptionalString(args.bookingUrl) || "https://www.irctc.co.in/nget/train-search";

      const summary = {
        serviceType: "train",
        provider: "IRCTC",
        trainNumber: trainNumber || "Select on IRCTC",
        trainName: trainName || "",
        source,
        destination,
        date: dateRes.ok ? dateRes.readableDate : coerceOptionalString(args.date),
        travelClass,
        passengers,
        availabilityStatus,
        ticketPrice: farePerPassenger,
        totalAmount: farePerPassenger !== null ? Number((farePerPassenger * passengers).toFixed(2)) : null,
        currency: "INR",
        verificationStatus:
          farePerPassenger !== null
            ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED
            : DATA_VERIFICATION_STATUS.UNAVAILABLE,
        bookingUrl,
        bookingState: BOOKING_STATES.AWAITING_USER_CONFIRMATION,
        confirmationPrompt: "Would you like me to continue to the official IRCTC booking page?"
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

    async openTrainBooking(args = {}) {
      if (args.confirmed !== true) {
        return {
          ok: false,
          error: "CONFIRMATION_REQUIRED",
          bookingState: BOOKING_STATES.AWAITING_USER_CONFIRMATION,
          message: "Would you like me to continue to the official IRCTC booking page?"
        };
      }
      const bookingUrl =
        coerceOptionalString(args.bookingUrl) || "https://www.irctc.co.in/nget/train-search";

      return {
        ok: true,
        bookingState: BOOKING_STATES.OPENING_PROVIDER,
        provider: "IRCTC",
        bookingUrl,
        message:
          "Opening the official IRCTC booking page. Complete your login, OTP, and payment directly on IRCTC.",
        richPayload: {
          bookingState: BOOKING_STATES.OPENING_PROVIDER,
          providerAction: {
            label: "Continue to Official IRCTC",
            url: bookingUrl,
            autoOpen: true,
            provider: "IRCTC"
          }
        }
      };
    }
  };
}
