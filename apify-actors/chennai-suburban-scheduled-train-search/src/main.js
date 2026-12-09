import { Actor } from "apify";
import { loadVerifiedTimetable, publishValidatedTimetable } from "./datasetManager.js";
import { parseAndValidateInput } from "./input.js";
import { buildSearchApiResponse } from "./resultFormatter.js";
import { findTrainRouteByNumber, matchSuburbanRoutes } from "./routeMatcher.js";
import { createStationResolver } from "./stationResolver.js";
import { scrapeCompleteChennaiTimetable } from "./timetableScraper.js";

export async function runChennaiSuburbanSearch(rawInput = {}, {
  kvStore = null,
  dataset = null,
  timetableOverride = null,
  nowProvider = () => new Date(),
  logger = console
} = {}) {
  const parsedInput = parseAndValidateInput(rawInput, nowProvider);
  if (!parsedInput.ok) {
    return { success: false, error: parsedInput.error, message: parsedInput.message };
  }

  let activeTimetable = timetableOverride;
  let loadedFrom = timetableOverride ? "OVERRIDE" : "NONE";

  if (!activeTimetable) {
    const loaded = await loadVerifiedTimetable({ kvStore });
    activeTimetable = loaded.timetable;
    loadedFrom = loaded.loadedFrom;
  }

  let refreshStatus = null;
  if (parsedInput.refreshTimetable || !activeTimetable) {
    const scrapeRes = await scrapeCompleteChennaiTimetable({
      persistStorage: Boolean(kvStore),
      previousMetadata: activeTimetable,
      logger
    });
    const pubRes = await publishValidatedTimetable(scrapeRes.timetable, {
      kvStore,
      previousTimetable: activeTimetable,
      writeDisk: !kvStore
    });
    refreshStatus = {
      attempted: true,
      published: pubRes.published,
      validCount: pubRes.validation?.validCount || 0,
      failures: pubRes.validation?.failures || []
    };
    if (pubRes.published) {
      activeTimetable = pubRes.timetable;
      loadedFrom = "LIVE_REFRESHED";
    } else if (!activeTimetable) {
      return {
        success: false,
        error: "TIMETABLE_UNAVAILABLE",
        message: "Verified Chennai suburban timetable could not be extracted or validated.",
        refreshStatus
      };
    }
  }

  const stationResolver = createStationResolver();

  // Optional single-train complete route lookup mode
  if (parsedInput.trainNumber && (!parsedInput.originStation || !parsedInput.destinationStation)) {
    const routeRes = findTrainRouteByNumber(activeTimetable.trains, parsedInput.trainNumber, stationResolver);
    if (!routeRes.ok) {
      return { success: false, error: routeRes.error, message: routeRes.message };
    }
    const output = {
      success: true,
      mode: "TRAIN_ROUTE",
      ...routeRes,
      timetableEffectiveDate: activeTimetable.effectiveDate,
      lastVerifiedAt: activeTimetable.lastVerifiedAt,
      source: activeTimetable.source || "Southern Railway",
      loadedFrom,
      ...(refreshStatus ? { refreshStatus } : {})
    };
    if (dataset && typeof dataset.pushData === "function") {
      await dataset.pushData(output);
    }
    return output;
  }

  if (!parsedInput.originStation || !parsedInput.destinationStation) {
    return {
      success: false,
      error: "MISSING_STATIONS",
      message: "Both originStation and destinationStation are required."
    };
  }

  const originResolved = stationResolver.resolveStation(parsedInput.originStation);
  if (!originResolved.ok) {
    return {
      success: false,
      error: originResolved.error,
      ambiguous: Boolean(originResolved.ambiguous),
      candidates: originResolved.candidates || [],
      message: originResolved.message
    };
  }

  const destResolved = stationResolver.resolveStation(parsedInput.destinationStation);
  if (!destResolved.ok) {
    return {
      success: false,
      error: destResolved.error,
      ambiguous: Boolean(destResolved.ambiguous),
      candidates: destResolved.candidates || [],
      message: destResolved.message
    };
  }

  const matchResult = matchSuburbanRoutes(activeTimetable.trains, {
    originResolved,
    destResolved,
    dayType: parsedInput.dayType,
    dayCode: parsedInput.dayCode,
    departureAfter: parsedInput.departureAfter,
    departureBefore: parsedInput.departureBefore,
    includeIntermediateStops: parsedInput.includeIntermediateStops,
    includeAllServices: parsedInput.includeAllServices,
    sortBy: parsedInput.sortBy,
    maxResults: parsedInput.maxResults,
    stationResolver
  });

  if (!matchResult.ok) {
    return { success: false, error: matchResult.error, message: matchResult.message };
  }

  const response = buildSearchApiResponse({
    originResolved,
    destResolved,
    parsedInput,
    matchResult,
    timetable: activeTimetable
  });
  response.loadedFrom = loadedFrom;
  if (refreshStatus) response.refreshStatus = refreshStatus;

  if (dataset && typeof dataset.pushData === "function" && response.results.length > 0) {
    await dataset.pushData(response.results);
  }

  return response;
}

const isEntrypoint =
  typeof process !== "undefined" &&
  Array.isArray(process.argv) &&
  process.argv[1] &&
  import.meta.url.endsWith(process.argv[1].replace(/\\/g, "/"));

if (isEntrypoint) {
  await Actor.main(async () => {
    const rawInput = (await Actor.getInput()) || {};
    const kvStore = await Actor.openKeyValueStore();
    const dataset = await Actor.openDataset();

    const result = await runChennaiSuburbanSearch(rawInput, {
      kvStore,
      dataset,
      logger: console
    });

    await Actor.setValue("OUTPUT", result);
    if (!result.success) {
      console.warn("Search returned error:", result.error, result.message);
    } else {
      console.log(
        `Matched ${result.totalResults ?? 1} services (${result.origin || result.trainNumber} -> ${result.destination || "Route"})`
      );
    }
  });
}
