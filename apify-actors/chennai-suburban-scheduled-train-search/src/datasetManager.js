import fs from "node:fs";
import path from "node:path";
import { validateTimetableDataset } from "./timetableValidator.js";

const DEFAULT_TIMETABLE_FILE = new URL("../data/verified-timetable.json", import.meta.url);
const KVS_TIMETABLE_KEY = "VERIFIED_TIMETABLE";
const KVS_VERSIONS_KEY = "TIMETABLE_VERSIONS";

export function readBundledTimetable(filePath = DEFAULT_TIMETABLE_FILE) {
  try {
    const raw = fs.readFileSync(filePath, "utf8");
    const parsed = JSON.parse(raw);
    if (Array.isArray(parsed?.trains) && parsed.trains.length > 0) {
      return parsed;
    }
  } catch {
    // Not extracted yet
  }
  return null;
}

export function writeBundledTimetable(timetable, filePath = DEFAULT_TIMETABLE_FILE) {
  const target = filePath instanceof URL ? filePath : path.resolve(filePath);
  if (typeof target === "string") {
    fs.mkdirSync(path.dirname(target), { recursive: true });
  }
  fs.writeFileSync(target, JSON.stringify(timetable, null, 2), "utf8");
}

export async function loadVerifiedTimetable({
  kvStore = null,
  fallbackFile = DEFAULT_TIMETABLE_FILE
} = {}) {
  if (kvStore && typeof kvStore.getValue === "function") {
    try {
      const fromKv = await kvStore.getValue(KVS_TIMETABLE_KEY);
      if (Array.isArray(fromKv?.trains) && fromKv.trains.length > 0) {
        return { timetable: fromKv, loadedFrom: "APIFY_KVS" };
      }
    } catch {
      // Fall through to bundled verified snapshot
    }
  }

  const fromDisk = readBundledTimetable(fallbackFile);
  if (fromDisk) {
    return { timetable: fromDisk, loadedFrom: "VERIFIED_SNAPSHOT" };
  }

  return { timetable: null, loadedFrom: "NONE" };
}

export async function publishValidatedTimetable(candidateTimetable, {
  kvStore = null,
  previousTimetable = null,
  writeDisk = false,
  diskPath = DEFAULT_TIMETABLE_FILE
} = {}) {
  const validation = validateTimetableDataset(candidateTimetable?.trains || []);
  if (!validation.ok) {
    return {
      published: false,
      validation,
      retainedPrevious: Boolean(previousTimetable),
      message: `Validation rejected incomplete timetable (${validation.failures.join(" ")}); retained previous verified dataset.`
    };
  }

  const finalTimetable = {
    ...candidateTimetable,
    trainCount: validation.validCount,
    corridorCounts: validation.corridorCounts,
    trains: validation.validTrains
  };

  if (kvStore && typeof kvStore.setValue === "function") {
    const existingHistory = (await kvStore.getValue(KVS_VERSIONS_KEY).catch(() => null)) || [];
    if (previousTimetable && Array.isArray(previousTimetable.trains)) {
      const auditEntry = {
        effectiveDate: previousTimetable.effectiveDate || null,
        lastVerifiedAt: previousTimetable.lastVerifiedAt || null,
        trainCount: previousTimetable.trains.length,
        corridorCounts: previousTimetable.corridorCounts || {},
        archivedAt: new Date().toISOString()
      };
      const updatedHistory = [auditEntry, ...(Array.isArray(existingHistory) ? existingHistory : [])].slice(0, 5);
      await kvStore.setValue(KVS_VERSIONS_KEY, updatedHistory);
    }
    await kvStore.setValue(KVS_TIMETABLE_KEY, finalTimetable);
  }

  if (writeDisk) {
    writeBundledTimetable(finalTimetable, diskPath);
  }

  return {
    published: true,
    validation,
    timetable: finalTimetable
  };
}
