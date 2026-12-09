import { sha256Hex } from "../cache.js";
import { normalizeProfileId } from "../preferenceStore.js";
import { coerceOptionalString } from "../utils.js";
import {
  AUTHORIZATION_STATUS,
  CONNECTION_STATUS,
  DATA_ACCESS_STATUS,
  getAllProviderDefinitions,
  getProviderDefinition,
  normalizeProviderId
} from "./providerRegistry.js";

const DEFAULT_SESSION_TTL_MS = 30 * 24 * 60 * 60 * 1000; // 30 days browser session check reminder
const PENDING_STATE_TTL_MS = 15 * 60 * 1000; // 15 minutes for CSRF/OAuth state
const KV_ACCOUNT_TTL_SECONDS = 90 * 24 * 60 * 60;
const KV_AUTH_TTL_SECONDS = 365 * 24 * 60 * 60;

function base64UrlEncode(bytes) {
  let binary = "";
  const arr = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  for (let i = 0; i < arr.length; i++) {
    binary += String.fromCharCode(arr[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function base64UrlDecode(str) {
  const padded = String(str || "").replace(/-/g, "+").replace(/_/g, "/");
  const padLen = (4 - (padded.length % 4)) % 4;
  const binary = atob(padded + "=".repeat(padLen));
  const out = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    out[i] = binary.charCodeAt(i);
  }
  return out;
}

function constantTimeEqual(a, b) {
  const sa = String(a || "");
  const sb = String(b || "");
  if (sa.length !== sb.length) return false;
  let diff = 0;
  for (let i = 0; i < sa.length; i++) {
    diff |= sa.charCodeAt(i) ^ sb.charCodeAt(i);
  }
  return diff === 0;
}

async function deriveAesKey(secretMaterial) {
  const keyText = coerceOptionalString(secretMaterial);
  if (!keyText || keyText.length < 16) {
    throw new Error("ACCOUNT_TOKEN_ENCRYPTION_KEY is not configured or too short");
  }
  const encoded = new TextEncoder().encode(keyText);
  const digest = await crypto.subtle.digest("SHA-256", encoded);
  return crypto.subtle.importKey("raw", digest, { name: "AES-GCM" }, false, [
    "encrypt",
    "decrypt"
  ]);
}

export async function encryptAccountTokenPayload(payloadObj, encryptionSecret) {
  const key = await deriveAesKey(encryptionSecret);
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const plaintext = new TextEncoder().encode(JSON.stringify(payloadObj));
  const ciphertext = await crypto.subtle.encrypt({ name: "AES-GCM", iv }, key, plaintext);
  return `v1.${base64UrlEncode(iv)}.${base64UrlEncode(ciphertext)}`;
}

export async function decryptAccountTokenPayload(encryptedString, encryptionSecret) {
  const parts = String(encryptedString || "").split(".");
  if (parts.length !== 3 || parts[0] !== "v1") {
    throw new Error("Invalid encrypted token format");
  }
  const key = await deriveAesKey(encryptionSecret);
  const iv = base64UrlDecode(parts[1]);
  const ciphertext = base64UrlDecode(parts[2]);
  const plaintext = await crypto.subtle.decrypt({ name: "AES-GCM", iv }, key, ciphertext);
  return JSON.parse(new TextDecoder().decode(plaintext));
}

export async function computePkceChallengeS256(codeVerifier) {
  const bytes = new TextEncoder().encode(String(codeVerifier || ""));
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return base64UrlEncode(digest);
}

export async function verifyPkceS256(codeVerifier, expectedChallenge) {
  const verifier = coerceOptionalString(codeVerifier);
  const expected = coerceOptionalString(expectedChallenge);
  if (!verifier || verifier.length < 43 || verifier.length > 128 || !expected) {
    return false;
  }
  const computed = await computePkceChallengeS256(verifier);
  return constantTimeEqual(computed, expected);
}

export function createAccountConnectionStore({
  kv = null,
  env = {},
  nowProvider = () => new Date()
} = {}) {
  const memoryStore = new Map();

  async function readJson(key) {
    if (kv && typeof kv.get === "function") {
      const val = await kv.get(key, { type: "json" });
      if (val !== null && val !== undefined) return val;
    }
    const raw = memoryStore.get(key);
    return raw ? JSON.parse(raw) : null;
  }

  async function writeJson(key, value, expirationTtl) {
    const serialized = JSON.stringify(value);
    memoryStore.set(key, serialized);
    if (kv && typeof kv.put === "function") {
      await kv.put(key, serialized, { expirationTtl });
    }
  }

  async function deleteKey(key) {
    memoryStore.delete(key);
    if (kv && typeof kv.delete === "function") {
      await kv.delete(key);
    }
  }

  function authKey(profileId) {
    return `acct_auth:${normalizeProfileId(profileId)}`;
  }

  function accountKey(profileId, providerId) {
    return `acct:${normalizeProfileId(profileId)}:${providerId}`;
  }

  function oauthTokenKey(profileId, providerId) {
    return `oauth_tok:${normalizeProfileId(profileId)}:${providerId}`;
  }

  /**
   * Authenticates per-user profile ownership using X-LoveBot-Profile-Id + X-LoveBot-Device-Secret.
   * Binds SHA-256 token hash on first authenticated request for that UUID profile; rejects mismatches.
   */
  async function authenticateUser(rawProfileId, rawDeviceSecret) {
    const profileId = normalizeProfileId(rawProfileId);
    const secret = coerceOptionalString(rawDeviceSecret);
    if (!profileId || profileId === "default") {
      return {
        ok: false,
        status: 401,
        error: "INVALID_PROFILE_ID",
        message: "A valid non-default profile ID is required for account connections."
      };
    }
    if (!secret || secret.length < 16) {
      return {
        ok: false,
        status: 401,
        error: "MISSING_DEVICE_SECRET",
        message: "Missing or invalid X-LoveBot-Device-Secret authentication header."
      };
    }

    const tokenHash = await sha256Hex(`${profileId}:${secret}`);
    const existing = await readJson(authKey(profileId));
    if (!existing) {
      await writeJson(
        authKey(profileId),
        {
          tokenHash,
          createdAt: nowProvider().toISOString()
        },
        KV_AUTH_TTL_SECONDS
      );
      return { ok: true, profileId, registered: true };
    }

    if (!constantTimeEqual(existing.tokenHash, tokenHash)) {
      return {
        ok: false,
        status: 403,
        error: "UNAUTHORIZED_PROFILE",
        message: "Device authentication token does not match this profile."
      };
    }

    return { ok: true, profileId, registered: false };
  }

  async function getSanitizedAccountState(profileId, providerId) {
    const def = getProviderDefinition(providerId, env);
    if (!def) return null;

    const record = await readJson(accountKey(profileId, def.provider));
    const nowMs = nowProvider().getTime();
    const nowIso = nowProvider().toISOString();

    if (!record) {
      return {
        ...def,
        connectionStatus: CONNECTION_STATUS.NOT_CONNECTED,
        connectedAt: null,
        lastCheckedAt: null,
        expiresAt: null,
        lastError: null
      };
    }

    let connectionStatus = record.connectionStatus || CONNECTION_STATUS.NOT_CONNECTED;
    if (
      connectionStatus === CONNECTION_STATUS.LOGIN_COMPLETED &&
      record.expiresAt &&
      Date.parse(record.expiresAt) <= nowMs
    ) {
      connectionStatus = CONNECTION_STATUS.SESSION_EXPIRED;
      await writeJson(
        accountKey(profileId, def.provider),
        {
          ...record,
          connectionStatus: CONNECTION_STATUS.SESSION_EXPIRED,
          lastCheckedAt: nowIso
        },
        KV_ACCOUNT_TTL_SECONDS
      );
    } else if (
      connectionStatus === CONNECTION_STATUS.LOGIN_IN_PROGRESS &&
      record.pendingExpiresAt &&
      Date.parse(record.pendingExpiresAt) <= nowMs
    ) {
      connectionStatus = CONNECTION_STATUS.NOT_CONNECTED;
    }

    // Never allow LOGIN_COMPLETED to falsely imply API_ACCESS_AVAILABLE when no official API exists
    const dataAccessStatus = def.capabilities.officialApiSupported
      ? DATA_ACCESS_STATUS.API_ACCESS_AVAILABLE
      : DATA_ACCESS_STATUS.API_ACCESS_NOT_AVAILABLE;

    const authorizationStatus = def.capabilities.oauthSupported && record.hasEncryptedOAuthToken
      ? AUTHORIZATION_STATUS.AUTHORIZATION_SUPPORTED
      : def.authorizationStatus;

    return {
      ...def,
      authorizationStatus,
      dataAccessStatus,
      connectionStatus,
      connectedAt: record.connectedAt || null,
      lastCheckedAt: record.lastCheckedAt || null,
      expiresAt: record.expiresAt || null,
      lastError: record.lastError || null
    };
  }

  async function listAccounts(profileId) {
    const defs = getAllProviderDefinitions(env);
    const providers = await Promise.all(
      defs.map((d) => getSanitizedAccountState(profileId, d.provider))
    );
    const connectedCount = providers.filter(
      (p) => p.connectionStatus === CONNECTION_STATUS.LOGIN_COMPLETED
    ).length;
    const apiAvailableCount = providers.filter(
      (p) => p.dataAccessStatus === DATA_ACCESS_STATUS.API_ACCESS_AVAILABLE
    ).length;
    return {
      ok: true,
      profileId: normalizeProfileId(profileId),
      checkedAt: nowProvider().toISOString(),
      summary: {
        totalProviders: providers.length,
        connectedCount,
        apiAvailableCount
      },
      providers
    };
  }

  async function startConnect(profileId, rawProviderId, { state, codeChallenge } = {}) {
    const providerId = normalizeProviderId(rawProviderId);
    const def = getProviderDefinition(providerId, env);
    if (!def) {
      return { ok: false, status: 400, error: "UNKNOWN_PROVIDER", message: "Unsupported provider." };
    }

    const now = nowProvider();
    const cleanState = coerceOptionalString(state) || base64UrlEncode(crypto.getRandomValues(new Uint8Array(18)));
    const record = {
      provider: providerId,
      connectionStatus: CONNECTION_STATUS.LOGIN_IN_PROGRESS,
      loginMethod: def.loginMethod,
      pendingState: cleanState,
      pendingCodeChallenge: coerceOptionalString(codeChallenge) || null,
      pendingExpiresAt: new Date(now.getTime() + PENDING_STATE_TTL_MS).toISOString(),
      connectedAt: null,
      lastCheckedAt: now.toISOString(),
      expiresAt: null,
      hasEncryptedOAuthToken: false,
      lastError: null
    };

    await writeJson(accountKey(profileId, providerId), record, KV_ACCOUNT_TTL_SECONDS);
    return {
      ok: true,
      state: cleanState,
      account: await getSanitizedAccountState(profileId, providerId)
    };
  }

  async function completeConnect(
    profileId,
    rawProviderId,
    { state, verifiedLogin = true, errorMessage = "", sessionTtlMs = DEFAULT_SESSION_TTL_MS } = {}
  ) {
    const providerId = normalizeProviderId(rawProviderId);
    const def = getProviderDefinition(providerId, env);
    if (!def) {
      return { ok: false, status: 400, error: "UNKNOWN_PROVIDER", message: "Unsupported provider." };
    }

    const existing = await readJson(accountKey(profileId, providerId));
    const now = nowProvider();
    const cleanState = coerceOptionalString(state);

    if (existing?.pendingState && cleanState && !constantTimeEqual(existing.pendingState, cleanState)) {
      return {
        ok: false,
        status: 400,
        error: "STATE_MISMATCH",
        message: "Login state validation failed. Please start the connection again."
      };
    }

    if (!verifiedLogin) {
      const errorRecord = {
        provider: providerId,
        connectionStatus: CONNECTION_STATUS.CONNECTION_ERROR,
        loginMethod: def.loginMethod,
        connectedAt: existing?.connectedAt || null,
        lastCheckedAt: now.toISOString(),
        expiresAt: existing?.expiresAt || null,
        hasEncryptedOAuthToken: Boolean(existing?.hasEncryptedOAuthToken),
        lastError: coerceOptionalString(errorMessage) || "Login was cancelled or could not be verified."
      };
      await writeJson(accountKey(profileId, providerId), errorRecord, KV_ACCOUNT_TTL_SECONDS);
      return {
        ok: true,
        account: await getSanitizedAccountState(profileId, providerId)
      };
    }

    const expiresAt = new Date(now.getTime() + Math.max(60_000, sessionTtlMs)).toISOString();
    const completedRecord = {
      provider: providerId,
      connectionStatus: CONNECTION_STATUS.LOGIN_COMPLETED,
      loginMethod: def.loginMethod,
      connectedAt: now.toISOString(),
      lastCheckedAt: now.toISOString(),
      expiresAt,
      hasEncryptedOAuthToken: Boolean(existing?.hasEncryptedOAuthToken),
      lastError: null
    };

    await writeJson(accountKey(profileId, providerId), completedRecord, KV_ACCOUNT_TTL_SECONDS);
    return {
      ok: true,
      account: await getSanitizedAccountState(profileId, providerId)
    };
  }

  async function markSessionExpired(profileId, rawProviderId, reason = "Session expired; please sign in again.") {
    const providerId = normalizeProviderId(rawProviderId);
    const def = getProviderDefinition(providerId, env);
    if (!def) {
      return { ok: false, status: 400, error: "UNKNOWN_PROVIDER", message: "Unsupported provider." };
    }
    const existing = await readJson(accountKey(profileId, providerId));
    const nowIso = nowProvider().toISOString();
    await writeJson(
      accountKey(profileId, providerId),
      {
        provider: providerId,
        connectionStatus: CONNECTION_STATUS.SESSION_EXPIRED,
        loginMethod: def.loginMethod,
        connectedAt: existing?.connectedAt || null,
        lastCheckedAt: nowIso,
        expiresAt: nowIso,
        hasEncryptedOAuthToken: false,
        lastError: reason
      },
      KV_ACCOUNT_TTL_SECONDS
    );
    await deleteKey(oauthTokenKey(profileId, providerId));
    return {
      ok: true,
      account: await getSanitizedAccountState(profileId, providerId)
    };
  }

  async function disconnectAccount(profileId, rawProviderId) {
    const providerId = normalizeProviderId(rawProviderId);
    const def = getProviderDefinition(providerId, env);
    if (!def) {
      return { ok: false, status: 400, error: "UNKNOWN_PROVIDER", message: "Unsupported provider." };
    }
    await Promise.all([
      deleteKey(accountKey(profileId, providerId)),
      deleteKey(oauthTokenKey(profileId, providerId))
    ]);
    return {
      ok: true,
      account: await getSanitizedAccountState(profileId, providerId)
    };
  }

  /**
   * Stores an official OAuth token payload encrypted server-side with AES-256-GCM.
   * Never returns plaintext tokens to Android.
   */
  async function storeEncryptedOAuthToken(
    profileId,
    rawProviderId,
    { accessToken, refreshToken = null, expiresInSeconds = 3600, scope = "" }
  ) {
    const providerId = normalizeProviderId(rawProviderId);
    const def = getProviderDefinition(providerId, env);
    if (!def) {
      return { ok: false, status: 400, error: "UNKNOWN_PROVIDER", message: "Unsupported provider." };
    }
    if (!def.capabilities.oauthSupported) {
      return {
        ok: false,
        status: 400,
        error: "OAUTH_NOT_SUPPORTED",
        message: `${def.name} does not support consumer OAuth authorization.`
      };
    }
    const encryptionKey = coerceOptionalString(env?.ACCOUNT_TOKEN_ENCRYPTION_KEY);
    if (!encryptionKey || encryptionKey.length < 16) {
      return {
        ok: false,
        status: 500,
        error: "ENCRYPTION_KEY_MISSING",
        message: "Worker secret ACCOUNT_TOKEN_ENCRYPTION_KEY is required to store OAuth tokens."
      };
    }

    const now = nowProvider();
    const expiresAt = new Date(now.getTime() + Number(expiresInSeconds || 3600) * 1000).toISOString();
    const cipherEnvelope = await encryptAccountTokenPayload(
      {
        provider: providerId,
        accessToken: String(accessToken),
        refreshToken: refreshToken ? String(refreshToken) : null,
        scope: coerceOptionalString(scope),
        issuedAt: now.toISOString(),
        expiresAt
      },
      encryptionKey
    );

    await writeJson(
      oauthTokenKey(profileId, providerId),
      { encrypted: cipherEnvelope, expiresAt },
      Math.max(300, Number(expiresInSeconds || 3600))
    );

    await writeJson(
      accountKey(profileId, providerId),
      {
        provider: providerId,
        connectionStatus: CONNECTION_STATUS.LOGIN_COMPLETED,
        loginMethod: def.loginMethod,
        connectedAt: now.toISOString(),
        lastCheckedAt: now.toISOString(),
        expiresAt,
        hasEncryptedOAuthToken: true,
        lastError: null
      },
      KV_ACCOUNT_TTL_SECONDS
    );

    return {
      ok: true,
      account: await getSanitizedAccountState(profileId, providerId)
    };
  }

  async function readServerSideOAuthToken(profileId, rawProviderId) {
    const providerId = normalizeProviderId(rawProviderId);
    const encryptionKey = coerceOptionalString(env?.ACCOUNT_TOKEN_ENCRYPTION_KEY);
    if (!providerId || !encryptionKey) return null;
    const stored = await readJson(oauthTokenKey(profileId, providerId));
    if (!stored?.encrypted) return null;
    if (stored.expiresAt && Date.parse(stored.expiresAt) <= nowProvider().getTime()) {
      await markSessionExpired(profileId, providerId, "OAuth token expired");
      return null;
    }
    return decryptAccountTokenPayload(stored.encrypted, encryptionKey);
  }

  async function handleOAuthCallback(
    profileId,
    { provider: rawProviderId, code, state, redirectUri, codeVerifier, fetchImpl = fetch }
  ) {
    const providerId = normalizeProviderId(rawProviderId);
    const def = getProviderDefinition(providerId, env);
    if (!def) {
      return { ok: false, status: 400, error: "UNKNOWN_PROVIDER", message: "Unsupported provider." };
    }
    if (!def.capabilities.oauthSupported) {
      return {
        ok: false,
        status: 400,
        error: "AUTHORIZATION_NOT_SUPPORTED",
        message: `${def.name} does not support consumer OAuth 2.0 authorization.`
      };
    }

    const existing = await readJson(accountKey(profileId, providerId));
    if (!existing?.pendingState || !constantTimeEqual(existing.pendingState, coerceOptionalString(state))) {
      return { ok: false, status: 400, error: "INVALID_STATE", message: "OAuth state mismatch." };
    }
    if (existing.pendingCodeChallenge) {
      const pkceOk = await verifyPkceS256(codeVerifier, existing.pendingCodeChallenge);
      if (!pkceOk) {
        return { ok: false, status: 400, error: "INVALID_PKCE", message: "PKCE verification failed." };
      }
    }

    const allowedRedirect =
      coerceOptionalString(env?.OAUTH_ALLOWED_REDIRECT_URI) || "lovebotconnect://account-callback";
    if (coerceOptionalString(redirectUri) !== allowedRedirect) {
      return {
        ok: false,
        status: 400,
        error: "INVALID_REDIRECT_URI",
        message: "Unregistered redirect URI."
      };
    }

    const tokenUrl = coerceOptionalString(env?.[`OAUTH_${providerId.toUpperCase()}_TOKEN_URL`]);
    const clientId = coerceOptionalString(env?.[`OAUTH_${providerId.toUpperCase()}_CLIENT_ID`]);
    const clientSecret = coerceOptionalString(env?.[`OAUTH_${providerId.toUpperCase()}_CLIENT_SECRET`]);
    if (!tokenUrl || !clientId) {
      return {
        ok: false,
        status: 400,
        error: "OAUTH_NOT_CONFIGURED",
        message: "OAuth token endpoint is not configured for this provider."
      };
    }

    const params = new URLSearchParams({
      grant_type: "authorization_code",
      code: coerceOptionalString(code),
      redirect_uri: allowedRedirect,
      client_id: clientId,
      ...(clientSecret ? { client_secret: clientSecret } : {}),
      ...(codeVerifier ? { code_verifier: coerceOptionalString(codeVerifier) } : {})
    });

    const res = await fetchImpl(tokenUrl, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded", Accept: "application/json" },
      body: params.toString()
    });
    if (!res.ok) {
      return {
        ok: false,
        status: 502,
        error: "OAUTH_EXCHANGE_FAILED",
        message: `Provider token exchange failed (HTTP ${res.status}).`
      };
    }
    const tokenJson = await res.json();
    if (!tokenJson?.access_token) {
      return {
        ok: false,
        status: 502,
        error: "OAUTH_TOKEN_MISSING",
        message: "Provider did not return an access token."
      };
    }

    return storeEncryptedOAuthToken(profileId, providerId, {
      accessToken: tokenJson.access_token,
      refreshToken: tokenJson.refresh_token || null,
      expiresInSeconds: tokenJson.expires_in || 3600,
      scope: tokenJson.scope || ""
    });
  }

  return {
    authenticateUser,
    listAccounts,
    getSanitizedAccountState,
    startConnect,
    completeConnect,
    markSessionExpired,
    disconnectAccount,
    storeEncryptedOAuthToken,
    readServerSideOAuthToken,
    handleOAuthCallback
  };
}
