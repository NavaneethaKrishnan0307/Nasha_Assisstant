import test from "node:test";
import assert from "node:assert/strict";
import {
  buildSupabaseHeaders,
  createSupabaseClient,
  REQUIRED_STORAGE_BUCKETS,
  REQUIRED_SUPABASE_TABLES
} from "../src/services/supabaseClient.js";
import {
  createSupabaseRepository,
  parseStructuredDatasetContent
} from "../src/services/supabaseRepository.js";
import { redactSecrets } from "../src/utils.js";
import { createWorkerHandler } from "../src/worker.js";

const FIXED_NOW = new Date("2026-12-08T10:00:00.000Z");
const nowProvider = () => FIXED_NOW;

function createInMemorySupabaseFetchMock(env = {}) {
  const tables = new Map(REQUIRED_SUPABASE_TABLES.map((t) => [t, []]));
  const buckets = new Map();
  const storageObjects = new Map();
  let seq = 1;
  let forceBatchFailOnce = false;

  const mockFetch = async (urlInput, options = {}) => {
    const url = new URL(String(urlInput));
    const method = String(options.method || "GET").toUpperCase();
    const hdrs = new Headers(options.headers || {});

    // Reject if sb_secret_ is mistakenly sent in Authorization Bearer
    const authHdr = hdrs.get("Authorization") || "";
    if (authHdr.includes("sb_secret_") || authHdr.includes("sb_publishable_")) {
      return new Response(JSON.stringify({ message: "Invalid JWT" }), { status: 401 });
    }
    const apiKeyHdr = hdrs.get("apikey") || "";
    if (!apiKeyHdr) {
      return new Response(JSON.stringify({ message: "Missing apikey" }), { status: 401 });
    }

    // OpenAPI schema discovery
    if (url.pathname === "/rest/v1/" && method === "GET") {
      const paths = {};
      for (const tbl of REQUIRED_SUPABASE_TABLES) paths[`/${tbl}`] = {};
      return new Response(JSON.stringify({ paths }), { status: 200 });
    }

    // Storage buckets
    if (url.pathname === "/storage/v1/bucket" && method === "GET") {
      return new Response(JSON.stringify([...buckets.values()]), { status: 200 });
    }
    if (url.pathname === "/storage/v1/bucket" && method === "POST") {
      const body = JSON.parse(options.body || "{}");
      buckets.set(body.name, { id: body.id || body.name, name: body.name, public: Boolean(body.public) });
      return new Response(JSON.stringify({ name: body.name }), { status: 200 });
    }
    if (url.pathname.startsWith("/storage/v1/object/list/") && method === "POST") {
      const bucket = url.pathname.replace("/storage/v1/object/list/", "");
      const list = [];
      for (const [k, v] of storageObjects.entries()) {
        if (k.startsWith(`${bucket}/`)) list.push({ name: k.slice(bucket.length + 1), metadata: { size: v.length } });
      }
      return new Response(JSON.stringify(list), { status: 200 });
    }
    if (url.pathname.startsWith("/storage/v1/object/")) {
      const rel = url.pathname.replace("/storage/v1/object/", "");
      if (method === "POST") {
        storageObjects.set(rel, String(options.body || ""));
        return new Response(JSON.stringify({ Key: rel }), { status: 200 });
      }
      if (method === "GET") {
        if (!storageObjects.has(rel)) return new Response("Not found", { status: 404 });
        return new Response(storageObjects.get(rel), { status: 200 });
      }
    }

    // PostgREST table routes
    if (url.pathname.startsWith("/rest/v1/")) {
      const table = url.pathname.slice("/rest/v1/".length);
      if (!tables.has(table)) {
        return new Response(JSON.stringify({ message: `Unknown table ${table}` }), { status: 404 });
      }
      const rows = tables.get(table);

      const matchesFilters = (row) => {
        for (const [k, v] of url.searchParams.entries()) {
          if (["select", "order", "limit", "offset", "on_conflict"].includes(k)) continue;
          if (v === "is.null") {
            if (row[k] !== null && row[k] !== undefined) return false;
          } else if (v.startsWith("eq.")) {
            const expected = v.slice(3);
            if (String(row[k]) !== expected) return false;
          } else if (v.startsWith("ilike.")) {
            const pat = v.slice(6).replace(/%/g, "").toLowerCase();
            if (!String(row[k] || "").toLowerCase().includes(pat)) return false;
          } else if (v.startsWith("lt.")) {
            const cmp = v.slice(3);
            if (!(String(row[k] || "") < cmp)) return false;
          } else if (v.startsWith("in.(")) {
            const inner = v.slice(4, -1).split(",").map((s) => s.replace(/^"|"$/g, ""));
            if (!inner.includes(String(row[k]))) return false;
          } else if (v.startsWith("wfts.")) {
            const qTokens = v.slice(5).toLowerCase().split(/\s+/).filter(Boolean);
            const hay = JSON.stringify(row).toLowerCase();
            if (!qTokens.every((t) => hay.includes(t))) return false;
          }
        }
        return true;
      };

      if (method === "GET") {
        const filtered = rows.filter(matchesFilters);
        const prefer = hdrs.get("Prefer") || "";
        if (prefer.includes("count=exact")) {
          return new Response(JSON.stringify(filtered.slice(0, 1)), {
            status: 200,
            headers: { "content-range": `0-0/${filtered.length}` }
          });
        }
        return new Response(JSON.stringify(filtered), { status: 200 });
      }

      if (method === "POST") {
        const incoming = JSON.parse(options.body || "[]");
        if (forceBatchFailOnce && incoming.length > 1) {
          forceBatchFailOnce = false;
          return new Response(JSON.stringify({ message: "Simulated batch failure" }), { status: 400 });
        }
        const conflictCols = (url.searchParams.get("on_conflict") || "").split(",").filter(Boolean);
        const out = [];
        for (const item of incoming) {
          if (item && item.__forceFail) {
            return new Response(JSON.stringify({ message: "Simulated row constraint failure" }), { status: 400 });
          }
          const copy = {
            id: item.id || `00000000-0000-4000-8000-${String(seq++).padStart(12, "0")}`,
            created_at: FIXED_NOW.toISOString(),
            ...item
          };
          let existingIdx = -1;
          if (conflictCols.length > 0) {
            existingIdx = rows.findIndex((r) => conflictCols.every((c) => String(r[c]) === String(copy[c])));
          }
          if (existingIdx >= 0) {
            rows[existingIdx] = { ...rows[existingIdx], ...copy, id: rows[existingIdx].id };
            out.push(rows[existingIdx]);
          } else {
            rows.push(copy);
            out.push(copy);
          }
        }
        return new Response(JSON.stringify(out), { status: 201 });
      }

      if (method === "PATCH") {
        const patch = JSON.parse(options.body || "{}");
        const updated = [];
        for (let i = 0; i < rows.length; i++) {
          if (matchesFilters(rows[i])) {
            rows[i] = { ...rows[i], ...patch };
            updated.push(rows[i]);
          }
        }
        return new Response(JSON.stringify(updated), { status: 200 });
      }
    }

    return new Response(JSON.stringify({ error: "Not mocked" }), { status: 404 });
  };

  return {
    fetchImpl: mockFetch,
    tables,
    buckets,
    storageObjects,
    triggerBatchFailNext() {
      forceBatchFailOnce = true;
    },
    env: {
      SUPABASE_URL: "https://testproj.supabase.co",
      SUPABASE_PUBLISHABLE_KEY: "sb_publishable_test_public_key_123",
      SUPABASE_SECRET_KEY: "sb_secret_test_secret_key_xyz",
      ...env
    }
  };
}

test("buildSupabaseHeaders handles sb_secret_/sb_publishable_ without Authorization Bearer and redactSecrets masks keys", () => {
  const secretHeaders = buildSupabaseHeaders("sb_secret_abc1234567890");
  assert.equal(secretHeaders.apikey, "sb_secret_abc1234567890");
  assert.equal(secretHeaders.Authorization, undefined);

  const jwtHeaders = buildSupabaseHeaders("eyJhbGciOiJIUzI1NiJ9.payload.sig");
  assert.equal(jwtHeaders.Authorization, "Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig");

  const leaked = redactSecrets(
    "url=https://p.supabase.co key=sb_secret_abc1234567890 db=postgresql://postgres:pw@db.supabase.co:5432/postgres token=sbp_1234567890abcdef1234",
    {
      SUPABASE_SECRET_KEY: "sb_secret_abc1234567890",
      SUPABASE_PUBLISHABLE_KEY: "sb_publishable_xyz987654"
    }
  );
  assert.doesNotMatch(leaked, /sb_secret_abc1234567890/);
  assert.doesNotMatch(leaked, /postgresql:\/\/postgres:pw/);
  assert.doesNotMatch(leaked, /sbp_1234567890abcdef/);
});

test("supabaseClient enforces table/path allowlists, verifies connection, creates 4 buckets, and isolates batch row errors", async () => {
  const mock = createInMemorySupabaseFetchMock();
  const client = createSupabaseClient({ env: mock.env, fetchImpl: mock.fetchImpl, nowProvider });

  const conn = await client.verifyConnection();
  assert.equal(conn.connected, true);
  assert.equal(conn.requiredTableCount, 37);
  assert.equal(conn.existingTableCount, 37);
  assert.equal(conn.publishableKeyVerified, true);

  const bucketRes = await client.ensureStorageBuckets();
  assert.equal(bucketRes.ok, true);
  assert.deepEqual(bucketRes.created, [...REQUIRED_STORAGE_BUCKETS]);

  await assert.rejects(() => client.select("users; DROP TABLE products"), /Disallowed or invalid Supabase table/);
  await assert.rejects(() => client.uploadStorageObject("raw-datasets", "../../etc/passwd", "x"), /Invalid storage object path/);
  await assert.rejects(() => client.update("products", { is_stale: true }, {}), /non-empty filters/);

  // Simulate batch failure -> client falls back to row-by-row so valid row succeeds and bad row is recorded
  mock.triggerBatchFailNext();
  const batchRes = await client.insert("training_examples", [
    { category: "ok", input_text: "hello", output_text: "world", source: "test" },
    { category: "bad", input_text: "bad", output_text: "fail", source: "test", __forceFail: true }
  ]);
  assert.equal(batchRes.ok, false);
  assert.equal(batchRes.partial, true);
  assert.equal(batchRes.insertedCount, 1);
  assert.equal(batchRes.failedCount, 1);
});

test("supabaseRepository implements all 15 product, quick-commerce, cinema, bus, train, training, refresh & status operations", async () => {
  const mock = createInMemorySupabaseFetchMock();
  const client = createSupabaseClient({ env: mock.env, fetchImpl: mock.fetchImpl, nowProvider });
  await client.ensureStorageBuckets();
  const repo = createSupabaseRepository({ client, env: mock.env, fetchImpl: mock.fetchImpl, nowProvider });

  // 1-4: Product persistence, searchProducts, compareProductPrices, getProductPriceHistory, searchQuickCommerce
  await repo.persistProductsBatch(
    [
      {
        platform: "Amazon India",
        asin: "B0AMUL500",
        productName: "Amul Taaza Toned Milk 500 ml",
        brand: "Amul",
        quantity: "500 ml",
        productPrice: 28,
        mrp: 30,
        deliveryFee: 0,
        availability: "In Stock",
        priceType: "VERIFIED_LIVE",
        priceVerified: true,
        productUrl: "https://www.amazon.in/dp/B0AMUL500"
      },
      {
        platform: "Blinkit",
        productId: "BL_AMUL_500",
        productName: "Amul Taaza Toned Milk 500 ml",
        brand: "Amul",
        quantity: "500 ml",
        productPrice: 27,
        mrp: 30,
        deliveryFee: 15,
        availability: "In Stock",
        locality: "Adyar",
        priceType: "VERIFIED_LIVE",
        priceVerified: true,
        productUrl: "https://blinkit.com/prn/amul"
      },
      {
        platform: "Flipkart",
        productId: "FK_AMUL_250",
        productName: "Amul Taaza Toned Milk 250 ml",
        brand: "Amul",
        quantity: "250 ml",
        productPrice: 16,
        availability: "In Stock",
        priceType: "VERIFIED_LIVE",
        priceVerified: true
      }
    ],
    { query: "Amul Taaza Milk 500 ml", pincode: "600020", source: "test" }
  );

  const searchRes = await repo.searchProducts({ query: "Amul" });
  assert.equal(searchRes.ok, true);
  assert.equal(searchRes.count, 3);

  const cmpRes = await repo.compareProductPrices({ query: "Amul Taaza Milk 500 ml", pincode: "600020" });
  assert.equal(cmpRes.ok, true);
  assert.equal(cmpRes.offers.length, 2);
  assert.equal(cmpRes.excludedMismatches.length, 1); // 250 ml excluded!
  assert.equal(cmpRes.lowestVerifiedOffer.platform, "Amazon India"); // ₹28 total vs ₹27+₹15=₹42

  const qcRes = await repo.searchQuickCommerce({ query: "Amul", pincode: "600020" });
  assert.equal(qcRes.ok, true);
  assert.equal(qcRes.items.length, 1);
  assert.equal(qcRes.items[0].platform, "Blinkit");

  const histRes = await repo.getProductPriceHistory({ query: "Amul Taaza Milk 500 ml" });
  assert.equal(histRes.ok, true);
  assert.equal(histRes.points.length >= 2, true);

  // 5-6: Cinema
  await repo.persistCinemaResults({
    city: "Chennai",
    dateIso: "2026-12-08",
    movies: [{ title: "Coolie", movieId: "coolie", language: "Tamil", format: "2D" }],
    theatres: [{ name: "PVR Sathyam", city: "Chennai", locality: "Royapettah", rating: 4.6 }],
    showtimes: [
      {
        showId: "BMS_101",
        movieName: "Coolie",
        theatreName: "PVR Sathyam",
        showtime: "19:30",
        startingPrice: 190,
        convenienceFee: 30,
        bookingUrl: "https://in.bookmyshow.com/buytickets/coolie"
      }
    ]
  });
  const cinemaCmp = await repo.compareCinemaPrices({ movie: "Coolie", city: "Chennai" });
  assert.equal(cinemaCmp.ok, true);
  assert.equal(cinemaCmp.lowestOption.finalPrice, 220);

  // 7-9: Bus trips, getLowestBusFare, getBusBookingLink
  await repo.persistBusResults({
    fromCity: "Chennai",
    toCity: "Coimbatore",
    dateIso: "2026-12-09",
    buses: [
      {
        tripId: "RB_901",
        operator: "IntrCity SmartBus",
        busType: "AC Sleeper",
        departureTime: "22:00",
        arrivalTime: "06:00",
        baseFare: 800,
        taxes: 40,
        finalPayableFare: 840,
        availableSeats: 12,
        bookingUrl: "https://www.redbus.in/bus-tickets/chennai-to-coimbatore",
        verificationStatus: "LIVE_VERIFIED"
      },
      {
        tripId: "RB_902",
        operator: "KPN Travels",
        busType: "Non-AC Seater",
        departureTime: "21:00",
        arrivalTime: "05:30",
        baseFare: 600,
        taxes: 30,
        finalPayableFare: 630,
        availableSeats: 8,
        tripBookingUrl: "https://www.redbus.in/trip/RB_902",
        verificationStatus: "LIVE_VERIFIED"
      }
    ]
  });
  const lowestBus = await repo.getLowestBusFare({ origin: "Chennai", destination: "Coimbatore" });
  assert.equal(lowestBus.ok, true);
  assert.equal(lowestBus.lowestTrip.providerTripId, "RB_902");
  assert.equal(lowestBus.lowestTrip.finalPayableFare, 630);

  const linkRes = await repo.getBusBookingLink({ providerTripId: "RB_901" });
  assert.equal(linkRes.found, true);
  assert.equal(linkRes.hasTripSpecificDeepLink, false);
  assert.match(linkRes.limitationNote, /unavailable/i);

  // 10-11: Train static schedule vs availability separation
  await repo.persistTrainResults({
    networkType: "chennai_suburban",
    source: "Southern Railway",
    trains: [
      {
        trainNumber: "40501",
        trainName: "Beach-Tambaram EMU",
        originCode: "MSB",
        destinationCode: "TBM",
        departureTime: "06:15",
        arrivalTime: "07:05",
        operatingDays: ["MON", "TUE", "WED", "THU", "FRI", "SAT"]
      }
    ]
  });
  const schedRes = await repo.searchTrainSchedules({ originCode: "MSB", destinationCode: "TBM" });
  assert.equal(schedRes.ok, true);
  assert.equal(schedRes.liveInventoryIncluded, false);
  assert.equal(schedRes.schedules[0].train_number, "40501");

  const availRes = await repo.getTrainAvailability({ trainNumber: "40501" });
  assert.equal(availRes.ok, true);
  assert.deepEqual(availRes.availability, []);

  // 12-13: Training dataset import (JSONL, CSV, duplicate skip)
  const jsonlRes = await repo.saveTrainingDataset({
    datasetName: "nasha_intent_v1",
    datasetType: "intent_classification_examples",
    format: "jsonl",
    records: [
      { prompt_text: "Find buses from Chennai to Madurai", expected_intent: "BUS_TICKET_SEARCH" },
      { prompt_text: "Latest AI news", expected_intent: "NEWS_SEARCH" }
    ]
  });
  assert.equal(jsonlRes.ok, true);
  assert.equal(jsonlRes.importedRecords, 2);

  // Duplicate SHA-256 skip
  const dupRes = await repo.saveTrainingDataset({
    datasetName: "nasha_intent_v1",
    datasetType: "intent_classification_examples",
    format: "jsonl",
    records: [
      { prompt_text: "Find buses from Chennai to Madurai", expected_intent: "BUS_TICKET_SEARCH" },
      { prompt_text: "Latest AI news", expected_intent: "NEWS_SEARCH" }
    ]
  });
  assert.equal(dupRes.skippedDuplicate, true);
  assert.equal(dupRes.status, "SKIPPED_DUPLICATE");

  // CSV with one valid and one malformed row
  const csvContent = [
    "category,input_text,output_text",
    "shopping,iphone 16 price,Comparing verified offers",
    "bad_only_two_cols,missing_third"
  ].join("\n");
  const csvRes = await repo.importDataset({
    datasetName: "csv_sample",
    datasetType: "training_examples",
    format: "csv",
    content: csvContent
  });
  assert.equal(csvRes.ok, true);
  assert.equal(csvRes.status, "PARTIAL");
  assert.equal(csvRes.importedRecords, 1);
  assert.equal(csvRes.failedRecordsCount, 1);

  // 14-15: Refresh + Status
  const refRes = await repo.refreshDataset({ domain: "all", force: true, markStaleOnly: true });
  assert.equal(refRes.ok, true);

  const status = await repo.getDatasetStatus();
  assert.equal(status.connected, true);
  assert.equal(status.schemaReady, true);
  assert.equal(status.counts.productsTotal, 3);
  assert.equal(status.counts.busTrips, 2);
  assert.equal(status.counts.trainSchedules, 1);
  assert.equal(status.counts.trainingExamplesTotal, 3);
});

test("worker exposes /admin/database, /api/supabase/* with optional token protection, and backup-kv", async () => {
  const mock = createInMemorySupabaseFetchMock({ ADMIN_DASHBOARD_TOKEN: "dash-pass-99" });
  const kvStore = new Map([
    ["prefs:default", JSON.stringify({ city: "Chennai", secretLeak: "sb_secret_test_secret_key_xyz" })]
  ]);
  const mockKv = {
    async list() {
      return { keys: [...kvStore.keys()].map((name) => ({ name })) };
    },
    async get(k, opts) {
      const val = kvStore.get(k) || null;
      return opts?.type === "json" && val ? JSON.parse(val) : val;
    },
    async put(k, v) {
      kvStore.set(k, v);
    }
  };

  const handler = createWorkerHandler({ fetchImpl: mock.fetchImpl, nowProvider });

  // Dashboard HTML never leaks secrets
  const dashRes = await handler.fetch(
    new Request("https://worker.local/admin/database"),
    { ...mock.env, USER_PREFERENCES_KV: mockKv }
  );
  assert.equal(dashRes.status, 200);
  const html = await dashRes.text();
  assert.match(html, /Supabase Cloud Database Dashboard/);
  assert.doesNotMatch(html, /sb_secret_test_secret_key_xyz/);

  // Unauthorized without X-Admin-Token
  const unauthRes = await handler.fetch(
    new Request("https://worker.local/api/supabase/status"),
    { ...mock.env, USER_PREFERENCES_KV: mockKv }
  );
  assert.equal(unauthRes.status, 401);

  // Setup buckets
  const setupRes = await handler.fetch(
    new Request("https://worker.local/api/supabase/setup", {
      method: "POST",
      headers: { "X-Admin-Token": "dash-pass-99" }
    }),
    { ...mock.env, USER_PREFERENCES_KV: mockKv }
  );
  assert.equal(setupRes.status, 200);
  const setupJson = await setupRes.json();
  assert.equal(setupJson.connection.schemaReady, true);

  // Backup KV -> Storage `import-archives`
  const backupRes = await handler.fetch(
    new Request("https://worker.local/api/supabase/backup-kv", {
      method: "POST",
      headers: { "X-Admin-Token": "dash-pass-99" }
    }),
    { ...mock.env, USER_PREFERENCES_KV: mockKv }
  );
  assert.equal(backupRes.status, 200);
  const backupJson = await backupRes.json();
  assert.equal(backupJson.ok, true);
  assert.equal(backupJson.backedUpKeys, 1);

  // Check secret was redacted in uploaded KV archive
  const archiveText = [...mock.storageObjects.values()].find((v) => v.includes("prefs:default"));
  assert.ok(archiveText);
  assert.doesNotMatch(archiveText, /sb_secret_test_secret_key_xyz/);

  // Scheduled cron runs cleanly with Supabase refresh
  const schedOut = await handler.scheduled({}, { ...mock.env, USER_PREFERENCES_KV: mockKv }, {});
  assert.equal(schedOut.supabaseRefresh.ok, true);
});
