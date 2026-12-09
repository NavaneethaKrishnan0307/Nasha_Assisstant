import fs from "node:fs";

let cachedStationDb = null;

export function loadStationDatabase() {
  if (cachedStationDb) return cachedStationDb;
  const dbUrl = new URL("../data/stations.json", import.meta.url);
  cachedStationDb = JSON.parse(fs.readFileSync(dbUrl, "utf8"));
  return cachedStationDb;
}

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
    let curr = [i];
    for (let j = 1; j <= b.length; j++) {
      const cost = a[i - 1] === b[j - 1] ? 0 : 1;
      curr[j] = Math.min(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost);
    }
    for (let j = 0; j <= b.length; j++) prev[j] = curr[j];
  }
  return prev[b.length];
}

export function createStationResolver(customDb = null) {
  const db = customDb || loadStationDatabase();
  const byCode = new Map();
  const exactIndex = new Map();
  const groupByAlias = new Map();

  for (const st of db.stations || []) {
    byCode.set(st.stationCode.toUpperCase(), st);
    const forms = [
      st.stationCode,
      st.canonicalName,
      ...(st.erailNames || []),
      ...(st.aliases || [])
    ];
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

  function resolveStation(rawInput) {
    const raw = String(rawInput || "").trim();
    if (!raw) {
      return { ok: false, error: "MISSING_STATION", message: "Station name is required." };
    }

    const rawLower = raw.toLowerCase().replace(/\s+/g, " ").trim();
    const norm = normalizeStationQuery(raw);

    // 1. Check explicit multi-station group (e.g., "St. Thomas Mount" -> [STM, STMM])
    // Unless user explicitly asked for STM or STMM or MRTS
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

    // 2. Check genuine ambiguous bare queries (e.g., "Park" -> MPK vs MPKT; "Chennai" -> MSB/MASS/MS...)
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

    // 3. Direct station code match (e.g., TBM, VLCY, MSB, MLHS)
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

    // 4. Exact normalized alias match
    const exactMatches = exactIndex.get(norm);
    if (exactMatches && exactMatches.size === 1) {
      const code = [...exactMatches][0];
      const st = byCode.get(code);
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
      // Check if preferred disambiguation exists (e.g., "Tambaram" -> TBM, not TBMS)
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

    // 5. Conservative fuzzy match (only on normalized terms >= 5 chars, edit distance <= 2, distinct winner)
    if (norm.length >= 5) {
      const fuzzyCandidates = [];
      for (const [aliasNorm, codesSet] of exactIndex.entries()) {
        if (aliasNorm.length < 4 || Math.abs(aliasNorm.length - norm.length) > 2) continue;
        const dist = levenshtein(norm, aliasNorm);
        if (dist <= 2) {
          for (const code of codesSet) {
            fuzzyCandidates.push({ code, dist, aliasNorm });
          }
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
      message: `Unknown Chennai suburban/MRTS station "${raw}". Please enter a valid station name or code (e.g., Tambaram, Chengalpattu, Velachery, Light House, Chennai Beach).`
    };
  }

  return {
    resolveStation,
    getByCode: (code) => byCode.get(String(code || "").toUpperCase()) || null,
    getAllStations: () => db.stations || []
  };
}
