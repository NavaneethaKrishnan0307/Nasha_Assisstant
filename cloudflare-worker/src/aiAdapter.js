import {
  callGeminiGenerateContent,
  callGeminiStreamGenerateContent,
  DEFAULT_GEMINI_MODEL,
  parseSseEventsFromStream,
  resolveGeminiModel
} from "./geminiProvider.js";
import {
  fetchWithTimeout,
  redactSecrets,
  sanitizeToolArguments,
  UpstreamAiError
} from "./utils.js";

export { DEFAULT_GEMINI_MODEL, resolveGeminiModel, UpstreamAiError };

export const DEFAULT_ACCOUNT_ID = "2348131cd5415ad61ecbeb8b40793d0f";
export const DEFAULT_MODEL = "@cf/google/gemma-4-26b-a4b-it";
export const DEFAULT_MAX_TOKENS = 300;
const AI_REQUEST_TIMEOUT_MS = 20000;

const QUOTA_TEXT_PATTERN =
  /\b(?:4006|3036)\b|used\s+up\s+your\s+daily\s+free\s+allocation|daily\s+free\s+allocation(?:\s+of\s+[\d,]+\s+neurons)?|neurons?[\s\w]{0,25}(?:limit|quota|exhausted|exceeded|allocation)/i;

const AUTH_TEXT_PATTERN =
  /\b(?:401|403)\b|unauthorized|authentication\s+(?:error|failed)|invalid\s+(?:api\s+)?(?:token|key|credentials)|forbidden/i;

const RATE_LIMIT_TEXT_PATTERN =
  /\b429\b|too\s+many\s+requests|rate\s*limit(?:ed|ing)?/i;

const BAD_REQUEST_TEXT_PATTERN =
  /\b(?:400|404|422)\b|bad\s+request|invalid\s+(?:request|input|parameter|argument|schema|message)|validation\s+failed/i;

const PRIMARY_TOOLS_UNSUPPORTED_PATTERN =
  /(?:function|tool)\s*(?:calling|use|s)?\s+(?:is\s+not|are\s+not|not)\s+(?:enabled|supported|available)|does\s+not\s+support\s+(?:tool|function)\s*(?:calling|use|s)/i;

export function isQuotaLimitError(error) {
  if (!error) return false;
  const visited = new Set();
  let current = error;

  while (current && typeof current === "object" && !visited.has(current)) {
    visited.add(current);
    if (current.isQuotaError === true || current.code === "QUOTA_EXCEEDED") {
      return true;
    }
    if (current.code === 4006 || current.code === 3036) {
      return true;
    }

    const details = current.details;
    const errorItems = Array.isArray(details?.errors)
      ? details.errors
      : Array.isArray(current.errors)
        ? current.errors
        : [];
    for (const item of errorItems) {
      if (item && (item.code === 4006 || item.code === 3036)) {
        return true;
      }
      if (typeof item?.message === "string" && QUOTA_TEXT_PATTERN.test(item.message)) {
        return true;
      }
    }

    const upstreamStatus = details?.upstream_status ?? current.upstreamStatus;
    const textParts = [
      typeof current.message === "string" ? current.message : "",
      typeof details === "string" ? details : details ? JSON.stringify(details) : ""
    ].join(" ");

    if (QUOTA_TEXT_PATTERN.test(textParts)) {
      return true;
    }

    if (upstreamStatus === 401 || upstreamStatus === 403 || AUTH_TEXT_PATTERN.test(textParts)) {
      return false;
    }

    current = current.cause;
  }

  if (typeof error === "string" && QUOTA_TEXT_PATTERN.test(error)) {
    return true;
  }

  return false;
}

function extractHttpStatus(error) {
  if (!error || typeof error !== "object") return null;
  const candidates = [
    error.upstreamStatus,
    error.details?.upstream_status,
    typeof error.status === "number" && error.status !== 502 ? error.status : null
  ];
  for (const val of candidates) {
    if (typeof val === "number" && Number.isInteger(val) && val >= 100 && val <= 599) {
      return val;
    }
  }
  const msg = typeof error.message === "string" ? error.message : "";
  const match = msg.match(/\b(400|401|403|404|422|429|500|502|503|504|520|522|524|529)\b/);
  return match ? Number(match[1]) : null;
}

export function classifyCloudflareAiError(error) {
  if (!error) {
    return {
      fallbackEligible: false,
      reason: "unknown_error",
      category: "unknown",
      upstreamStatus: null
    };
  }

  const upstreamStatus = extractHttpStatus(error);
  const text = [
    typeof error.message === "string" ? error.message : "",
    typeof error.details === "string"
      ? error.details
      : error.details
        ? JSON.stringify(error.details)
        : ""
  ].join(" ");

  if (isQuotaLimitError(error)) {
    return {
      fallbackEligible: true,
      reason: "quota_exceeded",
      category: "quota_exceeded",
      upstreamStatus
    };
  }

  if (
    error.code === "AUTH_ERROR" ||
    upstreamStatus === 401 ||
    upstreamStatus === 403 ||
    AUTH_TEXT_PATTERN.test(text)
  ) {
    return {
      fallbackEligible: false,
      reason: "auth_error",
      category: "auth_error",
      upstreamStatus
    };
  }

  if (error.code === "CONFIG_ERROR") {
    return {
      fallbackEligible: false,
      reason: "config_error",
      category: "config_error",
      upstreamStatus
    };
  }

  if (
    upstreamStatus === 429 ||
    RATE_LIMIT_TEXT_PATTERN.test(text)
  ) {
    return {
      fallbackEligible: true,
      reason: "rate_limited",
      category: "rate_limited",
      upstreamStatus: upstreamStatus || 429
    };
  }

  if (PRIMARY_TOOLS_UNSUPPORTED_PATTERN.test(text)) {
    return {
      fallbackEligible: true,
      reason: "primary_tools_unsupported",
      category: "tools_unsupported",
      upstreamStatus
    };
  }

  if (
    upstreamStatus === 400 ||
    upstreamStatus === 404 ||
    upstreamStatus === 422 ||
    error.code === "BAD_REQUEST" ||
    BAD_REQUEST_TEXT_PATTERN.test(text)
  ) {
    return {
      fallbackEligible: false,
      reason: "invalid_request",
      category: "invalid_request",
      upstreamStatus
    };
  }

  if (typeof upstreamStatus === "number" && upstreamStatus >= 500 && upstreamStatus <= 599) {
    return {
      fallbackEligible: true,
      reason: `upstream_http_${upstreamStatus}`,
      category: "server_error",
      upstreamStatus
    };
  }

  if (
    error.code === "NETWORK_ERROR" ||
    error.code === "TIMEOUT_ERROR" ||
    error.name === "TimeoutError" ||
    /timed\s*out|timeout|network|temporarily\s+unavailable|service\s+unavailable|model\s+busy|overloaded/i.test(
      text
    )
  ) {
    return {
      fallbackEligible: true,
      reason:
        error.code === "TIMEOUT_ERROR" || error.name === "TimeoutError"
          ? "provider_timeout"
          : "provider_unavailable",
      category: "unavailable",
      upstreamStatus
    };
  }

  if (
    error instanceof UpstreamAiError &&
    (error.code === "WORKERS_AI_ERROR" || error.code === "UPSTREAM_AI_ERROR")
  ) {
    return {
      fallbackEligible: true,
      reason: "workers_ai_failure",
      category: "service_failure",
      upstreamStatus
    };
  }

  return {
    fallbackEligible: false,
    reason: "application_error",
    category: "application_error",
    upstreamStatus
  };
}

function tryParseAiUtilsAssistantToolCall(message) {
  if (!message || message.role !== "assistant" || Array.isArray(message.tool_calls)) {
    return null;
  }
  if (typeof message.content !== "string") return null;
  const trimmed = message.content.trim();
  if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null;

  try {
    const parsed = JSON.parse(trimmed);
    if (
      parsed &&
      typeof parsed === "object" &&
      typeof parsed.name === "string" &&
      parsed.name.length > 0 &&
      "arguments" in parsed
    ) {
      return {
        name: parsed.name,
        arguments:
          typeof parsed.arguments === "string"
            ? parsed.arguments
            : JSON.stringify(parsed.arguments || {}),
        ...(typeof parsed.thoughtSignature === "string" && parsed.thoughtSignature
          ? { thoughtSignature: parsed.thoughtSignature }
          : {}),
        ...(typeof parsed.id === "string" && parsed.id
          ? { providerCallId: parsed.id }
          : {})
      };
    }
  } catch {
    return null;
  }
  return null;
}

/**
 * `@cloudflare/ai-utils` records each tool invocation as:
 *   { role: "assistant", content: JSON.stringify({ name, arguments }) }
 *   { role: "tool", name, content: JSON.stringify(result) }
 * without `tool_calls` arrays or `tool_call_id`s. Gemma 4 / vLLM needs standard
 * OpenAI-style `assistant.tool_calls` + `tool.tool_call_id` pairs to render
 * `<|tool_response>` correctly.
 */
export function normalizeMessagesForGemma4(messages = []) {
  const out = [];
  let callCounter = 0;
  let pendingToolIds = [];
  let i = 0;

  while (i < messages.length) {
    const msg = messages[i];
    const parsedCall = tryParseAiUtilsAssistantToolCall(msg);

    if (parsedCall) {
      const batchCalls = [];
      while (i < messages.length) {
        const nextCall = tryParseAiUtilsAssistantToolCall(messages[i]);
        if (!nextCall) break;
        const id = `call_${++callCounter}`;
        batchCalls.push({
          id,
          type: "function",
          function: {
            name: nextCall.name,
            arguments: nextCall.arguments
          },
          ...(nextCall.thoughtSignature ? { thoughtSignature: nextCall.thoughtSignature } : {}),
          ...(nextCall.providerCallId ? { providerCallId: nextCall.providerCallId } : {})
        });
        pendingToolIds.push({ id, name: nextCall.name });
        i++;
      }

      out.push({
        role: "assistant",
        content: "",
        tool_calls: batchCalls
      });
      continue;
    }

    if (msg?.role === "tool") {
      let matchedIndex = pendingToolIds.findIndex((p) => p.name === msg.name);
      if (matchedIndex === -1 && pendingToolIds.length > 0) {
        matchedIndex = 0;
      }
      const matched =
        matchedIndex !== -1 ? pendingToolIds.splice(matchedIndex, 1)[0] : null;

      out.push({
        role: "tool",
        tool_call_id: msg.tool_call_id || matched?.id || `call_${++callCounter}`,
        ...(msg.name ? { name: msg.name } : {}),
        content: typeof msg.content === "string" ? msg.content : JSON.stringify(msg.content ?? "")
      });
      i++;
      continue;
    }

    pendingToolIds = [];
    out.push(msg);
    i++;
  }

  return out;
}

function stripProviderOnlyFieldsForCloudflare(messages = []) {
  return messages.map((msg) => {
    if (!msg || !Array.isArray(msg.tool_calls)) {
      return msg;
    }
    return {
      ...msg,
      tool_calls: msg.tool_calls.map(({ thoughtSignature: _ts, providerCallId: _pid, ...rest }) => rest)
    };
  });
}

/**
 * Converts Gemma 4 inline argument object syntax such as:
 *   city: "Chennai", day: "tomorrow"
 *   tools: [<|"|>getPublicHolidays<|"|>]
 * into a standard JS object.
 */
function parseGemmaObjectBody(rawBody) {
  const body = String(rawBody || "").trim();
  if (!body) return {};

  const withStdQuotes = body.replace(/<\|"\|>/g, "\"");

  try {
    const parsed = JSON.parse(`{${withStdQuotes}}`);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return sanitizeToolArguments(parsed);
    }
  } catch {
    // Continue to lenient key-quoting normalization
  }

  let out = "{";
  let inString = false;
  let escaped = false;
  let i = 0;

  while (i < withStdQuotes.length) {
    const ch = withStdQuotes[i];

    if (inString) {
      out += ch;
      if (escaped) {
        escaped = false;
      } else if (ch === "\\") {
        escaped = true;
      } else if (ch === "\"") {
        inString = false;
      }
      i++;
      continue;
    }

    if (ch === "\"") {
      inString = true;
      out += ch;
      i++;
      continue;
    }

    const keyMatch = withStdQuotes.slice(i).match(/^([A-Za-z_][A-Za-z0-9_-]*)\s*:/);
    if (keyMatch && (i === 0 || /[\s,{]/.test(withStdQuotes[i - 1]))) {
      out += `"${keyMatch[1]}":`;
      i += keyMatch[0].length;
      continue;
    }

    if (ch === ",") {
      const rest = withStdQuotes.slice(i + 1).trimStart();
      if (rest.startsWith("}") || rest.startsWith("]") || rest === "") {
        i++;
        continue;
      }
    }

    out += ch;
    i++;
  }
  out += "}";

  try {
    const parsed = JSON.parse(out);
    return sanitizeToolArguments(parsed);
  } catch {
    return {};
  }
}

export function parseGemmaTextToolCalls(text) {
  if (!text || typeof text !== "string" || !text.includes("<|tool_call>")) {
    return [];
  }

  const matches = [];
  const pattern =
    /<\|tool_call>\s*call:([A-Za-z0-9_.:-]+)\s*\{([\s\S]*?)\}\s*(?:<tool_call\|>|<\|\/tool_call>|<\|call\|>)/g;

  let match;
  while ((match = pattern.exec(text)) !== null) {
    const rawName = match[1].trim();
    const name = rawName.includes(":") ? rawName.split(":").pop() : rawName;
    const args = parseGemmaObjectBody(match[2]);
    if (name) {
      matches.push({ name, arguments: args });
    }
  }

  return matches;
}

function extractMessageText(content) {
  if (typeof content === "string") {
    return content;
  }
  if (Array.isArray(content)) {
    return content
      .map((part) => {
        if (typeof part === "string") return part;
        if (part && typeof part.text === "string") return part.text;
        return "";
      })
      .join("")
      .trim();
  }
  return "";
}

export function normalizeWorkersAiResponse(rawResult) {
  if (!rawResult || typeof rawResult !== "object") {
    return { response: "", tool_calls: [], raw: rawResult };
  }

  const choiceMessage = rawResult?.choices?.[0]?.message;

  let responseText =
    typeof rawResult.response === "string"
      ? rawResult.response
      : extractMessageText(choiceMessage?.content);

  const normalizedToolCalls = [];

  if (Array.isArray(rawResult.tool_calls)) {
    for (const tc of rawResult.tool_calls) {
      if (!tc) continue;
      if (tc.function?.name) {
        normalizedToolCalls.push({
          name: tc.function.name,
          arguments: sanitizeToolArguments(tc.function.arguments)
        });
      } else if (tc.name) {
        normalizedToolCalls.push({
          name: tc.name,
          arguments: sanitizeToolArguments(tc.arguments)
        });
      }
    }
  } else if (Array.isArray(choiceMessage?.tool_calls)) {
    for (const tc of choiceMessage.tool_calls) {
      if (!tc) continue;
      if (tc.function?.name) {
        normalizedToolCalls.push({
          name: tc.function.name,
          arguments: sanitizeToolArguments(tc.function.arguments)
        });
      } else if (tc.name) {
        normalizedToolCalls.push({
          name: tc.name,
          arguments: sanitizeToolArguments(tc.arguments)
        });
      }
    }
  }

  if (normalizedToolCalls.length === 0 && responseText.includes("<|tool_call>")) {
    const textToolCalls = parseGemmaTextToolCalls(responseText);
    if (textToolCalls.length > 0) {
      normalizedToolCalls.push(...textToolCalls);
      responseText = "";
    }
  }

  return {
    ...rawResult,
    response: responseText,
    tool_calls: normalizedToolCalls
  };
}

function logProviderEvent(event) {
  console.log(JSON.stringify({ aiProviderEvent: event }));
}

export function createCompatibleAiRunner(
  env = {},
  {
    fetchImpl = fetch,
    accountId = env?.CF_ACCOUNT_ID || DEFAULT_ACCOUNT_ID,
    timeoutMs = AI_REQUEST_TIMEOUT_MS,
    maxTokens = DEFAULT_MAX_TOKENS
  } = {}
) {
  const noToolResponseCache = new Map();
  let lastToolsForToolConversation = null;

  const hasGeminiKey =
    typeof env?.GEMINI_API_KEY === "string" && env.GEMINI_API_KEY.trim().length > 0;
  const geminiModel = resolveGeminiModel(env);

  // Gemini Flash is the primary provider (faster first token); Cloudflare
  // Gemma takes over for the rest of the request when Gemini quota is
  // exhausted (or otherwise fallback-eligible). Without a Gemini key the
  // runner behaves exactly as before: Cloudflare primary, no backup.
  const primaryProvider = hasGeminiKey ? "google_ai_studio" : "cloudflare";
  let activeProvider = primaryProvider;
  const providerState = {
    selectedProvider: primaryProvider,
    primaryModel: primaryProvider === "google_ai_studio" ? geminiModel : DEFAULT_MODEL,
    backupModel:
      primaryProvider === "google_ai_studio"
        ? DEFAULT_MODEL
        : hasGeminiKey
          ? geminiModel
          : null,
    primaryOutcome: null,
    backupActivated: false,
    fallbackReason: null,
    primaryHttpStatus: null,
    httpStatus: null,
    totalLatencyMs: 0,
    calls: []
  };

  async function callCloudflarePrimary(model, normalizedMessages, effectiveTools, input, requestedMaxTokens) {
    const cfMessages = stripProviderOnlyFieldsForCloudflare(normalizedMessages);
    const payload = {
      messages: cfMessages,
      stream: false,
      chat_template_kwargs: {
        enable_thinking: false,
        ...(input.chat_template_kwargs || {})
      }
    };

    if (effectiveTools.length > 0) {
      payload.tools = effectiveTools;
    }

    if (typeof input.temperature === "number") {
      payload.temperature = input.temperature;
    }

    if (requestedMaxTokens !== null) {
      payload.max_tokens = requestedMaxTokens;
    }

    let rawResult;
    let httpStatus = 200;

    if (env?.AI && typeof env.AI.run === "function") {
      try {
        rawResult = await env.AI.run(model, payload);
      } catch (error) {
        const isQuota = isQuotaLimitError(error);
        const extractedStatus = extractHttpStatus(error);
        const isTimeout = error?.name === "TimeoutError";
        const isAuth =
          !isQuota &&
          (extractedStatus === 401 ||
            extractedStatus === 403 ||
            AUTH_TEXT_PATTERN.test(error?.message || ""));
        throw new UpstreamAiError(
          `Workers AI binding failed: ${redactSecrets(error?.message || "Unknown error", env)}`,
          {
            status: 502,
            upstreamStatus: extractedStatus,
            details: redactSecrets(error?.message || "Unknown error", env),
            code: isQuota
              ? "QUOTA_EXCEEDED"
              : isAuth
                ? "AUTH_ERROR"
                : isTimeout
                  ? "TIMEOUT_ERROR"
                  : "WORKERS_AI_ERROR",
            isQuotaError: isQuota,
            provider: "cloudflare"
          }
        );
      }
    } else if (env?.Nasha_Assistant) {
      const url = `https://api.cloudflare.com/client/v4/accounts/${encodeURIComponent(
        accountId
      )}/ai/run/${model}`;

      let response;
      try {
        response = await fetchWithTimeout(
          url,
          {
            method: "POST",
            headers: {
              Authorization: `Bearer ${env.Nasha_Assistant}`,
              "Content-Type": "application/json"
            },
            body: JSON.stringify(payload)
          },
          timeoutMs,
          fetchImpl
        );
      } catch (error) {
        const isTimeout = error?.name === "TimeoutError";
        throw new UpstreamAiError(
          `Gemma API request failed: ${redactSecrets(error?.message || "Network error", env)}`,
          {
            status: 502,
            details: redactSecrets(error?.message || "Network error", env),
            code: isTimeout ? "TIMEOUT_ERROR" : "NETWORK_ERROR",
            provider: "cloudflare"
          }
        );
      }

      httpStatus = response.status;
      const data = await response.json().catch(() => null);
      if (!response.ok || !data?.success) {
        const details = {
          upstream_status: response.status,
          errors: data?.errors || data?.messages || data || null
        };
        const isQuota = isQuotaLimitError({ details, upstreamStatus: response.status });
        const isAuth = !isQuota && (response.status === 401 || response.status === 403);
        const isRateLimit = !isQuota && response.status === 429;
        throw new UpstreamAiError("Gemma API request failed", {
          status: 502,
          details,
          upstreamStatus: response.status,
          code: isQuota
            ? "QUOTA_EXCEEDED"
            : isAuth
              ? "AUTH_ERROR"
              : isRateLimit
                ? "RATE_LIMITED"
                : "UPSTREAM_AI_ERROR",
          isQuotaError: isQuota,
          provider: "cloudflare"
        });
      }
      rawResult = data.result;
    } else {
      throw new UpstreamAiError(
        "Neither Workers AI binding (env.AI) nor env.Nasha_Assistant secret is configured",
        {
          status: 500,
          code: "CONFIG_ERROR",
          provider: "cloudflare"
        }
      );
    }

    return {
      normalized: normalizeWorkersAiResponse(rawResult),
      httpStatus
    };
  }

  async function collectCloudflareSseStream(stream, onDelta) {
    let fullText = "";
    const toolCallsByIndex = new Map();
    let suppressedAsToolCall = false;
    let guardBuffer = "";
    const TOOL_PREFIX = "<|tool_call>";

    const emitSafeText = async (piece) => {
      if (!piece || suppressedAsToolCall) return;
      fullText += piece;
      guardBuffer += piece;

      if (guardBuffer.includes(TOOL_PREFIX) || guardBuffer.includes("<|")) {
        if (guardBuffer.includes(TOOL_PREFIX)) {
          suppressedAsToolCall = true;
          guardBuffer = "";
          return;
        }
        // Wait if buffer ends with a partial '<|' or '<|tool_call>' prefix
        const ltIdx = guardBuffer.lastIndexOf("<");
        if (ltIdx >= 0) {
          const tail = guardBuffer.slice(ltIdx);
          if (TOOL_PREFIX.startsWith(tail)) {
            const safeHead = guardBuffer.slice(0, ltIdx);
            guardBuffer = tail;
            if (safeHead) {
              await onDelta?.(safeHead);
            }
            return;
          }
        }
      }

      const toEmit = guardBuffer;
      guardBuffer = "";
      if (toEmit) {
        await onDelta?.(toEmit);
      }
    };

    await parseSseEventsFromStream(stream, async (rawData) => {
      let chunk;
      try {
        chunk = JSON.parse(rawData);
      } catch {
        return;
      }

      const choice = chunk?.choices?.[0];
      const delta = choice?.delta;
      if (Array.isArray(delta?.tool_calls)) {
        suppressedAsToolCall = true;
        guardBuffer = "";
        for (const tc of delta.tool_calls) {
          const idx = typeof tc?.index === "number" ? tc.index : 0;
          const existing = toolCallsByIndex.get(idx) || { name: "", argStr: "" };
          if (tc.function?.name) existing.name += tc.function.name;
          else if (tc.name) existing.name += tc.name;
          if (typeof tc.function?.arguments === "string") {
            existing.argStr += tc.function.arguments;
          } else if (tc.function?.arguments && typeof tc.function.arguments === "object") {
            existing.argObj = tc.function.arguments;
          }
          toolCallsByIndex.set(idx, existing);
        }
      }

      const textPiece =
        typeof chunk?.response === "string"
          ? chunk.response
          : typeof delta?.content === "string"
            ? delta.content
            : typeof choice?.message?.content === "string"
              ? choice.message.content
              : "";
      if (textPiece) {
        await emitSafeText(textPiece);
      }
    });

    if (guardBuffer && !suppressedAsToolCall) {
      await onDelta?.(guardBuffer);
      guardBuffer = "";
    }

    if (toolCallsByIndex.size > 0) {
      const normalizedCalls = [];
      for (const entry of toolCallsByIndex.values()) {
        if (!entry.name) continue;
        normalizedCalls.push({
          name: entry.name.trim(),
          arguments: sanitizeToolArguments(entry.argObj ?? entry.argStr)
        });
      }
      return { response: "", tool_calls: normalizedCalls };
    }

    return normalizeWorkersAiResponse({ response: fullText });
  }

  async function streamCloudflarePrimary(
    model,
    normalizedMessages,
    effectiveTools,
    input,
    requestedMaxTokens,
    onDelta
  ) {
    const cfMessages = stripProviderOnlyFieldsForCloudflare(normalizedMessages);
    const payload = {
      messages: cfMessages,
      stream: true,
      chat_template_kwargs: {
        enable_thinking: false,
        ...(input.chat_template_kwargs || {})
      }
    };

    if (effectiveTools.length > 0) {
      payload.tools = effectiveTools;
    }
    if (typeof input.temperature === "number") {
      payload.temperature = input.temperature;
    }
    if (requestedMaxTokens !== null) {
      payload.max_tokens = requestedMaxTokens;
    }

    let rawResult;
    let httpStatus = 200;

    if (env?.AI && typeof env.AI.run === "function") {
      try {
        rawResult = await env.AI.run(model, payload);
      } catch (error) {
        const isQuota = isQuotaLimitError(error);
        const extractedStatus = extractHttpStatus(error);
        const isTimeout = error?.name === "TimeoutError";
        const isAuth =
          !isQuota &&
          (extractedStatus === 401 ||
            extractedStatus === 403 ||
            AUTH_TEXT_PATTERN.test(error?.message || ""));
        throw new UpstreamAiError(
          `Workers AI binding failed: ${redactSecrets(error?.message || "Unknown error", env)}`,
          {
            status: 502,
            upstreamStatus: extractedStatus,
            details: redactSecrets(error?.message || "Unknown error", env),
            code: isQuota
              ? "QUOTA_EXCEEDED"
              : isAuth
                ? "AUTH_ERROR"
                : isTimeout
                  ? "TIMEOUT_ERROR"
                  : "WORKERS_AI_ERROR",
            isQuotaError: isQuota,
            provider: "cloudflare"
          }
        );
      }

      if (rawResult && typeof rawResult.getReader === "function") {
        const normalized = await collectCloudflareSseStream(rawResult, onDelta);
        return { normalized, httpStatus };
      }
      if (rawResult?.body && typeof rawResult.body.getReader === "function") {
        const normalized = await collectCloudflareSseStream(rawResult.body, onDelta);
        return { normalized, httpStatus: rawResult.status || 200 };
      }
      const normalized = normalizeWorkersAiResponse(rawResult);
      if (normalized.tool_calls.length === 0 && normalized.response) {
        await onDelta?.(normalized.response);
      }
      return { normalized, httpStatus };
    }

    if (env?.Nasha_Assistant) {
      const url = `https://api.cloudflare.com/client/v4/accounts/${encodeURIComponent(
        accountId
      )}/ai/run/${model}`;

      let response;
      try {
        response = await fetchWithTimeout(
          url,
          {
            method: "POST",
            headers: {
              Authorization: `Bearer ${env.Nasha_Assistant}`,
              "Content-Type": "application/json",
              Accept: "text/event-stream"
            },
            body: JSON.stringify(payload)
          },
          timeoutMs,
          fetchImpl
        );
      } catch (error) {
        const isTimeout = error?.name === "TimeoutError";
        throw new UpstreamAiError(
          `Gemma API request failed: ${redactSecrets(error?.message || "Network error", env)}`,
          {
            status: 502,
            details: redactSecrets(error?.message || "Network error", env),
            code: isTimeout ? "TIMEOUT_ERROR" : "NETWORK_ERROR",
            provider: "cloudflare"
          }
        );
      }

      httpStatus = response.status;
      const contentType = (response.headers?.get("Content-Type") || "").toLowerCase();
      if (!response.ok) {
        const data = await response.json().catch(() => null);
        const details = {
          upstream_status: response.status,
          errors: data?.errors || data?.messages || data || null
        };
        const isQuota = isQuotaLimitError({ details, upstreamStatus: response.status });
        const isAuth = !isQuota && (response.status === 401 || response.status === 403);
        const isRateLimit = !isQuota && response.status === 429;
        throw new UpstreamAiError("Gemma API request failed", {
          status: 502,
          details,
          upstreamStatus: response.status,
          code: isQuota
            ? "QUOTA_EXCEEDED"
            : isAuth
              ? "AUTH_ERROR"
              : isRateLimit
                ? "RATE_LIMITED"
                : "UPSTREAM_AI_ERROR",
          isQuotaError: isQuota,
          provider: "cloudflare"
        });
      }

      if (contentType.includes("text/event-stream") && response.body?.getReader) {
        const normalized = await collectCloudflareSseStream(response.body, onDelta);
        return { normalized, httpStatus };
      }

      const data = await response.json().catch(() => null);
      if (!data?.success) {
        const details = {
          upstream_status: response.status,
          errors: data?.errors || data?.messages || data || null
        };
        throw new UpstreamAiError("Gemma API request failed", {
          status: 502,
          details,
          upstreamStatus: response.status,
          code: "UPSTREAM_AI_ERROR",
          provider: "cloudflare"
        });
      }
      const normalized = normalizeWorkersAiResponse(data.result);
      if (normalized.tool_calls.length === 0 && normalized.response) {
        await onDelta?.(normalized.response);
      }
      return { normalized, httpStatus };
    }

    throw new UpstreamAiError(
      "Neither Workers AI binding (env.AI) nor env.Nasha_Assistant secret is configured",
      {
        status: 500,
        code: "CONFIG_ERROR",
        provider: "cloudflare"
      }
    );
  }

  return {
    getProviderInfo() {
      return {
        ...providerState,
        model:
          providerState.selectedProvider === "google_ai_studio"
            ? geminiModel
            : DEFAULT_MODEL,
        calls: providerState.calls.slice()
      };
    },

    async runStream(model, input = {}, onDelta = null) {
      const normalizedMessages = normalizeMessagesForGemma4(
        Array.isArray(input.messages) ? input.messages : []
      );
      const hasToolHistory = normalizedMessages.some((m) => m?.role === "tool");

      let effectiveTools = [];
      if (!input.forceNoTools) {
        if (Array.isArray(input.tools) && input.tools.length > 0) {
          effectiveTools = input.tools;
          lastToolsForToolConversation = input.tools;
        } else if (
          hasToolHistory &&
          Array.isArray(lastToolsForToolConversation) &&
          lastToolsForToolConversation.length > 0
        ) {
          effectiveTools = lastToolsForToolConversation;
        }
      }

      const requestedMaxTokens =
        input.max_tokens === null
          ? null
          : typeof input.max_tokens === "number" &&
              Number.isFinite(input.max_tokens) &&
              input.max_tokens > 0
            ? Math.round(input.max_tokens)
            : typeof maxTokens === "number" && Number.isFinite(maxTokens) && maxTokens > 0
              ? Math.round(maxTokens)
              : null;

      const effectiveModel =
        activeProvider === "google_ai_studio" ? geminiModel : model;
      const cacheKey = `${activeProvider}\0${effectiveModel}\0${requestedMaxTokens ?? ""}\0${JSON.stringify(normalizedMessages)}`;
      if (!input.tools && noToolResponseCache.has(cacheKey)) {
        return noToolResponseCache.get(cacheKey);
      }

      let emittedAnyDelta = false;
      const wrappedDelta = async (chunk) => {
        if (!chunk) return;
        emittedAnyDelta = true;
        await onDelta?.(chunk);
      };

      // Gemini primary path (sticky Gemma fallback takes over below on
      // quota/rate-limit/server errors when no delta has been emitted yet).
      if (activeProvider === "google_ai_studio") {
        const geminiStartMs = Date.now();
        try {
          const { normalized, httpStatus } = await callGeminiStreamGenerateContent({
            apiKey: env.GEMINI_API_KEY,
            model: geminiModel,
            messages: normalizedMessages,
            tools: effectiveTools,
            temperature: input.temperature,
            maxTokens: requestedMaxTokens,
            fetchImpl,
            timeoutMs,
            env,
            onDelta: wrappedDelta
          });
          const latencyMs = Date.now() - geminiStartMs;
          providerState.primaryOutcome = "success";
          providerState.primaryHttpStatus = httpStatus;
          providerState.httpStatus = httpStatus;
          providerState.totalLatencyMs += latencyMs;
          providerState.calls.push({
            provider: "google_ai_studio",
            model: geminiModel,
            outcome: "success",
            httpStatus,
            latencyMs
          });
          if (normalized.tool_calls.length === 0 && normalized.response) {
            noToolResponseCache.set(cacheKey, normalized);
          }
          return normalized;
        } catch (geminiError) {
          const latencyMs = Date.now() - geminiStartMs;
          const classification = classifyCloudflareAiError(geminiError);
          providerState.primaryOutcome = "failure";
          providerState.primaryHttpStatus = classification.upstreamStatus;
          providerState.httpStatus = classification.upstreamStatus;
          providerState.totalLatencyMs += latencyMs;
          providerState.calls.push({
            provider: "google_ai_studio",
            model: geminiModel,
            outcome: "failure",
            httpStatus: classification.upstreamStatus,
            latencyMs,
            errorCode: geminiError?.code || classification.category
          });
          if (geminiError?.backupAuthError) {
            console.error(
              JSON.stringify({
                aiPrimaryDiagnostic: {
                  provider: "google_ai_studio",
                  model: geminiModel,
                  httpStatus: classification.upstreamStatus,
                  errorCode: "AUTH_ERROR",
                  diagnostic:
                    "Google AI Studio authentication failed. Verify the GEMINI_API_KEY Worker secret."
                }
              })
            );
          }
          if (emittedAnyDelta || !classification.fallbackEligible) {
            throw geminiError;
          }
          activeProvider = "cloudflare";
          providerState.selectedProvider = "cloudflare";
          providerState.backupActivated = true;
          providerState.fallbackReason = classification.reason;
        }
      }

      if (activeProvider === "cloudflare") {
        providerState.primaryModel = model;
        const cfStartMs = Date.now();
        try {
          const { normalized, httpStatus } = await streamCloudflarePrimary(
            model,
            normalizedMessages,
            effectiveTools,
            input,
            requestedMaxTokens,
            wrappedDelta
          );
          const latencyMs = Date.now() - cfStartMs;
          providerState.primaryOutcome = "success";
          providerState.primaryHttpStatus = httpStatus;
          providerState.httpStatus = httpStatus;
          providerState.totalLatencyMs += latencyMs;
          providerState.calls.push({
            provider: "cloudflare",
            model,
            outcome: "success",
            httpStatus,
            latencyMs
          });
          if (normalized.tool_calls.length === 0 && normalized.response) {
            noToolResponseCache.set(cacheKey, normalized);
          }
          return normalized;
        } catch (cfError) {
          const latencyMs = Date.now() - cfStartMs;
          const classification = classifyCloudflareAiError(cfError);
          providerState.primaryOutcome = "failure";
          providerState.primaryHttpStatus = classification.upstreamStatus;
          providerState.httpStatus = classification.upstreamStatus;
          providerState.totalLatencyMs += latencyMs;
          providerState.calls.push({
            provider: "cloudflare",
            model,
            outcome: "failure",
            httpStatus: classification.upstreamStatus,
            latencyMs,
            errorCode: cfError?.code || classification.category
          });
          if (
            emittedAnyDelta ||
            !classification.fallbackEligible ||
            !hasGeminiKey ||
            primaryProvider !== "cloudflare"
          ) {
            throw cfError;
          }
          activeProvider = "google_ai_studio";
          providerState.selectedProvider = "google_ai_studio";
          providerState.backupActivated = true;
          providerState.fallbackReason = classification.reason;
        }
      }

      const geminiCacheKey = `google_ai_studio\0${geminiModel}\0${requestedMaxTokens ?? ""}\0${JSON.stringify(normalizedMessages)}`;
      if (!input.tools && noToolResponseCache.has(geminiCacheKey)) {
        return noToolResponseCache.get(geminiCacheKey);
      }

      const geminiStartMs = Date.now();
      try {
        const { normalized, httpStatus } = await callGeminiStreamGenerateContent({
          apiKey: env.GEMINI_API_KEY,
          model: geminiModel,
          messages: normalizedMessages,
          tools: effectiveTools,
          temperature: input.temperature,
          maxTokens: requestedMaxTokens,
          fetchImpl,
          timeoutMs,
          env,
          onDelta: wrappedDelta
        });
        const latencyMs = Date.now() - geminiStartMs;
        providerState.httpStatus = httpStatus;
        providerState.totalLatencyMs += latencyMs;
        providerState.calls.push({
          provider: "google_ai_studio",
          model: geminiModel,
          outcome: "success",
          httpStatus,
          latencyMs
        });
        if (normalized.tool_calls.length === 0 && normalized.response) {
          noToolResponseCache.set(geminiCacheKey, normalized);
        }
        return normalized;
      } catch (geminiError) {
        const latencyMs = Date.now() - geminiStartMs;
        providerState.httpStatus = geminiError?.upstreamStatus || 502;
        providerState.totalLatencyMs += latencyMs;
        providerState.calls.push({
          provider: "google_ai_studio",
          model: geminiModel,
          outcome: "failure",
          httpStatus: geminiError?.upstreamStatus || null,
          latencyMs,
          errorCode: geminiError?.code || "BACKUP_ERROR"
        });
        throw geminiError;
      }
    },

    async run(model, input = {}) {
      const normalizedMessages = normalizeMessagesForGemma4(
        Array.isArray(input.messages) ? input.messages : []
      );
      const hasToolHistory = normalizedMessages.some((m) => m?.role === "tool");

      let effectiveTools = [];
      if (!input.forceNoTools) {
        if (Array.isArray(input.tools) && input.tools.length > 0) {
          effectiveTools = input.tools;
          lastToolsForToolConversation = input.tools;
        } else if (
          hasToolHistory &&
          Array.isArray(lastToolsForToolConversation) &&
          lastToolsForToolConversation.length > 0
        ) {
          effectiveTools = lastToolsForToolConversation;
        }
      }

      const requestedMaxTokens =
        input.max_tokens === null
          ? null
          : typeof input.max_tokens === "number" &&
              Number.isFinite(input.max_tokens) &&
              input.max_tokens > 0
            ? Math.round(input.max_tokens)
            : typeof maxTokens === "number" && Number.isFinite(maxTokens) && maxTokens > 0
              ? Math.round(maxTokens)
              : null;

      const effectiveModel =
        activeProvider === "google_ai_studio" ? geminiModel : model;
      const cacheKey = `${activeProvider}\0${effectiveModel}\0${requestedMaxTokens ?? ""}\0${JSON.stringify(normalizedMessages)}`;
      if (!input.tools && noToolResponseCache.has(cacheKey)) {
        return noToolResponseCache.get(cacheKey);
      }

      // Gemini primary path (sticky Gemma fallback takes over below on
      // quota_exceeded / rate_limited / server errors).
      if (activeProvider === "google_ai_studio") {
        const geminiStartMs = Date.now();
        try {
          const { normalized, httpStatus } = await callGeminiGenerateContent({
            apiKey: env.GEMINI_API_KEY,
            model: geminiModel,
            messages: normalizedMessages,
            tools: effectiveTools,
            temperature: input.temperature,
            maxTokens: requestedMaxTokens,
            fetchImpl,
            timeoutMs,
            env
          });
          const latencyMs = Date.now() - geminiStartMs;
          providerState.primaryOutcome = "success";
          providerState.primaryHttpStatus = httpStatus;
          providerState.httpStatus = httpStatus;
          providerState.totalLatencyMs += latencyMs;
          providerState.calls.push({
            provider: "google_ai_studio",
            model: geminiModel,
            outcome: "success",
            httpStatus,
            latencyMs
          });
          logProviderEvent({
            provider: "google_ai_studio",
            model: geminiModel,
            outcome: "success",
            httpStatus,
            latencyMs
          });
          if (normalized.tool_calls.length === 0 && normalized.response) {
            noToolResponseCache.set(cacheKey, normalized);
          }
          return normalized;
        } catch (geminiError) {
          const latencyMs = Date.now() - geminiStartMs;
          const classification = classifyCloudflareAiError(geminiError);
          providerState.primaryOutcome = "failure";
          providerState.primaryHttpStatus = classification.upstreamStatus;
          providerState.httpStatus = classification.upstreamStatus;
          providerState.totalLatencyMs += latencyMs;
          providerState.calls.push({
            provider: "google_ai_studio",
            model: geminiModel,
            outcome: "failure",
            httpStatus: classification.upstreamStatus,
            latencyMs,
            errorCode: geminiError?.code || classification.category
          });
          logProviderEvent({
            provider: "google_ai_studio",
            model: geminiModel,
            outcome: "failure",
            httpStatus: classification.upstreamStatus,
            latencyMs,
            errorCode: geminiError?.code || classification.category
          });
          if (geminiError?.backupAuthError) {
            console.error(
              JSON.stringify({
                aiPrimaryDiagnostic: {
                  provider: "google_ai_studio",
                  model: geminiModel,
                  httpStatus: classification.upstreamStatus,
                  errorCode: "AUTH_ERROR",
                  diagnostic:
                    "Google AI Studio authentication failed. Verify the GEMINI_API_KEY Worker secret."
                }
              })
            );
          }
          if (!classification.fallbackEligible) {
            throw geminiError;
          }
          activeProvider = "cloudflare";
          providerState.selectedProvider = "cloudflare";
          providerState.backupActivated = true;
          providerState.fallbackReason = classification.reason;
          console.warn(
            JSON.stringify({
              aiFallbackEvent: {
                fromProvider: "google_ai_studio",
                toProvider: "cloudflare",
                primaryModel: geminiModel,
                backupModel: model,
                fallbackReason: classification.reason,
                primaryHttpStatus: classification.upstreamStatus,
                primaryErrorCode: geminiError?.code || null
              }
            })
          );
        }
      }

      if (activeProvider === "cloudflare") {
        providerState.primaryModel = model;
        const cfStartMs = Date.now();
        try {
          const { normalized, httpStatus } = await callCloudflarePrimary(
            model,
            normalizedMessages,
            effectiveTools,
            input,
            requestedMaxTokens
          );
          const latencyMs = Date.now() - cfStartMs;
          providerState.primaryOutcome = "success";
          providerState.primaryHttpStatus = httpStatus;
          providerState.httpStatus = httpStatus;
          providerState.totalLatencyMs += latencyMs;
          providerState.calls.push({
            provider: "cloudflare",
            model,
            outcome: "success",
            httpStatus,
            latencyMs
          });
          logProviderEvent({
            provider: "cloudflare",
            model,
            outcome: "success",
            httpStatus,
            latencyMs
          });

          if (normalized.tool_calls.length === 0 && normalized.response) {
            noToolResponseCache.set(cacheKey, normalized);
          }
          return normalized;
        } catch (cfError) {
          const latencyMs = Date.now() - cfStartMs;
          const classification = classifyCloudflareAiError(cfError);
          providerState.primaryOutcome = "failure";
          providerState.primaryHttpStatus = classification.upstreamStatus;
          providerState.httpStatus = classification.upstreamStatus;
          providerState.totalLatencyMs += latencyMs;
          providerState.calls.push({
            provider: "cloudflare",
            model,
            outcome: "failure",
            httpStatus: classification.upstreamStatus,
            latencyMs,
            errorCode: cfError?.code || classification.category
          });
          logProviderEvent({
            provider: "cloudflare",
            model,
            outcome: "failure",
            httpStatus: classification.upstreamStatus,
            latencyMs,
            errorCode: cfError?.code || classification.category
          });

          if (!classification.fallbackEligible || !hasGeminiKey) {
            throw cfError;
          }

          // Gemini already failed as primary in this request; do not bounce
          // back to it — report both providers failed.
          if (primaryProvider === "google_ai_studio") {
            throw new UpstreamAiError(
              "Both primary Google AI Studio and backup Cloudflare AI providers are unavailable",
              {
                status: 502,
                upstreamStatus: classification.upstreamStatus,
                code: "ALL_PROVIDERS_FAILED",
                provider: "cloudflare",
                bothProvidersFailed: true,
                details: {
                  primary_provider: "google_ai_studio",
                  primary_status:
                    providerState.calls.find(
                      (c) => c.provider === "google_ai_studio" && c.outcome === "failure"
                    )?.httpStatus || null,
                  backup_provider: "cloudflare",
                  backup_model: model,
                  backup_status: classification.upstreamStatus,
                  backup_code: cfError?.code || null,
                  fallback_reason: providerState.fallbackReason
                }
              }
            );
          }

          activeProvider = "google_ai_studio";
          providerState.selectedProvider = "google_ai_studio";
          providerState.backupActivated = true;
          providerState.fallbackReason = classification.reason;

          console.warn(
            JSON.stringify({
              aiFallbackEvent: {
                fromProvider: "cloudflare",
                toProvider: "google_ai_studio",
                primaryModel: model,
                backupModel: geminiModel,
                fallbackReason: classification.reason,
                primaryHttpStatus: classification.upstreamStatus,
                primaryErrorCode: cfError?.code || null
              }
            })
          );
        }
      }

      // Google AI Studio backup provider path (either switched above or sticky for this request)
      const geminiCacheKey = `google_ai_studio\0${geminiModel}\0${requestedMaxTokens ?? ""}\0${JSON.stringify(normalizedMessages)}`;
      if (!input.tools && noToolResponseCache.has(geminiCacheKey)) {
        return noToolResponseCache.get(geminiCacheKey);
      }

      const geminiStartMs = Date.now();
      try {
        const { normalized, httpStatus } = await callGeminiGenerateContent({
          apiKey: env.GEMINI_API_KEY,
          model: geminiModel,
          messages: normalizedMessages,
          tools: effectiveTools,
          temperature: input.temperature,
          maxTokens: requestedMaxTokens,
          fetchImpl,
          timeoutMs,
          env
        });
        const latencyMs = Date.now() - geminiStartMs;
        providerState.httpStatus = httpStatus;
        providerState.totalLatencyMs += latencyMs;
        providerState.calls.push({
          provider: "google_ai_studio",
          model: geminiModel,
          outcome: "success",
          httpStatus,
          latencyMs
        });
        logProviderEvent({
          provider: "google_ai_studio",
          model: geminiModel,
          outcome: "success",
          httpStatus,
          latencyMs,
          backupActivated: true,
          fallbackReason: providerState.fallbackReason
        });

        if (normalized.tool_calls.length === 0 && normalized.response) {
          noToolResponseCache.set(geminiCacheKey, normalized);
        }
        return normalized;
      } catch (geminiError) {
        const latencyMs = Date.now() - geminiStartMs;
        const backupStatus = geminiError?.upstreamStatus || null;
        providerState.httpStatus = backupStatus || 502;
        providerState.totalLatencyMs += latencyMs;
        providerState.calls.push({
          provider: "google_ai_studio",
          model: geminiModel,
          outcome: "failure",
          httpStatus: backupStatus,
          latencyMs,
          errorCode: geminiError?.code || "BACKUP_ERROR"
        });
        logProviderEvent({
          provider: "google_ai_studio",
          model: geminiModel,
          outcome: "failure",
          httpStatus: backupStatus,
          latencyMs,
          errorCode: geminiError?.code || "BACKUP_ERROR",
          backupActivated: true,
          fallbackReason: providerState.fallbackReason
        });

        if (geminiError?.backupAuthError) {
          console.error(
            JSON.stringify({
              aiBackupDiagnostic: {
                provider: "google_ai_studio",
                model: geminiModel,
                httpStatus: backupStatus,
                errorCode: "AUTH_ERROR",
                diagnostic:
                  "Google AI Studio authentication failed. Verify the GEMINI_API_KEY Worker secret."
              }
            })
          );
          throw new UpstreamAiError(
            "Primary AI provider failed and backup Google AI Studio authentication failed",
            {
              status: 502,
              upstreamStatus: backupStatus,
              code: "BACKUP_AUTH_ERROR",
              provider: "google_ai_studio",
              bothProvidersFailed: true,
              backupAuthError: true,
              details: {
                primary_provider: "cloudflare",
                primary_status: providerState.primaryHttpStatus,
                backup_provider: "google_ai_studio",
                backup_model: geminiModel,
                backup_status: backupStatus,
                fallback_reason: providerState.fallbackReason
              }
            }
          );
        }

        if (geminiError?.backupToolsUnsupported) {
          console.error(
            JSON.stringify({
              aiBackupDiagnostic: {
                provider: "google_ai_studio",
                model: geminiModel,
                httpStatus: backupStatus,
                errorCode: "BACKUP_TOOLS_UNSUPPORTED",
                diagnostic: `Configured backup model '${geminiModel}' does not support tool calling.`
              }
            })
          );
          throw new UpstreamAiError(
            `Backup Google model '${geminiModel}' does not support tool calling`,
            {
              status: 502,
              upstreamStatus: backupStatus,
              code: "BACKUP_TOOLS_UNSUPPORTED",
              provider: "google_ai_studio",
              bothProvidersFailed: true,
              backupToolsUnsupported: true,
              details: {
                primary_provider: "cloudflare",
                primary_status: providerState.primaryHttpStatus,
                backup_provider: "google_ai_studio",
                backup_model: geminiModel,
                backup_status: backupStatus,
                fallback_reason: providerState.fallbackReason
              }
            }
          );
        }

        throw new UpstreamAiError(
          "Both primary Cloudflare AI and backup Google AI Studio providers are unavailable",
          {
            status: 502,
            upstreamStatus: backupStatus,
            code: "ALL_PROVIDERS_FAILED",
            provider: "google_ai_studio",
            bothProvidersFailed: true,
            details: {
              primary_provider: "cloudflare",
              primary_status: providerState.primaryHttpStatus,
              backup_provider: "google_ai_studio",
              backup_model: geminiModel,
              backup_status: backupStatus,
              backup_code: geminiError?.code || null,
              fallback_reason: providerState.fallbackReason
            }
          }
        );
      }
    }
  };
}
