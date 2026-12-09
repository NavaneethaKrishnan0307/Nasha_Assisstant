import { coerceOptionalNumber, coerceOptionalString, fetchWithTimeout, redactSecrets } from "../utils.js";

export const REQUIRED_STORAGE_BUCKETS = Object.freeze([
  "raw-datasets",
  "processed-datasets",
  "training-datasets",
  "import-archives"
]);

export const REQUIRED_SUPABASE_TABLES = Object.freeze([
  // Product database (6)
  "product_platforms",
  "products",
  "product_variants",
  "product_prices",
  "product_locations",
  "product_price_history",
  // Cinema database (5)
  "cinema_movies",
  "cinema_theatres",
  "cinema_showtimes",
  "cinema_prices",
  "cinema_booking_links",
  // Bus database (6)
  "bus_operators",
  "bus_routes",
  "bus_trips",
  "bus_seats",
  "bus_fares",
  "bus_booking_links",
  // Train database (7)
  "train_stations",
  "train_station_aliases",
  "train_routes",
  "train_schedules",
  "train_stops",
  "train_fares",
  "train_availability",
  // Training dataset database (7)
  "dataset_import_jobs",
  "training_examples",
  "product_matching_examples",
  "intent_classification_examples",
  "price_comparison_examples",
  "booking_link_examples",
  "conversation_examples",
  // Search, history & storage metadata (6)
  "search_history",
  "price_comparison_history",
  "booking_selection_history",
  "data_collection_logs",
  "storage_dataset_files",
  "refresh_job_state"
]);

const ALLOWED_TABLES_SET = new Set(REQUIRED_SUPABASE_TABLES);
const ALLOWED_BUCKETS_SET = new Set(REQUIRED_STORAGE_BUCKETS);
const SAFE_IDENT_RE = /^[a-z_][a-z0-9_]{0,63}$/i;
const SAFE_STORAGE_PATH_RE = /^[a-zA-Z0-9._/@-]+$/;
const RETRYABLE_HTTP_STATUSES = new Set([408, 429, 500, 502, 503, 504]);

function defaultSleep(ms) {
  if (!ms || ms <= 0) return Promise.resolve();
  return new Promise((resolve) => setTimeout(resolve, ms));
}

export async function sha256Hex(input) {
  const bytes =
    input instanceof Uint8Array
      ? input
      : new TextEncoder().encode(typeof input === "string" ? input : JSON.stringify(input ?? ""));
  const hashBuffer = await crypto.subtle.digest("SHA-256", bytes);
  const hashArray = Array.from(new Uint8Array(hashBuffer));
  return hashArray.map((b) => b.toString(16).padStart(2, "0")).join("");
}

function assertSafeTable(table) {
  const clean = coerceOptionalString(table);
  if (!clean || !ALLOWED_TABLES_SET.has(clean)) {
    throw new Error(`Disallowed or invalid Supabase table name: "${table}"`);
  }
  return clean;
}

function assertSafeColumn(column) {
  const clean = coerceOptionalString(column);
  if (!clean || !SAFE_IDENT_RE.test(clean)) {
    throw new Error(`Invalid Supabase column identifier: "${column}"`);
  }
  return clean;
}

function assertSafeBucket(bucket) {
  const clean = coerceOptionalString(bucket);
  if (!clean || !ALLOWED_BUCKETS_SET.has(clean)) {
    throw new Error(`Disallowed or invalid Supabase storage bucket: "${bucket}"`);
  }
  return clean;
}

function assertSafeStoragePath(objectPath) {
  const clean = String(objectPath || "").replace(/^\/+/, "").trim();
  if (!clean || clean.includes("..") || !SAFE_STORAGE_PATH_RE.test(clean)) {
    throw new Error(`Invalid storage object path: "${objectPath}"`);
  }
  return clean;
}

function isJwtKey(key = "") {
  return String(key || "").trim().startsWith("eyJ");
}

/**
 * Builds Supabase headers safely:
 * - For opaque `sb_secret_...` / `sb_publishable_...` keys, sets `apikey` ONLY
 *   (omitting Authorization Bearer so Supabase Gateway translates it cleanly).
 * - For legacy JWT keys (`eyJ...`), sets both `apikey` and `Authorization: Bearer`.
 */
export function buildSupabaseHeaders(apiKey, extraHeaders = {}) {
  const key = coerceOptionalString(apiKey);
  const headers = {
    Accept: "application/json",
    ...extraHeaders
  };
  if (key) {
    headers.apikey = key;
    if (isJwtKey(key) && !headers.Authorization) {
      headers.Authorization = `Bearer ${key}`;
    }
  }
  return headers;
}

function formatFilterValue(op, val) {
  const validOps = new Set([
    "eq",
    "neq",
    "gt",
    "gte",
    "lt",
    "lte",
    "like",
    "ilike",
    "is",
    "in",
    "cs",
    "cd",
    "fts",
    "plfts",
    "phfts",
    "wfts"
  ]);
  if (!validOps.has(op)) {
    throw new Error(`Unsupported PostgREST filter operator: "${op}"`);
  }
  if (op === "in" && Array.isArray(val)) {
    const escaped = val.map((v) => `"${String(v).replace(/"/g, '\\"')}"`).join(",");
    return `in.(${escaped})`;
  }
  if (val === null) return `${op}.null`;
  return `${op}.${String(val)}`;
}

function buildFilterParams(url, filters = {}) {
  if (!filters || typeof filters !== "object") return;
  for (const [col, spec] of Object.entries(filters)) {
    const safeCol = assertSafeColumn(col);
    if (spec && typeof spec === "object" && !Array.isArray(spec) && spec.op) {
      url.searchParams.append(safeCol, formatFilterValue(spec.op, spec.value));
    } else if (Array.isArray(spec)) {
      url.searchParams.append(safeCol, formatFilterValue("in", spec));
    } else if (spec === null) {
      url.searchParams.append(safeCol, "is.null");
    } else {
      url.searchParams.append(safeCol, `eq.${String(spec)}`);
    }
  }
}

export function createSupabaseClient({
  env = {},
  fetchImpl = fetch,
  timeoutMs = 15_000,
  maxRetries = 2,
  sleepFn = defaultSleep,
  nowProvider = () => new Date()
} = {}) {
  function getBaseUrl() {
    const raw = coerceOptionalString(env?.SUPABASE_URL);
    return raw ? raw.replace(/\/+$/, "") : "";
  }

  function getSecretKey() {
    return coerceOptionalString(env?.SUPABASE_SECRET_KEY || env?.SUPABASE_SERVICE_ROLE_KEY);
  }

  function getPublishableKey() {
    return coerceOptionalString(env?.SUPABASE_PUBLISHABLE_KEY || env?.SUPABASE_ANON_KEY);
  }

  function getBackendKey({ usePublishable = false } = {}) {
    if (usePublishable) {
      return getPublishableKey() || getSecretKey();
    }
    return getSecretKey() || getPublishableKey();
  }

  function isConfigured() {
    return Boolean(getBaseUrl() && (getSecretKey() || getPublishableKey()));
  }

  function hasSecretKey() {
    return Boolean(getBaseUrl() && getSecretKey());
  }

  async function requestWithRetry(url, options = {}, { retries = maxRetries } = {}) {
    let lastError = null;
    for (let attempt = 0; attempt <= retries; attempt++) {
      try {
        const res = await fetchWithTimeout(url, options, timeoutMs, fetchImpl);
        if (res.ok) return res;
        const bodyText = await res.text().catch(() => "");
        const err = new Error(
          redactSecrets(
            `Supabase HTTP ${res.status}${bodyText ? `: ${bodyText.slice(0, 260)}` : ""}`,
            env
          )
        );
        err.status = res.status;
        err.bodyText = redactSecrets(bodyText, env);
        if (!RETRYABLE_HTTP_STATUSES.has(res.status) || attempt === retries) {
          throw err;
        }
        lastError = err;
      } catch (err) {
        lastError = err;
        const status = err?.status;
        const retryable = status === undefined || RETRYABLE_HTTP_STATUSES.has(status);
        if (!retryable || attempt === retries) {
          const clean = new Error(redactSecrets(err?.message || String(err), env));
          clean.status = err?.status;
          clean.bodyText = err?.bodyText;
          throw clean;
        }
      }
      await sleepFn(Math.min(2000, 250 * Math.pow(2, attempt)));
    }
    throw lastError || new Error("Supabase request failed");
  }

  async function select(
    table,
    {
      columns = "*",
      filters = {},
      order = null,
      limit = 50,
      offset = 0,
      fts = null,
      usePublishable = false
    } = {}
  ) {
    if (!isConfigured()) {
      return { ok: false, error: "SUPABASE_NOT_CONFIGURED", rows: [] };
    }
    const safeTable = assertSafeTable(table);
    const key = getBackendKey({ usePublishable });
    const url = new URL(`${getBaseUrl()}/rest/v1/${safeTable}`);

    const selectCols = Array.isArray(columns)
      ? columns.map((c) => assertSafeColumn(c)).join(",")
      : String(columns || "*").trim() || "*";
    url.searchParams.set("select", selectCols);

    buildFilterParams(url, filters);

    if (fts && fts.column && fts.query) {
      url.searchParams.append(
        assertSafeColumn(fts.column),
        formatFilterValue(fts.operator || "wfts", fts.query)
      );
    }

    if (order) {
      const orderSpecs = Array.isArray(order) ? order : [order];
      const safeOrder = orderSpecs
        .map((item) => {
          const [colPart, dirPart = "desc"] = String(item).split(".");
          const safeCol = assertSafeColumn(colPart);
          const dir = ["asc", "desc"].includes(dirPart.toLowerCase()) ? dirPart.toLowerCase() : "desc";
          return `${safeCol}.${dir}`;
        })
        .join(",");
      if (safeOrder) url.searchParams.set("order", safeOrder);
    }

    const safeLimit = Math.max(1, Math.min(1000, Number(limit) || 50));
    const safeOffset = Math.max(0, Number(offset) || 0);
    url.searchParams.set("limit", String(safeLimit));
    if (safeOffset > 0) url.searchParams.set("offset", String(safeOffset));

    const res = await requestWithRetry(url.toString(), {
      method: "GET",
      headers: buildSupabaseHeaders(key)
    });
    const rows = await res.json();
    return { ok: true, rows: Array.isArray(rows) ? rows : [] };
  }

  async function countRows(table, filters = {}) {
    if (!isConfigured()) {
      return { ok: false, error: "SUPABASE_NOT_CONFIGURED", count: 0 };
    }
    const safeTable = assertSafeTable(table);
    const key = getBackendKey();
    const url = new URL(`${getBaseUrl()}/rest/v1/${safeTable}`);
    url.searchParams.set("select", "id");
    buildFilterParams(url, filters);

    const res = await requestWithRetry(url.toString(), {
      method: "GET",
      headers: buildSupabaseHeaders(key, {
        Prefer: "count=exact",
        Range: "0-0"
      })
    });
    const contentRange = res.headers?.get?.("content-range") || "";
    const match = contentRange.match(/\/(\d+)$/);
    const count = match ? Number(match[1]) : 0;
    return { ok: true, count };
  }

  async function writeBatch(
    table,
    rows,
    { onConflict = null, batchSize = 100, returning = "representation", upsertMode = false } = {}
  ) {
    if (!hasSecretKey()) {
      return {
        ok: false,
        error: isConfigured() ? "SUPABASE_SECRET_KEY_REQUIRED" : "SUPABASE_NOT_CONFIGURED",
        inserted: [],
        failed: Array.isArray(rows) ? rows : [],
        errors: ["Backend SUPABASE_SECRET_KEY is required for write operations."]
      };
    }

    const safeTable = assertSafeTable(table);
    const list = Array.isArray(rows) ? rows : [rows];
    if (list.length === 0) {
      return { ok: true, inserted: [], failed: [], errors: [] };
    }

    const safeBatchSize = Math.max(1, Math.min(500, Number(batchSize) || 100));
    const inserted = [];
    const failed = [];
    const errors = [];

    for (let i = 0; i < list.length; i += safeBatchSize) {
      const chunk = list.slice(i, i + safeBatchSize);
      const url = new URL(`${getBaseUrl()}/rest/v1/${safeTable}`);
      if (upsertMode && onConflict) {
        const conflictCols = String(onConflict)
          .split(",")
          .map((c) => assertSafeColumn(c.trim()))
          .join(",");
        url.searchParams.set("on_conflict", conflictCols);
      }

      const preferParts = [`return=${returning}`];
      if (upsertMode) {
        preferParts.push("resolution=merge-duplicates");
      }

      try {
        const res = await requestWithRetry(url.toString(), {
          method: "POST",
          headers: buildSupabaseHeaders(getSecretKey(), {
            "Content-Type": "application/json",
            Prefer: preferParts.join(",")
          }),
          body: JSON.stringify(chunk)
        });
        const data = returning === "minimal" ? [] : await res.json().catch(() => []);
        if (Array.isArray(data) && data.length > 0) {
          inserted.push(...data);
        } else {
          inserted.push(...chunk);
        }
      } catch (batchErr) {
        // Retry row-by-row if batch failed so valid rows succeed and failed records are isolated
        for (const singleRow of chunk) {
          try {
            const singleRes = await requestWithRetry(url.toString(), {
              method: "POST",
              headers: buildSupabaseHeaders(getSecretKey(), {
                "Content-Type": "application/json",
                Prefer: preferParts.join(",")
              }),
              body: JSON.stringify([singleRow])
            }, { retries: 0 });
            const singleData = returning === "minimal" ? [] : await singleRes.json().catch(() => []);
            if (Array.isArray(singleData) && singleData.length > 0) {
              inserted.push(...singleData);
            } else {
              inserted.push(singleRow);
            }
          } catch (rowErr) {
            failed.push({ row: singleRow, error: redactSecrets(rowErr?.message || String(rowErr), env) });
            errors.push(redactSecrets(rowErr?.message || batchErr?.message || "Row insert failed", env));
          }
        }
      }
    }

    return {
      ok: failed.length === 0,
      partial: inserted.length > 0 && failed.length > 0,
      insertedCount: inserted.length,
      failedCount: failed.length,
      inserted,
      failed,
      errors
    };
  }

  async function insert(table, rows, opts = {}) {
    return writeBatch(table, rows, { ...opts, upsertMode: false });
  }

  async function upsert(table, rows, opts = {}) {
    return writeBatch(table, rows, { ...opts, upsertMode: true });
  }

  async function update(table, patch = {}, filters = {}, { returning = "representation" } = {}) {
    if (!hasSecretKey()) {
      return { ok: false, error: "SUPABASE_SECRET_KEY_REQUIRED", rows: [] };
    }
    if (!filters || Object.keys(filters).length === 0) {
      throw new Error("Supabase update requires non-empty filters for safety.");
    }
    const safeTable = assertSafeTable(table);
    const url = new URL(`${getBaseUrl()}/rest/v1/${safeTable}`);
    buildFilterParams(url, filters);

    const res = await requestWithRetry(url.toString(), {
      method: "PATCH",
      headers: buildSupabaseHeaders(getSecretKey(), {
        "Content-Type": "application/json",
        Prefer: `return=${returning}`
      }),
      body: JSON.stringify(patch)
    });
    const rows = returning === "minimal" ? [] : await res.json().catch(() => []);
    return { ok: true, rows: Array.isArray(rows) ? rows : [] };
  }

  async function deleteRows(table, filters = {}) {
    if (!hasSecretKey()) {
      return { ok: false, error: "SUPABASE_SECRET_KEY_REQUIRED" };
    }
    if (!filters || Object.keys(filters).length === 0) {
      throw new Error("Supabase delete requires non-empty filters for safety.");
    }
    const safeTable = assertSafeTable(table);
    const url = new URL(`${getBaseUrl()}/rest/v1/${safeTable}`);
    buildFilterParams(url, filters);

    await requestWithRetry(url.toString(), {
      method: "DELETE",
      headers: buildSupabaseHeaders(getSecretKey(), { Prefer: "return=minimal" })
    });
    return { ok: true };
  }

  async function listBuckets() {
    if (!hasSecretKey()) {
      return { ok: false, error: "SUPABASE_SECRET_KEY_REQUIRED", buckets: [] };
    }
    const res = await requestWithRetry(`${getBaseUrl()}/storage/v1/bucket`, {
      method: "GET",
      headers: buildSupabaseHeaders(getSecretKey())
    });
    const buckets = await res.json().catch(() => []);
    return { ok: true, buckets: Array.isArray(buckets) ? buckets : [] };
  }

  async function ensureStorageBuckets() {
    if (!hasSecretKey()) {
      return { ok: false, error: "SUPABASE_SECRET_KEY_REQUIRED", created: [], existing: [] };
    }
    const existingRes = await listBuckets();
    const existingNames = new Set((existingRes.buckets || []).map((b) => b.name || b.id));
    const created = [];
    const existing = [];
    const errors = [];

    for (const bucketName of REQUIRED_STORAGE_BUCKETS) {
      if (existingNames.has(bucketName)) {
        existing.push(bucketName);
        continue;
      }
      try {
        await requestWithRetry(`${getBaseUrl()}/storage/v1/bucket`, {
          method: "POST",
          headers: buildSupabaseHeaders(getSecretKey(), {
            "Content-Type": "application/json"
          }),
          body: JSON.stringify({
            id: bucketName,
            name: bucketName,
            public: false,
            file_size_limit: 52428800
          })
        });
        created.push(bucketName);
      } catch (err) {
        errors.push({ bucket: bucketName, error: redactSecrets(err?.message || String(err), env) });
      }
    }

    return {
      ok: errors.length === 0,
      created,
      existing,
      errors
    };
  }

  async function uploadStorageObject(
    bucket,
    objectPath,
    content,
    { contentType = "application/json", upsert = true } = {}
  ) {
    if (!hasSecretKey()) {
      return { ok: false, error: "SUPABASE_SECRET_KEY_REQUIRED" };
    }
    const safeBucket = assertSafeBucket(bucket);
    const safePath = assertSafeStoragePath(objectPath);
    const bodyText = typeof content === "string" ? content : JSON.stringify(content, null, 2);
    const sha256 = await sha256Hex(bodyText);

    const url = `${getBaseUrl()}/storage/v1/object/${safeBucket}/${safePath}`;
    await requestWithRetry(url, {
      method: "POST",
      headers: buildSupabaseHeaders(getSecretKey(), {
        "Content-Type": contentType,
        "x-upsert": upsert ? "true" : "false"
      }),
      body: bodyText
    });

    return {
      ok: true,
      bucket: safeBucket,
      path: safePath,
      sha256,
      byteSize: new TextEncoder().encode(bodyText).byteLength
    };
  }

  async function downloadStorageObject(bucket, objectPath) {
    if (!hasSecretKey()) {
      return { ok: false, error: "SUPABASE_SECRET_KEY_REQUIRED" };
    }
    const safeBucket = assertSafeBucket(bucket);
    const safePath = assertSafeStoragePath(objectPath);
    const url = `${getBaseUrl()}/storage/v1/object/${safeBucket}/${safePath}`;
    const res = await requestWithRetry(url, {
      method: "GET",
      headers: buildSupabaseHeaders(getSecretKey())
    });
    const text = await res.text();
    return { ok: true, bucket: safeBucket, path: safePath, text };
  }

  async function listStorageObjects(bucket, { prefix = "", limit = 100, offset = 0 } = {}) {
    if (!hasSecretKey()) {
      return { ok: false, error: "SUPABASE_SECRET_KEY_REQUIRED", objects: [] };
    }
    const safeBucket = assertSafeBucket(bucket);
    const res = await requestWithRetry(`${getBaseUrl()}/storage/v1/object/list/${safeBucket}`, {
      method: "POST",
      headers: buildSupabaseHeaders(getSecretKey(), {
        "Content-Type": "application/json"
      }),
      body: JSON.stringify({
        prefix: coerceOptionalString(prefix) || "",
        limit: Math.max(1, Math.min(1000, Number(limit) || 100)),
        offset: Math.max(0, Number(offset) || 0)
      })
    });
    const objects = await res.json().catch(() => []);
    return { ok: true, bucket: safeBucket, objects: Array.isArray(objects) ? objects : [] };
  }

  async function verifyConnection() {
    if (!isConfigured()) {
      return {
        ok: false,
        connected: false,
        error: "SUPABASE_NOT_CONFIGURED",
        message: "SUPABASE_URL and SUPABASE_SECRET_KEY / SUPABASE_PUBLISHABLE_KEY are not configured."
      };
    }

    const startedMs = Date.now();
    try {
      const restRes = await requestWithRetry(`${getBaseUrl()}/rest/v1/`, {
        method: "GET",
        headers: buildSupabaseHeaders(getBackendKey())
      }, { retries: 1 });
      const openApi = await restRes.json().catch(() => ({}));
      const exposedPaths = Object.keys(openApi?.paths || {});
      const discoveredTables = new Set(
        exposedPaths
          .map((p) => p.replace(/^\/+/, "").trim())
          .filter(Boolean)
      );

      const missingTables = REQUIRED_SUPABASE_TABLES.filter((t) => !discoveredTables.has(t));
      const existingTables = REQUIRED_SUPABASE_TABLES.filter((t) => discoveredTables.has(t));

      let buckets = [];
      let missingBuckets = [...REQUIRED_STORAGE_BUCKETS];
      let storageReachable = false;
      if (hasSecretKey()) {
        try {
          const bRes = await listBuckets();
          if (bRes.ok) {
            storageReachable = true;
            buckets = bRes.buckets.map((b) => b.name || b.id);
            const bSet = new Set(buckets);
            missingBuckets = REQUIRED_STORAGE_BUCKETS.filter((b) => !bSet.has(b));
          }
        } catch {
          storageReachable = false;
        }
      }

      // Check publishable key read access cleanly if both keys exist
      let publishableKeyVerified = false;
      if (getPublishableKey()) {
        try {
          const pubRes = await fetchWithTimeout(
            `${getBaseUrl()}/rest/v1/`,
            { method: "GET", headers: buildSupabaseHeaders(getPublishableKey()) },
            timeoutMs,
            fetchImpl
          );
          publishableKeyVerified = pubRes.ok;
        } catch {
          publishableKeyVerified = false;
        }
      }

      return {
        ok: true,
        connected: true,
        latencyMs: Date.now() - startedMs,
        hasSecretKey: hasSecretKey(),
        hasPublishableKey: Boolean(getPublishableKey()),
        publishableKeyVerified,
        storageReachable,
        existingTableCount: existingTables.length,
        requiredTableCount: REQUIRED_SUPABASE_TABLES.length,
        existingTables,
        missingTables,
        buckets,
        missingBuckets,
        schemaReady: missingTables.length === 0 && missingBuckets.length === 0,
        checkedAt: nowProvider().toISOString()
      };
    } catch (err) {
      return {
        ok: false,
        connected: false,
        latencyMs: Date.now() - startedMs,
        error: "SUPABASE_CONNECTION_FAILED",
        message: redactSecrets(err?.message || String(err), env),
        checkedAt: nowProvider().toISOString()
      };
    }
  }

  return {
    isConfigured,
    hasSecretKey,
    verifyConnection,
    select,
    countRows,
    insert,
    upsert,
    update,
    deleteRows,
    listBuckets,
    ensureStorageBuckets,
    uploadStorageObject,
    downloadStorageObject,
    listStorageObjects
  };
}
