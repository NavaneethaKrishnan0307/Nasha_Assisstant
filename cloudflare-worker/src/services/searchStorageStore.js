import { coerceOptionalNumber, coerceOptionalString, redactSecrets } from "../utils.js";
import { createSupabaseRepository } from "./supabaseRepository.js";

export const STORAGE_AREAS = Object.freeze({
  RAW_ACTOR_RESULTS: "raw_actor_results",
  NORMALIZED_SEARCH_RESULTS: "normalized_search_results",
  PRODUCT_CATALOGUE: "product_catalogue",
  PRODUCT_PRICE_HISTORY: "product_price_history",
  BUSINESS_CATALOGUE: "business_catalogue",
  NEWS_ARTICLES: "news_articles",
  YOUTUBE_VIDEOS: "youtube_videos",
  RESEARCH_ANSWERS: "research_answers",
  CINEMA_RESULTS: "cinema_results",
  BUS_RESULTS: "bus_results",
  TRAIN_SCHEDULES: "train_schedules",
  BOOKING_REFERENCES: "booking_references",
  ACTOR_RUN_LOGS: "actor_run_logs",
  SEARCH_HISTORY: "search_history"
});

export const ALL_STORAGE_AREAS = Object.freeze(Object.values(STORAGE_AREAS));
const VALID_AREA_SET = new Set(ALL_STORAGE_AREAS);

const DEFAULT_TTL_BY_AREA = Object.freeze({
  raw_actor_results: 7 * 24 * 60 * 60,
  normalized_search_results: 7 * 24 * 60 * 60,
  product_catalogue: 30 * 24 * 60 * 60,
  product_price_history: 90 * 24 * 60 * 60,
  business_catalogue: 30 * 24 * 60 * 60,
  news_articles: 7 * 24 * 60 * 60,
  youtube_videos: 14 * 24 * 60 * 60,
  research_answers: 14 * 24 * 60 * 60,
  cinema_results: 3 * 24 * 60 * 60,
  bus_results: 3 * 24 * 60 * 60,
  train_schedules: 30 * 24 * 60 * 60,
  booking_references: 30 * 24 * 60 * 60,
  actor_run_logs: 30 * 24 * 60 * 60,
  search_history: 30 * 24 * 60 * 60
});

const MAX_INDEX_ITEMS = 100;

export function isValidStorageArea(area) {
  return VALID_AREA_SET.has(String(area || "").trim().toLowerCase());
}

function normalizeRecordKey(rawKey = "") {
  const clean = String(rawKey || "")
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9:_-]+/g, "_")
    .replace(/^_+|_+$/g, "")
    .slice(0, 120);
  return clean || `rec_${Date.now()}`;
}

function sanitizeValueForStorage(value, env = {}) {
  try {
    const json = JSON.stringify(value);
    if (!json) return null;
    const redacted = redactSecrets(json, env);
    return JSON.parse(redacted);
  } catch {
    return null;
  }
}

export function createSearchStorageStore({
  kv = null,
  env = {},
  nowProvider = () => new Date(),
  fetchImpl = fetch,
  supabaseRepo = null
} = {}) {
  const memoryKv = new Map();
  const activeSupabase =
    supabaseRepo ||
    (env?.SUPABASE_URL && (env?.SUPABASE_SECRET_KEY || env?.SUPABASE_SERVICE_ROLE_KEY)
      ? createSupabaseRepository({ env, fetchImpl, nowProvider })
      : null);

  async function readJson(storageKey) {
    if (kv && typeof kv.get === "function") {
      try {
        const parsed = await kv.get(storageKey, { type: "json" });
        return parsed ?? null;
      } catch {
        return null;
      }
    }
    const raw = memoryKv.get(storageKey);
    if (!raw) return null;
    try {
      return JSON.parse(raw);
    } catch {
      return null;
    }
  }

  async function writeJson(storageKey, value, ttlSeconds) {
    const serialized = redactSecrets(JSON.stringify(value), env);
    if (kv && typeof kv.put === "function") {
      await kv.put(storageKey, serialized, ttlSeconds ? { expirationTtl: ttlSeconds } : undefined);
      return;
    }
    memoryKv.set(storageKey, serialized);
  }

  async function saveRecord(area, keyOrPayload, maybePayload = {}, maybeOpts = {}) {
    const normArea = String(area || "").trim().toLowerCase();
    if (!isValidStorageArea(normArea)) {
      return {
        ok: false,
        error: "INVALID_STORAGE_AREA",
        message: `Unsupported storage area "${area}".`
      };
    }

    const isTwoArgObject = keyOrPayload && typeof keyOrPayload === "object" && !Array.isArray(keyOrPayload);
    const payload = isTwoArgObject ? keyOrPayload : (maybePayload && typeof maybePayload === "object" ? maybePayload : {});
    const opts = isTwoArgObject
      ? (maybePayload && typeof maybePayload === "object" ? maybePayload : {})
      : (maybeOpts && typeof maybeOpts === "object" ? maybeOpts : {});
    const { source = "", collectedAt = "" } = opts;

    const derivedKey = isTwoArgObject
      ? coerceOptionalString(payload.id) ||
        `${coerceOptionalString(payload.query || payload.product_name || payload.headline || normArea) || normArea}_${nowProvider().getTime()}_${Math.random().toString(36).slice(2, 7)}`
      : keyOrPayload;

    const normKey = normalizeRecordKey(derivedKey);
    const nowIso = coerceOptionalString(collectedAt) || nowProvider().toISOString();
    const cleanSource =
      coerceOptionalString(source || payload?.source || payload?.actorId || payload?.actor_id) || "nasha_backend";
    const safePayload = sanitizeValueForStorage(payload, env) || {};

    const envelope = {
      id: normKey,
      area: normArea,
      source: cleanSource,
      collected_at: nowIso,
      ...safePayload
    };

    const ttlSeconds = DEFAULT_TTL_BY_AREA[normArea] || 14 * 24 * 60 * 60;
    const recordKey = `storage:${normArea}:item:${normKey}`;
    const indexKey = `storage:${normArea}:index`;

    await writeJson(recordKey, envelope, ttlSeconds);

    const existingIndex = (await readJson(indexKey)) || { area: normArea, keys: [] };
    const entries = Array.isArray(existingIndex.keys) ? existingIndex.keys : [];
    const filtered = entries.filter((e) => e?.id !== normKey);
    filtered.unshift({
      id: normKey,
      source: cleanSource,
      collected_at: nowIso,
      title: coerceOptionalString(envelope.title || envelope.query || envelope.product_name || envelope.headline || normKey)
    });

    await writeJson(
      indexKey,
      {
        area: normArea,
        updated_at: nowIso,
        keys: filtered.slice(0, MAX_INDEX_ITEMS)
      },
      ttlSeconds
    );

    return { ok: true, area: normArea, id: normKey, record: envelope };
  }

  async function getRecord(area, key) {
    const normArea = String(area || "").trim().toLowerCase();
    if (!isValidStorageArea(normArea)) return null;
    const normKey = normalizeRecordKey(key);
    return readJson(`storage:${normArea}:item:${normKey}`);
  }

  async function listRecords(area, { limit = 25, includePayload = true } = {}) {
    const normArea = String(area || "").trim().toLowerCase();
    if (!isValidStorageArea(normArea)) {
      return {
        ok: false,
        error: "INVALID_STORAGE_AREA",
        message: `Unsupported storage area "${area}".`
      };
    }

    const maxItems = Math.max(1, Math.min(100, Number(limit) || 25));
    const index = (await readJson(`storage:${normArea}:index`)) || { area: normArea, keys: [] };
    const slice = (Array.isArray(index.keys) ? index.keys : []).slice(0, maxItems);

    if (!includePayload) {
      return {
        ok: true,
        area: normArea,
        count: slice.length,
        records: slice
      };
    }

    const loaded = await Promise.all(
      slice.map((entry) => readJson(`storage:${normArea}:item:${entry.id}`))
    );
    const records = loaded.filter(Boolean);
    return {
      ok: true,
      area: normArea,
      count: records.length,
      records
    };
  }

  async function saveRawAndNormalized({
    rawReferenceId,
    actorId,
    query = "",
    intent = "",
    rawItems = [],
    normalizedResults = [],
    domainArea = null,
    domainRecords = []
  } = {}) {
    const nowIso = nowProvider().toISOString();
    const refId = normalizeRecordKey(rawReferenceId || `${actorId || "actor"}_${Date.now()}`);

    const rawSave = await saveRecord(
      STORAGE_AREAS.RAW_ACTOR_RESULTS,
      refId,
      {
        rawReferenceId: refId,
        actorId: coerceOptionalString(actorId) || "unknown",
        query: coerceOptionalString(query) || "",
        intent: coerceOptionalString(intent) || "",
        itemCount: Array.isArray(rawItems) ? rawItems.length : 0,
        items: Array.isArray(rawItems) ? rawItems.slice(0, 50) : []
      },
      { source: actorId || "apify", collectedAt: nowIso }
    );

    const normSave = await saveRecord(
      STORAGE_AREAS.NORMALIZED_SEARCH_RESULTS,
      refId,
      {
        rawReferenceId: refId,
        actorId: coerceOptionalString(actorId) || "unknown",
        query: coerceOptionalString(query) || "",
        intent: coerceOptionalString(intent) || "",
        resultCount: Array.isArray(normalizedResults) ? normalizedResults.length : 0,
        results: Array.isArray(normalizedResults) ? normalizedResults.slice(0, 50) : []
      },
      { source: actorId || "apify", collectedAt: nowIso }
    );

    let domainSave = null;
    if (domainArea && isValidStorageArea(domainArea) && Array.isArray(domainRecords) && domainRecords.length > 0) {
      domainSave = await saveRecord(
        domainArea,
        `${refId}_${domainArea}`,
        {
          rawReferenceId: refId,
          query: coerceOptionalString(query) || "",
          intent: coerceOptionalString(intent) || "",
          count: domainRecords.length,
          items: domainRecords.slice(0, 50)
        },
        { source: actorId || "nasha_backend", collectedAt: nowIso }
      );
    }

    return {
      ok: true,
      rawReferenceId: refId,
      rawSaved: rawSave.ok,
      normalizedSaved: normSave.ok,
      domainSaved: Boolean(domainSave?.ok)
    };
  }

  async function logActorRun({
    actorId,
    runId = null,
    datasetId = null,
    query = "",
    status = "SUCCEEDED",
    itemCount = 0,
    estimatedCostUsd = 0,
    latencyMs = 0,
    cacheHit = false,
    error = null
  } = {}) {
    const nowIso = nowProvider().toISOString();
    const id = normalizeRecordKey(runId || `run_${Date.now()}_${Math.random().toString(36).slice(2, 7)}`);
    const cost = Math.max(0, Number(coerceOptionalNumber(estimatedCostUsd) ?? 0));

    await saveRecord(
      STORAGE_AREAS.ACTOR_RUN_LOGS,
      id,
      {
        actorId: coerceOptionalString(actorId) || "unknown",
        runId: coerceOptionalString(runId),
        datasetId: coerceOptionalString(datasetId),
        query: coerceOptionalString(query) || "",
        status: coerceOptionalString(status) || "UNKNOWN",
        itemCount: Number(itemCount) || 0,
        estimatedCostUsd: Number(cost.toFixed(6)),
        latencyMs: Math.max(0, Number(latencyMs) || 0),
        cacheHit: Boolean(cacheHit),
        error: coerceOptionalString(error)
      },
      { source: actorId || "apify_execution_manager", collectedAt: nowIso }
    );

    // Update rolling usage ledger for fast budget checks
    const dayKey = `storage:usage:daily:${nowIso.slice(0, 10)}`;
    const existing = (await readJson(dayKey)) || {
      date: nowIso.slice(0, 10),
      totalEstimatedCostUsd: 0,
      totalRuns: 0,
      cacheHits: 0,
      failedRuns: 0,
      byActor: {}
    };

    const next = {
      ...existing,
      updated_at: nowIso,
      totalRuns: Number(existing.totalRuns || 0) + (cacheHit ? 0 : 1),
      cacheHits: Number(existing.cacheHits || 0) + (cacheHit ? 1 : 0),
      failedRuns:
        Number(existing.failedRuns || 0) + (!cacheHit && status !== "SUCCEEDED" ? 1 : 0),
      totalEstimatedCostUsd: Number(
        (Number(existing.totalEstimatedCostUsd || 0) + (cacheHit ? 0 : cost)).toFixed(6)
      ),
      byActor: { ...(existing.byActor || {}) }
    };

    const actorKey = coerceOptionalString(actorId) || "unknown";
    const actorStats = next.byActor[actorKey] || {
      runs: 0,
      cacheHits: 0,
      items: 0,
      estimatedCostUsd: 0
    };
    next.byActor[actorKey] = {
      runs: actorStats.runs + (cacheHit ? 0 : 1),
      cacheHits: actorStats.cacheHits + (cacheHit ? 1 : 0),
      items: actorStats.items + (Number(itemCount) || 0),
      estimatedCostUsd: Number(
        (actorStats.estimatedCostUsd + (cacheHit ? 0 : cost)).toFixed(6)
      )
    };

    await writeJson(dayKey, next, 30 * 24 * 60 * 60);

    if (activeSupabase) {
      await activeSupabase
        .persistCollectionLog({
          jobType: cacheHit ? "apify_cache_hit" : "apify_actor_run",
          actorId: coerceOptionalString(actorId) || null,
          query: coerceOptionalString(query) || "",
          status: status === "SUCCEEDED" ? "SUCCEEDED" : "FAILED",
          recordsCollected: Number(itemCount) || 0,
          recordsSaved: Number(itemCount) || 0,
          estimatedCostUsd: cacheHit ? 0 : cost,
          latencyMs: Math.max(0, Number(latencyMs) || 0),
          errorMessage: coerceOptionalString(error) || null,
          source: actorId || "apify_execution_manager"
        })
        .catch(() => null);
    }

    return next;
  }

  async function getUsageSummary({ dateIso = null, budgetLimitUsd = null } = {}) {
    const day = coerceOptionalString(dateIso) || nowProvider().toISOString().slice(0, 10);
    const daily = (await readJson(`storage:usage:daily:${day}`)) || {
      date: day,
      totalEstimatedCostUsd: 0,
      totalRuns: 0,
      cacheHits: 0,
      failedRuns: 0,
      byActor: {}
    };
    const configuredBudget =
      coerceOptionalNumber(budgetLimitUsd) ??
      coerceOptionalNumber(env?.APIFY_MAX_BUDGET_USD) ??
      1.0;
    const spent = Number(daily.totalEstimatedCostUsd || 0);
    const remainingBudgetUsd = Number(Math.max(0, configuredBudget - spent).toFixed(6));

    return {
      ok: true,
      ...daily,
      budgetLimitUsd: Number(configuredBudget),
      remainingBudgetUsd,
      budgetExceeded: spent >= configuredBudget
    };
  }

  async function recordSearchHistory({
    query,
    intent,
    location = "",
    pincode = "",
    actorsUsed = [],
    resultCount = 0,
    rawReferenceId = null,
    missingProviders = []
  } = {}) {
    const cleanQuery = coerceOptionalString(query);
    if (!cleanQuery) return null;
    const nowIso = nowProvider().toISOString();
    const id = normalizeRecordKey(`${intent || "search"}_${cleanQuery}_${nowIso.slice(0, 19)}`);
    const kvRes = await saveRecord(
      STORAGE_AREAS.SEARCH_HISTORY,
      id,
      {
        query: cleanQuery,
        intent: coerceOptionalString(intent) || "WEB_SEARCH",
        actorsUsed: Array.isArray(actorsUsed) ? actorsUsed : [],
        resultCount: Number(resultCount) || 0,
        rawReferenceId: coerceOptionalString(rawReferenceId),
        missingProviders: Array.isArray(missingProviders) ? missingProviders : []
      },
      { source: "nasha_intent_router", collectedAt: nowIso }
    );
    if (activeSupabase) {
      await activeSupabase
        .persistSearchHistory({
          query: cleanQuery,
          intent,
          location,
          pincode,
          actorsUsed,
          resultCount,
          rawReferenceId,
          missingProviders,
          source: "nasha_intent_router"
        })
        .catch(() => null);
    }
    return kvRes;
  }

  async function saveRawActorResult({
    actorId = "unknown",
    query = "",
    rawItems = [],
    source = ""
  } = {}) {
    const nowIso = nowProvider().toISOString();
    const refId = normalizeRecordKey(`${actorId || "actor"}_${nowProvider().getTime()}_${Math.random().toString(36).slice(2, 7)}`);
    return saveRecord(
      STORAGE_AREAS.RAW_ACTOR_RESULTS,
      refId,
      {
        rawReferenceId: refId,
        actorId: coerceOptionalString(actorId) || "unknown",
        query: coerceOptionalString(query) || "",
        itemCount: Array.isArray(rawItems) ? rawItems.length : 0,
        items: Array.isArray(rawItems) ? rawItems.slice(0, 50) : []
      },
      { source: source || actorId || "apify", collectedAt: nowIso }
    );
  }

  return {
    areas: ALL_STORAGE_AREAS,
    saveRecord,
    getRecord,
    listRecords,
    saveRawActorResult,
    saveRawAndNormalized,
    logActorRun,
    getUsageSummary,
    recordSearchHistory
  };
}
