import {
  fetchWithTimeout,
  redactSecrets,
  sanitizeToolArguments,
  UpstreamAiError
} from "./utils.js";

export const GEMINI_API_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models";
export const DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite";
export const GEMINI_REQUEST_TIMEOUT_MS = 28000;

const GEMINI_AUTH_PATTERN =
  /api\s*key\s*(?:not\s+valid|invalid|expired|missing|revoked)|API_KEY_INVALID|permission_denied|unauthenticated|unauthorized/i;

const GEMINI_TOOLS_UNSUPPORTED_PATTERN =
  /function\s*calling\s+is\s+not\s+(?:enabled|supported)|tool\s*(?:use|calling)\s+is\s+not\s+(?:enabled|supported)|developer\s+instruction\s+is\s+not\s+enabled/i;

export function resolveGeminiModel(env = {}) {
  const configured = typeof env?.GEMINI_MODEL === "string" ? env.GEMINI_MODEL.trim() : "";
  return configured || DEFAULT_GEMINI_MODEL;
}

function toGeminiSchema(schema) {
  if (!schema || typeof schema !== "object") {
    return { type: "OBJECT", properties: {} };
  }

  const out = {};
  if (typeof schema.type === "string" && schema.type.trim()) {
    out.type = schema.type.trim().toUpperCase();
  }
  if (typeof schema.description === "string" && schema.description.trim()) {
    out.description = schema.description.trim();
  }
  if (Array.isArray(schema.enum) && schema.enum.length > 0) {
    out.enum = schema.enum;
  }
  if (schema.nullable === true) {
    out.nullable = true;
  }
  if (schema.properties && typeof schema.properties === "object") {
    out.properties = {};
    for (const [key, propSchema] of Object.entries(schema.properties)) {
      out.properties[key] = toGeminiSchema(propSchema);
    }
  }
  if (schema.items && typeof schema.items === "object") {
    out.items = toGeminiSchema(schema.items);
  }
  if (Array.isArray(schema.required) && schema.required.length > 0) {
    out.required = schema.required.filter((r) => typeof r === "string" && r.trim());
  }
  return out;
}

export function convertToolsToGeminiDeclarations(tools = []) {
  if (!Array.isArray(tools) || tools.length === 0) {
    return [];
  }

  const declarations = [];
  for (const item of tools) {
    const fn = item?.function && typeof item.function === "object" ? item.function : item;
    if (!fn || typeof fn.name !== "string" || !fn.name.trim()) continue;
    declarations.push({
      name: fn.name.trim(),
      description: typeof fn.description === "string" ? fn.description : "",
      parameters: toGeminiSchema(fn.parameters)
    });
  }
  return declarations;
}

function parseJsonObjectForGemini(rawContent) {
  if (rawContent && typeof rawContent === "object" && !Array.isArray(rawContent)) {
    return rawContent;
  }
  if (typeof rawContent !== "string") {
    return { result: rawContent ?? null };
  }
  const trimmed = rawContent.trim();
  if (!trimmed) {
    return { result: "" };
  }
  try {
    const parsed = JSON.parse(trimmed);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return parsed;
    }
    return { result: parsed };
  } catch {
    return { result: trimmed };
  }
}

function parseToolCallArgsForGemini(rawArgs) {
  if (rawArgs && typeof rawArgs === "object" && !Array.isArray(rawArgs)) {
    return rawArgs;
  }
  if (typeof rawArgs === "string") {
    try {
      const parsed = JSON.parse(rawArgs);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
        return parsed;
      }
    } catch {
      return {};
    }
  }
  return {};
}

export function buildGeminiRequestPayload({
  messages = [],
  tools = [],
  temperature = undefined,
  maxTokens = null
} = {}) {
  const systemParts = [];
  const contents = [];
  const callIdToGeminiId = new Map();
  let i = 0;

  while (i < messages.length) {
    const msg = messages[i];
    if (!msg || typeof msg !== "object") {
      i++;
      continue;
    }

    if (msg.role === "system") {
      const sysText = typeof msg.content === "string" ? msg.content.trim() : "";
      if (sysText) {
        systemParts.push({ text: sysText });
      }
      i++;
      continue;
    }

    if (msg.role === "user") {
      const userText = typeof msg.content === "string" ? msg.content : String(msg.content ?? "");
      contents.push({
        role: "user",
        parts: [{ text: userText }]
      });
      i++;
      continue;
    }

    if (msg.role === "assistant") {
      if (Array.isArray(msg.tool_calls) && msg.tool_calls.length > 0) {
        const parts = [];
        for (const tc of msg.tool_calls) {
          const fnName = tc?.function?.name || tc?.name;
          if (!fnName) continue;
          if (tc.id && tc.providerCallId) {
            callIdToGeminiId.set(tc.id, tc.providerCallId);
          }
          const part = {
            functionCall: {
              name: fnName,
              args: parseToolCallArgsForGemini(tc?.function?.arguments ?? tc?.arguments),
              ...(tc.providerCallId ? { id: tc.providerCallId } : {})
            },
            // Cross-provider handoff (e.g. CF Gemma 4 -> Gemini) lacks a Gemini thoughtSignature.
            thoughtSignature: tc.thoughtSignature || "skip_thought_signature_validator"
          };
          parts.push(part);
        }
        if (parts.length > 0) {
          contents.push({ role: "model", parts });
        }
      } else {
        const text = typeof msg.content === "string" ? msg.content : String(msg.content ?? "");
        contents.push({
          role: "model",
          parts: [{ text }]
        });
      }
      i++;
      continue;
    }

    if (msg.role === "tool") {
      const responseParts = [];
      while (i < messages.length && messages[i]?.role === "tool") {
        const toolMsg = messages[i];
        const geminiId = toolMsg.tool_call_id ? callIdToGeminiId.get(toolMsg.tool_call_id) : null;
        responseParts.push({
          functionResponse: {
            name: toolMsg.name || "tool",
            response: parseJsonObjectForGemini(toolMsg.content),
            ...(geminiId ? { id: geminiId } : {})
          }
        });
        i++;
      }
      if (responseParts.length > 0) {
        contents.push({ role: "user", parts: responseParts });
      }
      continue;
    }

    i++;
  }

  const payload = {
    contents
  };

  if (systemParts.length > 0) {
    payload.systemInstruction = { parts: systemParts };
  }

  const hasFunctionResponse = contents.some((c) =>
    Array.isArray(c?.parts) && c.parts.some((p) => Boolean(p?.functionResponse))
  );
  const FORCE_FIRST_TURN_TOOL_NAMES = new Set([
    "chooseTool",
    "webSearch",
    "convertCurrency",
    "getPublicHolidays",
    "getWordDefinition",
    "getCurrentDateTime",
    "getWeather",
    "getGoldPrice",
    "getStockQuote"
  ]);

  const functionDeclarations = convertToolsToGeminiDeclarations(tools);
  if (functionDeclarations.length > 0) {
    payload.tools = [{ functionDeclarations }];
    if (functionDeclarations.length === 1 && functionDeclarations[0].name === "chooseTool") {
      payload.toolConfig = {
        functionCallingConfig: {
          mode: "ANY",
          allowedFunctionNames: ["chooseTool"]
        }
      };
    } else if (
      !hasFunctionResponse &&
      ((functionDeclarations.length === 1 &&
        FORCE_FIRST_TURN_TOOL_NAMES.has(functionDeclarations[0].name)) ||
        functionDeclarations.some((d) => d.name === "webSearch"))
    ) {
      payload.toolConfig = {
        functionCallingConfig: {
          mode: "ANY",
          allowedFunctionNames: functionDeclarations.map((d) => d.name)
        }
      };
    }
  }

  const generationConfig = {};
  if (typeof maxTokens === "number" && Number.isFinite(maxTokens) && maxTokens > 0) {
    generationConfig.maxOutputTokens = Math.round(maxTokens);
  }
  if (typeof temperature === "number" && Number.isFinite(temperature)) {
    generationConfig.temperature = temperature;
  }
  if (Object.keys(generationConfig).length > 0) {
    payload.generationConfig = generationConfig;
  }

  return payload;
}

export function normalizeGeminiResponse(data) {
  if (!data || typeof data !== "object") {
    throw new UpstreamAiError("Google AI Studio returned an invalid response", {
      status: 502,
      code: "INVALID_RESPONSE",
      provider: "google_ai_studio"
    });
  }

  const blockReason = data?.promptFeedback?.blockReason;
  if (blockReason && (!Array.isArray(data.candidates) || data.candidates.length === 0)) {
    throw new UpstreamAiError(`Google AI Studio blocked the prompt (${blockReason})`, {
      status: 502,
      code: "CONTENT_BLOCKED",
      details: { provider: "google_ai_studio", blockReason },
      provider: "google_ai_studio"
    });
  }

  const candidate = Array.isArray(data.candidates) ? data.candidates[0] : null;
  const parts = Array.isArray(candidate?.content?.parts) ? candidate.content.parts : null;
  if (!candidate || !parts) {
    throw new UpstreamAiError("Google AI Studio returned no response candidates", {
      status: 502,
      code: "INVALID_RESPONSE",
      details: {
        provider: "google_ai_studio",
        finishReason: candidate?.finishReason || null
      },
      provider: "google_ai_studio"
    });
  }

  const textChunks = [];
  const toolCalls = [];

  for (const part of parts) {
    if (!part || typeof part !== "object") continue;
    if (part.thought === true) {
      continue;
    }
    if (typeof part.text === "string" && part.text.length > 0) {
      textChunks.push(part.text);
    }
    if (part.functionCall && typeof part.functionCall.name === "string" && part.functionCall.name.trim()) {
      toolCalls.push({
        name: part.functionCall.name.trim(),
        arguments: sanitizeToolArguments(part.functionCall.args),
        ...(typeof part.thoughtSignature === "string" && part.thoughtSignature
          ? { thoughtSignature: part.thoughtSignature }
          : {}),
        ...(typeof part.functionCall.id === "string" && part.functionCall.id
          ? { id: part.functionCall.id }
          : {})
      });
    }
  }

  const responseText = textChunks.join("").trim();
  if (!responseText && toolCalls.length === 0) {
    throw new UpstreamAiError("Google AI Studio returned an empty response", {
      status: 502,
      code: "EMPTY_RESPONSE",
      details: {
        provider: "google_ai_studio",
        finishReason: candidate.finishReason || null
      },
      provider: "google_ai_studio"
    });
  }

  return {
    response: responseText,
    tool_calls: toolCalls,
    raw: data
  };
}

function classifyGeminiHttpError(status, data, model, env) {
  const apiErr = data?.error && typeof data.error === "object" ? data.error : null;
  const rawMessage = typeof apiErr?.message === "string" ? apiErr.message : "";
  const safeMessage = redactSecrets(rawMessage, env);
  const apiStatus = typeof apiErr?.status === "string" ? apiErr.status : "";
  const detailsText = apiErr?.details ? redactSecrets(JSON.stringify(apiErr.details), env) : "";
  const combined = `${apiStatus} ${safeMessage} ${detailsText}`;

  const isAuth =
    status === 401 || status === 403 || GEMINI_AUTH_PATTERN.test(combined);
  const isQuota =
    status === 429 ||
    apiStatus === "RESOURCE_EXHAUSTED" ||
    /quota|rate\s*limit|resource_exhausted/i.test(combined);
  const isToolsUnsupported =
    status === 400 && !isAuth && GEMINI_TOOLS_UNSUPPORTED_PATTERN.test(combined);

  if (isAuth) {
    return new UpstreamAiError("Google AI Studio authentication failed", {
      status: 502,
      upstreamStatus: status,
      code: "AUTH_ERROR",
      provider: "google_ai_studio",
      backupAuthError: true,
      details: {
        provider: "google_ai_studio",
        model,
        upstream_status: status,
        api_status: apiStatus || null
      }
    });
  }

  if (isToolsUnsupported) {
    return new UpstreamAiError(
      `Configured backup model '${model}' does not support tool calling`,
      {
        status: 502,
        upstreamStatus: status,
        code: "BACKUP_TOOLS_UNSUPPORTED",
        provider: "google_ai_studio",
        backupToolsUnsupported: true,
        details: {
          provider: "google_ai_studio",
          model,
          upstream_status: status,
          message: safeMessage || null
        }
      }
    );
  }

  if (isQuota) {
    return new UpstreamAiError("Google AI Studio rate limit or quota exceeded", {
      status: 502,
      upstreamStatus: status,
      code: "QUOTA_EXCEEDED",
      isQuotaError: true,
      provider: "google_ai_studio",
      details: {
        provider: "google_ai_studio",
        model,
        upstream_status: status,
        api_status: apiStatus || null
      }
    });
  }

  return new UpstreamAiError("Google AI Studio request failed", {
    status: 502,
    upstreamStatus: status,
    code: status >= 500 ? "UPSTREAM_AI_ERROR" : "BAD_REQUEST",
    provider: "google_ai_studio",
    details: {
      provider: "google_ai_studio",
      model,
      upstream_status: status,
      api_status: apiStatus || null,
      ...(safeMessage ? { message: safeMessage.slice(0, 200) } : {})
    }
  });
}

export async function callGeminiGenerateContent({
  apiKey,
  model = DEFAULT_GEMINI_MODEL,
  messages = [],
  tools = [],
  temperature = undefined,
  maxTokens = null,
  fetchImpl = fetch,
  timeoutMs = GEMINI_REQUEST_TIMEOUT_MS,
  env = {}
} = {}) {
  const trimmedKey = typeof apiKey === "string" ? apiKey.trim() : "";
  if (!trimmedKey) {
    throw new UpstreamAiError("Google AI Studio API key is not configured", {
      status: 500,
      code: "CONFIG_ERROR",
      provider: "google_ai_studio"
    });
  }

  const endpoint = `${GEMINI_API_BASE_URL}/${encodeURIComponent(model)}:generateContent`;
  const payload = buildGeminiRequestPayload({
    messages,
    tools,
    temperature,
    maxTokens
  });

  const MAX_TRANSIENT_ATTEMPTS = 3;
  let lastError = null;

  for (let attempt = 1; attempt <= MAX_TRANSIENT_ATTEMPTS; attempt++) {
    let response;
    try {
      response = await fetchWithTimeout(
        endpoint,
        {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "x-goog-api-key": trimmedKey
          },
          body: JSON.stringify(payload)
        },
        timeoutMs,
        fetchImpl
      );
    } catch (error) {
      const isTimeout = error?.name === "TimeoutError";
      lastError = new UpstreamAiError(
        `Google AI Studio ${isTimeout ? "request timed out" : "network request failed"}`,
        {
          status: 502,
          code: isTimeout ? "TIMEOUT_ERROR" : "NETWORK_ERROR",
          provider: "google_ai_studio",
          details: {
            provider: "google_ai_studio",
            model,
            reason: redactSecrets(error?.message || "Network error", env)
          }
        }
      );
      if (!isTimeout && attempt < MAX_TRANSIENT_ATTEMPTS) {
        await new Promise((r) => setTimeout(r, attempt * 450));
        continue;
      }
      throw lastError;
    }

    const data = await response.json().catch(() => null);
    if (!response.ok) {
      lastError = classifyGeminiHttpError(response.status, data, model, env);
      // Never retry quota exhaustion: Gemini is primary and Gemma is the
      // quota fallback, so fail fast to the backup provider instead of
      // burning ~1.5s on retries that cannot succeed within the quota window.
      const isTransientRetryable =
        response.status >= 500 &&
        response.status <= 599 &&
        lastError.code !== "QUOTA_EXCEEDED" &&
        attempt < MAX_TRANSIENT_ATTEMPTS;
      if (isTransientRetryable) {
        await new Promise((r) => setTimeout(r, attempt * 500));
        continue;
      }
      throw lastError;
    }

    const normalized = normalizeGeminiResponse(data);
    return {
      normalized,
      httpStatus: response.status
    };
  }

  throw lastError;
}

export async function parseSseEventsFromStream(readableStream, onDataPayload) {
  if (!readableStream || typeof readableStream.getReader !== "function") {
    return;
  }
  const reader = readableStream.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let dataLines = [];

  const flushEvent = async () => {
    if (dataLines.length === 0) return;
    const rawData = dataLines.join("\n").trim();
    dataLines = [];
    if (!rawData || rawData === "[DONE]") return;
    await onDataPayload(rawData);
  };

  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) {
        buffer += decoder.decode();
        break;
      }
      buffer += decoder.decode(value, { stream: true });
      let newlineIdx;
      while ((newlineIdx = buffer.indexOf("\n")) !== -1) {
        const line = buffer.slice(0, newlineIdx).replace(/\r$/, "");
        buffer = buffer.slice(newlineIdx + 1);
        if (line === "") {
          await flushEvent();
        } else if (line.startsWith("data:")) {
          dataLines.push(line.slice(5).trimStart());
        }
      }
    }
    if (buffer.length > 0) {
      const trailing = buffer.replace(/\r$/, "");
      if (trailing.startsWith("data:")) {
        dataLines.push(trailing.slice(5).trimStart());
      }
    }
    await flushEvent();
  } finally {
    try {
      reader.releaseLock();
    } catch {
      // Ignore lock release failures
    }
  }
}

export async function callGeminiStreamGenerateContent({
  apiKey,
  model = DEFAULT_GEMINI_MODEL,
  messages = [],
  tools = [],
  temperature = undefined,
  maxTokens = null,
  fetchImpl = fetch,
  timeoutMs = GEMINI_REQUEST_TIMEOUT_MS,
  env = {},
  onDelta = null
} = {}) {
  const trimmedKey = typeof apiKey === "string" ? apiKey.trim() : "";
  if (!trimmedKey) {
    throw new UpstreamAiError("Google AI Studio API key is not configured", {
      status: 500,
      code: "CONFIG_ERROR",
      provider: "google_ai_studio"
    });
  }

  const endpoint = `${GEMINI_API_BASE_URL}/${encodeURIComponent(model)}:streamGenerateContent?alt=sse`;
  const payload = buildGeminiRequestPayload({
    messages,
    tools,
    temperature,
    maxTokens
  });

  let response;
  try {
    response = await fetchWithTimeout(
      endpoint,
      {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-goog-api-key": trimmedKey
        },
        body: JSON.stringify(payload)
      },
      timeoutMs,
      fetchImpl
    );
  } catch (error) {
    const isTimeout = error?.name === "TimeoutError";
    throw new UpstreamAiError(
      `Google AI Studio ${isTimeout ? "request timed out" : "network request failed"}`,
      {
        status: 502,
        code: isTimeout ? "TIMEOUT_ERROR" : "NETWORK_ERROR",
        provider: "google_ai_studio",
        details: {
          provider: "google_ai_studio",
          model,
          reason: redactSecrets(error?.message || "Network error", env)
        }
      }
    );
  }

  if (!response.ok) {
    const errData = await response.json().catch(() => null);
    throw classifyGeminiHttpError(response.status, errData, model, env);
  }

  const contentType = (response.headers?.get("Content-Type") || "").toLowerCase();
  if (!contentType.includes("text/event-stream") || !response.body) {
    const data = await response.json().catch(() => null);
    const normalized = normalizeGeminiResponse(data);
    if (normalized.tool_calls.length === 0 && normalized.response) {
      await onDelta?.(normalized.response);
    }
    return { normalized, httpStatus: response.status };
  }

  const textChunks = [];
  const toolCalls = [];
  let lastChunk = null;

  await parseSseEventsFromStream(response.body, async (rawData) => {
    let chunk;
    try {
      chunk = JSON.parse(rawData);
    } catch {
      return;
    }
    lastChunk = chunk;
    const candidate = Array.isArray(chunk?.candidates) ? chunk.candidates[0] : null;
    const parts = Array.isArray(candidate?.content?.parts) ? candidate.content.parts : [];
    for (const part of parts) {
      if (!part || typeof part !== "object" || part.thought === true) continue;
      if (typeof part.text === "string" && part.text.length > 0) {
        textChunks.push(part.text);
        if (toolCalls.length === 0) {
          await onDelta?.(part.text);
        }
      }
      if (part.functionCall && typeof part.functionCall.name === "string" && part.functionCall.name.trim()) {
        toolCalls.push({
          name: part.functionCall.name.trim(),
          arguments: sanitizeToolArguments(part.functionCall.args),
          ...(typeof part.thoughtSignature === "string" && part.thoughtSignature
            ? { thoughtSignature: part.thoughtSignature }
            : {}),
          ...(typeof part.functionCall.id === "string" && part.functionCall.id
            ? { id: part.functionCall.id }
            : {})
        });
      }
    }
  });

  const fullText = textChunks.join("").trim();
  if (!fullText && toolCalls.length === 0) {
    throw new UpstreamAiError("Google AI Studio returned an empty response", {
      status: 502,
      code: "EMPTY_RESPONSE",
      provider: "google_ai_studio"
    });
  }

  return {
    normalized: {
      response: fullText,
      tool_calls: toolCalls,
      raw: lastChunk
    },
    httpStatus: response.status
  };
}
