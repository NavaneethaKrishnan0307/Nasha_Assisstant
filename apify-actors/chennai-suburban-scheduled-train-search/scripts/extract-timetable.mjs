import fs from "node:fs";
import path from "node:path";
import { publishValidatedTimetable } from "../src/datasetManager.js";
import { loadStationDatabase } from "../src/stationResolver.js";
import { scrapeCompleteChennaiTimetable } from "../src/timetableScraper.js";

const MASK_DAY_ORDER = ["MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"];

function toDaysMask(operatingDays = []) {
  const set = new Set(operatingDays);
  return MASK_DAY_ORDER.map((d) => (set.has(d) ? "1" : "0")).join("");
}

async function main() {
  console.log("Starting full Chennai Suburban & MRTS timetable extraction...");
  const result = await scrapeCompleteChennaiTimetable({
    persistStorage: false,
    maxConcurrency: 20,
    logger: console
  });

  if (!result.ok) {
    console.error("Timetable validation FAILED:", result.validation.failures);
    console.error("Rejected sample:", result.validation.rejectedSample);
    process.exitCode = 1;
    return;
  }

  // Verify every stop's stationCode exists in data/stations.json
  const stationDb = loadStationDatabase();
  const knownCodes = new Set((stationDb.stations || []).map((s) => s.stationCode));
  const missingStationCodes = new Map();
  for (const train of result.timetable.trains) {
    for (const stop of train.stations) {
      if (!knownCodes.has(stop.stationCode)) {
        missingStationCodes.set(stop.stationCode, stop.stationName);
      }
    }
  }
  if (missingStationCodes.size > 0) {
    console.log("Notice - station codes found in timetable not yet in stations.json:");
    for (const [code, name] of missingStationCodes.entries()) {
      console.log(`  ${code}: ${name}`);
    }
  } else {
    console.log("All extracted station codes match data/stations.json.");
  }

  const pub = await publishValidatedTimetable(result.timetable, {
    writeDisk: true
  });
  if (!pub.published) {
    console.error("Failed to publish timetable:", pub.message);
    process.exitCode = 1;
    return;
  }

  // Write compact worker bundle snapshot
  const compactSnapshot = {
    schemaVersion: 1,
    source: pub.timetable.source,
    primarySourceUrl: pub.timetable.primarySourceUrl,
    effectiveDate: pub.timetable.effectiveDate,
    corridorEffectiveDates: pub.timetable.corridorEffectiveDates,
    officialSourceReachable: pub.timetable.officialSourceReachable,
    discoveredDocuments: pub.timetable.discoveredDocuments,
    lastVerifiedAt: pub.timetable.lastVerifiedAt,
    trainCount: pub.timetable.trainCount,
    corridorCounts: pub.timetable.corridorCounts,
    trains: pub.timetable.trains.map((t) => [
      t.trainNumber,
      t.trainName,
      t.serviceType,
      t.corridor,
      t.daysMask || toDaysMask(t.operatingDays),
      t.stations.map((st) => [st.stationCode, st.arrivalTime, st.departureTime])
    ])
  };

  const workerDataPath = path.resolve(
    new URL("../../../cloudflare-worker/src/data/chennaiSuburbanTimetable.json", import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, "$1")
  );
  fs.mkdirSync(path.dirname(workerDataPath), { recursive: true });
  fs.writeFileSync(workerDataPath, JSON.stringify(compactSnapshot), "utf8");

  // Also copy stations.json to cloudflare-worker/src/data/chennaiStations.json so Worker is self-contained
  const stationsSource = fs.readFileSync(new URL("../data/stations.json", import.meta.url), "utf8");
  const workerStationsPath = path.join(path.dirname(workerDataPath), "chennaiStations.json");
  fs.writeFileSync(workerStationsPath, stationsSource, "utf8");

  console.log(`Published ${pub.timetable.trainCount} validated trains to data/verified-timetable.json`);
  console.log(`Wrote compact Worker snapshot (${(fs.statSync(workerDataPath).size / 1024).toFixed(1)} KB) to ${workerDataPath}`);
  console.log("Corridor counts:", pub.timetable.corridorCounts);
}

main().catch((err) => {
  console.error("Extraction failed:", err);
  process.exitCode = 1;
});
