import { CACHE_TTLS_MS } from "../cache.js";
import { coerceOptionalNumber, coerceOptionalString, fetchWithTimeout, redactSecrets } from "../utils.js";
import {
  estimateActorRunCost,
  getActorSpec,
  inspectActorSchema,
  validateActorInput
} from "./apifyActorRegistry.js";
import { createSearchStorageStore } from "./searchStorageStore.js";
import { createProviderRateLimiter } from "./verification.js";

const APIFY_API_BASE = "https://api.apify.com/v2";
const APIFY_MCP_ENDPOINT = "https://mcp.apify.com";
const DEFAULT_ACTOR_RUN_TIMEOUT_MS = 20_000;
const DEFAULT_MAX_RETRIES = 2;

const RETRYABLE_HTTP_STATUSES = new Set([408, 429, 500, 502, 503, 504]);
const ACTOR_RUN_RETRYABLE_STATUSES = new Set([429, 502, 503, 504]);

const defaultRateLimiter = createProviderRateLimiter({
  maxRequests: 30,
  windowMs: 60_000
});

function toApifyPathActorId(actorId = "") {
  const clean = coerceOptionalString(actorId);
  if (!clean) return "";
  return encodeURIComponent(clean.replace(/\//g, "~"));
}

function sleep(ms) {
  if (!ms || ms <= 0) return Promise.resolve();
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function classifyApifyError({ status = null, code = "", message = "", statusMessage = "" } = {}) {
  const combined = `${code} ${message} ${statusMessage}`.toLowerCase();
  if (code === "APIFY_TIMEOUT" || /timed?\s*out|timeout/.test(combined)) {
    return "APIFY_TIMEOUT";
  }
  if (status === 401 || status === 403 || /invalid token|unauthorized|forbidden/.test(combined)) {
    return "APIFY_AUTH_ERROR";
  }
  if (status === 402 || /insufficient|credit|balance|usage limit|monthly limit/.test(combined)) {
    return "APIFY_INSUFFICIENT_CREDITS";
  }
  if (status === 429 || /rate limit|too many requests/.test(combined)) {
    return "RATE_LIMITED";
  }
  if (/proxy|econnreset|tunnel|err_proxy|407|residential/.test(combined)) {
    return "APIFY_PROXY_ERROR";
  }
  return code || "APIFY_RUN_FAILED";
}

function parseSseOrJsonText(rawText = "") {
  const text = String(rawText || "").trim();
  if (!text) return null;
  if (text.startsWith("{") || text.startsWith("[")) {
    try {
      return JSON.parse(text);
    } catch {
      // Fall through to SSE parsing
    }
  }
  const lines = text.split(/\r?\n/);
  let lastParsed = null;
  for (const line of lines) {
    const trimmed = line.trim();
    if (!trimmed.startsWith("data:")) continue;
    const jsonPart = trimmed.slice(5).trim();
    if (!jsonPart || jsonPart === "[DONE]") continue;
    try {
      const parsed = JSON.parse(jsonPart);
      if (parsed && (parsed.result !== undefined || parsed.error !== undefined)) {
        lastParsed = parsed;
      } else if (!lastParsed) {
        lastParsed = parsed;
      }
    } catch {
      // Ignore malformed SSE chunk
    }
  }
  return lastParsed;
}

function extractMcpContentPayload(rpcResponse) {
  if (!rpcResponse || typeof rpcResponse !== "object") return null;
  if (rpcResponse.error) {
    const err = new Error(rpcResponse.error.message || "Apify MCP tool error");
    err.code = "APIFY_MCP_ERROR";
    err.rpcCode = rpcResponse.error.code;
    throw err;
  }
  const result = rpcResponse.result ?? rpcResponse;
  if (result?.structuredContent !== undefined) {
    return result.structuredContent;
  }
  if (Array.isArray(result?.content)) {
    const textParts = result.content
      .filter((c) => c?.type === "text" && typeof c.text === "string")
      .map((c) => c.text);
    if (textParts.length >= 1) {
      const joined = textParts.join("\n").trim();
      if (joined.startsWith("{") || joined.startsWith("[")) {
        try {
          return JSON.parse(joined);
        } catch {
          return joined;
        }
      }
      return joined;
    }
  }
  return result;
}

export function createApifyClient({
  env = {},
  fetchImpl = fetch,
  cache = null,
  waitUntil = null,
  rateLimiter = defaultRateLimiter,
  timeoutMs = DEFAULT_ACTOR_RUN_TIMEOUT_MS,
  maxRetries = DEFAULT_MAX_RETRIES,
  sleepFn = sleep,
  nowProvider = () => new Date(),
  storageStore = null
} = {}) {
  const inFlightRequests = new Map();
  const activeStorage =
    storageStore ||
    createSearchStorageStore({
      kv: env?.USER_PREFERENCES_KV || null,
      env,
      nowProvider
    });

  function getToken() {
    return coerceOptionalString(env?.APIFY_API_TOKEN || env?.APIFY_TOKEN);
  }

  function isConfigured() {
    return Boolean(getToken());
  }

  function getTimeoutMs() {
    return coerceOptionalNumber(env?.APIFY_TIMEOUT_MS) || timeoutMs;
  }

  function getMaxRetries() {
    const envRetries = coerceOptionalNumber(env?.APIFY_MAX_RETRIES);
    return envRetries !== null ? Math.max(0, Math.min(4, Math.round(envRetries))) : maxRetries;
  }

  function safeErrorMessage(error) {
    return redactSecrets(error?.message || String(error || "Apify request failed"), env);
  }

  async function requestWithRetry(
    url,
    options = {},
    {
      reqTimeoutMs = getTimeoutMs(),
      retries = getMaxRetries(),
      retryOnTimeout = true,
      retryStatuses = RETRYABLE_HTTP_STATUSES
    } = {}
  ) {
    let lastError = null;
    for (let attempt = 0; attempt <= retries; attempt++) {
      try {
        const res = await fetchWithTimeout(url, options, reqTimeoutMs, fetchImpl);
        if (res.ok) {
          return res;
        }
        const bodyPreview = await res.text().catch(() => "");
        const httpErr = new Error(
          redactSecrets(
            `Apify HTTP ${res.status}${bodyPreview ? `: ${bodyPreview.slice(0, 180)}` : ""}`,
            env
          )
        );
        httpErr.status = res.status;
        httpErr.code = classifyApifyError({ status: res.status, message: bodyPreview });
        if (!retryStatuses.has(res.status) || attempt === retries) {
          throw httpErr;
        }
        lastError = httpErr;
      } catch (err) {
        lastError = err;
        const isTimeout = err?.name === "TimeoutError" || err?.code === "APIFY_TIMEOUT";
        const isRetryable =
          (isTimeout && retryOnTimeout) ||
          (!isTimeout && err?.status === undefined && !/auth|credit/i.test(err?.code || "")) ||
          retryStatuses.has(err?.status);
        if (!isRetryable || attempt === retries) {
          const cleanErr = new Error(safeErrorMessage(err));
          cleanErr.name = err?.name || "ApifyError";
          cleanErr.status = err?.status;
          cleanErr.code = classifyApifyError({
            status: err?.status,
            code: isTimeout ? "APIFY_TIMEOUT" : err?.code,
            message: err?.message
          });
          throw cleanErr;
        }
      }

      const backoffMs = Math.min(2500, 300 * Math.pow(2, attempt));
      await sleepFn(backoffMs);
    }
    throw lastError || new Error("Apify request failed");
  }

  async function callMcpTool(toolName, args = {}, { reqTimeoutMs = getTimeoutMs() } = {}) {
    const token = getToken();
    if (!token) {
      return {
        ok: false,
        error: "APIFY_NOT_CONFIGURED",
        message: "Apify API token is not configured in Worker secrets."
      };
    }

    try {
      const rpcBody = {
        jsonrpc: "2.0",
        id: `nasha-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
        method: "tools/call",
        params: {
          name: toolName,
          arguments: args
        }
      };

      const res = await requestWithRetry(
        APIFY_MCP_ENDPOINT,
        {
          method: "POST",
          headers: {
            Authorization: `Bearer ${token}`,
            "Content-Type": "application/json",
            Accept: "application/json, text/event-stream"
          },
          body: JSON.stringify(rpcBody)
        },
        { reqTimeoutMs }
      );

      const rawText = await res.text();
      const parsed = parseSseOrJsonText(rawText);
      const data = extractMcpContentPayload(parsed);
      return { ok: true, source: "apify_mcp", toolName, data };
    } catch (error) {
      return {
        ok: false,
        source: "apify_mcp",
        toolName,
        error: error?.code || "APIFY_MCP_FAILED",
        message: safeErrorMessage(error)
      };
    }
  }

  async function searchActors({ search = "", limit = 10, viaMcp = true } = {}) {
    const token = getToken();
    if (!token) {
      return {
        ok: false,
        error: "APIFY_NOT_CONFIGURED",
        message: "Apify API token is not configured."
      };
    }
    if (viaMcp) {
      const mcpRes = await callMcpTool("search-actors", {
        search: coerceOptionalString(search),
        limit: Math.max(1, Math.min(25, Number(limit) || 10))
      });
      if (mcpRes.ok) return mcpRes;
    }

    try {
      const url = `${APIFY_API_BASE}/store?search=${encodeURIComponent(
        coerceOptionalString(search)
      )}&limit=${Math.max(1, Math.min(25, Number(limit) || 10))}`;
      const res = await requestWithRetry(url, {
        headers: { Authorization: `Bearer ${token}`, Accept: "application/json" }
      });
      const json = await res.json();
      return { ok: true, source: "apify_rest", data: json?.data || json };
    } catch (error) {
      return {
        ok: false,
        source: "apify_rest",
        error: error?.code || "APIFY_SEARCH_FAILED",
        message: safeErrorMessage(error)
      };
    }
  }

  async function fetchActorDetails(actorId, { viaMcp = false } = {}) {
    const localSchema = inspectActorSchema(actorId);
    const token = getToken();
    if (!token) {
      if (localSchema.ok) {
        return {
          ok: true,
          source: "local_registry",
          data: localSchema
        };
      }
      return {
        ok: false,
        error: "APIFY_NOT_CONFIGURED",
        message: "Apify API token is not configured."
      };
    }
    const cleanActor = coerceOptionalString(actorId);
    if (!cleanActor) {
      return { ok: false, error: "INVALID_ACTOR_ID", message: "Actor ID is required." };
    }

    if (viaMcp) {
      const mcpRes = await callMcpTool("fetch-actor-details", { actor: cleanActor });
      if (mcpRes.ok) return mcpRes;
    }

    try {
      const res = await requestWithRetry(`${APIFY_API_BASE}/acts/${toApifyPathActorId(cleanActor)}`, {
        headers: { Authorization: `Bearer ${token}`, Accept: "application/json" }
      });
      const json = await res.json();
      return { ok: true, source: "apify_rest", data: json?.data || json };
    } catch (error) {
      if (localSchema.ok) {
        return {
          ok: true,
          source: "local_registry_fallback",
          data: localSchema,
          upstreamWarning: safeErrorMessage(error)
        };
      }
      return {
        ok: false,
        source: "apify_rest",
        error: error?.code || "APIFY_DETAILS_FAILED",
        message: safeErrorMessage(error)
      };
    }
  }

  async function fetchDatasetItems({
    datasetId,
    limit = 15,
    offset = 0,
    pageSize = 50,
    reqTimeoutMs = getTimeoutMs()
  } = {}) {
    const token = getToken();
    if (!token) {
      return { ok: false, error: "APIFY_NOT_CONFIGURED", items: [] };
    }
    const cleanDsId = coerceOptionalString(datasetId);
    if (!cleanDsId) {
      return { ok: false, error: "MISSING_DATASET_ID", items: [] };
    }

    const totalWanted = Math.max(1, Math.min(300, Number(limit) || 15));
    const collected = [];
    let cursorOffset = Math.max(0, Number(offset) || 0);

    while (collected.length < totalWanted) {
      const batchLimit = Math.min(pageSize, totalWanted - collected.length);
      const url = `${APIFY_API_BASE}/datasets/${encodeURIComponent(
        cleanDsId
      )}/items?clean=true&offset=${cursorOffset}&limit=${batchLimit}`;
      const res = await requestWithRetry(
        url,
        {
          headers: {
            Authorization: `Bearer ${token}`,
            Accept: "application/json"
          }
        },
        { reqTimeoutMs }
      );
      const pageData = await res.json();
      const pageItems = Array.isArray(pageData)
        ? pageData
        : Array.isArray(pageData?.items)
          ? pageData.items
          : [];
      if (pageItems.length === 0) break;
      collected.push(...pageItems);
      cursorOffset += pageItems.length;
      if (pageItems.length < batchLimit) break;
    }

    return {
      ok: true,
      datasetId: cleanDsId,
      items: collected.slice(0, totalWanted),
      retrievedAt: nowProvider().toISOString()
    };
  }

  async function startAsyncActorRun({
    actorId,
    actorApiId = null,
    input = {},
    runTimeoutMs = getTimeoutMs()
  } = {}) {
    const token = getToken();
    const targetActor = toApifyPathActorId(actorApiId || actorId);
    const timeoutSec = Math.max(5, Math.min(120, Math.floor(runTimeoutMs / 1000)));
    const url = `${APIFY_API_BASE}/acts/${targetActor}/runs?timeout=${timeoutSec}`;
    const res = await requestWithRetry(
      url,
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${token}`,
          "Content-Type": "application/json",
          Accept: "application/json"
        },
        body: JSON.stringify(input)
      },
      {
        reqTimeoutMs: runTimeoutMs,
        retries: 1,
        retryStatuses: ACTOR_RUN_RETRYABLE_STATUSES
      }
    );
    const json = await res.json();
    const runData = json?.data || json || {};
    return {
      ok: true,
      runId: coerceOptionalString(runData.id),
      status: String(runData.status || "RUNNING").toUpperCase(),
      defaultDatasetId: coerceOptionalString(runData.defaultDatasetId)
    };
  }

  async function pollActorRunUntilComplete({
    actorId,
    runId,
    maxItems = 15,
    runTimeoutMs = getTimeoutMs()
  } = {}) {
    const token = getToken();
    const deadline = nowProvider().getTime() + Math.min(runTimeoutMs, 25_000);
    while (nowProvider().getTime() < deadline) {
      const res = await requestWithRetry(
        `${APIFY_API_BASE}/actor-runs/${encodeURIComponent(runId)}`,
        {
          headers: { Authorization: `Bearer ${token}`, Accept: "application/json" }
        },
        { reqTimeoutMs: 10_000, retries: 1 }
      );
      const json = await res.json();
      const runData = json?.data || json || {};
      const status = String(runData.status || "").toUpperCase();
      if (status === "SUCCEEDED") {
        const dsId = coerceOptionalString(runData.defaultDatasetId);
        const dsRes = dsId
          ? await fetchDatasetItems({ datasetId: dsId, limit: maxItems, reqTimeoutMs: runTimeoutMs })
          : { ok: true, items: [] };
        return {
          ok: true,
          source: "apify_rest_async",
          actorId,
          runId,
          datasetId: dsId,
          status,
          items: dsRes.items || [],
          retrievedAt: nowProvider().toISOString()
        };
      }
      if (["FAILED", "ABORTED", "TIMED-OUT"].includes(status)) {
        const classified = classifyApifyError({
          code: `ACTOR_RUN_${status.replace(/-/g, "_")}`,
          statusMessage: runData.statusMessage || ""
        });
        return {
          ok: false,
          source: "apify_rest_async",
          actorId,
          runId,
          status,
          error:
            classified === "APIFY_PROXY_ERROR"
              ? "APIFY_PROXY_ERROR"
              : `ACTOR_RUN_${status.replace(/-/g, "_")}`,
          message: redactSecrets(
            `Apify Actor ${actorId} ended with status ${status}${
              runData.statusMessage ? `: ${runData.statusMessage}` : ""
            }.`,
            env
          ),
          items: []
        };
      }
      await sleepFn(1000);
    }

    return {
      ok: false,
      source: "apify_rest_async",
      actorId,
      runId,
      status: "TIMED-OUT",
      error: "APIFY_TIMEOUT",
      message: `Apify Actor ${actorId} run ${runId} timed out while polling.`,
      items: []
    };
  }

  async function runActorViaRest({
    actorId,
    actorApiId,
    input = {},
    maxItems = 15,
    runTimeoutMs = getTimeoutMs(),
    asyncPoll = false
  }) {
    if (asyncPoll) {
      const started = await startAsyncActorRun({ actorId, actorApiId, input, runTimeoutMs });
      if (!started.runId) {
        return {
          ok: false,
          source: "apify_rest_async",
          actorId: actorId || actorApiId,
          error: "ACTOR_RUN_START_FAILED",
          message: `Could not capture run ID for ${actorId || actorApiId}.`,
          items: []
        };
      }
      return pollActorRunUntilComplete({
        actorId: actorId || actorApiId,
        runId: started.runId,
        maxItems,
        runTimeoutMs
      });
    }

    const token = getToken();
    const targetActor = toApifyPathActorId(actorApiId || actorId);
    const syncTimeoutSec = Math.max(5, Math.min(60, Math.floor(runTimeoutMs / 1000)));
    const safeLimit = Math.max(1, Math.min(300, Number(maxItems) || 15));

    const syncUrl = `${APIFY_API_BASE}/acts/${targetActor}/run-sync-get-dataset-items?timeout=${syncTimeoutSec}&limit=${safeLimit}&clean=true`;
    const res = await requestWithRetry(
      syncUrl,
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${token}`,
          "Content-Type": "application/json",
          Accept: "application/json"
        },
        body: JSON.stringify(input)
      },
      {
        reqTimeoutMs: runTimeoutMs + 3000,
        retries: 1,
        retryOnTimeout: false,
        retryStatuses: ACTOR_RUN_RETRYABLE_STATUSES
      }
    );

    const runIdHeader = coerceOptionalString(res.headers?.get?.("x-apify-run-id"));
    const datasetIdHeader = coerceOptionalString(res.headers?.get?.("x-apify-dataset-id"));
    const items = await res.json();
    const normalizedItems = Array.isArray(items)
      ? items
      : Array.isArray(items?.items)
        ? items.items
        : [];

    return {
      ok: true,
      source: "apify_rest",
      actorId: actorId || actorApiId,
      ...(runIdHeader ? { runId: runIdHeader } : {}),
      ...(datasetIdHeader ? { datasetId: datasetIdHeader } : {}),
      items: normalizedItems.slice(0, safeLimit),
      retrievedAt: nowProvider().toISOString()
    };
  }

  async function runActorViaMcp({
    actorId,
    input = {},
    maxItems = 15,
    runTimeoutMs = getTimeoutMs()
  }) {
    const callRes = await callMcpTool(
      "call-actor",
      {
        actor: actorId,
        input,
        async: false
      },
      { reqTimeoutMs: runTimeoutMs }
    );
    if (!callRes.ok) {
      return callRes;
    }

    const payload = callRes.data;
    if (Array.isArray(payload)) {
      return {
        ok: true,
        source: "apify_mcp",
        actorId,
        items: payload.slice(0, maxItems),
        retrievedAt: nowProvider().toISOString()
      };
    }
    if (Array.isArray(payload?.items)) {
      return {
        ok: true,
        source: "apify_mcp",
        actorId,
        items: payload.items.slice(0, maxItems),
        retrievedAt: nowProvider().toISOString()
      };
    }

    const datasetId = coerceOptionalString(payload?.defaultDatasetId || payload?.datasetId);
    if (datasetId) {
      const dsRes = await callMcpTool("get-dataset-items", {
        datasetId,
        limit: Math.max(1, Math.min(300, Number(maxItems) || 15)),
        clean: true
      });
      if (dsRes.ok) {
        const dsItems = Array.isArray(dsRes.data)
          ? dsRes.data
          : Array.isArray(dsRes.data?.items)
            ? dsRes.data.items
            : [];
        return {
          ok: true,
          source: "apify_mcp",
          actorId,
          datasetId,
          items: dsItems,
          retrievedAt: nowProvider().toISOString()
        };
      }
    }

    const runId = coerceOptionalString(payload?.id || payload?.runId);
    if (runId) {
      const deadline = Date.now() + Math.min(runTimeoutMs, 20_000);
      while (Date.now() < deadline) {
        const statusRes = await callMcpTool("get-actor-run", { runId });
        if (!statusRes.ok) break;
        const status = String(statusRes.data?.status || "").toUpperCase();
        if (status === "SUCCEEDED") {
          const dsId = coerceOptionalString(statusRes.data?.defaultDatasetId);
          if (dsId) {
            const dsRes = await callMcpTool("get-dataset-items", {
              datasetId: dsId,
              limit: Math.max(1, Math.min(300, Number(maxItems) || 15)),
              clean: true
            });
            if (dsRes.ok) {
              const dsItems = Array.isArray(dsRes.data)
                ? dsRes.data
                : Array.isArray(dsRes.data?.items)
                  ? dsRes.data.items
                  : [];
              return {
                ok: true,
                source: "apify_mcp",
                actorId,
                runId,
                datasetId: dsId,
                items: dsItems,
                retrievedAt: nowProvider().toISOString()
              };
            }
          }
          break;
        }
        if (["FAILED", "ABORTED", "TIMED-OUT"].includes(status)) {
          return {
            ok: false,
            source: "apify_mcp",
            actorId,
            runId,
            error: `ACTOR_RUN_${status.replace(/-/g, "_")}`,
            message: `Apify Actor ${actorId} ended with status ${status}.`
          };
        }
        await sleepFn(1200);
      }
      await callMcpTool("abort-actor-run", { runId }).catch(() => {});
      return {
        ok: false,
        source: "apify_mcp",
        actorId,
        runId,
        error: "APIFY_TIMEOUT",
        message: `Apify Actor ${actorId} timed out.`
      };
    }

    return {
      ok: false,
      source: "apify_mcp",
      actorId,
      error: "APIFY_UNEXPECTED_MCP_PAYLOAD",
      message: `Unexpected MCP response from Apify Actor ${actorId}.`
    };
  }

  async function runActorAndGetDataset({
    platformKey = "default",
    actorId,
    actorApiId = null,
    actorSpec = null,
    input = {},
    query = "",
    maxItems = 15,
    runTimeoutMs = getTimeoutMs(),
    cacheKey = null,
    cacheTtlMs = CACHE_TTLS_MS.APIFY_ACTOR_DATASET || 5 * 60 * 1000,
    useMcp = false,
    asyncPoll = false,
    bypassBudgetCheck = false
  } = {}) {
    const token = getToken();
    if (!token) {
      return {
        ok: false,
        error: "APIFY_NOT_CONFIGURED",
        message: "Apify API token is not configured in Worker secrets.",
        items: []
      };
    }

    const resolvedSpec = actorSpec || getActorSpec(actorId || actorApiId);
    const effectiveActorId = actorId || resolvedSpec?.actorId || actorApiId;
    if (!coerceOptionalString(effectiveActorId)) {
      return {
        ok: false,
        error: "UNSUPPORTED_ACTOR",
        message: "No supported Apify Actor ID is configured for this platform.",
        items: []
      };
    }

    // Pre-execution schema validation when spec is known
    if (resolvedSpec) {
      const validation = validateActorInput(resolvedSpec, input);
      if (!validation.ok) {
        return {
          ok: false,
          actorId: effectiveActorId,
          error: validation.error,
          message: validation.message,
          items: [],
          dataFreshness: "UNAVAILABLE"
        };
      }
    }

    const effectiveCacheKey = cacheKey || `${effectiveActorId}:${JSON.stringify(input)}`;
    if (cache && cacheTtlMs > 0) {
      const cached = await cache.get("apify-dataset", effectiveCacheKey).catch(() => null);
      if (cached && Array.isArray(cached.items)) {
        await activeStorage
          .logActorRun({
            actorId: effectiveActorId,
            runId: cached.runId || null,
            datasetId: cached.datasetId || null,
            query: query || effectiveCacheKey,
            status: "SUCCEEDED",
            itemCount: cached.items.length,
            estimatedCostUsd: 0,
            latencyMs: 0,
            cacheHit: true
          })
          .catch(() => {});
        return {
          ...cached,
          cacheHit: true,
          dataFreshness: "CACHED_FRESH"
        };
      }
    }

    if (inFlightRequests.has(effectiveCacheKey)) {
      return inFlightRequests.get(effectiveCacheKey);
    }

    // Budget guard (cost control)
    if (!bypassBudgetCheck) {
      const usage = await activeStorage.getUsageSummary().catch(() => null);
      if (usage?.budgetExceeded) {
        return {
          ok: false,
          actorId: effectiveActorId,
          error: "APIFY_BUDGET_EXCEEDED",
          message: `Daily Apify budget limit ($${usage.budgetLimitUsd}) reached ($${usage.totalEstimatedCostUsd} used). Returning fallback/cached data only.`,
          items: [],
          usage,
          dataFreshness: "UNAVAILABLE"
        };
      }
    }

    const rate = rateLimiter.check(`apify:${platformKey}`);
    if (!rate.allowed) {
      return {
        ok: false,
        actorId: effectiveActorId,
        error: "RATE_LIMITED",
        retryAfterMs: rate.retryAfterMs,
        message: `Rate limit reached for ${platformKey} Apify requests. Please retry shortly.`,
        items: []
      };
    }

    const safeMaxItems = resolvedSpec?.hardMaxResults
      ? Math.max(1, Math.min(resolvedSpec.hardMaxResults, Number(maxItems) || resolvedSpec.defaultMaxResults || 10))
      : Math.max(1, Math.min(300, Number(maxItems) || 15));

    const runPromise = (async () => {
      const startedAtMs = Date.now();
      try {
        let outcome;
        if (useMcp) {
          outcome = await runActorViaMcp({
            actorId: effectiveActorId,
            input,
            maxItems: safeMaxItems,
            runTimeoutMs
          });
          if (!outcome.ok && outcome.error !== "RATE_LIMITED") {
            outcome = await runActorViaRest({
              actorId: effectiveActorId,
              actorApiId: actorApiId || resolvedSpec?.actorApiId,
              input,
              maxItems: safeMaxItems,
              runTimeoutMs,
              asyncPoll
            });
          }
        } else {
          outcome = await runActorViaRest({
            actorId: effectiveActorId,
            actorApiId: actorApiId || resolvedSpec?.actorApiId,
            input,
            maxItems: safeMaxItems,
            runTimeoutMs,
            asyncPoll
          });
        }

        const itemCount = Array.isArray(outcome.items) ? outcome.items.length : 0;
        const estCostUsd = outcome.ok ? estimateActorRunCost(effectiveActorId, itemCount) : 0;
        const latencyMs = Date.now() - startedAtMs;

        await activeStorage
          .logActorRun({
            actorId: effectiveActorId,
            runId: outcome.runId || null,
            datasetId: outcome.datasetId || null,
            query: query || effectiveCacheKey,
            status: outcome.ok ? "SUCCEEDED" : outcome.status || "FAILED",
            itemCount,
            estimatedCostUsd: estCostUsd,
            latencyMs,
            cacheHit: false,
            error: outcome.error || null
          })
          .catch(() => {});

        if (outcome.ok && cache && cacheTtlMs > 0 && itemCount > 0) {
          await cache
            .set(
              "apify-dataset",
              effectiveCacheKey,
              { ...outcome, estimatedCostUsd: estCostUsd, dataFreshness: "LIVE" },
              cacheTtlMs,
              waitUntil
            )
            .catch(() => {});
        }

        console.log(
          JSON.stringify({
            apifyEvent: {
              platformKey,
              actorId: effectiveActorId,
              runId: outcome.runId || null,
              ok: Boolean(outcome.ok),
              source: outcome.source || (useMcp ? "apify_mcp" : "apify_rest"),
              itemCount,
              estimatedCostUsd: estCostUsd,
              error: outcome.error || null,
              latencyMs
            }
          })
        );

        return {
          ...outcome,
          estimatedCostUsd: estCostUsd,
          cacheHit: false,
          dataFreshness: outcome.ok ? "LIVE" : "UNAVAILABLE"
        };
      } catch (error) {
        const safeMsg = safeErrorMessage(error);
        const classified = classifyApifyError({
          status: error?.status,
          code: error?.code,
          message: safeMsg
        });
        const latencyMs = Date.now() - startedAtMs;

        await activeStorage
          .logActorRun({
            actorId: effectiveActorId,
            query: query || effectiveCacheKey,
            status: "FAILED",
            itemCount: 0,
            estimatedCostUsd: 0,
            latencyMs,
            cacheHit: false,
            error: classified
          })
          .catch(() => {});

        console.log(
          JSON.stringify({
            apifyEvent: {
              platformKey,
              actorId: effectiveActorId,
              ok: false,
              httpStatus: error?.status || null,
              error: classified,
              message: safeMsg.slice(0, 160),
              latencyMs
            }
          })
        );

        return {
          ok: false,
          actorId: effectiveActorId,
          errorStatus: error?.status || null,
          error: classified,
          message: safeMsg,
          items: [],
          estimatedCostUsd: 0,
          dataFreshness: "UNAVAILABLE"
        };
      } finally {
        inFlightRequests.delete(effectiveCacheKey);
      }
    })();

    inFlightRequests.set(effectiveCacheKey, runPromise);
    return runPromise;
  }

  return {
    isConfigured,
    callMcpTool,
    searchActors,
    fetchActorDetails,
    fetchDatasetItems,
    startAsyncActorRun,
    pollActorRunUntilComplete,
    runActorAndGetDataset,
    getUsageSummary: (opts) => activeStorage.getUsageSummary(opts),
    storageStore: activeStorage
  };
}
