const DAY_CODES = ["SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"];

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

export function getKolkataTodayParts(now = new Date()) {
  const fmt = new Intl.DateTimeFormat("en-CA", {
    timeZone: "Asia/Kolkata",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    weekday: "short"
  });
  const parts = {};
  for (const p of fmt.formatToParts(now)) {
    parts[p.type] = p.value;
  }
  const year = Number(parts.year);
  const month = Number(parts.month);
  const day = Number(parts.day);
  const weekdayIdx = WEEKDAY_NAME_TO_INDEX[String(parts.weekday || "").toLowerCase()] ?? 0;
  return {
    year,
    month,
    day,
    isoDate: `${String(year).padStart(4, "0")}-${String(month).padStart(2, "0")}-${String(day).padStart(2, "0")}`,
    weekdayIndex: weekdayIdx,
    dayCode: DAY_CODES[weekdayIdx]
  };
}

function makeValidUtcDate(year, month, day) {
  if (!Number.isInteger(year) || !Number.isInteger(month) || !Number.isInteger(day)) return null;
  if (year < 2020 || year > 2100 || month < 1 || month > 12 || day < 1 || day > 31) return null;
  const d = new Date(Date.UTC(year, month - 1, day));
  if (d.getUTCFullYear() !== year || d.getUTCMonth() + 1 !== month || d.getUTCDate() !== day) {
    return null;
  }
  return d;
}

function addDaysToParts(parts, deltaDays) {
  const d = new Date(Date.UTC(parts.year, parts.month - 1, parts.day + deltaDays));
  const weekdayIndex = d.getUTCDay();
  const isoDate = `${d.getUTCFullYear()}-${String(d.getUTCMonth() + 1).padStart(2, "0")}-${String(d.getUTCDate()).padStart(2, "0")}`;
  return {
    isoDate,
    weekdayIndex,
    dayCode: DAY_CODES[weekdayIndex]
  };
}

export function dayTypeFromDayCode(dayCode) {
  if (dayCode === "SUN") return "SUNDAY";
  if (dayCode === "SAT") return "SATURDAY";
  return "WEEKDAY";
}

export function resolveTravelDateAndDayType(rawDate, rawDayType = "AUTO", nowProvider = () => new Date()) {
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
  let dateProvided = Boolean(trimmedDate);

  if (trimmedDate) {
    const lower = trimmedDate.toLowerCase();
    if (lower === "today") {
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
          message: `Invalid calendar date "${trimmedDate}". Please use a valid YYYY-MM-DD date.`
        };
      }
      resolvedIso = trimmedDate;
      resolvedDayCode = DAY_CODES[dt.getUTCDay()];
    } else if (/^\d{1,2}[/-]\d{1,2}[/-]\d{4}$/.test(trimmedDate)) {
      const [d, m, y] = trimmedDate.split(/[/-]/).map(Number);
      const dt = makeValidUtcDate(y, m, d);
      if (!dt) {
        return {
          ok: false,
          error: "INVALID_TRAVEL_DATE",
          message: `Invalid travel date "${trimmedDate}".`
        };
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
        return {
          ok: false,
          error: "INVALID_TRAVEL_DATE",
          message: `Invalid travel date "${trimmedDate}".`
        };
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
          message: `Could not understand travel date "${trimmedDate}". Use YYYY-MM-DD, today, tomorrow, or a weekday name.`
        };
      }
    }
  }

  let dayType;
  let dayCodeFilter = resolvedDayCode;
  if (explicitDayType && explicitDayType !== "AUTO") {
    dayType = explicitDayType;
    if (explicitDayType === "SUNDAY") dayCodeFilter = "SUN";
    else if (explicitDayType === "SATURDAY") dayCodeFilter = "SAT";
    else if (explicitDayType === "WEEKDAY") {
      // If user also gave a specific weekday date, keep its exact dayCode; otherwise match any Mon-Fri weekday schedule
      dayCodeFilter = ["MON", "TUE", "WED", "THU", "FRI"].includes(resolvedDayCode) && dateProvided
        ? resolvedDayCode
        : "WEEKDAY_ANY";
    }
  } else {
    dayType = dayTypeFromDayCode(resolvedDayCode);
  }

  return {
    ok: true,
    travelDate: resolvedIso,
    dayType,
    dayCode: dayCodeFilter,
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
    const meridiem = m12[3].toLowerCase();
    if (h >= 1 && h <= 12 && m >= 0 && m <= 59) {
      if (meridiem === "pm" && h < 12) h += 12;
      if (meridiem === "am" && h === 12) h = 0;
      return { ok: true, value: `${String(h).padStart(2, "0")}:${String(m).padStart(2, "0")}` };
    }
  }

  return {
    ok: false,
    error: "INVALID_TIME_FILTER",
    message: `Invalid ${fieldName} "${rawTime}". Expected 24-hour HH:mm format (e.g., 18:00).`
  };
}

export function parseAndValidateInput(rawInput = {}, nowProvider = () => new Date()) {
  const input = rawInput && typeof rawInput === "object" ? rawInput : {};
  const trainNumber = String(input.trainNumber || "").trim();
  const refreshTimetable = Boolean(input.refreshTimetable);

  const originStation = String(input.originStation || input.source || input.from || "").trim();
  const destinationStation = String(input.destinationStation || input.destination || input.to || "").trim();

  const dateRes = resolveTravelDateAndDayType(input.travelDate || input.date, input.dayType || "AUTO", nowProvider);
  if (!dateRes.ok) return dateRes;

  const afterRes = normalizeTimeFilter(input.departureAfter, "departureAfter");
  if (!afterRes.ok) return afterRes;

  const beforeRes = normalizeTimeFilter(input.departureBefore, "departureBefore");
  if (!beforeRes.ok) return beforeRes;

  const sortByRaw = String(input.sortBy || "departure").trim().toLowerCase();
  const sortBy = sortByRaw === "arrival" ? "arrival" : "departure";

  const maxResultsRaw = Number(input.maxResults);
  const maxResults = Number.isFinite(maxResultsRaw) && maxResultsRaw >= 1
    ? Math.min(500, Math.floor(maxResultsRaw))
    : 100;

  // Strictly scheduled-only fields: never emit or act on quota/class/fare/live-status/PNR
  return {
    ok: true,
    originStation,
    destinationStation,
    trainNumber,
    refreshTimetable,
    travelDate: dateRes.travelDate,
    dayType: dateRes.dayType,
    dayCode: dateRes.dayCode,
    assumedToday: dateRes.assumedToday,
    departureAfter: afterRes.value,
    departureBefore: beforeRes.value,
    includeIntermediateStops: input.includeIntermediateStops !== false,
    includeAllServices: input.includeAllServices !== false,
    sortBy,
    maxResults
  };
}
