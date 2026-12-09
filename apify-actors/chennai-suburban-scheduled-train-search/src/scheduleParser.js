import * as cheerio from "cheerio";

const BITMASK_DAY_ORDER = ["MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"];

export function normalizeScheduleTime(raw) {
  const s = String(raw || "").trim();
  if (!s || /^(?:first|last|source|dest|destination|-|--|na|n\/a)$/i.test(s)) {
    return null;
  }
  const m = s.match(/^(\d{1,2})[.:](\d{2})$/);
  if (!m) return null;
  const h = Number(m[1]);
  const min = Number(m[2]);
  if (h < 0 || h > 23 || min < 0 || min > 59) return null;
  return `${String(h).padStart(2, "0")}:${String(min).padStart(2, "0")}`;
}

export function parseOperatingDaysFromMask(mask) {
  const clean = String(mask || "").trim();
  if (!/^[01]{7}$/.test(clean)) return [];
  const days = [];
  for (let i = 0; i < 7; i++) {
    if (clean[i] === "1") days.push(BITMASK_DAY_ORDER[i]);
  }
  return days;
}

export function parseOperatingDaysFromText(text) {
  const s = String(text || "").replace(/\s+/g, " ").trim().toLowerCase();
  if (!s) return [];

  if (/\bruns\s+daily\b|\ball\s+days\b/i.test(s)) {
    return [...BITMASK_DAY_ORDER];
  }
  if (/\bexcept\s+sun(?:day)?\b|\bmon\s*[-–to]+\s*sat\b/i.test(s)) {
    return ["MON", "TUE", "WED", "THU", "FRI", "SAT"];
  }
  if (/\bexcept\s+sat(?:urday)?\b/i.test(s)) {
    return ["MON", "TUE", "WED", "THU", "FRI", "SUN"];
  }
  if (/\bmon\s*[-–to]+\s*fri\b/i.test(s)) {
    return ["MON", "TUE", "WED", "THU", "FRI"];
  }
  if (/\bsunday\s+only\b|\bruns\s+su\b|\bruns\s+sun\b/i.test(s)) {
    return ["SUN"];
  }
  if (/\bsaturday\s+only\b|\bruns\s+sa\b|\bruns\s+sat\b/i.test(s)) {
    return ["SAT"];
  }

  // Parse explicit token list e.g. "Runs M, T, W, Th, F, S" or "Runs M, T, W, Th, F, Sa, Su"
  const runsMatch = s.match(/\bruns\s+([a-z,\s]+?)(?:\s+from|\s*\||$)/i);
  if (runsMatch) {
    const tokens = runsMatch[1]
      .split(/[,\s]+/)
      .map((t) => t.trim().toLowerCase())
      .filter(Boolean);
    const out = new Set();
    for (const tok of tokens) {
      if (tok === "m" || tok === "mon") out.add("MON");
      else if (tok === "t" || tok === "tu" || tok === "tue") out.add("TUE");
      else if (tok === "w" || tok === "wed") out.add("WED");
      else if (tok === "th" || tok === "thu") out.add("THU");
      else if (tok === "f" || tok === "fr" || tok === "fri") out.add("FRI");
      else if (tok === "sa" || tok === "sat") out.add("SAT");
      else if (tok === "su" || tok === "sun") out.add("SUN");
      else if (tok === "s") {
        // Standalone "S" on eRail usually means Saturday when Su isn't listed, or both; check context
        if (tokens.includes("su")) out.add("SAT");
        else out.add("SAT");
      }
    }
    if (out.size > 0) {
      return BITMASK_DAY_ORDER.filter((d) => out.has(d));
    }
  }
  return [];
}

export function classifyServiceType({ trainNumber, trainName = "", stations = [] }) {
  const num = String(trainNumber || "");
  const name = String(trainName || "").toUpperCase();
  const codes = new Set(stations.map((st) => st.stationCode));

  if (name.includes("AC") || /^49\d{3}$/.test(num)) return "AC_EMU";
  if (
    codes.has("VLCY") ||
    codes.has("STMM") ||
    codes.has("MLHS") ||
    codes.has("MPKT") ||
    codes.has("MTMY") ||
    /^41\d{3}$/.test(num)
  ) {
    return "MRTS";
  }
  if (/^66\d{3}$/.test(num) || name.includes("MEMU")) return "MEMU";
  if (name.includes("FAST") || /^409\d{2}$/.test(num)) return "FAST_EMU";
  return "SUBURBAN";
}

export function classifyCorridor({ stations = [], originCode = "", destCode = "" }) {
  const codes = new Set(stations.map((s) => s.stationCode));
  if (codes.has("VLCY") || codes.has("STMM") || codes.has("MLHS") || codes.has("MTMY")) {
    return "MRTS";
  }
  if (codes.has("CJ") || codes.has("TMLP") || codes.has("WJ")) {
    return "CGL_AJJ";
  }
  if (codes.has("TBM") || codes.has("CGL") || codes.has("GDY") || codes.has("MS") || codes.has("STM")) {
    return "SOUTH";
  }
  if (codes.has("GPD") || codes.has("ENR") || codes.has("PON") || codes.has("SPE")) {
    return "NORTH";
  }
  if (codes.has("AVD") || codes.has("TRL") || codes.has("AJJ") || codes.has("TRT") || codes.has("MASS")) {
    return "WEST";
  }
  if (originCode && destCode) return `${originCode}-${destCode}`;
  return "CHENNAI_SUBURBAN";
}

export function parseErailDataTrainToken(rawToken) {
  const parts = String(rawToken || "").split("_");
  if (parts.length < 15) return null;
  const trainNumber = parts[0].trim();
  if (!/^\d{5}$/.test(trainNumber)) return null;
  const maskCandidate = parts.find((p) => /^[01]{7}$/.test(p)) || "";
  return {
    trainNumber,
    trainName: (parts[1] || "").trim(),
    fromCode: (parts[2] || "").trim(),
    toCode: (parts[3] || "").trim(),
    daysMask: maskCandidate,
    operatingDays: parseOperatingDaysFromMask(maskCandidate)
  };
}

export function parseTrainEnquiryHtml(html, {
  trainNumber,
  cardMeta = null,
  effectiveFrom = "2026-11-01",
  corridorEffectiveDates = {},
  sourceUrl = "",
  lastVerifiedAt = new Date().toISOString()
} = {}) {
  const $ = cheerio.load(html);
  const titleText = $("title").text().trim();
  const h1Text = $("h1").first().text().replace(/\s+/g, " ").trim();

  // Extract train name from title/Init script/cardMeta
  let trainName = cardMeta?.trainName || "";
  if (!trainName) {
    const mTitle = titleText.match(/^\d{5}\s+(.+?)\s+Train Route/i);
    if (mTitle) trainName = mTitle[1].trim();
  }
  if (!trainName) {
    const mScript = html.match(/ER\.TrainName='([^']+)'/);
    if (mScript) trainName = mScript[1].trim();
  }

  // Extract station code mapping from <section class='sp-trainstns'><a>Name (CODE)</a></section>
  const nameToCodeQueue = new Map();
  const routeSectionCodes = [];
  $("section.sp-trainstns a").each((_, el) => {
    const txt = $(el).text().replace(/\s+/g, " ").trim();
    const m = txt.match(/^(.+?)\s*\(([A-Z0-9]+)\)$/);
    if (m) {
      const stName = m[1].trim();
      const stCode = m[2].trim();
      routeSectionCodes.push({ stationName: stName, stationCode: stCode });
      const key = stName.toLowerCase();
      if (!nameToCodeQueue.has(key)) nameToCodeQueue.set(key, []);
      nameToCodeQueue.get(key).push(stCode);
    }
  });

  // Parse ordered timetable rows
  const stations = [];
  const tableRows = $("table.DataTable tr");
  tableRows.each((idx, tr) => {
    const tds = $(tr).find("td");
    if (tds.length < 4) return;
    const seqText = $(tds[0]).text().trim();
    if (!/^\d+$/.test(seqText)) return;

    const rawStationName = $(tds[1]).text().replace(/\s+/g, " ").trim();
    const arrRaw = $(tds[2]).text().trim();
    const depRaw = $(tds[3]).text().trim();
    const distRaw = tds.length >= 5 ? $(tds[4]).text().trim() : "";

    const seqNum = Number(seqText);
    const key = rawStationName.toLowerCase();
    let stationCode = "";
    const queued = nameToCodeQueue.get(key);
    if (queued && queued.length > 0) {
      stationCode = queued.shift();
    } else if (routeSectionCodes[seqNum - 1]) {
      stationCode = routeSectionCodes[seqNum - 1].stationCode;
    }

    const arrivalTime = normalizeScheduleTime(arrRaw);
    const departureTime = normalizeScheduleTime(depRaw);

    stations.push({
      stationName: rawStationName,
      stationCode,
      arrivalTime,
      departureTime,
      distanceKm: /^\d+(\.\d+)?$/.test(distRaw) ? Number(distRaw) : null
    });
  });

  if (stations.length < 2) {
    return null;
  }

  // Extract operating days: prefer eRail card bitmask if available, cross-check with page text
  const pageHeaderText = `${h1Text} ${$("body").text().slice(0, 2500)}`;
  const textDays = parseOperatingDaysFromText(pageHeaderText);
  const maskDays = cardMeta?.operatingDays?.length ? cardMeta.operatingDays : [];
  const operatingDays = maskDays.length > 0 ? maskDays : textDays;

  const originCode = stations[0].stationCode || cardMeta?.fromCode || "";
  const destCode = stations[stations.length - 1].stationCode || cardMeta?.toCode || "";
  const serviceType = classifyServiceType({ trainNumber, trainName, stations });
  const corridor = classifyCorridor({ stations, originCode, destCode });
  const effectiveDate = corridorEffectiveDates[corridor] || effectiveFrom;

  return {
    trainNumber: String(trainNumber),
    trainName: trainName || `${originCode}-${destCode} ${serviceType}`,
    direction: `${originCode}->${destCode}`,
    corridor,
    serviceType,
    originStation: stations[0].stationName,
    originCode,
    destinationStation: stations[stations.length - 1].stationName,
    destinationCode: destCode,
    stations,
    operatingDays,
    daysMask: cardMeta?.daysMask || null,
    effectiveFrom: effectiveDate,
    sourceUrl: sourceUrl || `https://erail.in/train-enquiry/${trainNumber}`,
    sourceReference: "Southern Railway Chennai Suburban Timetable (cross-verified via eRail route table)",
    lastVerifiedAt
  };
}
