import assert from "node:assert/strict";
import test from "node:test";
import { publishValidatedTimetable } from "../src/datasetManager.js";
import { parseAndValidateInput } from "../src/input.js";
import { runChennaiSuburbanSearch } from "../src/main.js";
import { createStationResolver } from "../src/stationResolver.js";
import { validateTimetableDataset } from "../src/timetableValidator.js";

const REQUIRED_TWELVE_ROUTES = [
  ["Tambaram", "Chengalpattu"],
  ["Chengalpattu", "Tambaram"],
  ["Chennai Beach", "Tambaram"],
  ["Tambaram", "Chennai Beach"],
  ["Velachery", "Light House"],
  ["Light House", "Velachery"],
  ["Guindy", "Tambaram"],
  ["Tambaram", "Guindy"],
  ["Chennai Beach", "St. Thomas Mount"],
  ["St. Thomas Mount", "Chennai Beach"],
  ["Egmore", "Chengalpattu"],
  ["Chengalpattu", "Chennai Beach"]
];

const DAY_TYPES = ["WEEKDAY", "SATURDAY", "SUNDAY"];

test("All 12 required routes return verified scheduled trains across Weekday, Saturday, and Sunday", async () => {
  for (const [originStation, destinationStation] of REQUIRED_TWELVE_ROUTES) {
    for (const dayType of DAY_TYPES) {
      const res = await runChennaiSuburbanSearch({
        originStation,
        destinationStation,
        dayType,
        includeIntermediateStops: true,
        includeAllServices: true,
        maxResults: 300
      });
      assert.equal(res.success, true, `${originStation} -> ${destinationStation} (${dayType}) failed`);
      assert.ok(
        res.totalResults > 0,
        `Expected >0 trains for ${originStation} -> ${destinationStation} on ${dayType}`
      );
      assert.ok(res.earliestDeparture, "earliestDeparture should be present");
      assert.ok(res.latestDeparture, "latestDeparture should be present");
      assert.equal(res.source, "Southern Railway");

      const first = res.results[0];
      assert.match(first.trainNumber, /^\d{5}$/);
      assert.ok(first.departureTime && /^\d{2}:\d{2}$/.test(first.departureTime));
      assert.ok(first.arrivalTime && /^\d{2}:\d{2}$/.test(first.arrivalTime));
      assert.ok(first.durationMinutes > 0);

      // Verify dayType consistency: Sunday searches only return Sunday-operating trains
      if (dayType === "SUNDAY") {
        assert.ok(
          res.results.every((t) => t.operatingDays.includes("SUN")),
          `Sunday search for ${originStation} -> ${destinationStation} returned non-Sunday train`
        );
      } else if (dayType === "SATURDAY") {
        assert.ok(
          res.results.every((t) => t.operatingDays.includes("SAT")),
          `Saturday search for ${originStation} -> ${destinationStation} returned non-Saturday train`
        );
      }
    }
  }
});

test("Official timetable cross-check: 40501 MSB->CGL and fast train 40903 skipping stops", async () => {
  const tbmCglWeekday = await runChennaiSuburbanSearch({
    originStation: "Tambaram Railway Station",
    destinationStation: "CGL",
    dayType: "WEEKDAY",
    maxResults: 200
  });
  const train40501 = tbmCglWeekday.results.find((t) => t.trainNumber === "40501");
  assert.ok(train40501, "40501 should exist in Tambaram -> Chengalpattu weekday schedule");
  assert.equal(train40501.departureTime, "04:45");
  assert.equal(train40501.arrivalTime, "05:45");
  assert.equal(train40501.intermediateStops.length, 9);
  assert.equal(train40501.intermediateStops[0].stationName, "Perungalathur");

  // 40501 runs Except Sun (1111110), so it MUST NOT appear on Sunday
  const tbmCglSunday = await runChennaiSuburbanSearch({
    originStation: "Tambaram",
    destinationStation: "Chengalpattu",
    dayType: "SUNDAY",
    maxResults: 200
  });
  assert.equal(
    tbmCglSunday.results.some((t) => t.trainNumber === "40501"),
    false,
    "Mon-Sat train 40501 must not appear on Sunday schedule"
  );

  // Fast train 40903 skips intermediate suburban stations such as Saidapet & Pallavaram
  const msbTbmWeekday = await runChennaiSuburbanSearch({
    originStation: "Beach Station",
    destinationStation: "TBM",
    dayType: "WEEKDAY",
    maxResults: 250
  });
  const fast40903 = msbTbmWeekday.results.find((t) => t.trainNumber === "40903");
  assert.ok(fast40903, "Fast train 40903 should appear in Beach -> Tambaram");
  assert.equal(
    fast40903.intermediateStops.some((s) => s.stationCode === "SP" || s.stationCode === "PV"),
    false,
    "Fast train 40903 must not fabricate stops at skipped stations Saidapet/Pallavaram"
  );
});

test("Morning & evening departure filters and arrival sorting", async () => {
  const morning = await runChennaiSuburbanSearch({
    originStation: "Velachery",
    destinationStation: "Light House",
    dayType: "WEEKDAY",
    departureAfter: "06:00",
    departureBefore: "09:00"
  });
  assert.equal(morning.success, true);
  assert.ok(morning.results.length > 0);
  for (const t of morning.results) {
    assert.ok(t.departureTime >= "06:00" && t.departureTime <= "09:00");
  }

  const evening = await runChennaiSuburbanSearch({
    originStation: "Guindy",
    destinationStation: "Chengalpattu",
    dayType: "WEEKDAY",
    departureAfter: "18:00",
    departureBefore: "22:00",
    sortBy: "arrival"
  });
  assert.equal(evening.success, true);
  assert.ok(evening.results.length > 0);
  for (const t of evening.results) {
    assert.ok(t.departureTime >= "18:00" && t.departureTime <= "22:00");
  }
  for (let i = 1; i < evening.results.length; i++) {
    assert.ok(evening.results[i - 1].arrivalTime <= evening.results[i].arrivalTime);
  }
});

test("Reverse direction independence: Tambaram->Chengalpattu never returns Chengalpattu->Tambaram trains", async () => {
  const fwd = await runChennaiSuburbanSearch({
    originStation: "Tambaram",
    destinationStation: "Chengalpattu",
    dayType: "WEEKDAY"
  });
  const rev = await runChennaiSuburbanSearch({
    originStation: "Chengalpattu",
    destinationStation: "Tambaram",
    dayType: "WEEKDAY"
  });
  const fwdSet = new Set(fwd.results.map((t) => t.trainNumber));
  const revSet = new Set(rev.results.map((t) => t.trainNumber));
  for (const num of fwdSet) {
    assert.equal(revSet.has(num), false, `Train ${num} cannot serve both directions`);
  }
});

test("No direct train triggers separate interchange journeys without merging into direct trains", async () => {
  const res = await runChennaiSuburbanSearch({
    originStation: "Tambaram",
    destinationStation: "Velachery",
    dayType: "WEEKDAY"
  });
  assert.equal(res.success, true);
  assert.equal(res.totalResults, 0);
  assert.equal(res.results.length, 0);
  assert.ok(Array.isArray(res.interchanges) && res.interchanges.length > 0);
  const ic = res.interchanges[0];
  assert.ok(ic.interchangeStation);
  assert.notEqual(ic.firstTrain.trainNumber, ic.secondTrain.trainNumber);
  assert.ok(ic.transferWaitMinutes >= 5 && ic.transferWaitMinutes <= 45);
});

test("MRTS St. Thomas Mount extension (Puzhuthivakkam) & complete trainNumber route lookup", async () => {
  const route41047 = await runChennaiSuburbanSearch({ trainNumber: "41047" });
  assert.equal(route41047.success, true);
  assert.equal(route41047.mode, "TRAIN_ROUTE");
  assert.ok(route41047.stations.some((s) => s.stationCode === "PZV"));
  assert.equal(route41047.stations[0].arrivalTime, null);
  assert.equal(route41047.stations[route41047.stations.length - 1].departureTime, null);

  const stmmVlcy = await runChennaiSuburbanSearch({
    originStation: "St. Thomas Mount",
    destinationStation: "Velachery",
    dayType: "WEEKDAY"
  });
  assert.equal(stmmVlcy.success, true);
  assert.ok(stmmVlcy.totalResults > 0);
  assert.ok(stmmVlcy.results[0].intermediateStops.some((s) => s.stationCode === "PZV"));
});

test("Station recognition handles aliases, ambiguity, and invalid stations", () => {
  const resolver = createStationResolver();
  assert.equal(resolver.resolveStation("Beach Station").stationCode, "MSB");
  assert.equal(resolver.resolveStation("Lighthouse").stationCode, "MLHS");
  assert.equal(resolver.resolveStation("Tambaram Railway Station").stationCode, "TBM");
  assert.equal(resolver.resolveStation("Chennai Park").stationCode, "MPK");
  assert.equal(resolver.resolveStation("Park Town").stationCode, "MPKT");

  const amb = resolver.resolveStation("Park");
  assert.equal(amb.ok, false);
  assert.equal(amb.ambiguous, true);
  assert.equal(amb.candidates.length, 2);

  const bad = resolver.resolveStation("Atlantis Station");
  assert.equal(bad.ok, false);
  assert.equal(bad.error, "UNKNOWN_STATION");
});

test("Asia/Kolkata date & dayType detection rejects invalid dates and auto-resolves weekday/weekend", () => {
  const sun = parseAndValidateInput({
    originStation: "Tambaram",
    destinationStation: "Chengalpattu",
    travelDate: "2026-12-13"
  });
  assert.equal(sun.ok, true);
  assert.equal(sun.dayType, "SUNDAY");

  const sat = parseAndValidateInput({
    originStation: "Tambaram",
    destinationStation: "Chengalpattu",
    travelDate: "2026-12-12"
  });
  assert.equal(sat.ok, true);
  assert.equal(sat.dayType, "SATURDAY");

  const tue = parseAndValidateInput({
    originStation: "Tambaram",
    destinationStation: "Chengalpattu",
    travelDate: "2026-12-15"
  });
  assert.equal(tue.ok, true);
  assert.equal(tue.dayType, "WEEKDAY");

  const invalid = parseAndValidateInput({
    originStation: "Tambaram",
    destinationStation: "Chengalpattu",
    travelDate: "2026-02-30"
  });
  assert.equal(invalid.ok, false);
  assert.equal(invalid.error, "INVALID_TRAVEL_DATE");
});

test("Timetable validator rejects incomplete timetable without overwriting previous valid timetable", async () => {
  const badValidation = validateTimetableDataset([{ trainNumber: "40001", stations: [] }]);
  assert.equal(badValidation.ok, false);

  const pub = await publishValidatedTimetable(
    { trains: [{ trainNumber: "40001", stations: [] }] },
    { previousTimetable: { trains: [{ trainNumber: "40501" }] } }
  );
  assert.equal(pub.published, false);
  assert.equal(pub.retainedPrevious, true);
});
