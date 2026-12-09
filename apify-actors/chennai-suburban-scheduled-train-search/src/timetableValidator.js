const VALID_DAYS = new Set(["MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"]);
const HHMM_RE = /^([01]\d|2[0-3]):[0-5]\d$/;

export function validateSingleTrainRecord(record) {
  if (!record || typeof record !== "object") {
    return { ok: false, reason: "MISSING_RECORD" };
  }
  const trainNumber = String(record.trainNumber || "").trim();
  if (!/^\d{4,6}$/.test(trainNumber)) {
    return { ok: false, reason: "INVALID_TRAIN_NUMBER" };
  }
  if (!Array.isArray(record.stations) || record.stations.length < 2) {
    return { ok: false, reason: "INSUFFICIENT_STOPS" };
  }
  if (!Array.isArray(record.operatingDays) || record.operatingDays.length === 0) {
    return { ok: false, reason: "MISSING_OPERATING_DAYS" };
  }
  for (const d of record.operatingDays) {
    if (!VALID_DAYS.has(d)) {
      return { ok: false, reason: `INVALID_DAY:${d}` };
    }
  }

  const first = record.stations[0];
  const last = record.stations[record.stations.length - 1];
  if (!first.departureTime || !HHMM_RE.test(first.departureTime)) {
    return { ok: false, reason: "MISSING_ORIGIN_DEPARTURE" };
  }
  if (!last.arrivalTime || !HHMM_RE.test(last.arrivalTime)) {
    return { ok: false, reason: "MISSING_DEST_ARRIVAL" };
  }

  for (let i = 0; i < record.stations.length; i++) {
    const st = record.stations[i];
    if (!st.stationName || !st.stationCode) {
      return { ok: false, reason: `MISSING_STATION_ID_AT_${i}` };
    }
    if (st.arrivalTime !== null && !HHMM_RE.test(st.arrivalTime)) {
      return { ok: false, reason: `INVALID_ARR_AT_${i}` };
    }
    if (st.departureTime !== null && !HHMM_RE.test(st.departureTime)) {
      return { ok: false, reason: `INVALID_DEP_AT_${i}` };
    }
    if (i > 0 && st.stationCode === record.stations[i - 1].stationCode) {
      return { ok: false, reason: `DUPLICATE_CONSECUTIVE_STOP_${st.stationCode}` };
    }
  }

  return { ok: true };
}

export function deduplicateTrains(trains = []) {
  const byNumber = new Map();
  let duplicatesRemoved = 0;

  for (const t of trains) {
    const num = String(t?.trainNumber || "").trim();
    if (!num) continue;
    if (!byNumber.has(num)) {
      byNumber.set(num, t);
    } else {
      duplicatesRemoved++;
      const existing = byNumber.get(num);
      if ((t.stations?.length || 0) > (existing.stations?.length || 0)) {
        byNumber.set(num, t);
      }
    }
  }

  return {
    trains: [...byNumber.values()].sort((a, b) => a.trainNumber.localeCompare(b.trainNumber)),
    duplicatesRemoved
  };
}

export function validateTimetableDataset(trains = [], options = {}) {
  const minTotalTrains = Number(options.minTotalTrains ?? 400);
  const minSouthTrains = Number(options.minSouthTrains ?? 100);
  const minMrtsTrains = Number(options.minMrtsTrains ?? 50);

  const validTrains = [];
  const rejectedTrains = [];

  const deduped = deduplicateTrains(trains);
  for (const train of deduped.trains) {
    const check = validateSingleTrainRecord(train);
    if (check.ok) {
      validTrains.push(train);
    } else {
      rejectedTrains.push({
        trainNumber: train?.trainNumber || "unknown",
        reason: check.reason
      });
    }
  }

  const corridorCounts = {};
  for (const t of validTrains) {
    corridorCounts[t.corridor || "OTHER"] = (corridorCounts[t.corridor || "OTHER"] || 0) + 1;
  }

  const failures = [];
  if (validTrains.length < minTotalTrains) {
    failures.push(`Expected at least ${minTotalTrains} valid trains, got ${validTrains.length}.`);
  }
  if ((corridorCounts.SOUTH || 0) < minSouthTrains) {
    failures.push(`Expected at least ${minSouthTrains} SOUTH corridor trains, got ${corridorCounts.SOUTH || 0}.`);
  }
  if ((corridorCounts.MRTS || 0) < minMrtsTrains) {
    failures.push(`Expected at least ${minMrtsTrains} MRTS corridor trains, got ${corridorCounts.MRTS || 0}.`);
  }

  const ok = failures.length === 0;
  return {
    ok,
    totalInput: trains.length,
    duplicatesRemoved: deduped.duplicatesRemoved,
    validCount: validTrains.length,
    rejectedCount: rejectedTrains.length,
    corridorCounts,
    failures,
    rejectedSample: rejectedTrains.slice(0, 20),
    validTrains
  };
}
