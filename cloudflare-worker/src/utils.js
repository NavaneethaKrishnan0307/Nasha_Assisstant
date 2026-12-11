export const DEFAULT_USER_AGENT = "LoveBotConnect/1.0 (https://nasha-ai.navaneethakrishnan0307.workers.dev/)";
export const DEFAULT_HTTP_TIMEOUT_MS = 8000;

export function coerceOptionalString(value) {
  if (value === null || value === undefined) return "";
  const str = String(value).trim();
  if (!str) return "";
  const lower = str.toLowerCase();
  if (lower === "null" || lower === "none" || lower === "undefined" || lower === "n/a") {
    return "";
  }
  return str;
}

export function coerceOptionalNumber(value) {
  if (value === null || value === undefined || value === "") return null;
  if (typeof value === "number") {
    return Number.isFinite(value) ? value : null;
  }
  const str = coerceOptionalString(value);
  if (!str) return null;
  const num = Number(str.replace(/,/g, ""));
  return Number.isFinite(num) ? num : null;
}

export class UpstreamAiError extends Error {
  constructor(
    message,
    {
      status = 502,
      details = null,
      code = null,
      upstreamStatus = null,
      isQuotaError = false,
      provider = null,
      bothProvidersFailed = false,
      backupAuthError = false,
      backupToolsUnsupported = false
    } = {}
  ) {
    super(message);
    this.name = "UpstreamAiError";
    this.status = status;
    this.details = details;
    this.code = code || (isQuotaError ? "QUOTA_EXCEEDED" : "UPSTREAM_AI_ERROR");
    this.upstreamStatus = upstreamStatus;
    this.isQuotaError = Boolean(isQuotaError);
    this.provider = provider;
    this.bothProvidersFailed = Boolean(bothProvidersFailed);
    this.backupAuthError = Boolean(backupAuthError);
    this.backupToolsUnsupported = Boolean(backupToolsUnsupported);
  }
}

export function sanitizeToolArguments(rawArgs) {
  let parsed = rawArgs;
  if (typeof rawArgs === "string") {
    const trimmed = rawArgs.trim();
    if (!trimmed) {
      return {};
    }
    try {
      parsed = JSON.parse(trimmed);
    } catch {
      return {};
    }
  }

  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return {};
  }

  const cleaned = {};
  for (const [key, value] of Object.entries(parsed)) {
    if (typeof value === "string") {
      const normalized = coerceOptionalString(value);
      if (normalized !== "") {
        cleaned[key] = normalized;
      }
    } else if (value !== null && value !== undefined) {
      cleaned[key] = value;
    }
  }
  return cleaned;
}

export function redactSecrets(input, env = {}) {
  let text = typeof input === "string" ? input : JSON.stringify(input ?? "");
  if (!text) return "";

  const candidates = [
    env?.GEMINI_API_KEY,
    env?.Nasha_Assistant,
    env?.APIFY_API_TOKEN,
    env?.APIFY_TOKEN,
    env?.AMAZON_CREDENTIAL_SECRET,
    env?.FLIPKART_AFFILIATE_TOKEN,
    env?.REDBUS_API_KEY,
    env?.REDBUS_CONSUMER_SECRET,
    env?.RAIL_API_KEY,
    env?.MOVIE_PROVIDER_API_KEY,
    env?.ZEPTO_API_KEY,
    env?.BLINKIT_API_KEY,
    env?.INSTAMART_API_KEY,
    env?.ZOMATO_PARTNER_API_KEY,
    env?.GOOGLE_PLACES_API_KEY,
    env?.ACCOUNT_TOKEN_ENCRYPTION_KEY,
    env?.AUDIO_RELAY_TOKEN_SECRET,
    env?.SUPABASE_SECRET_KEY,
    env?.SUPABASE_SERVICE_ROLE_KEY,
    env?.SUPABASE_PUBLISHABLE_KEY,
    env?.SUPABASE_DB_URL,
    env?.SUPABASE_ACCESS_TOKEN,
    env?.ADMIN_DASHBOARD_TOKEN
  ];
  for (const secret of candidates) {
    if (typeof secret === "string" && secret.trim().length >= 4) {
      text = text.split(secret.trim()).join("[REDACTED]");
    }
  }

  return text
    .replace(/AIza[0-9A-Za-z_-]{20,}/g, "[REDACTED_KEY]")
    .replace(/apify_api_[0-9A-Za-z_-]{16,}/g, "[REDACTED_APIFY_TOKEN]")
    .replace(/sb_secret_[0-9A-Za-z_-]{12,}/g, "[REDACTED_SUPABASE_SECRET]")
    .replace(/sbp_[0-9A-Za-z_-]{16,}/g, "[REDACTED_SUPABASE_TOKEN]")
    .replace(/postgresql:\/\/[^\s"']+/gi, "[REDACTED_DB_URL]")
    .replace(/(Bearer\s+)[A-Za-z0-9._-]+/gi, "$1[REDACTED]")
    .replace(/([?&](?:key|token|ticket|secret)=)[^&\s"']+/gi, "$1[REDACTED]")
    .replace(/("(?:access_token|refresh_token|code_verifier|client_secret|deviceSecret|deviceToken|wsTicket|receiverToken|transmitterToken|apifyToken|supabaseSecretKey)"\s*:\s*")[^"]+"/gi, '$1[REDACTED]"');
}

export async function fetchWithTimeout(
  url,
  options = {},
  timeoutMs = DEFAULT_HTTP_TIMEOUT_MS,
  fetchImpl = fetch
) {
  const controller = new AbortController();
  const timeoutId = setTimeout(() => {
    controller.abort(new Error(`Request timed out after ${timeoutMs}ms`));
  }, timeoutMs);

  const headers = new Headers(options.headers || {});
  if (!headers.has("User-Agent")) {
    headers.set("User-Agent", DEFAULT_USER_AGENT);
  }

  try {
    const response = await fetchImpl(url, {
      ...options,
      headers,
      signal: controller.signal
    });
    return response;
  } catch (error) {
    if (error?.name === "AbortError" || controller.signal.aborted) {
      const timeoutError = new Error(`Request timed out after ${timeoutMs}ms`);
      timeoutError.name = "TimeoutError";
      throw timeoutError;
    }
    throw error;
  } finally {
    clearTimeout(timeoutId);
  }
}

export async function fetchJsonWithTimeout(
  url,
  options = {},
  timeoutMs = DEFAULT_HTTP_TIMEOUT_MS,
  fetchImpl = fetch
) {
  const response = await fetchWithTimeout(url, options, timeoutMs, fetchImpl);
  if (!response.ok) {
    const bodyPreview = await response.text().catch(() => "");
    const httpError = new Error(
      `HTTP ${response.status} from ${url}${bodyPreview ? `: ${bodyPreview.slice(0, 160)}` : ""}`
    );
    httpError.status = response.status;
    throw httpError;
  }
  return response.json();
}

export function decodeHtmlEntities(input) {
  if (!input) return "";
  return String(input)
    .replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, "\"")
    .replace(/&#39;|&apos;/g, "'")
    .replace(/&nbsp;/g, " ")
    .replace(/&#(\d+);/g, (_, dec) => String.fromCharCode(Number(dec)))
    .replace(/&#x([0-9a-fA-F]+);/g, (_, hex) => String.fromCharCode(parseInt(hex, 16)));
}

/**
 * Strip internal model tokens and raw HTML from user-facing replies.
 * Handles Gemma channel tokens like `<|channel|>thought <channel|>`
 * and stray markup such as `<br>` so neither UI nor speech ever shows them.
 */
export function cleanReplyText(text) {
  return String(text || "")
    .replace(/<\|channel\|>\s*thought/gi, " ")
    .replace(/<\|[^|]*\|?>/g, " ")
    .replace(/<\/?channel[^>]*>/gi, " ")
    .replace(/<br\s*\/?>/gi, " ")
    .replace(/<[^>]+>/g, " ")
    .replace(/[ \t]+/g, " ")
    .replace(/\n{3,}/g, "\n\n")
    .trim();
}

export function stripMarkdownForVoice(text) {
  if (!text) return "";
  return String(text)
    // Remove any stray model control/tool tokens if emitted
    .replace(/<\|[^|>]*\|>?/g, " ")
    // Remove fenced code blocks while keeping inner plain text
    .replace(/```[a-zA-Z0-9_-]*\n?([\s\S]*?)```/g, "$1")
    // Convert markdown links [label](url) -> label
    .replace(/\[([^\]]+)\]\((?:https?:\/\/|mailto:)[^)]+\)/g, "$1")
    // Remove inline code backticks
    .replace(/`([^`]+)`/g, "$1")
    // Remove headings (#, ##, ###)
    .replace(/^\s{0,3}#{1,6}\s+/gm, "")
    // Remove blockquotes
    .replace(/^\s{0,3}>\s?/gm, "")
    // Remove bullet points and numbered list prefixes
    .replace(/^\s*[-*•+]\s+/gm, "")
    .replace(/^\s*\d+[.)]\s+/gm, "")
    // Remove bold/italic markers
    .replace(/\*\*([^*]+)\*\*/g, "$1")
    .replace(/__([^_]+)__/g, "$1")
    .replace(/(^|\s)\*([^*\n]+)\*(?=\s|[.,!?;:]|$)/g, "$1$2")
    .replace(/(^|\s)_([^_\n]+)_(?=\s|[.,!?;:]|$)/g, "$1$2")
    // Remove stray markdown asterisks
    .replace(/\*{2,}/g, "")
    // Collapse multiple newlines and spaces into clean spoken sentences
    .replace(/\r?\n+/g, " ")
    .replace(/\s{2,}/g, " ")
    .trim();
}
