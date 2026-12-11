import test from "node:test";
import assert from "node:assert/strict";

import {
  createChennaiSuburbanService,
  resolveChennaiStation,
  resolveSuburbanDateAndDayType,
  isPureChennaiSuburbanPair
} from "../src/services/chennaiSuburbanService.js";
import { createWorkerHandler } from "../src/worker.js";
import { detectClearTier2ToolNames } from "../src/router.js";

const REQUIRED_12_ROUTES = [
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

test("Chennai Suburban service handles all 12 required routes across Weekday, Saturday, and Sunday", async () => {
  const service = createChennaiSuburbanService({
    nowProvider: () => new Date("2026-12-07T04:00:00.000Z") // Monday in IST
  });

  const dayFixtures = [
    { dayType: "WEEKDAY", travelDate: "2026-12-07" },
    { dayType: "SATURDAY", travelDate: "2026-12-12" },
    { dayType: "SUNDAY", travelDate: "2026-12-13" }
  ];

  for (const [origin, destination] of REQUIRED_12_ROUTES) {
    for (const day of dayFixtures) {
      const res = await service.searchChennaiSuburbanTrains({
        originStation: origin,
        destinationStation: destination,
        travelDate: day.travelDate,
        includeAllServices: true,
        includeIntermediateStops: true,
        maxResults: 250
      });

      assert.equal(res.ok, true, `${origin} -> ${destination} (${day.dayType}) should succeed`);
      assert.equal(res.dayType, day.dayType);
      assert.ok(res.totalResults >= 20, `${origin} -> ${destination} (${day.dayType}) expected >= 20 trains, got ${res.totalResults}`);
      assert.ok(res.earliestDeparture, "earliestDeparture should be set");
      assert.ok(res.latestDeparture, "latestDeparture should be set");
      assert.ok(res.formattedSummary.includes("CHENNAI SUBURBAN TRAIN SEARCH"));
      assert.ok(res.richPayload?.trains?.length > 0, "richPayload trains should be populated");

      // Verify ascending departure sort & valid timing + stops
      for (let i = 0; i < res.results.length; i++) {
        const t = res.results[i];
        assert.match(t.trainNumber, /^\d{5}$/);
        assert.match(t.departureTime, /^\d{2}:\d{2}$/);
        assert.match(t.arrivalTime, /^\d{2}:\d{2}$/);
        assert.ok(t.durationMinutes > 0);
        if (i > 0) {
          assert.ok(
            res.results[i - 1].departureTime <= t.departureTime,
            `Sorted ascending departure order broken at ${res.results[i - 1].departureTime} > ${t.departureTime}`
          );
        }
      }
    }
  }
});

test("Chennai Suburban service supports MRTS St. Thomas Mount extension (Puzhuthivakkam), fast train skipping, time filters, and interchanges", async () => {
  const service = createChennaiSuburbanService({
    nowProvider: () => new Date("2026-12-07T04:00:00.000Z")
  });

  // St. Thomas Mount -> Velachery extension includes Puzhuthivakkam (PZV)
  const mrtsExt = await service.searchChennaiSuburbanTrains({
    originStation: "St. Thomas Mount",
    destinationStation: "Velachery",
    dayType: "WEEKDAY",
    includeAllServices: true,
    includeIntermediateStops: true
  });
  assert.equal(mrtsExt.ok, true);
  assert.ok(mrtsExt.totalResults >= 30);
  const hasPzv = mrtsExt.results.some((t) =>
    t.intermediateStops.some((s) => s.stationCode === "PZV" && s.stationName === "Puzhuthivakkam")
  );
  assert.equal(hasPzv, true, "St. Thomas Mount -> Velachery trains should list Puzhuthivakkam stop");

  // Morning & evening filters
  const morningBeach = await service.searchChennaiSuburbanTrains({
    originStation: "Chennai Beach",
    destinationStation: "Tambaram",
    dayType: "WEEKDAY",
    departureAfter: "07:00",
    departureBefore: "09:30",
    includeAllServices: true
  });
  assert.equal(morningBeach.ok, true);
  assert.ok(morningBeach.totalResults > 0);
  assert.ok(
    morningBeach.results.every((t) => t.departureTime >= "07:00" && t.departureTime <= "09:30"),
    "All morning trains must fall in 07:00..09:30"
  );

  // Fast train skipping intermediate stops on Guindy -> Chengalpattu evening
  const guindyEvening = await service.searchChennaiSuburbanTrains({
    originStation: "Guindy",
    destinationStation: "Chengalpattu",
    dayType: "WEEKDAY",
    departureAfter: "18:00",
    includeAllServices: true,
    includeIntermediateStops: true
  });
  assert.equal(guindyEvening.ok, true);
  assert.ok(guindyEvening.results.every((t) => t.departureTime >= "18:00"));
  const fastTrain = guindyEvening.results.find((t) => t.trainNumber === "40903" || t.serviceType === "FAST_EMU");
  const slowTrain = guindyEvening.results.find((t) => t.serviceType === "SUBURBAN" && t.intermediateStops.length >= 16);
  assert.ok(fastTrain && slowTrain, "Should include both fast and slow EMU services");
  assert.ok(
    fastTrain.intermediateStops.length < slowTrain.intermediateStops.length,
    "Fast EMU should have fewer stops than slow EMU"
  );

  // No direct train: Tambaram -> Velachery yields interchange via St. Thomas Mount + richPayload.trains cards
  const interchangeRes = await service.searchChennaiSuburbanTrains({
    originStation: "Tambaram",
    destinationStation: "Velachery",
    dayType: "WEEKDAY",
    includeIntermediateStops: true
  });
  assert.equal(interchangeRes.ok, true);
  assert.equal(interchangeRes.totalResults, 0);
  assert.ok(interchangeRes.interchanges.length >= 1);
  assert.equal(interchangeRes.interchanges[0].interchangeStation, "St. Thomas Mount");
  assert.ok(interchangeRes.formattedSummary.includes("Interchange journey options"));
  assert.ok(interchangeRes.richPayload?.trains?.length >= 2, "Interchange routes must populate richPayload.trains cards");
  assert.ok(interchangeRes.richPayload.trains[0].availableClasses.some((c) => c.includes("Leg 1/2")));
  assert.ok(interchangeRes.richPayload.trains[1].availableClasses.some((c) => c.includes("Leg 2/2")));

  // No direct train: Velachery -> Tambaram prioritizes fastest St. Thomas Mount transfer & populates rich cards
  const vlcyToTbm = await service.searchChennaiSuburbanTrains({
    originStation: "Velachery",
    destinationStation: "Tambaram",
    dayType: "WEEKDAY",
    includeIntermediateStops: true
  });
  assert.equal(vlcyToTbm.ok, true);
  assert.equal(vlcyToTbm.totalResults, 0);
  assert.ok(vlcyToTbm.interchanges.length >= 1);
  assert.equal(vlcyToTbm.interchanges[0].interchangeStation, "St. Thomas Mount");
  assert.ok(vlcyToTbm.richPayload?.trains?.length >= 2);
  assert.match(vlcyToTbm.richPayload.trains[0].sourceStation, /Velachery/);
  assert.match(vlcyToTbm.richPayload.trains[1].destinationStation, /Tambaram/);

  // Single train complete route lookup (40501)
  const routeRes = await service.getChennaiTrainRoute({ trainNumber: "40501" });
  assert.equal(routeRes.ok, true);
  assert.equal(routeRes.trainNumber, "40501");
  assert.equal(routeRes.originCode, "MSB");
  assert.equal(routeRes.destinationCode, "CGL");
  assert.ok(routeRes.stations.length >= 25);
});

test("Station resolver & date validation reject invalid/ambiguous inputs cleanly and protect intercity queries", async () => {
  const service = createChennaiSuburbanService({
    nowProvider: () => new Date("2026-12-07T04:00:00.000Z")
  });

  // Ambiguous bare "Park"
  const ambPark = resolveChennaiStation("Park");
  assert.equal(ambPark.ok, false);
  assert.equal(ambPark.error, "AMBIGUOUS_STATION");
  assert.ok(ambPark.candidates.some((c) => c.stationCode === "MPK"));
  assert.ok(ambPark.candidates.some((c) => c.stationCode === "MPKT"));

  // Perungalathur resolves to PRGL (not PER Perambur)
  const prgl = resolveChennaiStation("Perungalathur");
  assert.equal(prgl.ok, true);
  assert.equal(prgl.stationCode, "PRGL");

  // Unknown station
  const invalidSt = await service.searchChennaiSuburbanTrains({
    originStation: "Atlantis",
    destinationStation: "Tambaram"
  });
  assert.equal(invalidSt.ok, false);
  assert.equal(invalidSt.error, "UNKNOWN_STATION");

  // Invalid date
  const badDate = resolveSuburbanDateAndDayType("2026-02-30", "AUTO");
  assert.equal(badDate.ok, false);
  assert.equal(badDate.error, "INVALID_TRAVEL_DATE");

  const invalidDateSearch = await service.searchChennaiSuburbanTrains({
    originStation: "Tambaram",
    destinationStation: "Chengalpattu",
    travelDate: "not-a-date"
  });
  assert.equal(invalidDateSearch.ok, false);
  assert.equal(invalidDateSearch.error, "INVALID_TRAVEL_DATE");

  // Chennai to Bangalore is NOT a Chennai suburban pair
  assert.equal(isPureChennaiSuburbanPair("Chennai", "Bangalore"), false);
  assert.deepEqual(detectClearTier2ToolNames("Find trains from Chennai to Bangalore"), ["searchTrains"]);
  // Ticket/showtime phrasing without a named chain routes to the composed
  // theatres+showtimes tool (introduced with that feature; this assertion
  // predated it and kept the old searchMovies route).
  assert.deepEqual(detectClearTier2ToolNames("Show movie tickets in Velachery"), ["listMovieTheatresAndShowtimes"]);
});

test("Chennai Suburban service integrates with configured Apify Actor and safely validates timetable updates in KV", async () => {
  const kvMap = new Map();
  const mockKv = {
    async get(k, opts) {
      const val = kvMap.get(k);
      return !val ? null : opts?.type === "json" ? JSON.parse(val) : val;
    },
    async put(k, v) {
      kvMap.set(k, v);
    }
  };

  let apifyCalled = false;
  const service = createChennaiSuburbanService({
    env: {
      APIFY_API_TOKEN: "apify_api_test_secret",
      APIFY_CHENNAI_TRAIN_ACTOR_ID: "user/chennai-suburban-actor",
      USER_PREFERENCES_KV: mockKv
    },
    kv: mockKv,
    nowProvider: () => new Date("2026-12-07T04:00:00.000Z"),
    fetchImpl: async (url, options = {}) => {
      const u = String(url);
      const mockItems = [
        {
          trainNumber: "40501",
          trainName: "Chennai Beach - Chengalpattu EMU",
          serviceType: "SUBURBAN",
          corridor: "SOUTH",
          originStation: "Tambaram",
          originCode: "TBM",
          destinationStation: "Chengalpattu",
          destinationCode: "CGL",
          departureTime: "04:45",
          arrivalTime: "05:30",
          durationMinutes: 45,
          durationText: "45m",
          operatingDays: ["MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"],
          intermediateStops: [{ stationName: "Perungalathur", stationCode: "PRGL", arrivalTime: "04:49", departureTime: "04:50" }],
          effectiveFrom: "2026-06-01",
          sourceUrl: "https://sr.indianrailways.gov.in/"
        }
      ];
      if (u.includes("api.apify.com/v2/acts/") && u.includes("/run-sync-get-dataset-items")) {
        apifyCalled = true;
        return Response.json(mockItems);
      }
      if (u === "https://mcp.apify.com") {
        apifyCalled = true;
        const body = JSON.parse(options.body);
        if (body.method === "tools/call") {
          return Response.json({
            jsonrpc: "2.0",
            id: body.id,
            result: {
              structuredContent: {
                runId: "run-chn-1",
                datasetId: "ds-chn-1",
                items: mockItems
              }
            }
          });
        }
      }
      if (u.includes("sr.indianrailways.gov.in")) {
        return new Response("<html><a href='/docs/suburban-timetable.pdf'>Suburban Time Table</a></html>", {
          status: 200,
          headers: { "Content-Type": "text/html" }
        });
      }
      return new Response("{}", { status: 200 });
    }
  });

  const actorSearch = await service.searchChennaiSuburbanTrains({
    originStation: "Tambaram",
    destinationStation: "Chengalpattu"
  });
  assert.equal(apifyCalled, true);
  assert.equal(actorSearch.ok, true);
  assert.equal(actorSearch.retrievalMode, "APIFY_ACTOR");
  assert.equal(actorSearch.results[0].trainNumber, "40501");

  // Refresh returns incomplete dataset -> retains previous verified timetable instead of overwriting KV
  const refreshService = createChennaiSuburbanService({
    env: {
      APIFY_API_TOKEN: "apify_api_test_secret",
      APIFY_CHENNAI_TRAIN_ACTOR_ID: "user/chennai-suburban-actor",
      USER_PREFERENCES_KV: mockKv
    },
    kv: mockKv,
    nowProvider: () => new Date("2026-12-07T04:00:00.000Z"),
    fetchImpl: async (url) => {
      const u = String(url);
      if (u.includes("sr.indianrailways.gov.in")) {
        return new Response("<html><a href='/docs/suburban-timetable.pdf'>Suburban Time Table</a></html>", {
          status: 200,
          headers: { "Content-Type": "text/html" }
        });
      }
      if (u.includes("api.apify.com/v2/acts/") && u.includes("/run-sync-get-dataset-items")) {
        return Response.json([]);
      }
      if (u === "https://mcp.apify.com") {
        return Response.json({ jsonrpc: "2.0", id: 1, result: { structuredContent: { items: [] } } });
      }
      return new Response("{}", { status: 200 });
    }
  });

  const refreshRes = await refreshService.refreshChennaiSuburbanTimetable({ force: true });
  assert.equal(refreshRes.ok, true);
  assert.equal(refreshRes.officialSourceReachable, true);
  assert.equal(refreshRes.publishedNewVersion, false);
  assert.equal(refreshRes.retainedPreviousTimetable, true);
  assert.ok(refreshRes.trainCount >= 1400);
});

test("Worker HTTP endpoints (/chennai-trains, /chennai-trains/refresh) and POST / natural-language chat queries work end-to-end", async () => {
  let aiRunCalls = 0;
  const worker = createWorkerHandler({
    nowProvider: () => new Date("2026-12-07T04:00:00.000Z"), // Monday
    fetchImpl: async (url) => {
      if (String(url).includes("sr.indianrailways.gov.in")) {
        return new Response("<html></html>", { status: 200 });
      }
      return new Response("{}", { status: 200 });
    }
  });
  const env = {
    AI: {
      run: async () => {
        aiRunCalls++;
        return { response: "Mock AI fallback" };
      }
    }
  };

  // 1. GET /chennai-trains
  const getRes = await worker.fetch(
    new Request("https://worker.test/chennai-trains?origin=Tambaram&destination=Chengalpattu&dayType=WEEKDAY"),
    env
  );
  assert.equal(getRes.status, 200);
  const getJson = await getRes.json();
  assert.equal(getJson.ok, true);
  assert.ok(getJson.totalResults >= 40);

  // 2. POST /chennai-trains (single train route)
  const postRouteRes = await worker.fetch(
    new Request("https://worker.test/chennai-trains", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ trainNumber: "40501" })
    }),
    env
  );
  assert.equal(postRouteRes.status, 200);
  const postRouteJson = await postRouteRes.json();
  assert.equal(postRouteJson.trainNumber, "40501");
  assert.ok(postRouteJson.stations.length >= 25);

  // 3. POST /chennai-trains/refresh
  const refreshRes = await worker.fetch(
    new Request("https://worker.test/chennai-trains/refresh", { method: "POST" }),
    env
  );
  assert.equal(refreshRes.status, 200);
  const refreshJson = await refreshRes.json();
  assert.equal(refreshJson.ok, true);

  // 4. Natural-language chat prompts via POST / (direct deterministic execution: 0 AI calls!)
  const prompts = [
    { msg: "Show trains from Tambaram to Chengalpattu", expect: ["Tambaram", "Chengalpattu", "Departure"] },
    { msg: "Find the next scheduled local train from Velachery to Light House", expect: ["Velachery", "Light House"] },
    { msg: "Show trains from Chennai Beach to Tambaram tomorrow", expect: ["Chennai Beach", "Tambaram", "2026-12-08"] },
    { msg: "Show all local trains from Guindy to Chengalpattu after 6 PM", expect: ["Guindy", "Chengalpattu"] },
    { msg: "Find trains from Chengalpattu to Chennai Beach on Sunday", expect: ["Chengalpattu", "Chennai Beach", "Sunday"] },
    { msg: "Show the complete route of train number 40501", expect: ["40501", "Chennai Beach", "Chengalpattu"] },
    { msg: "Show all scheduled trains from St. Thomas Mount to Velachery", expect: ["St. Thomas Mount", "Velachery"] },
    { msg: "Show local trains from Tambaram", expect: ["destination station"] }
  ];

  for (const { msg, expect } of prompts) {
    const chatRes = await worker.fetch(
      new Request("https://worker.test/", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ message: msg })
      }),
      env
    );
    assert.equal(chatRes.status, 200, `POST / failed for "${msg}"`);
    assert.equal(chatRes.headers.get("X-Nasha-Direct"), "true", `Expected direct execution for "${msg}"`);
    const body = await chatRes.json();
    for (const token of expect) {
      assert.ok(body.reply.includes(token), `Reply for "${msg}" missing "${token}". Got:\n${body.reply}`);
    }
    if (!msg.includes("from Tambaram\"")) {
      // Full train queries populate richPayload except missing destination prompt
      if (!msg.endsWith("from Tambaram")) {
        assert.ok(body.richPayload?.trains?.length > 0, `Expected richPayload.trains for "${msg}"`);
      }
    }
  }
  assert.equal(aiRunCalls, 0, "All Chennai suburban queries should execute deterministically with 0 AI neuron calls");
});
