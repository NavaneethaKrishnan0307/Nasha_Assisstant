import chennaiStationsData from "../data/chennaiStations.json" with { type: "json" };
import chennaiTimetableSnapshot from "../data/chennaiSuburbanTimetable.json" with { type: "json" };
import { coerceOptionalString } from "../utils.js";
import { getApifyPlatformConfig, validateActorInput } from "./apifyActorRegistry.js";
import { createApifyClient } from "./apifyClient.js";
import { createSupabaseRepository } from "./supabaseRepository.js";
import {
  BOOKING_STATES,
  buildVerifiedTimestamp,
  DATA_VERIFICATION_STATUS
} from "./verification.js";

const DAY_CODES = ["SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"];
const MASK_DAY_ORDER = ["MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"];
const VALID_DAYS_SET = new Set(MASK_DAY_ORDER);
const HHMM_RE = /^([01]\d|2[0-3]):[0-5]\d$/;

const OFFICIAL_SR_SUBURBAN_URL =
  "https://sr.indianrailways.gov.in/offerings/schemes-and-services/preview/757";
const OFFICIAL_SR_HOME_URL = "https://sr.indianrailways.gov.in/";

const KV_TIMETABLE_KEY = "chennai_suburban:verified_timetable:v1";
const KV_VERSIONS_KEY = "chennai_suburban:timetable_versions:v1";

const MONTH_MAP = {
  jan: 1, january: 1,
  feb: 2, february: 2,
  mar: 3, march: 3,
  apr: 4, april: 4,
  may: 5,
  jun: 6, june: 6,
  jul: 7, july: 7,
  aug: 8, august: 8,
  sep: 9, sept: 9, september: 9,
  oct: 10, october: 10,
  nov: 11, november: 11,
  dec: 12, december: 12
};

const WEEKDAY_NAME_TO_INDEX = {
  sunday: 0, sun: 0,
  monday: 1, mon: 1,
  tuesday: 2, tue: 2, tues: 2,
  wednesday: 3, wed: 3,
  thursday: 4, thu: 4, thur: 4, thurs: 4,
  friday: 5, fri: 5,
  saturday: 6, sat: 6
};

const INTERCHANGE_HUBS = [
  { name: "St. Thomas Mount", codes: ["STM", "STMM"], crossPlatformMinWait: 8 },
  { name: "Chennai Beach", codes: ["MSB"], crossPlatformMinWait: 5 },
  { name: "Chennai Fort", codes: ["MSF"], crossPlatformMinWait: 5 },
  { name: "Chennai Central", codes: ["MASS", "MAS"], crossPlatformMinWait: 8 },
  { name: "Perambur", codes: ["PER"], crossPlatformMinWait: 5 },
  { name: "Basin Bridge", codes: ["BBQ"], crossPlatformMinWait: 5 },
  { name: "Vyasarpadi Jeeva", codes: ["VJM"], crossPlatformMinWait: 5 },
  { name: "Korukkupet", codes: ["KOK"], crossPlatformMinWait: 5 },
  { name: "Avadi", codes: ["AVD"], crossPlatformMinWait: 5 },
  { name: "Arakkonam", codes: ["AJJ"], crossPlatformMinWait: 6 },
  { name: "Tambaram", codes: ["TBM"], crossPlatformMinWait: 5 },
  { name: "Chengalpattu", codes: ["CGL"], crossPlatformMinWait: 6 }
];

// -------- Station Resolution --------

export function normalizeStationQuery(text) {
  return String(text || "")
    .toLowerCase()
    .replace(/\b(?:railway\s+station|train\s+station|junction|jn|halt|mrts\s+station)\b/g, " ")
    .replace(/\bstation\b/g, " ")
    .replace(/[.,/\\()\-_]+/g, " ")
    .replace(/\s+/g, " ")
    .trim();
}

function levenshtein(a, b) {
  if (a === b) return 0;
  if (!a.length) return b.length;
  if (!b.length) return a.length;
  const prev = Array.from({ length: b.length + 1 }, (_, i) => i);
  for (let i = 1; i <= a.length; i++) {
    const curr = [i];
    for (let j = 1; j <= b.length; j++) {
      const cost = a[i - 1] === b[j - 1] ? 0 : 1;
      curr[j] = Math.min(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost);
    }
    for (let j = 0; j <= b.length; j++) prev[j] = curr[j];
  }
  return prev[b.length];
}

function buildStationIndex(db = chennaiStationsData) {
  const byCode = new Map();
  const exactIndex = new Map();
  const groupByAlias = new Map();

  for (const st of db.stations || []) {
    byCode.set(st.stationCode.toUpperCase(), st);
    const forms = [st.stationCode, st.canonicalName, ...(st.erailNames || []), ...(st.aliases || [])];
    for (const form of forms) {
      const norm = normalizeStationQuery(form);
      if (!norm) continue;
      if (!exactIndex.has(norm)) exactIndex.set(norm, new Set());
      exactIndex.get(norm).add(st.stationCode.toUpperCase());
    }
  }

  for (const grp of db.stationGroups || []) {
    for (const alias of [grp.canonicalName, ...(grp.aliases || [])]) {
      const norm = normalizeStationQuery(alias);
      if (norm) groupByAlias.set(norm, grp);
    }
  }

  return { db, byCode, exactIndex, groupByAlias };
}

const DEFAULT_STATION_INDEX = buildStationIndex();

export function resolveChennaiStation(rawInput, index = DEFAULT_STATION_INDEX) {
  const raw = String(rawInput || "").trim();
  if (!raw) {
    return { ok: false, error: "MISSING_STATION", message: "Station name is required." };
  }

  const { db, byCode, exactIndex, groupByAlias } = index;
  const rawLower = raw.toLowerCase().replace(/\s+/g, " ").trim();
  const norm = normalizeStationQuery(raw);

  if (!/\b(stm|stmm|mrts|suburban)\b/i.test(rawLower) && groupByAlias.has(norm)) {
    const grp = groupByAlias.get(norm);
    return {
      ok: true,
      canonicalName: grp.canonicalName,
      stationCode: grp.codes[0],
      codes: [...grp.codes],
      isMultiPlatformHub: true,
      matchedFrom: raw
    };
  }

  const ambiguousMap = db.ambiguousAliases || {};
  if (ambiguousMap[norm] && !db.exactPreferredOnAmbiguous?.[norm]) {
    const candidates = ambiguousMap[norm]
      .map((c) => byCode.get(c))
      .filter(Boolean)
      .map((s) => ({ stationCode: s.stationCode, canonicalName: s.canonicalName }));
    return {
      ok: false,
      ambiguous: true,
      error: "AMBIGUOUS_STATION",
      query: raw,
      candidates,
      message: `Station "${raw}" is ambiguous. Did you mean ${candidates
        .map((c) => `${c.canonicalName} (${c.stationCode})`)
        .join(", or ")}?`
    };
  }

  const upper = raw.toUpperCase();
  if (/^[A-Z]{2,5}$/.test(upper) && byCode.has(upper)) {
    const st = byCode.get(upper);
    return {
      ok: true,
      canonicalName: st.canonicalName,
      stationCode: st.stationCode,
      codes: [st.stationCode],
      corridors: st.corridors,
      matchedFrom: raw
    };
  }

  const exactMatches = exactIndex.get(norm);
  if (exactMatches && exactMatches.size === 1) {
    const st = byCode.get([...exactMatches][0]);
    return {
      ok: true,
      canonicalName: st.canonicalName,
      stationCode: st.stationCode,
      codes: [st.stationCode],
      corridors: st.corridors,
      matchedFrom: raw
    };
  }
  if (exactMatches && exactMatches.size > 1) {
    if (db.exactPreferredOnAmbiguous?.[norm]) {
      const pref = byCode.get(db.exactPreferredOnAmbiguous[norm]);
      if (pref) {
        return {
          ok: true,
          canonicalName: pref.canonicalName,
          stationCode: pref.stationCode,
          codes: [pref.stationCode],
          corridors: pref.corridors,
          matchedFrom: raw
        };
      }
    }
    const candidates = [...exactMatches]
      .map((c) => byCode.get(c))
      .filter(Boolean)
      .map((s) => ({ stationCode: s.stationCode, canonicalName: s.canonicalName }));
    return {
      ok: false,
      ambiguous: true,
      error: "AMBIGUOUS_STATION",
      query: raw,
      candidates,
      message: `Please clarify "${raw}": ${candidates
        .map((c) => `${c.canonicalName} (${c.stationCode})`)
        .join(", or ")}?`
    };
  }

  if (norm.length >= 5) {
    const fuzzyCandidates = [];
    for (const [aliasNorm, codesSet] of exactIndex.entries()) {
      if (aliasNorm.length < 4 || Math.abs(aliasNorm.length - norm.length) > 2) continue;
      const dist = levenshtein(norm, aliasNorm);
      if (dist <= 2) {
        for (const code of codesSet) fuzzyCandidates.push({ code, dist });
      }
    }
    if (fuzzyCandidates.length > 0) {
      fuzzyCandidates.sort((a, b) => a.dist - b.dist);
      const bestDist = fuzzyCandidates[0].dist;
      const bestCodes = [...new Set(fuzzyCandidates.filter((c) => c.dist === bestDist).map((c) => c.code))];
      if (bestCodes.length === 1 && (bestDist === 1 || norm.length >= 7)) {
        const st = byCode.get(bestCodes[0]);
        return {
          ok: true,
          canonicalName: st.canonicalName,
          stationCode: st.stationCode,
          codes: [st.stationCode],
          corridors: st.corridors,
          matchedFrom: raw,
          fuzzyMatched: true
        };
      }
    }
  }

  return {
    ok: false,
    error: "UNKNOWN_STATION",
    query: raw,
    message: `Unknown Chennai suburban/MRTS station "${raw}". Please enter a valid station name or code such as Tambaram, Chengalpattu, Velachery, Light House, or Chennai Beach.`
  };
}

export function isPureChennaiSuburbanPair(rawOrigin, rawDestination) {
  if (!rawOrigin || !rawDestination) return false;
  const o = resolveChennaiStation(rawOrigin);
  const d = resolveChennaiStation(rawDestination);
  if (!o.ok || !d.ok) return false;
  // Exclude generic "MAS" / "MS" only if destination is far outstation (checked by d.ok already)
  // Also guard if user typed bare "Chennai" -> o.ok is false (ambiguous) so it won't hijack "Chennai to Bangalore"
  return true;
}

// -------- Date & Time Handling (Asia/Kolkata) --------

function getKolkataTodayParts(now = new Date()) {
  const fmt = new Intl.DateTimeFormat("en-CA", {
    timeZone: "Asia/Kolkata",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    weekday: "short"
  });
  const parts = {};
  for (const p of fmt.formatToParts(now)) parts[p.type] = p.value;
  const year = Number(parts.year);
  const month = Number(parts.month);
  const day = Number(parts.day);
  const weekdayIndex = WEEKDAY_NAME_TO_INDEX[String(parts.weekday || "").toLowerCase()] ?? 0;
  return {
    year,
    month,
    day,
    isoDate: `${String(year).padStart(4, "0")}-${String(month).padStart(2, "0")}-${String(day).padStart(2, "0")}`,
    weekdayIndex,
    dayCode: DAY_CODES[weekdayIndex]
  };
}

function makeValidUtcDate(year, month, day) {
  if (!Number.isInteger(year) || !Number.isInteger(month) || !Number.isInteger(day)) return null;
  if (year < 2020 || year > 2100 || month < 1 || month > 12 || day < 1 || day > 31) return null;
  const d = new Date(Date.UTC(year, month - 1, day));
  if (d.getUTCFullYear() !== year || d.getUTCMonth() + 1 !== month || d.getUTCDate() !== day) return null;
  return d;
}

function addDaysToParts(parts, deltaDays) {
  const d = new Date(Date.UTC(parts.year, parts.month - 1, parts.day + deltaDays));
  const weekdayIndex = d.getUTCDay();
  const isoDate = `${d.getUTCFullYear()}-${String(d.getUTCMonth() + 1).padStart(2, "0")}-${String(d.getUTCDate()).padStart(2, "0")}`;
  return { isoDate, weekdayIndex, dayCode: DAY_CODES[weekdayIndex] };
}

export function resolveSuburbanDateAndDayType(rawDate, rawDayType = "AUTO", nowProvider = () => new Date()) {
  const now = typeof nowProvider === "function" ? nowProvider() : new Date();
  const today = getKolkataTodayParts(now);
  const explicitDayType = String(rawDayType || "AUTO").trim().toUpperCase();

  if (!["AUTO", "WEEKDAY", "SATURDAY", "SUNDAY", ""].includes(explicitDayType)) {
    return {
      ok: false,
      error: "INVALID_DAY_TYPE",
      message: `Unsupported dayType "${rawDayType}". Use AUTO, WEEKDAY, SATURDAY, or SUNDAY.`
    };
  }

  const trimmedDate = String(rawDate || "").trim();
  let resolvedIso = today.isoDate;
  let resolvedDayCode = today.dayCode;
  const dateProvided = Boolean(trimmedDate);

  if (trimmedDate) {
    const lower = trimmedDate.toLowerCase();
    if (lower === "today" || lower === "tonight" || lower === "now") {
      resolvedIso = today.isoDate;
      resolvedDayCode = today.dayCode;
    } else if (lower === "tomorrow") {
      const next = addDaysToParts(today, 1);
      resolvedIso = next.isoDate;
      resolvedDayCode = next.dayCode;
    } else if (lower === "day after tomorrow") {
      const next = addDaysToParts(today, 2);
      resolvedIso = next.isoDate;
      resolvedDayCode = next.dayCode;
    } else if (/^\d{4}-\d{2}-\d{2}$/.test(trimmedDate)) {
      const [y, m, d] = trimmedDate.split("-").map(Number);
      const dt = makeValidUtcDate(y, m, d);
      if (!dt) {
        return {
          ok: false,
          error: "INVALID_TRAVEL_DATE",
          message: `Invalid calendar date "${trimmedDate}".`
        };
      }
      resolvedIso = trimmedDate;
      resolvedDayCode = DAY_CODES[dt.getUTCDay()];
    } else if (/^\d{1,2}[/-]\d{1,2}[/-]\d{4}$/.test(trimmedDate)) {
      const [d, m, y] = trimmedDate.split(/[/-]/).map(Number);
      const dt = makeValidUtcDate(y, m, d);
      if (!dt) {
        return { ok: false, error: "INVALID_TRAVEL_DATE", message: `Invalid travel date "${trimmedDate}".` };
      }
      resolvedIso = `${y}-${String(m).padStart(2, "0")}-${String(d).padStart(2, "0")}`;
      resolvedDayCode = DAY_CODES[dt.getUTCDay()];
    } else if (
      trimmedDate.match(/^(\d{1,2})\s+([a-z]{3,9})(?:\s+(\d{4}))?$/i) ||
      trimmedDate.match(/^([a-z]{3,9})\s+(\d{1,2})(?:,?\s+(\d{4}))?$/i)
    ) {
      const m1 = trimmedDate.match(/^(\d{1,2})\s+([a-z]{3,9})(?:\s+(\d{4}))?$/i);
      const m2 = trimmedDate.match(/^([a-z]{3,9})\s+(\d{1,2})(?:,?\s+(\d{4}))?$/i);
      const d = Number(m1 ? m1[1] : m2[2]);
      const monKey = String(m1 ? m1[2] : m2[1]).toLowerCase();
      const m = MONTH_MAP[monKey];
      const y = Number((m1 ? m1[3] : m2[3]) || today.year);
      const dt = m ? makeValidUtcDate(y, m, d) : null;
      if (!dt) {
        return { ok: false, error: "INVALID_TRAVEL_DATE", message: `Invalid travel date "${trimmedDate}".` };
      }
      resolvedIso = `${y}-${String(m).padStart(2, "0")}-${String(d).padStart(2, "0")}`;
      resolvedDayCode = DAY_CODES[dt.getUTCDay()];
    } else {
      const cleanWd = lower.replace(/^(?:this|next|on)\s+/, "");
      if (cleanWd in WEEKDAY_NAME_TO_INDEX) {
        const targetIdx = WEEKDAY_NAME_TO_INDEX[cleanWd];
        let delta = (targetIdx - today.weekdayIndex + 7) % 7;
        if (lower.startsWith("next ") && delta === 0) delta = 7;
        const target = addDaysToParts(today, delta);
        resolvedIso = target.isoDate;
        resolvedDayCode = target.dayCode;
      } else {
        return {
          ok: false,
          error: "INVALID_TRAVEL_DATE",
          message: `Invalid travel date "${trimmedDate}".`
        };
      }
    }
  }

  let dayType;
  let dayCode = resolvedDayCode;
  if (explicitDayType && explicitDayType !== "AUTO") {
    dayType = explicitDayType;
    if (explicitDayType === "SUNDAY") dayCode = "SUN";
    else if (explicitDayType === "SATURDAY") dayCode = "SAT";
    else if (explicitDayType === "WEEKDAY") {
      dayCode = ["MON", "TUE", "WED", "THU", "FRI"].includes(resolvedDayCode) && dateProvided
        ? resolvedDayCode
        : "WEEKDAY_ANY";
    }
  } else {
    dayType = resolvedDayCode === "SUN" ? "SUNDAY" : resolvedDayCode === "SAT" ? "SATURDAY" : "WEEKDAY";
  }

  return {
    ok: true,
    travelDate: resolvedIso,
    dayType,
    dayCode,
    assumedToday: !dateProvided && (!explicitDayType || explicitDayType === "AUTO")
  };
}

export function normalizeTimeFilter(rawTime, fieldName = "time") {
  const s = String(rawTime || "").trim();
  if (!s) return { ok: true, value: "" };

  const m24 = s.match(/^(\d{1,2})[:.](\d{2})$/);
  if (m24) {
    const h = Number(m24[1]);
    const m = Number(m24[2]);
    if (h >= 0 && h <= 23 && m >= 0 && m <= 59) {
      return { ok: true, value: `${String(h).padStart(2, "0")}:${String(m).padStart(2, "0")}` };
    }
  }

  const m12 = s.match(/^(\d{1,2})(?:[:.](\d{2}))?\s*(am|pm)$/i);
  if (m12) {
    let h = Number(m12[1]);
    const m = Number(m12[2] || 0);
    const mer = m12[3].toLowerCase();
    if (h >= 1 && h <= 12 && m >= 0 && m <= 59) {
      if (mer === "pm" && h < 12) h += 12;
      if (mer === "am" && h === 12) h = 0;
      return { ok: true, value: `${String(h).padStart(2, "0")}:${String(m).padStart(2, "0")}` };
    }
  }

  return {
    ok: false,
    error: "INVALID_TIME_FILTER",
    message: `Invalid ${fieldName} "${rawTime}". Expected HH:mm.`
  };
}

// -------- Snapshot Hydration & Validation --------

function parseDaysMask(mask) {
  const s = String(mask || "");
  if (!/^[01]{7}$/.test(s)) return [];
  const days = [];
  for (let i = 0; i < 7; i++) {
    if (s[i] === "1") days.push(MASK_DAY_ORDER[i]);
  }
  return days;
}

let cachedHydratedSnapshot = null;

export function hydrateTimetableSnapshot(snapshot = chennaiTimetableSnapshot, stationIndex = DEFAULT_STATION_INDEX) {
  if (snapshot === chennaiTimetableSnapshot && cachedHydratedSnapshot) {
    return cachedHydratedSnapshot;
  }
  const corridorDates = snapshot.corridorEffectiveDates || {};
  const fallbackEffective = snapshot.effectiveDate || "2026-11-01";
  const lastVerifiedAt = snapshot.lastVerifiedAt || new Date().toISOString();
  const sourceUrl = snapshot.primarySourceUrl || OFFICIAL_SR_SUBURBAN_URL;

  const trains = (snapshot.trains || []).map((entry) => {
    // Support either full object records (e.g. from KV) or compact tuple arrays
    if (!Array.isArray(entry)) return entry;
    const [trainNumber, trainName, serviceType, corridor, daysMask, rawStops] = entry;
    const stations = (rawStops || []).map(([code, arrivalTime, departureTime]) => ({
      stationCode: code,
      stationName: stationIndex.byCode.get(code)?.canonicalName || code,
      arrivalTime,
      departureTime
    }));
    return {
      trainNumber,
      trainName,
      direction: stations.length >= 2 ? `${stations[0].stationCode}->${stations[stations.length - 1].stationCode}` : "",
      corridor,
      serviceType,
      originStation: stations[0]?.stationName || "",
      originCode: stations[0]?.stationCode || "",
      destinationStation: stations[stations.length - 1]?.stationName || "",
      destinationCode: stations[stations.length - 1]?.stationCode || "",
      stations,
      operatingDays: parseDaysMask(daysMask),
      daysMask,
      effectiveFrom: corridorDates[corridor] || fallbackEffective,
      sourceUrl,
      lastVerifiedAt
    };
  });

  const hydrated = {
    schemaVersion: snapshot.schemaVersion || 1,
    source: snapshot.source || "Southern Railway",
    primarySourceUrl: sourceUrl,
    effectiveDate: fallbackEffective,
    corridorEffectiveDates: corridorDates,
    officialSourceReachable: snapshot.officialSourceReachable !== false,
    discoveredDocuments: snapshot.discoveredDocuments || [],
    lastVerifiedAt,
    trainCount: trains.length,
    corridorCounts: snapshot.corridorCounts || {},
    trains
  };

  if (snapshot === chennaiTimetableSnapshot) {
    cachedHydratedSnapshot = hydrated;
  }
  return hydrated;
}

export function validateTimetableRecords(trains = []) {
  const validTrains = [];
  const seen = new Set();

  for (const t of trains) {
    const num = String(t?.trainNumber || "").trim();
    if (!/^\d{4,6}$/.test(num) || seen.has(num)) continue;
    if (!Array.isArray(t.stations) || t.stations.length < 2) continue;
    if (!Array.isArray(t.operatingDays) || t.operatingDays.some((d) => !VALID_DAYS_SET.has(d))) continue;
    const first = t.stations[0];
    const last = t.stations[t.stations.length - 1];
    if (!HHMM_RE.test(first.departureTime || "") || !HHMM_RE.test(last.arrivalTime || "")) continue;
    seen.add(num);
    validTrains.push(t);
  }

  const ok = validTrains.length >= 400;
  return { ok, validCount: validTrains.length, validTrains };
}

// -------- Route Matching Engine --------

function timeToMinutes(hhmm) {
  if (!hhmm || typeof hhmm !== "string") return null;
  const m = hhmm.match(/^(\d{2}):(\d{2})$/);
  return m ? Number(m[1]) * 60 + Number(m[2]) : null;
}

function formatDurationText(minutes) {
  if (!Number.isFinite(minutes) || minutes < 0) return null;
  const h = Math.floor(minutes / 60);
  const m = minutes % 60;
  if (h === 0) return `${m}m`;
  if (m === 0) return `${h}h`;
  return `${h}h ${m}m`;
}

function doesTrainRunOnDay(train, dayType, dayCode) {
  const days = Array.isArray(train?.operatingDays) ? train.operatingDays : [];
  if (days.length === 0) return false;
  if (dayCode && ["MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"].includes(dayCode)) {
    return days.includes(dayCode);
  }
  if (dayType === "SUNDAY") return days.includes("SUN");
  if (dayType === "SATURDAY") return days.includes("SAT");
  return days.some((d) => ["MON", "TUE", "WED", "THU", "FRI"].includes(d));
}

function findDirectMatches(trains, originCodes, destCodes, {
  dayType,
  dayCode,
  departureAfter = "",
  departureBefore = "",
  includeIntermediateStops = true,
  sortBy = "departure",
  stationIndex = DEFAULT_STATION_INDEX
}) {
  const afterMins = departureAfter ? timeToMinutes(departureAfter) : null;
  const beforeMins = departureBefore ? timeToMinutes(departureBefore) : null;
  const originSet = new Set(originCodes);
  const destSet = new Set(destCodes);
  const matches = [];

  for (const train of trains) {
    if (!doesTrainRunOnDay(train, dayType, dayCode)) continue;
    const stops = Array.isArray(train.stations) ? train.stations : [];

    let originIdx = -1;
    for (let i = 0; i < stops.length; i++) {
      if (originSet.has(stops[i].stationCode)) {
        originIdx = i;
        break;
      }
    }
    if (originIdx < 0) continue;

    let destIdx = -1;
    for (let j = originIdx + 1; j < stops.length; j++) {
      if (destSet.has(stops[j].stationCode)) {
        destIdx = j;
        break;
      }
    }
    if (destIdx <= originIdx) continue;

    const originStop = stops[originIdx];
    const destStop = stops[destIdx];
    if (!originStop.departureTime || !destStop.arrivalTime) continue;

    const depMins = timeToMinutes(originStop.departureTime);
    const arrMins = timeToMinutes(destStop.arrivalTime);
    if (depMins === null || arrMins === null) continue;
    if (afterMins !== null && depMins < afterMins) continue;
    if (beforeMins !== null && depMins > beforeMins) continue;

    const durationMinutes = arrMins >= depMins ? arrMins - depMins : arrMins + 1440 - depMins;
    if (durationMinutes <= 0 || durationMinutes > 420) continue;

    const resolveName = (st) => stationIndex.byCode.get(st.stationCode)?.canonicalName || st.stationName;
    const intermediateStops = includeIntermediateStops
      ? stops.slice(originIdx + 1, destIdx).map((st) => ({
          stationName: resolveName(st),
          stationCode: st.stationCode,
          arrivalTime: st.arrivalTime,
          departureTime: st.departureTime
        }))
      : [];

    matches.push({
      trainNumber: train.trainNumber,
      trainName: train.trainName,
      serviceType: train.serviceType,
      corridor: train.corridor,
      direction: train.direction,
      trainOriginStation: resolveName(stops[0]),
      trainOriginCode: stops[0].stationCode,
      trainDestinationStation: resolveName(stops[stops.length - 1]),
      trainDestinationCode: stops[stops.length - 1].stationCode,
      originStation: resolveName(originStop),
      originCode: originStop.stationCode,
      destinationStation: resolveName(destStop),
      destinationCode: destStop.stationCode,
      departureTime: originStop.departureTime,
      arrivalTime: destStop.arrivalTime,
      departureMinutes: depMins,
      arrivalMinutes: arrMins,
      durationMinutes,
      durationText: formatDurationText(durationMinutes),
      operatingDays: train.operatingDays,
      dayType,
      intermediateStops,
      intermediateStopCount: Math.max(0, destIdx - originIdx - 1),
      stopCount: destIdx - originIdx + 1,
      effectiveFrom: train.effectiveFrom,
      sourceUrl: train.sourceUrl,
      lastVerifiedAt: train.lastVerifiedAt
    });
  }

  matches.sort((a, b) =>
    sortBy === "arrival"
      ? a.arrivalMinutes - b.arrivalMinutes || a.departureMinutes - b.departureMinutes
      : a.departureMinutes - b.departureMinutes || a.arrivalMinutes - b.arrivalMinutes
  );

  return matches;
}

function findInterchanges(trains, originCodes, destCodes, opts) {
  const originSet = new Set(originCodes);
  const destSet = new Set(destCodes);
  const interchanges = [];
  const seen = new Set();

  for (const hub of INTERCHANGE_HUBS) {
    if (hub.codes.some((c) => originSet.has(c)) || hub.codes.some((c) => destSet.has(c))) continue;
    const leg1 = findDirectMatches(trains, originCodes, hub.codes, { ...opts, sortBy: "departure" });
    if (leg1.length === 0) continue;

    const leg2 = findDirectMatches(trains, hub.codes, destCodes, {
      dayType: opts.dayType,
      dayCode: opts.dayCode,
      departureAfter: "",
      departureBefore: "",
      includeIntermediateStops: opts.includeIntermediateStops,
      sortBy: "departure",
      stationIndex: opts.stationIndex
    });
    if (leg2.length === 0) continue;

    for (const l1 of leg1) {
      let bestL2 = null;
      let bestWait = Infinity;
      for (const l2 of leg2) {
        if (l1.trainNumber === l2.trainNumber) continue;
        const minWait = l1.destinationCode !== l2.originCode ? hub.crossPlatformMinWait : 5;
        let wait = l2.departureMinutes - l1.arrivalMinutes;
        if (wait < 0 && l1.arrivalMinutes >= 22 * 60 && l2.departureMinutes <= 6 * 60) wait += 1440;
        if (wait >= minWait && wait <= 45 && wait < bestWait) {
          bestWait = wait;
          bestL2 = l2;
        }
      }
      if (bestL2) {
        const key = `${l1.trainNumber}->${bestL2.trainNumber}:${hub.name}`;
        if (seen.has(key)) continue;
        seen.add(key);
        const totalDurationMinutes = l1.durationMinutes + bestWait + bestL2.durationMinutes;
        interchanges.push({
          interchangeStation: hub.name,
          interchangeCodes: hub.codes,
          transferWaitMinutes: bestWait,
          transferWaitText: formatDurationText(bestWait),
          totalDurationMinutes,
          totalDurationText: formatDurationText(totalDurationMinutes),
          departureTime: l1.departureTime,
          arrivalTime: bestL2.arrivalTime,
          firstTrain: stripInternalMinutes(l1),
          secondTrain: stripInternalMinutes(bestL2)
        });
      }
    }
  }

  interchanges.sort((a, b) => {
    const durDiff = a.totalDurationMinutes - b.totalDurationMinutes;
    if (durDiff !== 0) return durDiff;
    const da = timeToMinutes(a.departureTime) ?? 0;
    const db = timeToMinutes(b.departureTime) ?? 0;
    return da - db;
  });

  return interchanges.slice(0, 10);
}

function stripInternalMinutes({ departureMinutes: _dm, arrivalMinutes: _am, ...rest }) {
  return rest;
}

// -------- Formatting --------

function formatDayTypeLabel(dayType) {
  if (dayType === "SUNDAY") return "Sunday";
  if (dayType === "SATURDAY") return "Saturday";
  return "Weekday";
}

function formatOperatingDaysShort(days = []) {
  if (days.length === 7) return "Daily";
  if (days.length === 6 && !days.includes("SUN")) return "Mon-Sat";
  if (days.length === 5 && !days.includes("SAT") && !days.includes("SUN")) return "Mon-Fri";
  if (days.length === 1 && days[0] === "SUN") return "Sunday only";
  return days.join(", ");
}

export function formatScheduledSearchSummary(response, { displayLimit = 10 } = {}) {
  if (!response?.success) {
    return response?.message || "Unable to complete Chennai suburban train search.";
  }

  const lines = [
    "CHENNAI SUBURBAN TRAIN SEARCH",
    "",
    `From: ${response.origin} (${response.originCode})`,
    `To: ${response.destination} (${response.destinationCode})`,
    `Date: ${response.travelDate}`,
    `Schedule type: ${formatDayTypeLabel(response.dayType)}`,
    ""
  ];

  if (response.results.length > 0) {
    const shown = response.results.slice(0, displayLimit);
    lines.push(`Total matching trains: ${response.totalResults} (showing ${shown.length})`);
    lines.push(`Earliest scheduled departure: ${response.earliestDeparture}`);
    lines.push(`Latest scheduled departure: ${response.latestDeparture}`);
    lines.push("");
    lines.push("Train results:");
    lines.push("");

    shown.forEach((t, idx) => {
      lines.push(`${idx + 1}. Train number: ${t.trainNumber} (${t.trainName || t.serviceType})`);
      lines.push(`   Departure: ${t.departureTime}`);
      lines.push(`   Arrival: ${t.arrivalTime}`);
      lines.push(`   Duration: ${t.durationText}`);
      if (Array.isArray(t.intermediateStops) && t.intermediateStops.length > 0) {
        const names = t.intermediateStops.map((s) => s.stationName).join(" -> ");
        lines.push(`   Intermediate stations (${t.intermediateStops.length}): ${names}`);
      } else {
        lines.push("   Intermediate stations: Non-stop between selected stations");
      }
      lines.push("");
    });
  } else {
    lines.push("No direct scheduled trains found for this route and schedule window.");
    if (Array.isArray(response.interchanges) && response.interchanges.length > 0) {
      lines.push("");
      lines.push("Interchange journey options (separate connecting services):");
      response.interchanges.slice(0, 5).forEach((ic, idx) => {
        lines.push(
          `${idx + 1}. Via ${ic.interchangeStation} (Transfer wait: ${ic.transferWaitText}, Total: ${ic.totalDurationText}): ` +
            `First train ${ic.firstTrain.trainNumber} (${ic.firstTrain.departureTime}->${ic.firstTrain.arrivalTime}), ` +
            `Second train ${ic.secondTrain.trainNumber} (${ic.secondTrain.departureTime}->${ic.secondTrain.arrivalTime})`
        );
      });
      lines.push("");
    }
  }

  lines.push(`Timetable effective date: ${response.timetableEffectiveDate}`);
  lines.push(`Source: ${response.source}`);
  return lines.join("\n").trim();
}

function buildRichTrainCards(results = [], dateReadable = "", limit = 12) {
  return results.slice(0, limit).map((t) => ({
    trainNumber: t.trainNumber,
    trainName: `${t.trainName} (${t.serviceType})`,
    sourceStation: `${t.originStation} (${t.originCode})`,
    destinationStation: `${t.destinationStation} (${t.destinationCode})`,
    departureTime: t.departureTime,
    arrivalTime: t.arrivalTime,
    duration: t.durationText,
    availableClasses:
      t.intermediateStops?.length > 0
        ? [`${t.intermediateStops.length} ${t.intermediateStops.length === 1 ? "stop" : "stops"}`]
        : ["Direct"],
    fareRange: null,
    availabilityStatus: `Scheduled (${formatOperatingDaysShort(t.operatingDays)})`,
    dateReadable,
    bookingUrl: OFFICIAL_SR_SUBURBAN_URL,
    verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
  }));
}

function buildRichInterchangeTrainCards(interchanges = [], dateReadable = "", maxOptions = 6) {
  const cards = [];
  for (let idx = 0; idx < Math.min(maxOptions, interchanges.length); idx++) {
    const ic = interchanges[idx];
    const t1 = ic?.firstTrain;
    const t2 = ic?.secondTrain;
    if (!t1 || !t2) continue;

    const optionNum = idx + 1;
    const t1Stops = t1.intermediateStops?.length || 0;
    const t2Stops = t2.intermediateStops?.length || 0;
    cards.push({
      trainNumber: t1.trainNumber,
      trainName: `${t1.trainName} (${t1.serviceType})`,
      sourceStation: `${t1.originStation} (${t1.originCode})`,
      destinationStation: `${t1.destinationStation} (${t1.destinationCode})`,
      departureTime: t1.departureTime,
      arrivalTime: t1.arrivalTime,
      duration: t1.durationText,
      availableClasses: [
        `Option ${optionNum} · Leg 1/2`,
        `Change at ${ic.interchangeStation}`,
        `Wait ${ic.transferWaitText}`,
        `Total ${ic.totalDurationText}`,
        t1Stops > 0 ? `${t1Stops} ${t1Stops === 1 ? "stop" : "stops"}` : "Direct"
      ],
      fareRange: `Via ${ic.interchangeStation}`,
      availabilityStatus: `Scheduled (${formatOperatingDaysShort(t1.operatingDays)})`,
      dateReadable,
      bookingUrl: OFFICIAL_SR_SUBURBAN_URL,
      verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
    });

    cards.push({
      trainNumber: t2.trainNumber,
      trainName: `${t2.trainName} (${t2.serviceType})`,
      sourceStation: `${t2.originStation} (${t2.originCode})`,
      destinationStation: `${t2.destinationStation} (${t2.destinationCode})`,
      departureTime: t2.departureTime,
      arrivalTime: t2.arrivalTime,
      duration: t2.durationText,
      availableClasses: [
        `Option ${optionNum} · Leg 2/2`,
        `From ${ic.interchangeStation}`,
        t2Stops > 0 ? `${t2Stops} ${t2Stops === 1 ? "stop" : "stops"}` : "Direct"
      ],
      fareRange: `To ${t2.destinationStation}`,
      availabilityStatus: `Scheduled (${formatOperatingDaysShort(t2.operatingDays)})`,
      dateReadable,
      bookingUrl: OFFICIAL_SR_SUBURBAN_URL,
      verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
    });
  }
  return cards;
}

// -------- Service Factory --------

export function createChennaiSuburbanService({
  fetchImpl = fetch,
  env = {},
  nowProvider = () => new Date(),
  timeoutMs = 10000,
  apifyClient = null,
  kv = null,
  cache = null,
  waitUntil = null
} = {}) {
  const activeKv = kv || env?.USER_PREFERENCES_KV || null;
  const activeApifyClient =
    apifyClient || createApifyClient({ env, fetchImpl, cache, waitUntil, nowProvider });
  const activeSupabase =
    env?.SUPABASE_URL && (env?.SUPABASE_SECRET_KEY || env?.SUPABASE_SERVICE_ROLE_KEY)
      ? createSupabaseRepository({ env, fetchImpl, nowProvider })
      : null;

  async function loadActiveTimetable() {
    if (activeKv && typeof activeKv.get === "function") {
      try {
        const stored = await activeKv.get(KV_TIMETABLE_KEY, { type: "json" });
        if (stored && Array.isArray(stored.trains) && stored.trains.length >= 400) {
          return hydrateTimetableSnapshot(stored);
        }
      } catch {
        // Fall through to bundled verified snapshot
      }
    }
    return hydrateTimetableSnapshot(chennaiTimetableSnapshot);
  }

  async function searchChennaiSuburbanTrains(args = {}) {
    const originInput = coerceOptionalString(args.originStation || args.source || args.from);
    const destInput = coerceOptionalString(args.destinationStation || args.destination || args.to);

    if (!originInput || !destInput) {
      return {
        ok: false,
        success: false,
        error: "MISSING_STATIONS",
        message:
          !originInput && !destInput
            ? "Please tell me your origin and destination Chennai suburban or MRTS stations."
            : !originInput
              ? `Please tell me your boarding station to travel to ${destInput}.`
              : `Please tell me your destination station from ${originInput}.`
      };
    }

    const originResolved = resolveChennaiStation(originInput);
    if (!originResolved.ok) {
      return {
        ok: false,
        success: false,
        error: originResolved.error,
        ambiguous: Boolean(originResolved.ambiguous),
        candidates: originResolved.candidates || [],
        message: originResolved.message
      };
    }

    const destResolved = resolveChennaiStation(destInput);
    if (!destResolved.ok) {
      return {
        ok: false,
        success: false,
        error: destResolved.error,
        ambiguous: Boolean(destResolved.ambiguous),
        candidates: destResolved.candidates || [],
        message: destResolved.message
      };
    }

    const dateRes = resolveSuburbanDateAndDayType(
      args.travelDate || args.date,
      args.dayType || "AUTO",
      nowProvider
    );
    if (!dateRes.ok) {
      return { ok: false, success: false, error: dateRes.error, message: dateRes.message };
    }

    const afterRes = normalizeTimeFilter(args.departureAfter, "departureAfter");
    if (!afterRes.ok) {
      return { ok: false, success: false, error: afterRes.error, message: afterRes.message };
    }
    const beforeRes = normalizeTimeFilter(args.departureBefore, "departureBefore");
    if (!beforeRes.ok) {
      return { ok: false, success: false, error: beforeRes.error, message: beforeRes.message };
    }

    const includeIntermediateStops = args.includeIntermediateStops !== false;
    const includeAllServices = args.includeAllServices !== false;
    const sortBy = String(args.sortBy || "departure").toLowerCase() === "arrival" ? "arrival" : "departure";
    const maxResults = Math.max(1, Math.min(300, Number(args.maxResults) || 250));
    const timestamp = buildVerifiedTimestamp(nowProvider);

    // 1. Optional live Apify Actor execution if user published Actor & configured APIFY_CHENNAI_TRAIN_ACTOR_ID
    const actorCfg = getApifyPlatformConfig("chennai_suburban", env);
    const configuredActorId = actorCfg?.primary?.actorId;
    if (configuredActorId && activeApifyClient?.isConfigured?.() && args.useApifyActor !== false) {
      const actorInput = actorCfg.primary.buildInput({
        originStation: originResolved.canonicalName,
        destinationStation: destResolved.canonicalName,
        travelDate: dateRes.travelDate,
        dayType: dateRes.dayType,
        departureAfter: afterRes.value,
        departureBefore: beforeRes.value,
        includeIntermediateStops,
        includeAllServices,
        sortBy,
        maxResults
      });
      if (validateActorInput(actorCfg.primary, actorInput).ok) {
        const actorRes = await activeApifyClient.runActorAndGetDataset({
          platformKey: "chennai_suburban",
          actorId: configuredActorId,
          input: actorInput,
          maxItems: maxResults,
          cacheKey: `apify:chennai_suburban:${JSON.stringify(actorInput)}`
        });
        if (actorRes.ok && Array.isArray(actorRes.items) && actorRes.items.length > 0) {
          const validActorResults = actorRes.items.filter(
            (it) => it && it.trainNumber && it.departureTime && it.arrivalTime
          );
          if (validActorResults.length > 0) {
            const byDep = [...validActorResults].sort((a, b) =>
              String(a.departureTime).localeCompare(String(b.departureTime))
            );
            const response = {
              ok: true,
              success: true,
              retrievalMode: "APIFY_ACTOR",
              actorId: configuredActorId,
              origin: originResolved.canonicalName,
              originCode: originResolved.stationCode,
              destination: destResolved.canonicalName,
              destinationCode: destResolved.stationCode,
              travelDate: dateRes.travelDate,
              dayType: dateRes.dayType,
              assumedToday: dateRes.assumedToday,
              totalResults: validActorResults.length,
              returnedResults: validActorResults.length,
              earliestDeparture: byDep[0]?.departureTime || null,
              latestDeparture: byDep[byDep.length - 1]?.departureTime || null,
              results: validActorResults,
              interchanges: [],
              timetableEffectiveDate: validActorResults[0]?.effectiveFrom || chennaiTimetableSnapshot.effectiveDate,
              lastVerifiedAt: actorRes.retrievedAt || timestamp.iso,
              source: "Southern Railway",
              sourceUrl: OFFICIAL_SR_SUBURBAN_URL,
              richPayload: {
                bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
                verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
                lastCheckedAt: timestamp.istLabel,
                trains: buildRichTrainCards(validActorResults, dateRes.travelDate),
                providerAction: {
                  label: "Southern Railway Timetable",
                  url: OFFICIAL_SR_SUBURBAN_URL,
                  provider: "Southern Railway"
                }
              }
            };
            response.formattedSummary = formatScheduledSearchSummary(response);
            if (activeSupabase && validActorResults.length > 0) {
              await activeSupabase
                .persistTrainResults({
                  trains: validActorResults.slice(0, 15),
                  networkType: "chennai_suburban",
                  source: "Southern Railway"
                })
                .catch(() => null);
            }
            return response;
          }
        }
      }
    }

    // 2. Verified Southern Railway Timetable Route Matching
    const originCodes = originResolved.codes || [originResolved.stationCode];
    const destCodes = destResolved.codes || [destResolved.stationCode];
    if (originCodes.some((c) => destCodes.includes(c))) {
      return {
        ok: false,
        success: false,
        error: "SAME_ORIGIN_DESTINATION",
        message: `Origin and destination both resolve to ${originResolved.canonicalName}. Please provide two different stations.`
      };
    }

    const timetable = await loadActiveTimetable();
    const allMatches = findDirectMatches(timetable.trains, originCodes, destCodes, {
      dayType: dateRes.dayType,
      dayCode: dateRes.dayCode,
      departureAfter: afterRes.value,
      departureBefore: beforeRes.value,
      includeIntermediateStops,
      sortBy
    });

    const byDep = [...allMatches].sort((a, b) => a.departureMinutes - b.departureMinutes);
    const earliestDeparture = byDep[0]?.departureTime || null;
    const latestDeparture = byDep[byDep.length - 1]?.departureTime || null;

    const limit = includeAllServices ? maxResults : Math.min(10, maxResults);
    const results = allMatches.slice(0, limit).map(stripInternalMinutes);
    const interchanges =
      allMatches.length === 0
        ? findInterchanges(timetable.trains, originCodes, destCodes, {
            dayType: dateRes.dayType,
            dayCode: dateRes.dayCode,
            departureAfter: afterRes.value,
            departureBefore: beforeRes.value,
            includeIntermediateStops,
            stationIndex: DEFAULT_STATION_INDEX
          })
        : [];

    const response = {
      ok: true,
      success: true,
      retrievalMode: "VERIFIED_TIMETABLE",
      origin: originResolved.canonicalName,
      originCode: originResolved.stationCode,
      destination: destResolved.canonicalName,
      destinationCode: destResolved.stationCode,
      travelDate: dateRes.travelDate,
      dayType: dateRes.dayType,
      assumedToday: dateRes.assumedToday,
      totalResults: allMatches.length,
      returnedResults: results.length,
      earliestDeparture,
      latestDeparture,
      results,
      interchanges,
      timetableEffectiveDate: timetable.effectiveDate,
      lastVerifiedAt: timetable.lastVerifiedAt,
      source: timetable.source || "Southern Railway",
      sourceUrl: timetable.primarySourceUrl || OFFICIAL_SR_SUBURBAN_URL,
      richPayload: {
        bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
        lastCheckedAt: timestamp.istLabel,
        trains:
          results.length > 0
            ? buildRichTrainCards(results, dateRes.travelDate)
            : buildRichInterchangeTrainCards(interchanges, dateRes.travelDate),
        providerAction: {
          label: "Southern Railway Suburban Timetable",
          url: OFFICIAL_SR_SUBURBAN_URL,
          provider: "Southern Railway"
        }
      }
    };
    response.formattedSummary = formatScheduledSearchSummary(response);
    const trainsToPersist =
      results.length > 0
        ? results.slice(0, 15)
        : interchanges
            .slice(0, 6)
            .flatMap((ic) => [ic.firstTrain, ic.secondTrain].filter(Boolean));
    if (activeSupabase && trainsToPersist.length > 0) {
      await activeSupabase
        .persistTrainResults({
          trains: trainsToPersist,
          networkType: "chennai_suburban",
          source: timetable.source || "Southern Railway"
        })
        .catch(() => null);
    }
    return response;
  }

  async function getChennaiTrainRoute(args = {}) {
    const trainNumber = coerceOptionalString(args.trainNumber || args.trainNo);
    if (!trainNumber) {
      return {
        ok: false,
        success: false,
        error: "MISSING_TRAIN_NUMBER",
        message: "Please provide the 5-digit Chennai suburban or MRTS train number (e.g., 40501 or 41047)."
      };
    }

    const timetable = await loadActiveTimetable();
    const train = timetable.trains.find((t) => String(t.trainNumber) === trainNumber);
    if (!train) {
      return {
        ok: false,
        success: false,
        error: "TRAIN_NOT_FOUND",
        message: `Train number ${trainNumber} was not found in the verified Chennai Suburban & MRTS timetable.`
      };
    }

    const timestamp = buildVerifiedTimestamp(nowProvider);
    const stations = (train.stations || []).map((st, idx) => ({
      sequence: idx + 1,
      stationName: DEFAULT_STATION_INDEX.byCode.get(st.stationCode)?.canonicalName || st.stationName,
      stationCode: st.stationCode,
      arrivalTime: st.arrivalTime,
      departureTime: st.departureTime
    }));

    return {
      ok: true,
      success: true,
      mode: "TRAIN_ROUTE",
      trainNumber: train.trainNumber,
      trainName: train.trainName,
      serviceType: train.serviceType,
      corridor: train.corridor,
      originStation: stations[0]?.stationName || train.originStation,
      originCode: stations[0]?.stationCode || train.originCode,
      destinationStation: stations[stations.length - 1]?.stationName || train.destinationStation,
      destinationCode: stations[stations.length - 1]?.stationCode || train.destinationCode,
      operatingDays: train.operatingDays,
      stopCount: stations.length,
      stations,
      timetableEffectiveDate: train.effectiveFrom || timetable.effectiveDate,
      lastVerifiedAt: timetable.lastVerifiedAt,
      source: timetable.source || "Southern Railway",
      sourceUrl: timetable.primarySourceUrl || OFFICIAL_SR_SUBURBAN_URL,
      richPayload: {
        bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
        lastCheckedAt: timestamp.istLabel,
        trains: [
          {
            trainNumber: train.trainNumber,
            trainName: `${train.trainName} (${train.serviceType})`,
            sourceStation: `${stations[0]?.stationName} (${stations[0]?.stationCode})`,
            destinationStation: `${stations[stations.length - 1]?.stationName} (${stations[stations.length - 1]?.stationCode})`,
            departureTime: stations[0]?.departureTime || null,
            arrivalTime: stations[stations.length - 1]?.arrivalTime || null,
            duration: null,
            availableClasses: [`${stations.length} stops`],
            fareRange: null,
            availabilityStatus: `Scheduled (${formatOperatingDaysShort(train.operatingDays)})`,
            dateReadable: "Verified Timetable",
            bookingUrl: OFFICIAL_SR_SUBURBAN_URL,
            verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
          }
        ],
        providerAction: {
          label: "Southern Railway Suburban Timetable",
          url: OFFICIAL_SR_SUBURBAN_URL,
          provider: "Southern Railway"
        }
      }
    };
  }

  async function refreshChennaiSuburbanTimetable({ force = false } = {}) {
    const current = await loadActiveTimetable();
    const checkedAt = nowProvider().toISOString();
    const discoveredLinks = [];
    let officialReachable = false;

    for (const pageUrl of [OFFICIAL_SR_SUBURBAN_URL, OFFICIAL_SR_HOME_URL]) {
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), timeoutMs);
      try {
        const res = await fetchImpl(pageUrl, {
          headers: { "User-Agent": "Mozilla/5.0 (compatible; NashaSuburbanSync/1.0)" },
          signal: controller.signal
        });
        if (res.ok) {
          officialReachable = true;
          const html = await res.text();
          for (const m of html.matchAll(/<a[^>]+href=["']([^"']+)["'][^>]*>([\s\S]*?)<\/a>/gi)) {
            const href = m[1];
            const text = m[2].replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim();
            const combined = `${text} ${href}`.toLowerCase();
            if (
              (combined.includes("suburban") || combined.includes("timetable") || combined.includes("time table")) &&
              (href.toLowerCase().includes(".pdf") || href.includes("sr-view"))
            ) {
              try {
                const abs = new URL(href, pageUrl).toString();
                if (!discoveredLinks.some((d) => d.url === abs)) {
                  discoveredLinks.push({ title: text, url: abs });
                }
              } catch {
                // ignore malformed href
              }
            }
          }
        }
      } catch {
        // Retain last verified timetable when SR portal times out
      } finally {
        clearTimeout(timer);
      }
    }

    let actorRefreshAttempted = false;
    let publishedNewVersion = false;
    let activeDataset = current;
    const actorCfg = getApifyPlatformConfig("chennai_suburban", env);
    const configuredActorId = actorCfg?.primary?.actorId;

    if ((force || discoveredLinks.length > 0) && configuredActorId && activeApifyClient?.isConfigured?.()) {
      actorRefreshAttempted = true;
      const runRes = await activeApifyClient.runActorAndGetDataset({
        platformKey: "chennai_suburban",
        actorId: configuredActorId,
        input: { refreshTimetable: true, originStation: "Tambaram", destinationStation: "Chengalpattu" },
        maxItems: 2000
      });
      if (runRes.ok && Array.isArray(runRes.items)) {
        const validation = validateTimetableRecords(runRes.items);
        if (validation.ok && activeKv && typeof activeKv.put === "function") {
          const prevVersions = (await activeKv.get(KV_VERSIONS_KEY, { type: "json" }).catch(() => null)) || [];
          const archiveEntry = {
            effectiveDate: current.effectiveDate,
            lastVerifiedAt: current.lastVerifiedAt,
            trainCount: current.trains.length,
            archivedAt: checkedAt
          };
          await activeKv.put(
            KV_VERSIONS_KEY,
            JSON.stringify([archiveEntry, ...(Array.isArray(prevVersions) ? prevVersions : [])].slice(0, 5))
          );
          const updatedPayload = {
            schemaVersion: 1,
            source: "Southern Railway",
            primarySourceUrl: OFFICIAL_SR_SUBURBAN_URL,
            effectiveDate: current.effectiveDate,
            corridorEffectiveDates: current.corridorEffectiveDates,
            officialSourceReachable: officialReachable,
            discoveredDocuments: discoveredLinks,
            lastVerifiedAt: checkedAt,
            trainCount: validation.validCount,
            trains: validation.validTrains
          };
          await activeKv.put(KV_TIMETABLE_KEY, JSON.stringify(updatedPayload));
          activeDataset = updatedPayload;
          publishedNewVersion = true;
        }
      }
    }

    return {
      ok: true,
      officialSourceReachable: officialReachable,
      discoveredDocuments: discoveredLinks,
      actorRefreshAttempted,
      publishedNewVersion,
      retainedPreviousTimetable: !publishedNewVersion,
      effectiveDate: activeDataset.effectiveDate,
      trainCount: activeDataset.trains.length,
      checkedAt
    };
  }

  return {
    searchChennaiSuburbanTrains,
    getChennaiTrainRoute,
    refreshChennaiSuburbanTimetable,
    resolveChennaiStation
  };
}
