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
  buildFallbackToolArgs,
  classifyUnifiedIntent,
  detectClearTier2ToolNames,
  matchBasicTools,
  runHybridRouter,
  sanitizeConversationHistory,
  UNIFIED_INTENTS
} from "./router.js";
import { createAccountConnectionStore } from "./services/accountConnectionStore.js";
import { renderAdminDatabaseDashboardHtml } from "./services/adminDashboardHtml.js";
import {
  getMissingProviderReport,
  inspectActorSchema,
  PRIMARY_EIGHT_ACTORS
} from "./services/apifyActorRegistry.js";
import { createApifyClient } from "./services/apifyClient.js";
import { createBusService } from "./services/busService.js";
import { createChennaiSuburbanService } from "./services/chennaiSuburbanService.js";
import { createEightActorsService } from "./services/eightActorsService.js";
import { createMovieService } from "./services/movieService.js";
import { createPriceHistoryStore, runScheduledPriceTracking } from "./services/priceHistoryStore.js";
import { createProductSearchService } from "./services/productSearchService.js";
import { createQuickCommerceService } from "./services/quickCommerceService.js";
import {
  ALL_STORAGE_AREAS,
  createSearchStorageStore,
  STORAGE_AREAS
} from "./services/searchStorageStore.js";
import { createShoppingService } from "./services/shoppingService.js";
import { createSupabaseRepository } from "./services/supabaseRepository.js";
import { createTrainService } from "./services/trainService.js";
import { createVoiceService } from "./services/voiceService.js";
import {
  buildDisplayFromRichPayload,
  buildDisplayMessage
} from "./services/esp32Protocol.js";
import { buildLanguageInstruction, resolveLanguageConfig } from "./services/languageSupport.js";
import { createAdvancedTools } from "./tools/advancedTools.js";
import { createBasicTools } from "./tools/basicTools.js";
import { handleAudioRelayRequest } from "./audioRelayApi.js";
import { AudioRelay } from "./audioRelayDO.js";
import { cleanReplyText, redactSecrets } from "./utils.js";

export { AudioRelay };

const MAX_MESSAGE_LENGTH = 4000;

export const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, Accept, X-LoveBot-Profile-Id, X-LoveBot-Device-Secret, X-LoveBot-Device-Id, X-LoveBot-Device-Token, X-Audio-Session-Id, X-Audio-Ws-Ticket, X-Admin-Token, X-LoveBot-Token, Authorization",
  "Access-Control-Expose-Headers": "X-Voice-Id, X-Audio-Sample-Rate, X-LoveBot-Reply"
};

function isAuthorizedSupabaseAdmin(request, env = {}) {
  const configured = typeof env?.ADMIN_DASHBOARD_TOKEN === "string" ? env.ADMIN_DASHBOARD_TOKEN.trim() : "";
  if (!configured) return true;
  const headerToken = (request.headers.get("X-Admin-Token") || "").trim();
  const bearer = (request.headers.get("Authorization") || "").replace(/^Bearer\s+/i, "").trim();
  return headerToken === configured || bearer === configured;
}

export function createWorkerHandler({
  fetchImpl = fetch,
  nowProvider = () => new Date(),
  createAiRunner = createCompatibleAiRunner,
  runHybridRouterFn = runHybridRouter,
  cache = null,
  preferenceStore = null,
  accountStore = null,
  lifestyleTtls = null
} = {}) {
  const activeCache =
    cache ||
    createHybridCache({
      nowProvider: () => nowProvider().getTime()
    });
  const fallbackPreferenceStore =
    preferenceStore || createPreferenceStore({ nowProvider });
  const fallbackAccountStore =
    accountStore || createAccountConnectionStore({ nowProvider });

  return {
    async fetch(request, env = {}, ctx = {}) {
      if (request.method === "OPTIONS") {
        return new Response(null, { status: 204, headers: CORS_HEADERS });
      }

      const url = new URL(request.url, "https://worker.local");
      const pathname = url.pathname.replace(/\/+$/, "") || "/";
      const waitUntil = typeof ctx?.waitUntil === "function" ? ctx.waitUntil.bind(ctx) : null;

      if (
        pathname === "/audio/pair" ||
        pathname === "/audio/session/create" ||
        pathname === "/audio/session/join" ||
        pathname === "/audio/connect"
      ) {
        const activeAccountStore =
          accountStore ||
          createAccountConnectionStore({
            kv: env?.USER_PREFERENCES_KV || null,
            env,
            nowProvider
          });
        const relayResponse = await handleAudioRelayRequest({
          request,
          url,
          pathname,
          env,
          accountStore: activeAccountStore,
          corsHeaders: CORS_HEADERS,
          nowProvider
        });
        if (relayResponse) {
          return relayResponse;
        }
      }

      if (
        pathname === "/health" ||
        pathname === "/tts/health" ||
        pathname === "/voices" ||
        pathname === "/tts/voices" ||
        pathname.startsWith("/voices/") ||
        pathname === "/voice/preferences" ||
        pathname === "/tts" ||
        pathname === "/esp32/talk" ||
        pathname === "/esp32/stt"
      ) {
        const activeVoiceService = createVoiceService({
          kv: env?.USER_PREFERENCES_KV || null,
          env,
          fetchImpl,
          nowProvider
        });

        if ((pathname === "/health" || pathname === "/tts/health") && request.method === "GET") {
          const health = await activeVoiceService.checkTtsHealth();
          return Response.json(health, { headers: CORS_HEADERS });
        }

        const activeAccountStore =
          accountStore ||
          createAccountConnectionStore({
            kv: env?.USER_PREFERENCES_KV || null,
            env,
            nowProvider
          });

        const rawProfileId =
          url.searchParams.get("profileId") ||
          request.headers.get("X-LoveBot-Profile-Id") ||
          "";
        const deviceSecret = request.headers.get("X-LoveBot-Device-Secret") || "";

        if (pathname === "/esp32/stt" && request.method === "POST") {
          const auth = await activeAccountStore.authenticateUser(rawProfileId, deviceSecret);
          if (!auth.ok) {
            return Response.json(
              { ok: false, error: auth.error, detail: auth.message, message: auth.message },
              { status: auth.status || 401, headers: CORS_HEADERS }
            );
          }
          if (!env?.AI || typeof env.AI.run !== "function") {
            return Response.json(
              {
                ok: false,
                error: "AI_BINDING_MISSING",
                detail: "Cloudflare Workers AI binding (env.AI) is required for /esp32/stt."
              },
              { status: 503, headers: CORS_HEADERS }
            );
          }
          const audioBytes = new Uint8Array(await request.arrayBuffer());
          if (audioBytes.byteLength < 100) {
            return Response.json(
              { ok: false, error: "AUDIO_TOO_SHORT", detail: "Captured audio is too short." },
              { status: 400, headers: CORS_HEADERS }
            );
          }
          if (audioBytes.byteLength > 1_500_000) {
            return Response.json(
              { ok: false, error: "AUDIO_TOO_LARGE", detail: "Audio payload exceeds 1.5 MB limit." },
              { status: 413, headers: CORS_HEADERS }
            );
          }
          // Use @cf/openai/whisper-large-v3-turbo for Google-Assistant/Alexa-class accuracy
          // (supports base64 audio + Indian/noisy English far better than legacy @cf/openai/whisper).
          const sttLang = url.searchParams.get("lang") || "en";
          const isGarbageLoop = (s) => {
            if (!s) return true;
            const low = s.toLowerCase().trim();
            const normalized = low.replace(/[.!?,;:\s]+$/g, "").trim();
            if (
              low.includes("castingwords") ||
              low.includes("subtitles by") ||
              low.includes("amara.org") ||
              low.includes("thanks for watching") ||
              low.includes("thank you for watching") ||
              low.includes("thank you very much for watching") ||
              normalized === "thank you" ||
              normalized === "thank you very much" ||
              normalized === "thanks" ||
              normalized === "bye" ||
              normalized === "bye-bye" ||
              normalized === "you" ||
              normalized === "okay" ||
              normalized === "hmm" ||
              normalized.length < 2
            ) return true;
            if (/(.)\1{5,}/.test(s)) return true; // repeated char loop e.g. वावावावा...
            if (/(\S{2,10})(\s*\1){4,}/i.test(s)) return true; // repeated token loop
            if (sttLang.toLowerCase().startsWith("en")) {
              const letters = s.replace(/[^a-zA-Z]/g, "").length;
              const nonAscii = s.replace(/[\x00-\x7F]/g, "").length;
              if (nonAscii > 3 && nonAscii > letters) return true;
            }
            return false;
          };
          const toBase64 = (bytes) => {
            let bin = "";
            const chunk = 0x8000;
            for (let i = 0; i < bytes.length; i += chunk) {
              bin += String.fromCharCode(...bytes.subarray(i, i + chunk));
            }
            return btoa(bin);
          };

          let sttModel = "@cf/openai/whisper-large-v3-turbo";
          try {
            let sttResult;
            try {
              sttResult = await env.AI.run(sttModel, {
                audio: toBase64(audioBytes),
                language: sttLang,
                task: "transcribe",
                initial_prompt: "English voice command for Nasha assistant."
              });
            } catch (_turboErr) {
              sttModel = "@cf/openai/whisper";
              sttResult = await env.AI.run(sttModel, {
                audio: Array.from(audioBytes),
                language: sttLang,
                task: "transcribe",
                initial_prompt: "English voice command for Nasha assistant."
              });
            }
            const rawText = String(sttResult?.text || "").trim();
            const text = isGarbageLoop(rawText) ? "" : rawText;
            return Response.json(
              { ok: true, text, model: sttModel, bytes: audioBytes.byteLength, filtered: rawText !== text },
              { headers: CORS_HEADERS }
            );
          } catch (err) {
            return Response.json(
              {
                ok: false,
                error: "STT_FAILED",
                detail: err?.message || "Speech-to-text transcription failed."
              },
              { status: 502, headers: CORS_HEADERS }
            );
          }
        }

        let parsedBody = null;
        if (request.method === "POST") {
          try {
            parsedBody = await request.json();
          } catch {
            return Response.json(
              { ok: false, error: "Invalid JSON request body" },
              { status: 400, headers: CORS_HEADERS }
            );
          }
        }

        const effectiveProfileId = parsedBody?.profileId || rawProfileId;
        const effectiveSecret = deviceSecret || parsedBody?.deviceSecret || "";
        const auth = await activeAccountStore.authenticateUser(
          effectiveProfileId,
          effectiveSecret
        );
        if (!auth.ok) {
          return Response.json(
            { ok: false, error: auth.error, detail: auth.message, message: auth.message },
            { status: auth.status || 401, headers: CORS_HEADERS }
          );
        }

        if (pathname === "/voice/preferences") {
          if (request.method === "GET") {
            const prefs = await activeVoiceService.getVoicePreferences(auth.profileId);
            return Response.json({ ok: true, preferences: prefs }, { headers: CORS_HEADERS });
          }
          if (request.method === "POST") {
            const saved = await activeVoiceService.saveVoicePreferences(auth.profileId, parsedBody || {});
            return Response.json(saved, {
              status: saved.ok ? 200 : saved.status || 400,
              headers: CORS_HEADERS
            });
          }
          return Response.json(
            { ok: false, error: "Method not allowed" },
            { status: 405, headers: CORS_HEADERS }
          );
        }

        if ((pathname === "/voices" || pathname === "/tts/voices") && request.method === "GET") {
          const result = await activeVoiceService.fetchVoices();
          return Response.json(result.body, {
            status: result.status,
            headers: CORS_HEADERS
          });
        }

        if (pathname.startsWith("/voices/") && pathname.endsWith("/preview") && request.method === "GET") {
          const voiceId = decodeURIComponent(
            pathname.slice("/voices/".length, pathname.length - "/preview".length)
          );
          const preview = await activeVoiceService.previewVoice(voiceId);
          if (!preview.ok) {
            return Response.json(preview.body || { error: "Preview failed" }, {
              status: preview.status || 503,
              headers: CORS_HEADERS
            });
          }
          return new Response(preview.bytes, {
            status: 200,
            headers: {
              ...CORS_HEADERS,
              "Content-Type": preview.contentType || "audio/wav"
            }
          });
        }

        if (pathname === "/tts" && request.method === "POST") {
          const ttsRes = await activeVoiceService.synthesizeSpeech({
            text: parsedBody?.text || "",
            voiceId: parsedBody?.voiceId || "",
            voiceEffect: parsedBody?.voiceEffect,
            pitch: parsedBody?.pitch,
            speed: parsedBody?.speed,
            language: parsedBody?.language || "en-US",
            format: parsedBody?.format || "wav",
            targetSampleRate: parsedBody?.targetSampleRate || 0,
            normalize: parsedBody?.normalize !== false,
            profileId: auth.profileId
          });
          if (!ttsRes.ok) {
            return Response.json(ttsRes.body, {
              status: ttsRes.status || 502,
              headers: CORS_HEADERS
            });
          }
          return new Response(ttsRes.bytes, {
            status: 200,
            headers: {
              ...CORS_HEADERS,
              "Content-Type": ttsRes.contentType,
              "X-Voice-Id": ttsRes.voiceId,
              "X-Audio-Sample-Rate": ttsRes.sampleRate
            }
          });
        }

        if (pathname === "/esp32/talk" && request.method === "POST") {
          const msgText = typeof parsedBody?.message === "string" ? parsedBody.message.trim() : "";
          if (!msgText) {
            return Response.json(
              { ok: false, error: "MISSING_MESSAGE", detail: "message is required" },
              { status: 400, headers: CORS_HEADERS }
            );
          }
          const storedVoicePrefs = await activeVoiceService.getVoicePreferences(auth.profileId).catch(() => null);
          const langConfig = resolveLanguageConfig(
            parsedBody?.languageTag ||
              parsedBody?.language ||
              storedVoicePrefs?.languageName ||
              "en-US"
          );
          const langInstruction = buildLanguageInstruction(langConfig);
          const nowIst = nowProvider().toLocaleString("en-IN", {
            timeZone: "Asia/Kolkata",
            weekday: "long",
            year: "numeric",
            month: "long",
            day: "numeric",
            hour: "numeric",
            minute: "2-digit",
            hour12: true
          });
          const aiRunner = createAiRunner(env, fetchImpl);
          const aiResp = await aiRunner.run(DEFAULT_MODEL, {
            messages: [
              {
                role: "system",
                content:
                  `You are Nasha, a friendly tiny AI companion. Current live date and time (India, Asia/Kolkata): ${nowIst}. When asked for the time, date, or day, give that exact value directly. ${langInstruction || "Reply in plain spoken English"} in ONE short sentence under 15 words (no emojis or markdown).`
              },
              { role: "user", content: msgText }
            ],
            max_tokens: 70,
            temperature: 0.6
          });
          const replyText = cleanReplyText(String(aiResp?.response || aiResp?.text || "").trim());
          if (!replyText) {
            return Response.json(
              { ok: false, error: "EMPTY_AI_REPLY", detail: "AI model returned empty reply." },
              { status: 502, headers: CORS_HEADERS }
            );
          }
          // ESP32 JSON mode: structured display protocol instead of audio bytes.
          // The robot fetches this for its TFT, then /tts for speech if wanted.
          if (parsedBody?.format === "json") {
            const displayRequestId =
              String(parsedBody?.requestId || "").trim() || crypto.randomUUID().slice(0, 12);
            return Response.json(
              {
                ok: true,
                requestId: displayRequestId,
                reply: replyText,
                speech: replyText,
                expression: "speaking",
                display: buildDisplayMessage({
                  requestId: displayRequestId,
                  type: "general",
                  title: "LoveBot",
                  results: [],
                  speech: replyText,
                  expression: "speaking"
                })
              },
              { headers: CORS_HEADERS }
            );
          }
          const ttsRes = await activeVoiceService.synthesizeSpeech({
            text: replyText,
            voiceId: parsedBody?.voiceId || "",
            voiceEffect: parsedBody?.voiceEffect,
            pitch: parsedBody?.pitch,
            speed: parsedBody?.speed,
            language: langConfig.tag,
            format: parsedBody?.format || "pcm",
            targetSampleRate: parsedBody?.targetSampleRate ?? 16000,
            normalize: true,
            profileId: auth.profileId
          });
          if (!ttsRes.ok) {
            return Response.json(
              { ...ttsRes.body, reply: replyText },
              { status: ttsRes.status || 502, headers: CORS_HEADERS }
            );
          }
          return new Response(ttsRes.bytes, {
            status: 200,
            headers: {
              ...CORS_HEADERS,
              "Content-Type": ttsRes.contentType,
              "X-Voice-Id": ttsRes.voiceId,
              "X-Audio-Sample-Rate": ttsRes.sampleRate,
              "X-LoveBot-Reply": replyText.slice(0, 500)
            }
          });
        }

        return Response.json(
          { ok: false, error: "Not found or method not allowed" },
          { status: 404, headers: CORS_HEADERS }
        );
      }

      // Live product search + the two-step cart/checkout flow used by the
      // Android rich cards. Authenticated because cart changes are real side
      // effects and selection memory is per profile.
      if (pathname.startsWith("/purchase/")) {
        const activeAccountStore =
          accountStore ||
          createAccountConnectionStore({
            kv: env?.USER_PREFERENCES_KV || null,
            env,
            nowProvider
          });

        if (request.method !== "POST") {
          return Response.json(
            { ok: false, error: "Method not allowed" },
            { status: 405, headers: CORS_HEADERS }
          );
        }

        let body = null;
        try {
          body = await request.json();
        } catch {
          return Response.json(
            { ok: false, error: "Invalid JSON request body" },
            { status: 400, headers: CORS_HEADERS }
          );
        }

        const profileId =
          body?.profileId ||
          url.searchParams.get("profileId") ||
          request.headers.get("X-LoveBot-Profile-Id") ||
          "";
        const secret =
          request.headers.get("X-LoveBot-Device-Secret") || body?.deviceSecret || "";
        const auth = await activeAccountStore.authenticateUser(profileId, secret);
        if (!auth.ok) {
          return Response.json(
            { ok: false, error: auth.error, message: auth.message },
            { status: auth.status || 401, headers: CORS_HEADERS }
          );
        }

        const productService = createProductSearchService({
          env,
          fetchImpl,
          timeoutMs: Math.max(timeoutMs, 20_000),
          nowProvider,
          profileId: auth.profileId
        });

        let result;
        if (pathname === "/purchase/search") {
          result = await productService.searchProductPrices(body || {});
        } else if (pathname === "/purchase/prepare") {
          result = await productService.prepareProductPurchase(body || {});
        } else if (pathname === "/purchase/confirm") {
          result = await productService.confirmProductPurchase(body || {});
        } else {
          return Response.json(
            { ok: false, error: "Not found" },
            { status: 404, headers: CORS_HEADERS }
          );
        }
        return Response.json(result, {
          status: result?.ok ? 200 : result?.status || 400,
          headers: CORS_HEADERS
        });
      }

      if (pathname.startsWith("/accounts")) {
        const activeAccountStore =
          accountStore ||
          createAccountConnectionStore({
            kv: env?.USER_PREFERENCES_KV || null,
            env,
            nowProvider
          });

        const rawProfileId =
          url.searchParams.get("profileId") ||
          request.headers.get("X-LoveBot-Profile-Id") ||
          "";
        const deviceSecret = request.headers.get("X-LoveBot-Device-Secret") || "";

        let parsedBody = null;
        if (request.method === "POST") {
          try {
            parsedBody = await request.json();
          } catch {
            return Response.json(
              { error: "Invalid JSON request body" },
              { status: 400, headers: CORS_HEADERS }
            );
          }
        }

        const effectiveProfileId = parsedBody?.profileId || rawProfileId;
        const effectiveSecret = deviceSecret || parsedBody?.deviceSecret || "";
        const auth = await activeAccountStore.authenticateUser(
          effectiveProfileId,
          effectiveSecret
        );
        if (!auth.ok) {
          return Response.json(
            { ok: false, error: auth.error, message: auth.message },
            { status: auth.status || 401, headers: CORS_HEADERS }
          );
        }

        if (pathname === "/accounts" && request.method === "GET") {
          const listing = await activeAccountStore.listAccounts(auth.profileId);
          return Response.json(listing, { headers: CORS_HEADERS });
        }

        if (pathname === "/accounts/connect" && request.method === "POST") {
          const phase = String(parsedBody?.phase || "start").toLowerCase();
          const provider = parsedBody?.provider || "";
          let result;
          if (phase === "start") {
            result = await activeAccountStore.startConnect(auth.profileId, provider, {
              state: parsedBody?.state,
              codeChallenge: parsedBody?.codeChallenge
            });
          } else if (phase === "complete") {
            result = await activeAccountStore.completeConnect(auth.profileId, provider, {
              state: parsedBody?.state,
              verifiedLogin: parsedBody?.verifiedLogin !== false,
              errorMessage: parsedBody?.errorMessage
            });
          } else if (phase === "expire") {
            result = await activeAccountStore.markSessionExpired(
              auth.profileId,
              provider,
              parsedBody?.reason
            );
          } else if (phase === "status") {
            const acct = await activeAccountStore.getSanitizedAccountState(
              auth.profileId,
              provider
            );
            result = acct
              ? { ok: true, account: acct }
              : { ok: false, status: 400, error: "UNKNOWN_PROVIDER", message: "Unsupported provider." };
          } else {
            return Response.json(
              { ok: false, error: "INVALID_CONNECT_PHASE", message: "Unsupported phase." },
              { status: 400, headers: CORS_HEADERS }
            );
          }
          return Response.json(result, {
            status: result?.ok ? 200 : result?.status || 400,
            headers: CORS_HEADERS
          });
        }

        if (pathname === "/accounts/disconnect" && request.method === "POST") {
          const result = await activeAccountStore.disconnectAccount(
            auth.profileId,
            parsedBody?.provider || ""
          );
          return Response.json(result, {
            status: result?.ok ? 200 : result?.status || 400,
            headers: CORS_HEADERS
          });
        }

        if (pathname === "/accounts/oauth/callback" && request.method === "POST") {
          const result = await activeAccountStore.handleOAuthCallback(auth.profileId, {
            provider: parsedBody?.provider || "",
            code: parsedBody?.code || "",
            state: parsedBody?.state || "",
            redirectUri: parsedBody?.redirectUri || "",
            codeVerifier: parsedBody?.codeVerifier || "",
            fetchImpl
          });
          return Response.json(result, {
            status: result?.ok ? 200 : result?.status || 400,
            headers: CORS_HEADERS
          });
        }

        return Response.json(
          { error: "Not found or method not allowed" },
          { status: 405, headers: CORS_HEADERS }
        );
      }

      if (pathname === "/price-history" && request.method === "GET") {
        const activeHistoryStore = createPriceHistoryStore({
          kv: env?.USER_PREFERENCES_KV || null,
          nowProvider
        });
        const query = url.searchParams.get("query") || "";
        const domain = url.searchParams.get("domain") || "shopping";
        const result = await activeHistoryStore.getHistory({ query, domain });
        return Response.json(result, {
          status: result?.ok ? 200 : 400,
          headers: CORS_HEADERS
        });
      }

      if (pathname === "/price-history/track" && request.method === "POST") {
        let trackBody;
        try {
          trackBody = await request.json();
        } catch {
          return Response.json(
            { ok: false, error: "Invalid JSON request body" },
            { status: 400, headers: CORS_HEADERS }
          );
        }
        const activeHistoryStore = createPriceHistoryStore({
          kv: env?.USER_PREFERENCES_KV || null,
          nowProvider
        });
        const result = await activeHistoryStore.addWatchlistItem({
          query: trackBody?.query || "",
          domain: trackBody?.domain || "shopping",
          platforms: Array.isArray(trackBody?.platforms) ? trackBody.platforms : [],
          location: trackBody?.location || ""
        });
        return Response.json(result, {
          status: result?.ok ? 200 : 400,
          headers: CORS_HEADERS
        });
      }

      if (pathname === "/chennai-trains" && (request.method === "GET" || request.method === "POST")) {
        const activeApifyClient = createApifyClient({
          env,
          fetchImpl,
          cache: activeCache,
          waitUntil,
          nowProvider
        });
        const suburbanService = createChennaiSuburbanService({
          fetchImpl,
          env,
          nowProvider,
          apifyClient: activeApifyClient,
          kv: env?.USER_PREFERENCES_KV || null,
          cache: activeCache,
          waitUntil
        });

        let params = {};
        if (request.method === "GET") {
          params = {
            originStation: url.searchParams.get("originStation") || url.searchParams.get("origin") || "",
            destinationStation: url.searchParams.get("destinationStation") || url.searchParams.get("destination") || "",
            travelDate: url.searchParams.get("travelDate") || url.searchParams.get("date") || "",
            dayType: url.searchParams.get("dayType") || "AUTO",
            departureAfter: url.searchParams.get("departureAfter") || "",
            departureBefore: url.searchParams.get("departureBefore") || "",
            includeIntermediateStops: url.searchParams.get("includeIntermediateStops") !== "false",
            includeAllServices: url.searchParams.get("includeAllServices") !== "false",
            sortBy: url.searchParams.get("sortBy") || "departure",
            maxResults: url.searchParams.get("maxResults") ? Number(url.searchParams.get("maxResults")) : 100,
            trainNumber: url.searchParams.get("trainNumber") || ""
          };
        } else {
          try {
            params = (await request.json()) || {};
          } catch {
            return Response.json(
              { success: false, error: "Invalid JSON request body" },
              { status: 400, headers: CORS_HEADERS }
            );
          }
        }

        const result = params.trainNumber && (!params.originStation || !params.destinationStation)
          ? await suburbanService.getChennaiTrainRoute({ trainNumber: params.trainNumber })
          : await suburbanService.searchChennaiSuburbanTrains(params);

        return Response.json(result, {
          status: result?.success ? 200 : 400,
          headers: CORS_HEADERS
        });
      }

      if (pathname === "/chennai-trains/refresh" && request.method === "POST") {
        let refreshBody = {};
        try {
          refreshBody = (await request.json()) || {};
        } catch {
          refreshBody = {};
        }
        const activeApifyClient = createApifyClient({
          env,
          fetchImpl,
          cache: activeCache,
          waitUntil,
          nowProvider
        });
        const suburbanService = createChennaiSuburbanService({
          fetchImpl,
          env,
          nowProvider,
          apifyClient: activeApifyClient,
          kv: env?.USER_PREFERENCES_KV || null,
          cache: activeCache,
          waitUntil
        });
        const refreshRes = await suburbanService.refreshChennaiSuburbanTimetable({
          force: Boolean(refreshBody?.force)
        });
        return Response.json(refreshRes, {
          status: refreshRes?.ok ? 200 : 500,
          headers: CORS_HEADERS
        });
      }

      if (pathname === "/admin/database" && request.method === "GET") {
        const html = renderAdminDatabaseDashboardHtml({
          authRequired: Boolean(env?.ADMIN_DASHBOARD_TOKEN)
        });
        return new Response(html, {
          status: 200,
          headers: {
            ...CORS_HEADERS,
            "Content-Type": "text/html; charset=utf-8",
            "Cache-Control": "no-store"
          }
        });
      }

      if (pathname.startsWith("/api/supabase")) {
        const supabaseRepo = createSupabaseRepository({ env, fetchImpl, nowProvider });
        const requireAuth = request.method === "POST" || Boolean(env?.ADMIN_DASHBOARD_TOKEN);
        if (requireAuth && !isAuthorizedSupabaseAdmin(request, env)) {
          return Response.json(
            { ok: false, error: "UNAUTHORIZED", message: "Valid X-Admin-Token required." },
            { status: 401, headers: CORS_HEADERS }
          );
        }

        try {
          if (pathname === "/api/supabase/status" && request.method === "GET") {
            const status = await supabaseRepo.getDatasetStatus();
            const safePayload = JSON.parse(redactSecrets(JSON.stringify(status), env));
            return Response.json(safePayload, { headers: CORS_HEADERS });
          }

          if (pathname === "/api/supabase/setup" && request.method === "POST") {
            const buckets = await supabaseRepo.client.ensureStorageBuckets();
            const conn = await supabaseRepo.client.verifyConnection();
            const safePayload = JSON.parse(
              redactSecrets(JSON.stringify({ ok: Boolean(conn.connected), buckets, connection: conn }), env)
            );
            return Response.json(safePayload, { headers: CORS_HEADERS });
          }

          if (pathname === "/api/supabase/import" && request.method === "POST") {
            let importBody;
            try {
              importBody = await request.json();
            } catch {
              return Response.json(
                { ok: false, error: "Invalid JSON request body" },
                { status: 400, headers: CORS_HEADERS }
              );
            }
            const res = await supabaseRepo.importDataset(importBody || {});
            const safePayload = JSON.parse(redactSecrets(JSON.stringify(res), env));
            return Response.json(safePayload, {
              status: res?.ok ? 200 : 400,
              headers: CORS_HEADERS
            });
          }

          if (pathname === "/api/supabase/refresh" && request.method === "POST") {
            let refreshBody = {};
            try {
              refreshBody = (await request.json()) || {};
            } catch {
              refreshBody = {};
            }
            const historyStore = createPriceHistoryStore({
              kv: env?.USER_PREFERENCES_KV || null,
              env,
              fetchImpl,
              nowProvider
            });
            const watchlistItems = await historyStore.listWatchlist().catch(() => []);
            const res = await supabaseRepo.refreshDataset({
              domain: refreshBody?.domain || "all",
              force: Boolean(refreshBody?.force),
              markStaleOnly: refreshBody?.markStaleOnly !== false,
              watchlistItems
            });
            const safePayload = JSON.parse(redactSecrets(JSON.stringify(res), env));
            return Response.json(safePayload, { headers: CORS_HEADERS });
          }

          if (pathname === "/api/supabase/backup-kv" && request.method === "POST") {
            const res = await supabaseRepo.backupKvToSupabaseStorage(env?.USER_PREFERENCES_KV || null);
            const safePayload = JSON.parse(redactSecrets(JSON.stringify(res), env));
            return Response.json(safePayload, {
              status: res?.ok ? 200 : 400,
              headers: CORS_HEADERS
            });
          }

          if (pathname === "/api/supabase/products/compare" && request.method === "GET") {
            const res = await supabaseRepo.compareProductPrices({
              query: url.searchParams.get("query") || "",
              pincode: url.searchParams.get("pincode") || "",
              includeStale: url.searchParams.get("includeStale") === "true"
            });
            return Response.json(res, { status: res?.ok ? 200 : 400, headers: CORS_HEADERS });
          }

          if (pathname === "/api/supabase/products/history" && request.method === "GET") {
            const res = await supabaseRepo.getProductPriceHistory({
              query: url.searchParams.get("query") || "",
              domain: url.searchParams.get("domain") || "shopping",
              platform: url.searchParams.get("platform") || "",
              pincode: url.searchParams.get("pincode") || ""
            });
            return Response.json(res, { status: res?.ok ? 200 : 400, headers: CORS_HEADERS });
          }

          if (pathname === "/api/supabase/cinema" && request.method === "GET") {
            const res = await supabaseRepo.compareCinemaPrices({
              movie: url.searchParams.get("movie") || "",
              city: url.searchParams.get("city") || "Chennai",
              showDate: url.searchParams.get("date") || ""
            });
            return Response.json(res, { status: res?.ok ? 200 : 400, headers: CORS_HEADERS });
          }

          if (pathname === "/api/supabase/bus/lowest" && request.method === "GET") {
            const res = await supabaseRepo.getLowestBusFare({
              origin: url.searchParams.get("origin") || "",
              destination: url.searchParams.get("destination") || "",
              journeyDate: url.searchParams.get("date") || "",
              includeStale: url.searchParams.get("includeStale") === "true"
            });
            return Response.json(res, { status: res?.ok ? 200 : 400, headers: CORS_HEADERS });
          }

          if (pathname === "/api/supabase/bus-booking-link" && request.method === "POST") {
            let linkBody = {};
            try {
              linkBody = (await request.json()) || {};
            } catch {
              return Response.json(
                { ok: false, error: "Invalid JSON request body" },
                { status: 400, headers: CORS_HEADERS }
              );
            }
            const res = await supabaseRepo.getBusBookingLink(linkBody);
            return Response.json(res, { status: res?.ok ? 200 : 400, headers: CORS_HEADERS });
          }

          if (pathname === "/api/supabase/trains/schedules" && request.method === "GET") {
            const res = await supabaseRepo.searchTrainSchedules({
              originCode: url.searchParams.get("origin") || "",
              destinationCode: url.searchParams.get("destination") || "",
              trainNumber: url.searchParams.get("trainNumber") || "",
              networkType: url.searchParams.get("networkType") || ""
            });
            return Response.json(res, { status: res?.ok ? 200 : 400, headers: CORS_HEADERS });
          }

          if (pathname === "/api/supabase/trains/availability" && request.method === "GET") {
            const res = await supabaseRepo.getTrainAvailability({
              trainNumber: url.searchParams.get("trainNumber") || "",
              journeyDate: url.searchParams.get("date") || "",
              travelClass: url.searchParams.get("travelClass") || "",
              quota: url.searchParams.get("quota") || "GN"
            });
            return Response.json(res, { status: res?.ok ? 200 : 400, headers: CORS_HEADERS });
          }

          return Response.json(
            { ok: false, error: "NOT_FOUND" },
            { status: 404, headers: CORS_HEADERS }
          );
        } catch (err) {
          return Response.json(
            { ok: false, error: "SUPABASE_ENDPOINT_ERROR", message: redactSecrets(err?.message || String(err), env) },
            { status: 500, headers: CORS_HEADERS }
          );
        }
      }

      if (pathname === "/api/actors" && request.method === "GET") {
        const actors = Object.values(PRIMARY_EIGHT_ACTORS).map((spec) =>
          inspectActorSchema(spec.actorId)
        );
        return Response.json(
          {
            ok: true,
            count: actors.length,
            apifyConfigured: Boolean(env?.APIFY_API_TOKEN || env?.APIFY_TOKEN),
            actors,
            missingProviders: getMissingProviderReport(env)
          },
          { headers: CORS_HEADERS }
        );
      }

      if (pathname === "/api/usage" && request.method === "GET") {
        const storageStore = createSearchStorageStore({
          kv: env?.USER_PREFERENCES_KV || null,
          env,
          nowProvider
        });
        const dateIso = url.searchParams.get("date") || undefined;
        const [summary, recentLogs] = await Promise.all([
          storageStore.getUsageSummary({ dateIso }),
          storageStore.listRecords(STORAGE_AREAS.ACTOR_RUN_LOGS, { limit: 25 })
        ]);
        const safePayload = JSON.parse(
          redactSecrets(JSON.stringify({ ok: true, summary, recentLogs }), env)
        );
        return Response.json(safePayload, { headers: CORS_HEADERS });
      }

      if (pathname.startsWith("/api/storage/") && request.method === "GET") {
        const area = pathname.slice("/api/storage/".length).trim();
        if (!ALL_STORAGE_AREAS.includes(area)) {
          return Response.json(
            {
              ok: false,
              error: "INVALID_STORAGE_AREA",
              validAreas: ALL_STORAGE_AREAS
            },
            { status: 400, headers: CORS_HEADERS }
          );
        }
        const storageStore = createSearchStorageStore({
          kv: env?.USER_PREFERENCES_KV || null,
          env,
          nowProvider
        });
        const limit = Math.max(1, Math.min(100, Number(url.searchParams.get("limit")) || 25));
        const listRes = await storageStore.listRecords(area, { limit });
        const items = Array.isArray(listRes?.records) ? listRes.records : [];
        const safePayload = JSON.parse(
          redactSecrets(JSON.stringify({ ok: true, area, count: items.length, records: items }), env)
        );
        return Response.json(safePayload, { headers: CORS_HEADERS });
      }

      if (pathname === "/api/bus/open" && request.method === "POST") {
        let busBody;
        try {
          busBody = await request.json();
        } catch {
          return Response.json(
            { ok: false, error: "Invalid JSON request body" },
            { status: 400, headers: CORS_HEADERS }
          );
        }
        const storageStore = createSearchStorageStore({
          kv: env?.USER_PREFERENCES_KV || null,
          env,
          nowProvider
        });
        const busService = createBusService({
          fetchImpl,
          env,
          nowProvider,
          storageStore,
          cache: activeCache,
          waitUntil
        });
        const result = await busService.openSelectedBus(
          busBody?.provider || "redBus",
          busBody?.tripId || "",
          { ...(busBody?.bookingReference || {}), ...busBody }
        );
        return Response.json(result, {
          status: result?.error === "MISSING_TRIP_ID" ? 400 : 200,
          headers: CORS_HEADERS
        });
      }

      if (pathname === "/api/search" && request.method === "POST") {
        let searchBody;
        try {
          searchBody = await request.json();
        } catch {
          return Response.json(
            { ok: false, error: "Invalid JSON request body" },
            { status: 400, headers: CORS_HEADERS }
          );
        }
        const query = typeof searchBody?.query === "string" ? searchBody.query.trim() : "";
        if (!query) {
          return Response.json(
            { ok: false, error: "MISSING_QUERY", message: "query is required" },
            { status: 400, headers: CORS_HEADERS }
          );
        }

        const storageStore = createSearchStorageStore({
          kv: env?.USER_PREFERENCES_KV || null,
          env,
          nowProvider
        });
        const activeApifyClient = createApifyClient({
          env,
          fetchImpl,
          cache: activeCache,
          waitUntil,
          nowProvider,
          storageStore
        });
        const eightActorsService = createEightActorsService({
          fetchImpl,
          env,
          nowProvider,
          apifyClient: activeApifyClient,
          storageStore,
          cache: activeCache,
          waitUntil
        });

        const classification = classifyUnifiedIntent(query);
        const intent = searchBody?.intent || classification.intent;
        const location = searchBody?.location || classification.entities?.location || "";
        const maxResults = Number(searchBody?.maxResults) || 6;

        let result;
        if (intent === UNIFIED_INTENTS.QUICK_COMMERCE_SEARCH) {
          const qcService = createQuickCommerceService({
            fetchImpl,
            env,
            nowProvider,
            apifyClient: activeApifyClient,
            cache: activeCache,
            waitUntil
          });
          const plat = /\bblinkit\b/i.test(query)
            ? "blinkit"
            : /\bzepto\b/i.test(query)
              ? "zepto"
              : /\binstamart\b/i.test(query)
                ? "swiggy_instamart"
                : null;
          result = plat
            ? await qcService.searchQuickCommerce(plat, query, location, searchBody)
            : await qcService.compareGroceryPrices({ query, location });
        } else if (intent === UNIFIED_INTENTS.MARKETPLACE_COMPARISON) {
          const shoppingService = createShoppingService({
            fetchImpl,
            env,
            nowProvider,
            apifyClient: activeApifyClient,
            cache: activeCache,
            waitUntil
          });
          result = /\bflipkart\b/i.test(query) && !/\bcompare|amazon\b/i.test(query)
            ? await shoppingService.searchFlipkartProducts({ query })
            : await shoppingService.compareProductPrices({ query });
        } else if (intent === UNIFIED_INTENTS.PRODUCT_PRICE_COMPARISON) {
          const shoppingService = createShoppingService({
            fetchImpl,
            env,
            nowProvider,
            apifyClient: activeApifyClient,
            cache: activeCache,
            waitUntil
          });
          result = await shoppingService.compareProductPrices({ query });
        } else if (intent === UNIFIED_INTENTS.CINEMA_SEARCH) {
          const movieService = createMovieService({
            fetchImpl,
            env,
            nowProvider,
            apifyClient: activeApifyClient,
            storageStore,
            cache: activeCache,
            waitUntil
          });
          const city = location || "Chennai";
          result = /\b(?:cinema|theatres?|theaters?)\b/i.test(query)
            ? await movieService.searchTheatres({ city, locality: location, movieName: query })
            : await movieService.searchMovies({ city, movieName: query });
        } else if (intent === UNIFIED_INTENTS.BUS_TICKET_SEARCH) {
          const busService = createBusService({
            fetchImpl,
            env,
            nowProvider,
            apifyClient: activeApifyClient,
            storageStore,
            cache: activeCache,
            waitUntil
          });
          const routeMatch = query.match(/\bfrom\s+([a-z\s]{2,25}?)\s+to\s+([a-z\s]{2,25}?)(?:$|[?!.,])/i);
          result = await busService.searchBuses({
            fromCity: searchBody?.fromCity || routeMatch?.[1]?.trim() || location || "Chennai",
            toCity: searchBody?.toCity || routeMatch?.[2]?.trim() || "Coimbatore",
            date: searchBody?.date || classification.entities?.date
          });
        } else if (intent === UNIFIED_INTENTS.CHENNAI_SUBURBAN_TRAIN_SEARCH) {
          const suburbanService = createChennaiSuburbanService({
            fetchImpl,
            env,
            nowProvider,
            apifyClient: activeApifyClient,
            kv: env?.USER_PREFERENCES_KV || null,
            cache: activeCache,
            waitUntil
          });
          const routeMatch = query.match(/\b(?:from\s+)?([a-z.\s]{2,28}?)\s+to\s+([a-z.\s]{2,28}?)(?:\s+(?:local|suburban|mrts|train|trains|on|tomorrow|today)|[?!.,]|$)/i);
          result = await suburbanService.searchChennaiSuburbanTrains({
            originStation: searchBody?.originStation || routeMatch?.[1]?.trim() || "",
            destinationStation: searchBody?.destinationStation || routeMatch?.[2]?.trim() || "",
            travelDate: searchBody?.travelDate || searchBody?.date || classification.entities?.date || ""
          });
        } else if (intent === UNIFIED_INTENTS.TRAIN_SEARCH) {
          const trainService = createTrainService({
            fetchImpl,
            env,
            nowProvider,
            apifyClient: activeApifyClient,
            storageStore,
            cache: activeCache,
            waitUntil
          });
          const routeMatch = query.match(/\bfrom\s+([a-z\s]{2,25}?)\s+to\s+([a-z\s]{2,25}?)(?:$|[?!.,])/i);
          result = await trainService.searchTrains({
            source: searchBody?.source || routeMatch?.[1]?.trim() || "Chennai",
            destination: searchBody?.destination || routeMatch?.[2]?.trim() || "Coimbatore",
            date: searchBody?.date || classification.entities?.date
          });
        } else if (intent === UNIFIED_INTENTS.EXACT_BOOKING_LINK) {
          const busService = createBusService({
            fetchImpl,
            env,
            nowProvider,
            apifyClient: activeApifyClient,
            storageStore,
            cache: activeCache,
            waitUntil
          });
          result = await busService.openSelectedBus(
            searchBody?.provider || "redBus",
            searchBody?.tripId || "",
            searchBody
          );
        } else {
          result = await eightActorsService.executeUnifiedSearch({
            intent,
            entities: { ...classification.entities, query, location },
            query,
            location,
            maxResults
          });
        }

        const safePayload = JSON.parse(
          redactSecrets(
            JSON.stringify({
              ...result,
              intent,
              entities: classification.entities,
              actorsPlanned: classification.actorsPlanned,
              unsupportedOrLimited: classification.unsupportedOrLimited,
              missingProviders: result?.missingProviders || getMissingProviderReport(env)
            }),
            env
          )
        );
        return Response.json(safePayload, {
          status: 200,
          headers: CORS_HEADERS
        });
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

      const todayIso = nowProvider().toISOString().slice(0, 10);
      const requestStartMs = Date.now();
      const explicitLanguage =
        (typeof body.languageTag === "string" && body.languageTag.trim()) ||
        (typeof body.language === "string" && body.language.trim()) ||
        (typeof body.languageName === "string" && body.languageName.trim()) ||
        "";
      const wantsStream =
        body.stream === true ||
        (request.headers.get("Accept") || "").toLowerCase().includes("text/event-stream");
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

        const voicePrefsPromise =
          !explicitLanguage && profileId !== "default" && env?.USER_PREFERENCES_KV
            ? createVoiceService({
                kv: env.USER_PREFERENCES_KV,
                env,
                fetchImpl,
                nowProvider
              })
                .getVoicePreferences(profileId)
                .catch(() => null)
            : Promise.resolve(null);

        const [prefs, activeFoodLocStatus, syncedVoicePrefs] = await Promise.all([
          activePreferenceStore.getPreferences(profileId).catch(() => ({})),
          activePreferenceStore
            .getFoodLocation(profileId)
            .catch(() => ({ valid: false, expired: false, record: null })),
          voicePrefsPromise
        ]);

        const langConfig = resolveLanguageConfig(
          explicitLanguage || syncedVoicePrefs?.languageName || "en-US"
        );

        const cacheDescriptor = await buildResponseCacheDescriptor({
          message,
          history,
          memory,
          profileId,
          language: langConfig.tag,
          matchedBasicToolNames,
          matchedLifestyleToolNames,
          prefs,
          foodLocation: activeFoodLocStatus?.valid ? activeFoodLocStatus.record : null,
          explicitFoodLocation,
          todayIso
        });

        const buildSseHeaders = (extra = {}) => ({
          ...CORS_HEADERS,
          "Content-Type": "text/event-stream; charset=utf-8",
          "Cache-Control": "no-cache, no-transform",
          Connection: "keep-alive",
          "X-Nasha-Language": langConfig.tag,
          ...extra
        });

        const formatSseEvent = (eventName, payload) =>
          `event: ${eventName}\ndata: ${JSON.stringify(payload)}\n\n`;

        if (cacheDescriptor.cacheable && activeCache) {
          try {
            const cachedPayload = await activeCache.get("response", cacheDescriptor.key);
            if (cachedPayload && typeof cachedPayload.reply === "string") {
              if (wantsStream) {
                const sseBody =
                  formatSseEvent("delta", { delta: cachedPayload.reply }) +
                  formatSseEvent("done", cachedPayload);
                return new Response(sseBody, {
                  headers: buildSseHeaders({
                    "X-Nasha-Cache": "HIT",
                    "X-Nasha-Cache-Layer": "response",
                    "X-Nasha-Cache-Scope": cacheDescriptor.scope
                  })
                });
              }
              return Response.json(cachedPayload, {
                headers: {
                  ...CORS_HEADERS,
                  "X-Nasha-Language": langConfig.tag,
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
          profileId,
          directArgsProvider: (toolName) => buildFallbackToolArgs(toolName, message)
        });

        const finalizeRouterResult = async ({
          reply,
          deviceAction,
          deviceActions,
          richPayload,
          routeInfo,
          providerInfo,
          executedTools,
          updatedFoodLocation
        }) => {
          const displayRequestId =
            request.headers.get("X-Request-Id") || crypto.randomUUID().slice(0, 12);
          const cleanReply = cleanReplyText(reply);
          const responsePayload = {
            reply: cleanReply,
            requestId: displayRequestId,
            ...(deviceAction ? { deviceAction, deviceActions } : {}),
            ...(richPayload ? { richPayload } : {}),
            // Standard ESP32 display protocol (additive; Android ignores unknown fields).
            display:
              buildDisplayFromRichPayload(richPayload, {
                speech: cleanReply,
                expression: "speaking",
                requestId: displayRequestId
              }) ||
              buildDisplayMessage({
                requestId: displayRequestId,
                type: "general",
                title: "LoveBot",
                results: [],
                speech: cleanReply,
                expression: "speaking"
              })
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
              language: langConfig.tag,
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
                  language: langConfig.tag,
                  latencyMs: Date.now() - requestStartMs
                }
              })
            );
          }

          return { responsePayload, ttlMs, finalCacheDescriptor };
        };

        if (wantsStream) {
          const encoder = new TextEncoder();
          const stream = new ReadableStream({
            async start(controller) {
              const sendEvent = (eventName, payload) => {
                try {
                  controller.enqueue(encoder.encode(formatSseEvent(eventName, payload)));
                } catch {
                  // Stream already closed by client
                }
              };

              try {
                const routerRes = await runHybridRouterFn({
                  message,
                  history,
                  memory,
                  profileId,
                  language: langConfig.name,
                  languageTag: langConfig.tag,
                  preferenceStore: activePreferenceStore,
                  prefetchedPrefs: prefs,
                  prefetchedFoodLocStatus: activeFoodLocStatus,
                  AI,
                  model: DEFAULT_MODEL,
                  basicTools: BASIC_TOOLS,
                  advancedTools: ADVANCED_TOOLS,
                  nowProvider,
                  cache: activeCache,
                  waitUntil,
                  onTextDelta: (delta) => {
                    if (delta) {
                      sendEvent("delta", { delta });
                    }
                  }
                });

                if (!routerRes?.reply) {
                  sendEvent("error", { error: "No response received from Gemma" });
                  controller.close();
                  return;
                }

                if (!routerRes.streamedText) {
                  sendEvent("delta", { delta: routerRes.reply });
                }

                const { responsePayload } = await finalizeRouterResult(routerRes);
                sendEvent("done", responsePayload);
                controller.close();
              } catch (error) {
                const upstream =
                  error instanceof UpstreamAiError
                    ? error
                    : error?.cause instanceof UpstreamAiError
                      ? error.cause
                      : null;
                const safeMessage = redactSecrets(
                  upstream?.message || error?.message || "Worker request failed",
                  env
                );
                sendEvent("error", { error: safeMessage });
                try {
                  controller.close();
                } catch {
                  // Ignore close error
                }
              }
            }
          });

          return new Response(stream, { headers: buildSseHeaders() });
        }

        const routerRes = await runHybridRouterFn({
          message,
          history,
          memory,
          profileId,
          language: langConfig.name,
          languageTag: langConfig.tag,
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

        const { reply, routeInfo, providerInfo } = routerRes;

        if (!reply) {
          return Response.json(
            { error: "No response received from Gemma" },
            { status: 502, headers: CORS_HEADERS }
          );
        }

        const { responsePayload, ttlMs, finalCacheDescriptor } = await finalizeRouterResult(routerRes);

        return Response.json(responsePayload, {
          headers: {
            ...CORS_HEADERS,
            "X-Nasha-Language": langConfig.tag,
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
    },

    async scheduled(_event, env = {}, ctx = {}) {
      const waitUntil = typeof ctx?.waitUntil === "function" ? ctx.waitUntil.bind(ctx) : null;
      const activeHistoryStore = createPriceHistoryStore({
        kv: env?.USER_PREFERENCES_KV || null,
        env,
        fetchImpl,
        nowProvider
      });
      const activeApifyClient = createApifyClient({
        env,
        fetchImpl,
        cache: activeCache,
        waitUntil,
        nowProvider
      });
      const shoppingService = createShoppingService({
        fetchImpl,
        env,
        nowProvider,
        apifyClient: activeApifyClient,
        priceHistoryStore: activeHistoryStore,
        cache: activeCache,
        waitUntil
      });
      const quickCommerceService = createQuickCommerceService({
        fetchImpl,
        env,
        nowProvider,
        apifyClient: activeApifyClient,
        priceHistoryStore: activeHistoryStore,
        cache: activeCache,
        waitUntil
      });
      const suburbanService = createChennaiSuburbanService({
        fetchImpl,
        env,
        nowProvider,
        apifyClient: activeApifyClient,
        kv: env?.USER_PREFERENCES_KV || null,
        cache: activeCache,
        waitUntil
      });
      const supabaseRepo = createSupabaseRepository({ env, fetchImpl, nowProvider });
      const task = (async () => {
        const watchlistItems = await activeHistoryStore.listWatchlist().catch(() => []);
        const [priceTracking, chennaiSuburban, supabaseRefresh] = await Promise.allSettled([
          runScheduledPriceTracking({
            env,
            priceHistoryStore: activeHistoryStore,
            shoppingService,
            quickCommerceService,
            nowProvider
          }),
          suburbanService.refreshChennaiSuburbanTimetable({ force: false }),
          supabaseRepo.client.hasSecretKey()
            ? supabaseRepo.refreshDataset({
                domain: "all",
                force: false,
                markStaleOnly: true,
                watchlistItems
              })
            : Promise.resolve({ ok: true, skipped: true })
        ]);
        const priceResult =
          priceTracking.status === "fulfilled" &&
          priceTracking.value &&
          typeof priceTracking.value === "object"
            ? priceTracking.value
            : {
                ok: false,
                error: String(priceTracking.reason?.message || priceTracking.reason || "price tracking failed")
              };
        const suburbanResult =
          chennaiSuburban.status === "fulfilled"
            ? chennaiSuburban.value
            : {
                ok: false,
                error: String(chennaiSuburban.reason?.message || chennaiSuburban.reason || "suburban refresh failed")
              };
        const supabaseResult =
          supabaseRefresh.status === "fulfilled"
            ? supabaseRefresh.value
            : {
                ok: false,
                error: String(supabaseRefresh.reason?.message || supabaseRefresh.reason || "supabase refresh failed")
              };
        return {
          ...priceResult,
          chennaiSuburban: suburbanResult,
          supabaseRefresh: supabaseResult
        };
      })();
      if (waitUntil) {
        waitUntil(task);
      }
      return task;
    }
  };
}

export default createWorkerHandler();
