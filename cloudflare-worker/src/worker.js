import { createCompatibleAiRunner, DEFAULT_MODEL, UpstreamAiError } from "./aiAdapter.js";
import {
  buildResponseCacheDescriptor,
  createHybridCache,
  resolveResponseCacheTtlMs
} from "./cache.js";
import {
  createPreferenceStore,
  extractIndianLocationFromText,
  normalizeProfileId
} from "./preferenceStore.js";
import {
  detectClearTier2ToolNames,
  matchBasicTools,
  runHybridRouter,
  sanitizeConversationHistory
} from "./router.js";
import { createAdvancedTools } from "./tools/advancedTools.js";
import { createBasicTools } from "./tools/basicTools.js";
import { redactSecrets } from "./utils.js";

const MAX_MESSAGE_LENGTH = 4000;

export const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, X-LoveBot-Profile-Id"
};

export function createWorkerHandler({
  fetchImpl = fetch,
  nowProvider = () => new Date(),
  createAiRunner = createCompatibleAiRunner,
  runHybridRouterFn = runHybridRouter,
  cache = null,
  preferenceStore = null,
  lifestyleTtls = null
} = {}) {
  const activeCache =
    cache ||
    createHybridCache({
      nowProvider: () => nowProvider().getTime()
    });
  const fallbackPreferenceStore =
    preferenceStore || createPreferenceStore({ nowProvider });

  return {
    async fetch(request, env = {}, ctx = {}) {
      if (request.method === "OPTIONS") {
        return new Response(null, { status: 204, headers: CORS_HEADERS });
      }

      if (request.method !== "POST") {
        return Response.json(
          { error: "Use POST method" },
          { status: 405, headers: CORS_HEADERS }
        );
      }

      let body;
      try {
        body = await request.json();
      } catch {
        return Response.json(
          { error: "Invalid JSON request body" },
          { status: 400, headers: CORS_HEADERS }
        );
      }

      if (!body || typeof body !== "object" || typeof body.message !== "string") {
        return Response.json(
          { error: "Message is required" },
          { status: 400, headers: CORS_HEADERS }
        );
      }

      const message = body.message.trim();
      if (!message) {
        return Response.json(
          { error: "Message is required" },
          { status: 400, headers: CORS_HEADERS }
        );
      }

      if (message.length > MAX_MESSAGE_LENGTH) {
        return Response.json(
          { error: "Message is too long" },
          { status: 400, headers: CORS_HEADERS }
        );
      }

      const hasAiBinding = Boolean(env?.AI && typeof env.AI.run === "function");
      const hasTokenSecret = Boolean(env?.Nasha_Assistant);
      if (!hasAiBinding && !hasTokenSecret) {
        return Response.json(
          { error: "Worker AI configuration is missing" },
          { status: 500, headers: CORS_HEADERS }
        );
      }

      const rawHistory = Array.isArray(body.history)
        ? body.history
        : Array.isArray(body.messages)
          ? body.messages
          : [];
      const history = sanitizeConversationHistory(rawHistory);
      const memory = typeof body.memory === "string" ? body.memory.trim() : "";
      const profileId = normalizeProfileId(
        body.profileId || request.headers.get("X-LoveBot-Profile-Id") || "default"
      );
      const activePreferenceStore =
        preferenceStore ||
        (env?.USER_PREFERENCES_KV
          ? createPreferenceStore({ kv: env.USER_PREFERENCES_KV, nowProvider })
          : fallbackPreferenceStore);

      const waitUntil = typeof ctx?.waitUntil === "function" ? ctx.waitUntil.bind(ctx) : null;
      const todayIso = nowProvider().toISOString().slice(0, 10);
      const requestStartMs = Date.now();
      let AI = null;

      try {
        const BASIC_TOOLS = createBasicTools({
          fetchImpl,
          env,
          nowProvider,
          cache: activeCache,
          waitUntil
        });
        const matchedBasicToolNames = matchBasicTools(message, BASIC_TOOLS).map((t) => t.name);
        const matchedLifestyleToolNames =
          matchedBasicToolNames.length === 0 ? detectClearTier2ToolNames(message, history) : [];
        const explicitFoodLocation = extractIndianLocationFromText(message);

        const [prefs, activeFoodLocStatus] = await Promise.all([
          activePreferenceStore.getPreferences(profileId).catch(() => ({})),
          activePreferenceStore
            .getFoodLocation(profileId)
            .catch(() => ({ valid: false, expired: false, record: null }))
        ]);

        const cacheDescriptor = await buildResponseCacheDescriptor({
          message,
          history,
          memory,
          profileId,
          matchedBasicToolNames,
          matchedLifestyleToolNames,
          prefs,
          foodLocation: activeFoodLocStatus?.valid ? activeFoodLocStatus.record : null,
          explicitFoodLocation,
          todayIso
        });

        if (cacheDescriptor.cacheable && activeCache) {
          try {
            const cachedPayload = await activeCache.get("response", cacheDescriptor.key);
            if (cachedPayload && typeof cachedPayload.reply === "string") {
              return Response.json(cachedPayload, {
                headers: {
                  ...CORS_HEADERS,
                  "X-Nasha-Cache": "HIT",
                  "X-Nasha-Cache-Layer": "response",
                  "X-Nasha-Cache-Scope": cacheDescriptor.scope
                }
              });
            }
          } catch {
            // Gracefully ignore cache read failure
          }
        }

        AI = createAiRunner(env, { fetchImpl });
        const ADVANCED_TOOLS = createAdvancedTools({
          fetchImpl,
          env,
          nowProvider,
          cache: activeCache,
          waitUntil,
          preferenceStore: activePreferenceStore,
          profileId
        });

        const {
          reply,
          deviceAction,
          deviceActions,
          routeInfo,
          providerInfo,
          executedTools,
          updatedFoodLocation
        } = await runHybridRouterFn({
          message,
          history,
          memory,
          profileId,
          preferenceStore: activePreferenceStore,
          prefetchedPrefs: prefs,
          prefetchedFoodLocStatus: activeFoodLocStatus,
          AI,
          model: DEFAULT_MODEL,
          basicTools: BASIC_TOOLS,
          advancedTools: ADVANCED_TOOLS,
          nowProvider,
          cache: activeCache,
          waitUntil
        });

        if (!reply) {
          return Response.json(
            { error: "No response received from Gemma" },
            { status: 502, headers: CORS_HEADERS }
          );
        }

        const responsePayload = {
          reply,
          ...(deviceAction ? { deviceAction, deviceActions } : {})
        };

        const ttlMs = resolveResponseCacheTtlMs({
          matchedBasicToolNames,
          routeInfo,
          executedTools,
          deviceAction,
          lifestyleTtls
        });

        let finalCacheDescriptor = cacheDescriptor;
        if (
          !finalCacheDescriptor.cacheable &&
          finalCacheDescriptor.deferPostSaveLifestyleKey &&
          updatedFoodLocation &&
          ttlMs > 0
        ) {
          finalCacheDescriptor = await buildResponseCacheDescriptor({
            message,
            history,
            memory,
            profileId,
            matchedBasicToolNames,
            matchedLifestyleToolNames,
            prefs,
            foodLocation: updatedFoodLocation,
            explicitFoodLocation: updatedFoodLocation,
            todayIso
          });
        }

        if (finalCacheDescriptor.cacheable && ttlMs > 0 && activeCache) {
          try {
            await activeCache.set(
              "response",
              finalCacheDescriptor.key,
              responsePayload,
              ttlMs,
              waitUntil
            );
          } catch {
            // Gracefully ignore cache write failure
          }
        }

        if (providerInfo) {
          console.log(
            JSON.stringify({
              aiRequestSummary: {
                selectedProvider: providerInfo.selectedProvider,
                primaryOutcome: providerInfo.primaryOutcome,
                backupActivated: providerInfo.backupActivated,
                fallbackReason: providerInfo.fallbackReason,
                model: providerInfo.model,
                httpStatus: providerInfo.httpStatus,
                latencyMs: Date.now() - requestStartMs
              }
            })
          );
        }

        return Response.json(responsePayload, {
          headers: {
            ...CORS_HEADERS,
            "X-Nasha-Cache":
              finalCacheDescriptor.cacheable && ttlMs > 0 ? "MISS" : "BYPASS",
            ...(finalCacheDescriptor.scope
              ? { "X-Nasha-Cache-Scope": finalCacheDescriptor.scope }
              : {}),
            ...(routeInfo?.trimCacheHit ? { "X-Nasha-Trim-Cache": "HIT" } : {}),
            ...(routeInfo?.directExecution ? { "X-Nasha-Direct": "true" } : {}),
            ...(routeInfo?.isQuotaFallback ? { "X-Nasha-Quota-Fallback": "true" } : {}),
            ...(providerInfo?.selectedProvider
              ? { "X-Nasha-Ai-Provider": providerInfo.selectedProvider }
              : {}),
            ...(providerInfo?.model ? { "X-Nasha-Ai-Model": providerInfo.model } : {}),
            ...(providerInfo?.backupActivated && providerInfo?.fallbackReason
              ? { "X-Nasha-Fallback-Reason": providerInfo.fallbackReason }
              : {})
          }
        });
      } catch (error) {
        const providerInfo = typeof AI?.getProviderInfo === "function" ? AI.getProviderInfo() : null;
        if (providerInfo) {
          console.error(
            JSON.stringify({
              aiRequestSummary: {
                selectedProvider: providerInfo.selectedProvider,
                primaryOutcome: providerInfo.primaryOutcome,
                backupActivated: providerInfo.backupActivated,
                fallbackReason: providerInfo.fallbackReason,
                model: providerInfo.model,
                httpStatus: providerInfo.httpStatus || 502,
                latencyMs: Date.now() - requestStartMs,
                errorCode: error?.code || "REQUEST_FAILED"
              }
            })
          );
        }

        const upstream =
          error instanceof UpstreamAiError
            ? error
            : error?.cause instanceof UpstreamAiError
              ? error.cause
              : null;
        if (upstream || /Workers AI|4006|neurons|Gemma|Google AI Studio/i.test(error?.message || "")) {
          const safeMessage = redactSecrets(
            upstream?.message || error?.message || "Gemma API request failed",
            env
          );
          const safeDetails = upstream?.details
            ? JSON.parse(redactSecrets(JSON.stringify(upstream.details), env))
            : undefined;
          return Response.json(
            {
              error: safeMessage,
              ...(safeDetails !== undefined ? { details: safeDetails } : {})
            },
            { status: upstream?.status || 502, headers: CORS_HEADERS }
          );
        }

        return Response.json(
          { error: "Worker request failed" },
          { status: 500, headers: CORS_HEADERS }
        );
      }
    }
  };
}

export default createWorkerHandler();
