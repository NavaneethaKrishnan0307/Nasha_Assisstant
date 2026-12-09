export function timeToMinutes(hhmm) {
  if (!hhmm || typeof hhmm !== "string") return null;
  const m = hhmm.match(/^(\d{2}):(\d{2})$/);
  if (!m) return null;
  return Number(m[1]) * 60 + Number(m[2]);
}

export function formatDurationText(minutes) {
  if (!Number.isFinite(minutes) || minutes < 0) return null;
  const hrs = Math.floor(minutes / 60);
  const mins = minutes % 60;
  if (hrs === 0) return `${mins}m`;
  if (mins === 0) return `${hrs}h`;
  return `${hrs}h ${mins}m`;
}

export function doesTrainRunOnDay(train, dayType, dayCode) {
  const days = Array.isArray(train?.operatingDays) ? train.operatingDays : [];
  if (days.length === 0) return false;

  if (dayCode && ["MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"].includes(dayCode)) {
    return days.includes(dayCode);
  }
  if (dayType === "SUNDAY") return days.includes("SUN");
  if (dayType === "SATURDAY") return days.includes("SAT");
  return days.some((d) => ["MON", "TUE", "WED", "THU", "FRI"].includes(d));
}

function getDisplayStationName(stop, stationResolver) {
  if (stationResolver) {
    const rec = stationResolver.getByCode(stop.stationCode);
    if (rec?.canonicalName) return rec.canonicalName;
  }
  return stop.stationName;
}

function matchStationStopIndices(stations, codesSet) {
  for (let i = 0; i < stations.length; i++) {
    if (codesSet.has(stations[i].stationCode)) {
      return i;
    }
  }
  return -1;
}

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

function findDirectMatches(trains, originCodes, destCodes, {
  dayType,
  dayCode,
  departureAfter,
  departureBefore,
  includeIntermediateStops = true,
  sortBy = "departure",
  stationResolver = null
}) {
  const afterMins = departureAfter ? timeToMinutes(departureAfter) : null;
  const beforeMins = departureBefore ? timeToMinutes(departureBefore) : null;
  const originSet = new Set(originCodes);
  const destSet = new Set(destCodes);

  const matches = [];
  for (const train of trains) {
    if (!doesTrainRunOnDay(train, dayType, dayCode)) continue;
    const stops = Array.isArray(train.stations) ? train.stations : [];
    const originIdx = matchStationStopIndices(stops, originSet);
    if (originIdx < 0) continue;

    // Locate destination STRICTLY AFTER originIdx in the train's actual stopping sequence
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
    // Sanity bound for single suburban leg (avoid corrupt wrap)
    if (durationMinutes <= 0 || durationMinutes > 420) continue;

    const intermediateStops = includeIntermediateStops
      ? stops.slice(originIdx + 1, destIdx).map((st) => ({
          stationName: getDisplayStationName(st, stationResolver),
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
      trainOriginStation: getDisplayStationName(stops[0], stationResolver),
      trainOriginCode: stops[0].stationCode,
      trainDestinationStation: getDisplayStationName(stops[stops.length - 1], stationResolver),
      trainDestinationCode: stops[stops.length - 1].stationCode,
      originStation: getDisplayStationName(originStop, stationResolver),
      originCode: originStop.stationCode,
      destinationStation: getDisplayStationName(destStop, stationResolver),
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

  matches.sort((a, b) => {
    if (sortBy === "arrival") {
      return a.arrivalMinutes - b.arrivalMinutes || a.departureMinutes - b.departureMinutes;
    }
    return a.departureMinutes - b.departureMinutes || a.arrivalMinutes - b.arrivalMinutes;
  });

  return matches;
}

export function findInterchangeRoutes(trains, originResolved, destResolved, options = {}) {
  const originCodes = originResolved.codes || [originResolved.stationCode];
  const destCodes = destResolved.codes || [destResolved.stationCode];
  const originSet = new Set(originCodes);
  const destSet = new Set(destCodes);
  const maxInterchanges = Number(options.maxInterchanges ?? 12);

  const interchanges = [];
  const seenKeys = new Set();

  for (const hub of INTERCHANGE_HUBS) {
    if (hub.codes.some((c) => originSet.has(c)) || hub.codes.some((c) => destSet.has(c))) {
      continue;
    }

    const leg1Candidates = findDirectMatches(trains, originCodes, hub.codes, {
      ...options,
      includeIntermediateStops: options.includeIntermediateStops !== false,
      sortBy: "departure"
    });
    if (leg1Candidates.length === 0) continue;

    // Leg 2 should not apply the user's origin departureBefore filter directly as a strict cap on leg 2
    const leg2Candidates = findDirectMatches(trains, hub.codes, destCodes, {
      dayType: options.dayType,
      dayCode: options.dayCode,
      departureAfter: "",
      departureBefore: "",
      includeIntermediateStops: options.includeIntermediateStops !== false,
      sortBy: "departure",
      stationResolver: options.stationResolver
    });
    if (leg2Candidates.length === 0) continue;

    for (const l1 of leg1Candidates) {
      let bestL2 = null;
      let bestWait = Infinity;

      for (const l2 of leg2Candidates) {
        if (l1.trainNumber === l2.trainNumber) continue;
        const minWait = l1.destinationCode !== l2.originCode ? hub.crossPlatformMinWait : 5;
        let wait = l2.departureMinutes - l1.arrivalMinutes;
        if (wait < 0 && l1.arrivalMinutes >= 22 * 60 && l2.departureMinutes <= 6 * 60) {
          wait += 1440;
        }
        if (wait >= minWait && wait <= 45 && wait < bestWait) {
          bestWait = wait;
          bestL2 = l2;
        }
      }

      if (bestL2) {
        const key = `${l1.trainNumber}->${bestL2.trainNumber}:${hub.name}`;
        if (seenKeys.has(key)) continue;
        seenKeys.add(key);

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
          firstTrain: l1,
          secondTrain: bestL2
        });
      }
    }
  }

  interchanges.sort((a, b) => {
    const depA = timeToMinutes(a.departureTime) ?? 0;
    const depB = timeToMinutes(b.departureTime) ?? 0;
    return depA - depB || a.totalDurationMinutes - b.totalDurationMinutes;
  });

  return interchanges.slice(0, maxInterchanges);
}

export function matchSuburbanRoutes(trains = [], {
  originResolved,
  destResolved,
  dayType = "WEEKDAY",
  dayCode = "WEEKDAY_ANY",
  departureAfter = "",
  departureBefore = "",
  includeIntermediateStops = true,
  includeAllServices = true,
  sortBy = "departure",
  maxResults = 100,
  stationResolver = null
} = {}) {
  const originCodes = originResolved.codes || [originResolved.stationCode];
  const destCodes = destResolved.codes || [destResolved.stationCode];

  if (originCodes.some((c) => destCodes.includes(c))) {
    return {
      ok: false,
      error: "SAME_ORIGIN_DESTINATION",
      message: `Origin and destination both resolve to ${originResolved.canonicalName}. Please provide two different stations.`
    };
  }

  const allMatches = findDirectMatches(trains, originCodes, destCodes, {
    dayType,
    dayCode,
    departureAfter,
    departureBefore,
    includeIntermediateStops,
    sortBy,
    stationResolver
  });

  const byDep = [...allMatches].sort((a, b) => a.departureMinutes - b.departureMinutes);
  const earliestDeparture = byDep[0]?.departureTime || null;
  const latestDeparture = byDep[byDep.length - 1]?.departureTime || null;

  const limit = includeAllServices ? maxResults : Math.min(10, maxResults);
  const results = allMatches.slice(0, limit).map(({ departureMinutes: _dm, arrivalMinutes: _am, ...rest }) => rest);

  let interchanges = [];
  if (allMatches.length === 0) {
    interchanges = findInterchangeRoutes(trains, originResolved, destResolved, {
      dayType,
      dayCode,
      departureAfter,
      departureBefore,
      includeIntermediateStops,
      stationResolver,
      maxInterchanges: Math.min(12, maxResults)
    });
  }

  return {
    ok: true,
    totalResults: allMatches.length,
    returnedResults: results.length,
    earliestDeparture,
    latestDeparture,
    results,
    interchanges
  };
}

export function findTrainRouteByNumber(trains = [], rawTrainNumber = "", stationResolver = null) {
  const target = String(rawTrainNumber || "").trim();
  if (!target) {
    return { ok: false, error: "MISSING_TRAIN_NUMBER", message: "Train number is required." };
  }
  const train = trains.find((t) => String(t.trainNumber) === target);
  if (!train) {
    return {
      ok: false,
      error: "TRAIN_NOT_FOUND",
      message: `Train number ${target} was not found in the verified Chennai Suburban & MRTS timetable.`
    };
  }
  const stops = (train.stations || []).map((st, idx) => ({
    sequence: idx + 1,
    stationName: getDisplayStationName(st, stationResolver),
    stationCode: st.stationCode,
    arrivalTime: st.arrivalTime,
    departureTime: st.departureTime,
    distanceKm: st.distanceKm ?? null
  }));
  return {
    ok: true,
    trainNumber: train.trainNumber,
    trainName: train.trainName,
    serviceType: train.serviceType,
    corridor: train.corridor,
    direction: train.direction,
    originStation: stops[0]?.stationName || train.originStation,
    originCode: stops[0]?.stationCode || train.originCode,
    destinationStation: stops[stops.length - 1]?.stationName || train.destinationStation,
    destinationCode: stops[stops.length - 1]?.stationCode || train.destinationCode,
    operatingDays: train.operatingDays,
    stopCount: stops.length,
    stations: stops,
    effectiveFrom: train.effectiveFrom,
    sourceUrl: train.sourceUrl,
    lastVerifiedAt: train.lastVerifiedAt
  };
}
