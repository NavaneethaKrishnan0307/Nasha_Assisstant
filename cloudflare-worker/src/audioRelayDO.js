import { coerceOptionalString } from "./utils.js";

export const AUDIO_RELAY_CONSTANTS = {
  PAIRING_CODE_LENGTH: 6,
  PAIRING_TTL_MS: 10 * 60 * 1000, // 10 minutes
  WS_TICKET_TTL_SEC: 120, // Short-lived 2-minute ticket for WebSocket upgrade
  MAX_SESSION_DURATION_SEC: 2 * 60 * 60, // 2 hours per session
  DAILY_SESSION_QUOTA_SEC: 24 * 60 * 60, // 24 hours/day per device/profile
  MAX_DAILY_SESSIONS: 500,
  MAX_PACKET_BYTES: 32768, // 32 KB ceiling (48kHz 16-bit mono 200ms = 19,200 + 24 bytes)
  MAX_PACKETS_PER_SEC: 35, // Protects Durable Object message quota
  PAIR_ATTEMPTS_PER_MIN: 12,
  RECEIVER_ONLINE_WINDOW_MS: 45 * 1000,
  DEFAULT_SAMPLE_RATE: 48000,
  DEFAULT_CHANNELS: 1,
  DEFAULT_BITS_PER_SAMPLE: 16,
  DEFAULT_PACKET_MS: 100,
  MIN_PACKET_MS: 100,
  MAX_PACKET_MS: 200,
  LBRA_HEADER_SIZE: 24,
  LBRA_MAGIC: [0x4c, 0x42, 0x52, 0x41] // "LBRA"
};

const PAIRING_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"; // Excludes 0/O/1/I/L
const ALLOWED_SAMPLE_RATES = new Set([16000, 24000, 44100, 48000]);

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

export function constantTimeEqual(a, b) {
  const sa = String(a || "");
  const sb = String(b || "");
  if (sa.length !== sb.length) return false;
  let diff = 0;
  for (let i = 0; i < sa.length; i++) {
    diff |= sa.charCodeAt(i) ^ sb.charCodeAt(i);
  }
  return diff === 0;
}

export async function sha256HexString(input) {
  const bytes = new TextEncoder().encode(String(input || ""));
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

export function resolveRelaySigningSecret(env = {}) {
  const dedicated = coerceOptionalString(env?.AUDIO_RELAY_TOKEN_SECRET);
  if (dedicated && dedicated.length >= 16) return dedicated;
  const fallbackKey = coerceOptionalString(env?.ACCOUNT_TOKEN_ENCRYPTION_KEY);
  if (fallbackKey && fallbackKey.length >= 16) return fallbackKey;
  return "";
}

async function importHmacKey(secret) {
  const keyBytes = new TextEncoder().encode(secret);
  return crypto.subtle.importKey(
    "raw",
    keyBytes,
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign", "verify"]
  );
}

export async function signWsTicket(payload, secret) {
  if (!secret || secret.length < 16) {
    throw new Error("AUDIO_RELAY_TOKEN_SECRET is not configured or too short");
  }
  const headerB64 = base64UrlEncode(new TextEncoder().encode(JSON.stringify({ alg: "HS256", typ: "LBRAT" })));
  const bodyB64 = base64UrlEncode(new TextEncoder().encode(JSON.stringify(payload)));
  const signingInput = `${headerB64}.${bodyB64}`;
  const key = await importHmacKey(secret);
  const sig = await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(signingInput));
  return `${signingInput}.${base64UrlEncode(sig)}`;
}

export async function verifyWsTicket(token, secret, nowMs = Date.now()) {
  if (!secret || secret.length < 16) {
    return { ok: false, status: 500, error: "RELAY_SECRET_NOT_CONFIGURED", message: "Worker relay signing secret is not configured." };
  }
  const parts = String(token || "").trim().split(".");
  if (parts.length !== 3) {
    return { ok: false, status: 401, error: "INVALID_TICKET", message: "Malformed WebSocket ticket." };
  }
  try {
    const signingInput = `${parts[0]}.${parts[1]}`;
    const key = await importHmacKey(secret);
    const sigBytes = base64UrlDecode(parts[2]);
    const valid = await crypto.subtle.verify(
      "HMAC",
      key,
      sigBytes,
      new TextEncoder().encode(signingInput)
    );
    if (!valid) {
      return { ok: false, status: 401, error: "INVALID_TICKET_SIGNATURE", message: "Invalid WebSocket ticket signature." };
    }
    const payloadJson = JSON.parse(new TextDecoder().decode(base64UrlDecode(parts[1])));
    if (!payloadJson || typeof payloadJson !== "object") {
      return { ok: false, status: 401, error: "INVALID_TICKET_PAYLOAD", message: "Invalid ticket payload." };
    }
    if (!payloadJson.exp || nowMs >= Number(payloadJson.exp)) {
      return { ok: false, status: 401, error: "TICKET_EXPIRED", message: "WebSocket ticket has expired. Request a new session ticket." };
    }
    if (payloadJson.role !== "transmitter" && payloadJson.role !== "receiver") {
      return { ok: false, status: 403, error: "INVALID_TICKET_ROLE", message: "Unsupported WebSocket role." };
    }
    if (!payloadJson.sessionId || !payloadJson.deviceId || !payloadJson.profileId) {
      return { ok: false, status: 401, error: "INCOMPLETE_TICKET", message: "WebSocket ticket missing session claims." };
    }
    return { ok: true, claims: payloadJson };
  } catch {
    return { ok: false, status: 401, error: "INVALID_TICKET", message: "Unable to verify WebSocket ticket." };
  }
}

export function generatePairingCode(length = AUDIO_RELAY_CONSTANTS.PAIRING_CODE_LENGTH) {
  const bytes = crypto.getRandomValues(new Uint8Array(length));
  let out = "";
  for (let i = 0; i < length; i++) {
    out += PAIRING_ALPHABET[bytes[i] % PAIRING_ALPHABET.length];
  }
  return out;
}

export function generateSessionId() {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  return Array.from(bytes)
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

export function normalizePairingCode(raw) {
  return String(raw || "")
    .toUpperCase()
    .replace(/[^A-Z0-9]/g, "")
    .trim();
}

export function validateAudioConfig(raw = {}) {
  const rawRate = Number(raw?.sampleRate ?? AUDIO_RELAY_CONSTANTS.DEFAULT_SAMPLE_RATE);
  const sampleRate = ALLOWED_SAMPLE_RATES.has(rawRate)
    ? rawRate
    : AUDIO_RELAY_CONSTANTS.DEFAULT_SAMPLE_RATE;

  const rawChannels = Number(raw?.channels ?? AUDIO_RELAY_CONSTANTS.DEFAULT_CHANNELS);
  const channels = rawChannels === 1 ? 1 : 1; // Mono 16-bit PCM default for speaker efficiency

  const bitsPerSample = Number(raw?.bitsPerSample ?? AUDIO_RELAY_CONSTANTS.DEFAULT_BITS_PER_SAMPLE) === 16 ? 16 : 16;

  const rawPacketMs = Number(raw?.packetMs ?? AUDIO_RELAY_CONSTANTS.DEFAULT_PACKET_MS);
  const packetMs = Number.isFinite(rawPacketMs)
    ? Math.min(AUDIO_RELAY_CONSTANTS.MAX_PACKET_MS, Math.max(AUDIO_RELAY_CONSTANTS.MIN_PACKET_MS, Math.round(rawPacketMs)))
    : AUDIO_RELAY_CONSTANTS.DEFAULT_PACKET_MS;

  return {
    codec: "pcm_s16le",
    sampleRate,
    channels,
    bitsPerSample,
    packetMs,
    bitrateKbps: Math.round((sampleRate * channels * bitsPerSample) / 1000)
  };
}

export function isValidLbraPacket(bytes) {
  if (!(bytes instanceof Uint8Array)) return false;
  if (bytes.byteLength < AUDIO_RELAY_CONSTANTS.LBRA_HEADER_SIZE) return false;
  if (bytes.byteLength > AUDIO_RELAY_CONSTANTS.MAX_PACKET_BYTES) return false;
  return (
    bytes[0] === AUDIO_RELAY_CONSTANTS.LBRA_MAGIC[0] &&
    bytes[1] === AUDIO_RELAY_CONSTANTS.LBRA_MAGIC[1] &&
    bytes[2] === AUDIO_RELAY_CONSTANTS.LBRA_MAGIC[2] &&
    bytes[3] === AUDIO_RELAY_CONSTANTS.LBRA_MAGIC[3]
  );
}

function getDayKey(nowMs) {
  return new Date(nowMs).toISOString().slice(0, 10);
}

/**
 * Cloudflare Durable Object for LoveBot Cross-Network Audio Relay.
 *
 * Uses two logical instances from the same SQLite-backed Durable Object class:
 *  1) Coordinator ("audio-relay-coordinator"): device registration, random 6-char pairing codes,
 *     device-to-profile ownership links, active session lookup, rate limits, and daily Free-plan quotas.
 *  2) Per-Session Relay ("relay:<sessionId>"): WebSocket Hibernation API relaying raw binary LBRA
 *     PCM frames in memory between transmitter and receiver without persisting audio bytes.
 */
export class AudioRelay {
  constructor(ctx, env = {}) {
    this.ctx = ctx;
    this.env = env;
    this.sql = ctx?.storage?.sql || null;
    this.schemaReady = false;
    this.rateTracker = new Map(); // in-memory per-second packet burst guard
    this.lastWaitingNoticeAt = 0;
    this.sessionCache = null;
    this.pendingPackets = 0;
    this.pendingBytes = 0;
    this.lastStatsFlushAt = 0;
  }

  getCachedSession() {
    if (!this.sessionCache) {
      this.sessionCache = this.queryOne("SELECT * FROM sessions LIMIT 1");
    }
    return this.sessionCache;
  }

  flushPendingStats(now) {
    if (this.pendingPackets <= 0 || !this.sessionCache) return;
    const pkts = this.pendingPackets;
    const bytes = this.pendingBytes;
    const sid = this.sessionCache.session_id;
    this.pendingPackets = 0;
    this.pendingBytes = 0;
    this.lastStatsFlushAt = now;
    this.sql.exec(
      "UPDATE sessions SET packets_forwarded = packets_forwarded + ?, bytes_forwarded = bytes_forwarded + ?, last_activity_at = ? WHERE session_id = ?",
      pkts,
      bytes,
      now,
      sid
    );
    this.sessionCache.packets_forwarded = Number(this.sessionCache.packets_forwarded || 0) + pkts;
    this.sessionCache.bytes_forwarded = Number(this.sessionCache.bytes_forwarded || 0) + bytes;
    this.sessionCache.last_activity_at = now;
  }

  ensureSchema() {
    if (this.schemaReady || !this.sql) return;
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS devices (
        device_id TEXT PRIMARY KEY,
        token_hash TEXT NOT NULL,
        device_name TEXT NOT NULL,
        paired_profile_id TEXT,
        paired_at INTEGER,
        last_seen_at INTEGER NOT NULL,
        active_session_id TEXT
      );
      CREATE TABLE IF NOT EXISTS pairings (
        code TEXT PRIMARY KEY,
        device_id TEXT NOT NULL,
        device_name TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        expires_at INTEGER NOT NULL,
        claimed_profile_id TEXT,
        claimed_at INTEGER
      );
      CREATE TABLE IF NOT EXISTS device_links (
        profile_id TEXT NOT NULL,
        device_id TEXT NOT NULL,
        device_name TEXT NOT NULL,
        paired_at INTEGER NOT NULL,
        PRIMARY KEY (profile_id, device_id)
      );
      CREATE TABLE IF NOT EXISTS sessions (
        session_id TEXT PRIMARY KEY,
        device_id TEXT NOT NULL,
        profile_id TEXT NOT NULL,
        status TEXT NOT NULL,
        sample_rate INTEGER NOT NULL,
        channels INTEGER NOT NULL,
        bits_per_sample INTEGER NOT NULL,
        packet_ms INTEGER NOT NULL,
        codec TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        expires_at INTEGER NOT NULL,
        max_duration_sec INTEGER NOT NULL,
        transmitter_connected INTEGER NOT NULL DEFAULT 0,
        receiver_connected INTEGER NOT NULL DEFAULT 0,
        started_at INTEGER,
        ended_at INTEGER,
        packets_forwarded INTEGER NOT NULL DEFAULT 0,
        bytes_forwarded INTEGER NOT NULL DEFAULT 0,
        last_activity_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS rate_limits (
        rate_key TEXT PRIMARY KEY,
        window_start INTEGER NOT NULL,
        count INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS usage_daily (
        usage_key TEXT PRIMARY KEY,
        total_seconds INTEGER NOT NULL,
        session_count INTEGER NOT NULL
      );
    `);
    this.schemaReady = true;
  }

  nowMs() {
    return typeof this.env?.__nowProvider === "function"
      ? this.env.__nowProvider()
      : Date.now();
  }

  queryOne(sql, ...params) {
    const cursor = this.sql.exec(sql, ...params);
    const rows = typeof cursor?.toArray === "function" ? cursor.toArray() : Array.from(cursor || []);
    return rows.length > 0 ? rows[0] : null;
  }

  queryAll(sql, ...params) {
    const cursor = this.sql.exec(sql, ...params);
    return typeof cursor?.toArray === "function" ? cursor.toArray() : Array.from(cursor || []);
  }

  checkWindowRateLimit(rateKey, maxCount, windowMs, nowMs) {
    const row = this.queryOne("SELECT window_start, count FROM rate_limits WHERE rate_key = ?", rateKey);
    if (!row || nowMs - Number(row.window_start) >= windowMs) {
      this.sql.exec(
        "INSERT OR REPLACE INTO rate_limits (rate_key, window_start, count) VALUES (?, ?, ?)",
        rateKey,
        nowMs,
        1
      );
      return true;
    }
    if (Number(row.count) >= maxCount) {
      return false;
    }
    this.sql.exec(
      "UPDATE rate_limits SET count = count + 1 WHERE rate_key = ?",
      rateKey
    );
    return true;
  }

  async fetch(request) {
    this.ensureSchema();
    const url = new URL(request.url, "https://do.local");
    const pathname = url.pathname;
    const now = this.nowMs();

    // WebSocket upgrade path inside per-session Durable Object
    if (pathname === "/ws" && request.headers.get("Upgrade")?.toLowerCase() === "websocket") {
      return this.handleWebSocketUpgrade(request, url, now);
    }

    let body = {};
    if (request.method === "POST") {
      try {
        body = await request.json();
      } catch {
        return Response.json({ ok: false, error: "INVALID_JSON", message: "Invalid JSON body." }, { status: 400 });
      }
    }

    switch (pathname) {
      case "/coordinator/device-register":
        return this.handleDeviceRegister(body, now);
      case "/coordinator/device-heartbeat":
        return this.handleDeviceHeartbeat(body, now);
      case "/coordinator/pair-claim":
        return this.handlePairClaim(body, now);
      case "/coordinator/pair-list":
        return this.handlePairList(body, now);
      case "/coordinator/pair-unpair":
        return this.handlePairUnpair(body);
      case "/coordinator/session-authorize-create":
        return this.handleAuthorizeCreate(body, now);
      case "/coordinator/session-authorize-join":
        return this.handleAuthorizeJoin(body, now);
      case "/coordinator/session-mark-stopped":
        return this.handleCoordinatorSessionStopped(body, now);
      case "/session/init":
        return this.handleSessionInit(body, now);
      case "/session/status":
        return this.handleSessionStatus(now);
      case "/session/terminate":
        return this.handleSessionTerminate(body, now);
      default:
        return Response.json({ ok: false, error: "NOT_FOUND" }, { status: 404 });
    }
  }

  async handleDeviceRegister(body, now) {
    const deviceId = coerceOptionalString(body.deviceId);
    const deviceToken = coerceOptionalString(body.deviceToken);
    const deviceName = coerceOptionalString(body.deviceName) || "LoveBot ESP32-S3";
    const refreshCode = Boolean(body.refreshCode);

    if (!deviceId || deviceId.length < 6 || deviceId.length > 80) {
      return Response.json({ ok: false, error: "INVALID_DEVICE_ID", message: "Valid deviceId is required." }, { status: 400 });
    }
    if (!deviceToken || deviceToken.length < 24) {
      return Response.json({ ok: false, error: "INVALID_DEVICE_TOKEN", message: "Device token header (>= 24 chars) is required." }, { status: 401 });
    }

    const tokenHash = await sha256HexString(`${deviceId}:${deviceToken}`);
    const existing = this.queryOne("SELECT * FROM devices WHERE device_id = ?", deviceId);
    if (existing) {
      if (!constantTimeEqual(existing.token_hash, tokenHash)) {
        return Response.json({ ok: false, error: "DEVICE_AUTH_FAILED", message: "Device token does not match registered device." }, { status: 403 });
      }
      this.sql.exec(
        "UPDATE devices SET last_seen_at = ?, device_name = ? WHERE device_id = ?",
        now,
        deviceName,
        deviceId
      );
    } else {
      this.sql.exec(
        "INSERT INTO devices (device_id, token_hash, device_name, paired_profile_id, paired_at, last_seen_at, active_session_id) VALUES (?, ?, ?, NULL, NULL, ?, NULL)",
        deviceId,
        tokenHash,
        deviceName,
        now
      );
    }

    // Purge expired unclaimed codes for cleanliness
    this.sql.exec("DELETE FROM pairings WHERE expires_at <= ? AND claimed_profile_id IS NULL", now);

    let activePairing = null;
    if (!refreshCode) {
      activePairing = this.queryOne(
        "SELECT * FROM pairings WHERE device_id = ? AND expires_at > ? AND claimed_profile_id IS NULL ORDER BY created_at DESC LIMIT 1",
        deviceId,
        now
      );
    }
    if (!activePairing) {
      this.sql.exec("DELETE FROM pairings WHERE device_id = ? AND claimed_profile_id IS NULL", deviceId);
      let code = generatePairingCode();
      for (let attempt = 0; attempt < 5; attempt++) {
        const collision = this.queryOne("SELECT code FROM pairings WHERE code = ?", code);
        if (!collision) break;
        code = generatePairingCode();
      }
      const expiresAt = now + AUDIO_RELAY_CONSTANTS.PAIRING_TTL_MS;
      this.sql.exec(
        "INSERT INTO pairings (code, device_id, device_name, created_at, expires_at, claimed_profile_id, claimed_at) VALUES (?, ?, ?, ?, ?, NULL, NULL)",
        code,
        deviceId,
        deviceName,
        now,
        expiresAt
      );
      activePairing = { code, created_at: now, expires_at: expiresAt };
    }

    const updatedDevice = this.queryOne("SELECT * FROM devices WHERE device_id = ?", deviceId);
    return Response.json({
      ok: true,
      deviceId,
      deviceName: updatedDevice?.device_name || deviceName,
      pairingCode: activePairing.code,
      pairingExpiresAt: activePairing.expires_at,
      paired: Boolean(updatedDevice?.paired_profile_id),
      pairedAt: updatedDevice?.paired_at || null,
      activeSessionId: updatedDevice?.active_session_id || null
    });
  }

  async handleDeviceHeartbeat(body, now) {
    const deviceId = coerceOptionalString(body.deviceId);
    const deviceToken = coerceOptionalString(body.deviceToken);
    if (!deviceId || !deviceToken) {
      return Response.json({ ok: false, error: "DEVICE_AUTH_FAILED", message: "Missing device credentials." }, { status: 401 });
    }
    const existing = this.queryOne("SELECT * FROM devices WHERE device_id = ?", deviceId);
    if (!existing) {
      return Response.json({ ok: false, error: "DEVICE_NOT_REGISTERED", message: "Device has not registered via /audio/pair." }, { status: 404 });
    }
    const tokenHash = await sha256HexString(`${deviceId}:${deviceToken}`);
    if (!constantTimeEqual(existing.token_hash, tokenHash)) {
      return Response.json({ ok: false, error: "DEVICE_AUTH_FAILED", message: "Invalid device token." }, { status: 403 });
    }
    this.sql.exec("UPDATE devices SET last_seen_at = ? WHERE device_id = ?", now, deviceId);
    return Response.json({
      ok: true,
      deviceId,
      paired: Boolean(existing.paired_profile_id),
      activeSessionId: existing.active_session_id || null,
      lastSeenAt: now
    });
  }

  async handlePairClaim(body, now) {
    const profileId = coerceOptionalString(body.profileId);
    const pairingCode = normalizePairingCode(body.pairingCode);
    const customName = coerceOptionalString(body.deviceName);

    if (!profileId) {
      return Response.json({ ok: false, error: "INVALID_PROFILE_ID", message: "Authenticated profileId required." }, { status: 401 });
    }
    if (!pairingCode || pairingCode.length !== AUDIO_RELAY_CONSTANTS.PAIRING_CODE_LENGTH) {
      return Response.json({ ok: false, error: "INVALID_PAIRING_CODE", message: "Enter the 6-character pairing code shown on LoveBot." }, { status: 400 });
    }
    if (!this.checkWindowRateLimit(`pair:${profileId}`, AUDIO_RELAY_CONSTANTS.PAIR_ATTEMPTS_PER_MIN, 60_000, now)) {
      return Response.json({ ok: false, error: "RATE_LIMIT_EXCEEDED", message: "Too many pairing attempts. Wait a minute and try again." }, { status: 429 });
    }

    const row = this.queryOne("SELECT * FROM pairings WHERE code = ?", pairingCode);
    if (!row) {
      return Response.json({ ok: false, error: "PAIRING_CODE_NOT_FOUND", message: "Pairing code is invalid or expired." }, { status: 404 });
    }
    if (Number(row.expires_at) <= now) {
      this.sql.exec("DELETE FROM pairings WHERE code = ?", pairingCode);
      return Response.json({ ok: false, error: "PAIRING_CODE_EXPIRED", message: "Pairing code expired. Refresh LoveBot to get a new code." }, { status: 410 });
    }
    if (row.claimed_profile_id && row.claimed_profile_id !== profileId) {
      return Response.json({ ok: false, error: "PAIRING_CODE_ALREADY_USED", message: "Pairing code was already claimed." }, { status: 409 });
    }

    const deviceRow = this.queryOne("SELECT * FROM devices WHERE device_id = ?", row.device_id);
    if (!deviceRow) {
      return Response.json({ ok: false, error: "DEVICE_NOT_FOUND", message: "Registered LoveBot device was not found." }, { status: 404 });
    }

    const finalName = customName || deviceRow.device_name || row.device_name || "LoveBot ESP32-S3";

    // Re-assign ownership cleanly if device was previously paired to another profile
    if (deviceRow.paired_profile_id && deviceRow.paired_profile_id !== profileId) {
      this.sql.exec(
        "DELETE FROM device_links WHERE profile_id = ? AND device_id = ?",
        deviceRow.paired_profile_id,
        row.device_id
      );
    }

    this.sql.exec(
      "UPDATE devices SET paired_profile_id = ?, paired_at = ?, device_name = ? WHERE device_id = ?",
      profileId,
      now,
      finalName,
      row.device_id
    );
    this.sql.exec(
      "INSERT OR REPLACE INTO device_links (profile_id, device_id, device_name, paired_at) VALUES (?, ?, ?, ?)",
      profileId,
      row.device_id,
      finalName,
      now
    );
    this.sql.exec(
      "UPDATE pairings SET claimed_profile_id = ?, claimed_at = ? WHERE code = ?",
      profileId,
      now,
      pairingCode
    );

    const receiverOnline = now - Number(deviceRow.last_seen_at || 0) <= AUDIO_RELAY_CONSTANTS.RECEIVER_ONLINE_WINDOW_MS;
    return Response.json({
      ok: true,
      device: {
        deviceId: row.device_id,
        deviceName: finalName,
        pairedAt: now,
        lastSeenAt: Number(deviceRow.last_seen_at || 0),
        receiverOnline
      }
    });
  }

  async handlePairList(body, now) {
    const profileId = coerceOptionalString(body.profileId);
    if (!profileId) {
      return Response.json({ ok: false, error: "INVALID_PROFILE_ID" }, { status: 401 });
    }
    const rows = this.queryAll(
      `SELECT l.device_id, l.device_name, l.paired_at, d.last_seen_at, d.active_session_id
       FROM device_links l
       JOIN devices d ON l.device_id = d.device_id
       WHERE l.profile_id = ?
       ORDER BY l.paired_at DESC`,
      profileId
    );
    const devices = rows.map((r) => ({
      deviceId: r.device_id,
      deviceName: r.device_name,
      pairedAt: Number(r.paired_at),
      lastSeenAt: Number(r.last_seen_at || 0),
      receiverOnline: now - Number(r.last_seen_at || 0) <= AUDIO_RELAY_CONSTANTS.RECEIVER_ONLINE_WINDOW_MS,
      activeSessionId: r.active_session_id || null
    }));
    return Response.json({ ok: true, devices });
  }

  async handlePairUnpair(body) {
    const profileId = coerceOptionalString(body.profileId);
    const deviceId = coerceOptionalString(body.deviceId);
    if (!profileId || !deviceId) {
      return Response.json({ ok: false, error: "MISSING_PARAMETERS" }, { status: 400 });
    }
    this.sql.exec("DELETE FROM device_links WHERE profile_id = ? AND device_id = ?", profileId, deviceId);
    this.sql.exec(
      "UPDATE devices SET paired_profile_id = NULL, active_session_id = NULL WHERE device_id = ? AND paired_profile_id = ?",
      deviceId,
      profileId
    );
    return Response.json({ ok: true, unpaired: true, deviceId });
  }

  async handleAuthorizeCreate(body, now) {
    const profileId = coerceOptionalString(body.profileId);
    // Group session: one transmitter session fanned out to multiple paired
    // receivers. Accepts deviceIds[] (preferred) or legacy single deviceId.
    const deviceIds = [...new Set(
      [body.deviceId, ...(Array.isArray(body.deviceIds) ? body.deviceIds : [])]
        .map((v) => coerceOptionalString(v))
        .filter(Boolean)
    )].slice(0, 8);
    if (!profileId || deviceIds.length === 0) {
      return Response.json({ ok: false, error: "MISSING_PARAMETERS", message: "deviceId is required." }, { status: 400 });
    }

    let primaryLink = null;
    let primaryRow = null;
    const previousSessionIds = [];
    let receiverOnline = false;
    for (const devId of deviceIds) {
      const link = this.queryOne(
        "SELECT * FROM device_links WHERE profile_id = ? AND device_id = ?",
        profileId,
        devId
      );
      if (!link) {
        return Response.json({ ok: false, error: "DEVICE_NOT_PAIRED", message: "This LoveBot device is not paired to your phone." }, { status: 403 });
      }

      const deviceRow = this.queryOne("SELECT * FROM devices WHERE device_id = ?", devId);
      if (!deviceRow) {
        return Response.json({ ok: false, error: "DEVICE_NOT_FOUND", message: "Paired LoveBot device not found." }, { status: 404 });
      }
      if (!primaryLink) {
        primaryLink = link;
        primaryRow = deviceRow;
      }
      if (deviceRow.active_session_id && !previousSessionIds.includes(deviceRow.active_session_id)) {
        previousSessionIds.push(deviceRow.active_session_id);
      }
      if (now - Number(deviceRow.last_seen_at || 0) <= AUDIO_RELAY_CONSTANTS.RECEIVER_ONLINE_WINDOW_MS) {
        receiverOnline = true;
      }
    }
    const link = primaryLink;
    const deviceRow = primaryRow;
    const deviceId = deviceIds[0];

    const dayKey = getDayKey(now);
    const usageKey = `${profileId}:${dayKey}`;
    const usage = this.queryOne("SELECT total_seconds, session_count FROM usage_daily WHERE usage_key = ?", usageKey);
    const usedSec = Number(usage?.total_seconds || 0);
    const usedSessions = Number(usage?.session_count || 0);

    if (usedSec >= AUDIO_RELAY_CONSTANTS.DAILY_SESSION_QUOTA_SEC || usedSessions >= AUDIO_RELAY_CONSTANTS.MAX_DAILY_SESSIONS) {
      return Response.json(
        {
          ok: false,
          error: "QUOTA_EXCEEDED",
          message: "Daily Free-plan relay limit reached. Streaming pauses until tomorrow's UTC reset.",
          dailyRemainingSec: 0
        },
        { status: 429 }
      );
    }

    const previousSessionId = previousSessionIds[0] || null;
    const sessionId = generateSessionId();
    const audioFormat = validateAudioConfig(body);
    const remainingDailySec = Math.max(60, AUDIO_RELAY_CONSTANTS.DAILY_SESSION_QUOTA_SEC - usedSec);
    const maxDurationSec = Math.min(AUDIO_RELAY_CONSTANTS.MAX_SESSION_DURATION_SEC, remainingDailySec);

    // Point every group member at this session so each receiver's existing
    // join/poll flow finds it via its own active_session_id.
    for (const devId of deviceIds) {
      this.sql.exec("UPDATE devices SET active_session_id = ? WHERE device_id = ?", sessionId, devId);
    }
    this.sql.exec(
      `INSERT INTO usage_daily (usage_key, total_seconds, session_count)
       VALUES (?, 0, 1)
       ON CONFLICT(usage_key) DO UPDATE SET session_count = session_count + 1`,
      usageKey
    );

    return Response.json({
      ok: true,
      sessionId,
      previousSessionId,
      previousSessionIds,
      deviceId,
      deviceIds,
      deviceName: link.device_name,
      audioFormat,
      maxDurationSec,
      dailyRemainingSec: remainingDailySec,
      receiverOnline
    });
  }

  async handleAuthorizeJoin(body, now) {
    const role = body.role === "receiver" ? "receiver" : "transmitter";
    if (role === "receiver") {
      const deviceId = coerceOptionalString(body.deviceId);
      const deviceToken = coerceOptionalString(body.deviceToken);
      if (!deviceId || !deviceToken) {
        return Response.json({ ok: false, error: "DEVICE_AUTH_FAILED", message: "Missing device credentials." }, { status: 401 });
      }
      const deviceRow = this.queryOne("SELECT * FROM devices WHERE device_id = ?", deviceId);
      if (!deviceRow) {
        return Response.json({ ok: false, error: "DEVICE_NOT_REGISTERED", message: "Device must register via /audio/pair first." }, { status: 404 });
      }
      const tokenHash = await sha256HexString(`${deviceId}:${deviceToken}`);
      if (!constantTimeEqual(deviceRow.token_hash, tokenHash)) {
        return Response.json({ ok: false, error: "DEVICE_AUTH_FAILED", message: "Invalid device token." }, { status: 403 });
      }
      this.sql.exec("UPDATE devices SET last_seen_at = ? WHERE device_id = ?", now, deviceId);

      const requestedSessionId = coerceOptionalString(body.sessionId);
      const targetSessionId = requestedSessionId || deviceRow.active_session_id || "";
      if (!targetSessionId || (requestedSessionId && deviceRow.active_session_id !== requestedSessionId)) {
        return Response.json({
          ok: true,
          hasActiveSession: false,
          status: "waiting_for_transmitter",
          deviceId
        });
      }
      return Response.json({
        ok: true,
        hasActiveSession: true,
        sessionId: targetSessionId,
        deviceId,
        profileId: deviceRow.paired_profile_id || "paired-user"
      });
    }

    // Transmitter role reconnect / refresh ticket
    const profileId = coerceOptionalString(body.profileId);
    const sessionId = coerceOptionalString(body.sessionId);
    if (!profileId || !sessionId) {
      return Response.json({ ok: false, error: "MISSING_PARAMETERS", message: "sessionId is required." }, { status: 400 });
    }
    const row = this.queryOne(
      `SELECT d.device_id, d.paired_profile_id, d.active_session_id, d.last_seen_at
       FROM devices d
       JOIN device_links l ON d.device_id = l.device_id
       WHERE l.profile_id = ? AND d.active_session_id = ?`,
      profileId,
      sessionId
    );
    if (!row) {
      return Response.json({ ok: false, error: "SESSION_NOT_FOUND", message: "Active session not found for this user." }, { status: 404 });
    }
    return Response.json({
      ok: true,
      hasActiveSession: true,
      sessionId,
      deviceId: row.device_id,
      profileId,
      receiverOnline: now - Number(row.last_seen_at || 0) <= AUDIO_RELAY_CONSTANTS.RECEIVER_ONLINE_WINDOW_MS
    });
  }

  async handleCoordinatorSessionStopped(body, now) {
    const sessionId = coerceOptionalString(body.sessionId);
    const profileId = coerceOptionalString(body.profileId);
    const durationSec = Math.max(0, Math.round(Number(body.durationSec || 0)));
    if (sessionId) {
      this.sql.exec(
        "UPDATE devices SET active_session_id = NULL WHERE active_session_id = ?",
        sessionId
      );
    }
    if (profileId && durationSec > 0) {
      const usageKey = `${profileId}:${getDayKey(now)}`;
      this.sql.exec(
        `INSERT INTO usage_daily (usage_key, total_seconds, session_count)
         VALUES (?, ?, 0)
         ON CONFLICT(usage_key) DO UPDATE SET total_seconds = total_seconds + ?`,
        usageKey,
        durationSec,
        durationSec
      );
    }
    return Response.json({ ok: true });
  }

  async handleSessionInit(body, now) {
    const sessionId = coerceOptionalString(body.sessionId);
    const deviceId = coerceOptionalString(body.deviceId);
    const profileId = coerceOptionalString(body.profileId);
    const audioFormat = validateAudioConfig(body.audioFormat || body);
    const maxDurationSec = Math.min(
      AUDIO_RELAY_CONSTANTS.MAX_SESSION_DURATION_SEC,
      Math.max(60, Number(body.maxDurationSec || AUDIO_RELAY_CONSTANTS.MAX_SESSION_DURATION_SEC))
    );
    const expiresAt = now + maxDurationSec * 1000;

    this.sql.exec(
      `INSERT OR REPLACE INTO sessions (
        session_id, device_id, profile_id, status,
        sample_rate, channels, bits_per_sample, packet_ms, codec,
        created_at, expires_at, max_duration_sec,
        transmitter_connected, receiver_connected, started_at, ended_at,
        packets_forwarded, bytes_forwarded, last_activity_at
      ) VALUES (?, ?, ?, 'active', ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, NULL, NULL, 0, 0, ?)`,
      sessionId,
      deviceId,
      profileId,
      audioFormat.sampleRate,
      audioFormat.channels,
      audioFormat.bitsPerSample,
      audioFormat.packetMs,
      audioFormat.codec,
      now,
      expiresAt,
      maxDurationSec,
      now
    );

    this.sessionCache = null;
    this.pendingPackets = 0;
    this.pendingBytes = 0;
    this.lastStatsFlushAt = now;

    if (typeof this.ctx?.storage?.setAlarm === "function") {
      await this.ctx.storage.setAlarm(expiresAt);
    }

    return Response.json({
      ok: true,
      sessionId,
      expiresAt,
      maxDurationSec,
      audioFormat
    });
  }

  handleSessionStatus(now) {
    this.flushPendingStats(now);
    const session = this.queryOne("SELECT * FROM sessions LIMIT 1");
    if (!session) {
      return Response.json({ ok: false, error: "SESSION_NOT_FOUND", message: "Relay session does not exist." }, { status: 404 });
    }
    const expired = now >= Number(session.expires_at) || session.status !== "active";
    return Response.json({
      ok: !expired,
      sessionId: session.session_id,
      deviceId: session.device_id,
      profileId: session.profile_id,
      status: expired && session.status === "active" ? "expired" : session.status,
      expiresAt: Number(session.expires_at),
      maxDurationSec: Number(session.max_duration_sec),
      remainingSec: Math.max(0, Math.floor((Number(session.expires_at) - now) / 1000)),
      transmitterConnected: Boolean(session.transmitter_connected),
      receiverConnected: Boolean(session.receiver_connected),
      packetsForwarded: Number(session.packets_forwarded || 0),
      bytesForwarded: Number(session.bytes_forwarded || 0),
      audioFormat: {
        codec: session.codec,
        sampleRate: Number(session.sample_rate),
        channels: Number(session.channels),
        bitsPerSample: Number(session.bits_per_sample),
        packetMs: Number(session.packet_ms)
      }
    });
  }

  async handleSessionTerminate(body, now) {
    const reason = coerceOptionalString(body.reason) || "Session stopped by user";
    this.flushPendingStats(now);
    this.sessionCache = null;
    const session = this.queryOne("SELECT * FROM sessions LIMIT 1");
    if (!session) {
      return Response.json({ ok: true, terminated: true, durationSec: 0 });
    }

    const startedAt = Number(session.started_at || session.created_at || now);
    const durationSec = Math.max(0, Math.round((now - startedAt) / 1000));
    this.sql.exec(
      "UPDATE sessions SET status = 'stopped', ended_at = ?, transmitter_connected = 0, receiver_connected = 0 WHERE session_id = ?",
      now,
      session.session_id
    );

    const sockets = this.getAttachedSockets();
    for (const ws of sockets) {
      this.safeSendJson(ws, { type: "stop", reason });
      try {
        ws.close(1000, reason);
      } catch {
        // Ignore already-closed WebSocket
      }
    }

    return Response.json({
      ok: true,
      terminated: true,
      sessionId: session.session_id,
      profileId: session.profile_id,
      durationSec
    });
  }

  handleWebSocketUpgrade(request, url, now) {
    const session = this.queryOne("SELECT * FROM sessions LIMIT 1");
    if (!session) {
      return Response.json({ ok: false, error: "SESSION_NOT_FOUND", message: "Audio relay session not found." }, { status: 404 });
    }
    if (session.status !== "active" || now >= Number(session.expires_at)) {
      return Response.json({ ok: false, error: "SESSION_EXPIRED", message: "Audio relay session has expired or stopped." }, { status: 410 });
    }

    const role = url.searchParams.get("role");
    const deviceId = url.searchParams.get("deviceId");
    const profileId = url.searchParams.get("profileId");
    if (role !== "transmitter" && role !== "receiver") {
      return Response.json({ ok: false, error: "INVALID_ROLE" }, { status: 403 });
    }
    // Transmitter must own the session. Receivers are authorized upstream by
    // the coordinator via their signed ticket (group members included), so a
    // receiver socket is accepted for its ticket-claimed device even when it
    // is not the session's primary device_id.
    if ((role === "transmitter" && deviceId !== session.device_id) ||
        (role === "transmitter" && profileId !== session.profile_id)) {
      return Response.json({ ok: false, error: "SESSION_OWNERSHIP_MISMATCH" }, { status: 403 });
    }

    // Close any stale socket for the same role so reconnects replace cleanly
    // without duplicates. Receivers: only the same device's stale socket —
    // group sessions keep every member receiver connected simultaneously.
    const deviceTag = `device:${deviceId}`;
    for (const existingWs of this.getAttachedSockets(role)) {
      if (role === "receiver") {
        const tags = typeof this.ctx?.getTags === "function" ? this.ctx.getTags(existingWs) : [];
        if (Array.isArray(tags) && tags.length > 0 && !tags.includes(deviceTag)) continue;
      }
      try {
        existingWs.close(1000, "Replaced by newer connection");
      } catch {
        // Ignore
      }
    }

    const pairFactory = this.env?.__createWebSocketPair || (() => new WebSocketPair());
    const pair = pairFactory();
    const client = pair[0];
    const server = pair[1];

    if (typeof this.ctx?.acceptWebSocket === "function") {
      this.ctx.acceptWebSocket(server, [role, session.session_id, deviceTag]);
    } else if (typeof server.accept === "function") {
      server.accept();
    }

    const updateCol = role === "transmitter" ? "transmitter_connected" : "receiver_connected";
    this.sql.exec(
      `UPDATE sessions SET ${updateCol} = 1, started_at = COALESCE(started_at, ?), last_activity_at = ? WHERE session_id = ?`,
      now,
      now,
      session.session_id
    );

    const updated = this.queryOne("SELECT * FROM sessions WHERE session_id = ?", session.session_id);
    const statusPayload = {
      type: "peer_status",
      sessionId: session.session_id,
      role,
      transmitterConnected: role === "transmitter" ? true : this.getAttachedSockets("transmitter").length > 0,
      receiverConnected: role === "receiver" ? true : this.getAttachedSockets("receiver").length > 0,
      remainingSec: Math.max(0, Math.floor((Number(updated.expires_at) - now) / 1000)),
      audioFormat: {
        codec: updated.codec,
        sampleRate: Number(updated.sample_rate),
        channels: Number(updated.channels),
        bitsPerSample: Number(updated.bits_per_sample),
        packetMs: Number(updated.packet_ms)
      }
    };

    // Send initial connection status + notify opposite peer
    this.safeSendJson(server, statusPayload);
    const peerRole = role === "transmitter" ? "receiver" : "transmitter";
    for (const peerWs of this.getAttachedSockets(peerRole)) {
      this.safeSendJson(peerWs, statusPayload);
    }

    const headers = new Headers();
    const proto = request.headers.get("Sec-WebSocket-Protocol");
    if (proto) headers.set("Sec-WebSocket-Protocol", proto);
    if (typeof this.env?.__createWebSocketResponse === "function") {
      return this.env.__createWebSocketResponse(client, headers);
    }
    return new Response(null, { status: 101, webSocket: client, headers });
  }

  getAttachedSockets(tag = undefined) {
    if (typeof this.ctx?.getWebSockets === "function") {
      return tag ? this.ctx.getWebSockets(tag) : this.ctx.getWebSockets();
    }
    return [];
  }

  getSocketRole(ws) {
    if (typeof this.ctx?.getTags === "function") {
      const tags = this.ctx.getTags(ws);
      if (Array.isArray(tags) && (tags[0] === "transmitter" || tags[0] === "receiver")) {
        return tags[0];
      }
    }
    return ws?.__role || "unknown";
  }

  safeSendJson(ws, obj) {
    try {
      ws.send(JSON.stringify(obj));
      return true;
    } catch {
      return false;
    }
  }

  async webSocketMessage(ws, message) {
    this.ensureSchema();
    const now = this.nowMs();
    const role = this.getSocketRole(ws);
    const session = this.getCachedSession();
    if (!session) {
      this.safeSendJson(ws, { type: "error", error: "SESSION_NOT_FOUND" });
      try { ws.close(1008, "Session missing"); } catch {}
      return;
    }

    if (session.status !== "active" || now >= Number(session.expires_at)) {
      this.safeSendJson(ws, {
        type: "quota_exceeded",
        error: "SESSION_EXPIRED",
        message: "Relay session duration limit reached. Start a new session."
      });
      this.flushPendingStats(now);
      this.sql.exec("UPDATE sessions SET status = 'expired', ended_at = ? WHERE session_id = ?", now, session.session_id);
      session.status = "expired";
      this.sessionCache = null;
      for (const sock of this.getAttachedSockets()) {
        try { sock.close(1008, "Session duration limit reached"); } catch {}
      }
      return;
    }

    // BINARY AUDIO FRAME (LBRA PCM) — NEVER written to SQLite or KV!
    if (typeof message !== "string") {
      if (role !== "transmitter") {
        this.safeSendJson(ws, { type: "error", error: "FORBIDDEN_ROLE", message: "Only transmitter may send audio packets." });
        return;
      }

      const bytes = message instanceof ArrayBuffer
        ? new Uint8Array(message)
        : message instanceof Uint8Array
          ? message
          : new Uint8Array(message);

      if (bytes.byteLength > AUDIO_RELAY_CONSTANTS.MAX_PACKET_BYTES) {
        this.safeSendJson(ws, { type: "error", error: "PACKET_TOO_LARGE", message: "Audio packet exceeds 32 KB limit." });
        return;
      }

      if (!isValidLbraPacket(bytes)) {
        this.safeSendJson(ws, { type: "error", error: "INVALID_AUDIO_PACKET", message: "Expected binary LBRA audio packet." });
        return;
      }

      // Per-second rate-limit guard against runaway DO WebSocket message bursts
      const secBucket = Math.floor(now / 1000);
      const prevBucket = this.rateTracker.get("tx") || { sec: secBucket, count: 0 };
      if (prevBucket.sec !== secBucket) {
        prevBucket.sec = secBucket;
        prevBucket.count = 0;
      }
      prevBucket.count += 1;
      this.rateTracker.set("tx", prevBucket);
      if (prevBucket.count > AUDIO_RELAY_CONSTANTS.MAX_PACKETS_PER_SEC) {
        this.safeSendJson(ws, {
          type: "quota_exceeded",
          error: "PACKET_RATE_EXCEEDED",
          message: "Audio packet rate too high for Free-plan relay. Use 100–200 ms packet duration."
        });
        return;
      }

      const receivers = this.getAttachedSockets("receiver");
      if (receivers.length === 0) {
        if (now - this.lastWaitingNoticeAt >= 2000) {
          this.lastWaitingNoticeAt = now;
          this.safeSendJson(ws, {
            type: "peer_status",
            sessionId: session.session_id,
            transmitterConnected: true,
            receiverConnected: false,
            waiting: true,
            message: "Waiting for LoveBot ESP32-S3 receiver to connect..."
          });
        }
        return;
      }

      let forwardedCount = 0;
      for (const rx of receivers) {
        try {
          rx.send(bytes);
          forwardedCount++;
        } catch {
          // Receiver socket died; will trigger webSocketClose/Error
        }
      }

      if (forwardedCount > 0) {
        // Pure in-memory accounting on the hot audio path (flush to SQLite every 15 s
        // to eliminate synchronous SQLite stalls & reduce DO row writes by 75x!).
        this.pendingPackets += 1;
        this.pendingBytes += bytes.byteLength;
        if (now - this.lastStatsFlushAt >= 15_000) {
          this.flushPendingStats(now);
        }
      }
      return;
    }

    // TEXT CONTROL MESSAGE (JSON)
    let ctrl;
    try {
      ctrl = JSON.parse(message);
    } catch {
      this.safeSendJson(ws, { type: "error", error: "INVALID_CONTROL_JSON" });
      return;
    }

    const type = String(ctrl?.type || "").toLowerCase();
    if (type === "ping") {
      this.safeSendJson(ws, {
        type: "pong",
        ts: ctrl?.ts || now,
        serverTs: now,
        transmitterConnected: this.getAttachedSockets("transmitter").length > 0,
        receiverConnected: this.getAttachedSockets("receiver").length > 0,
        packetsForwarded: Number(session.packets_forwarded || 0) + this.pendingPackets,
        remainingSec: Math.max(0, Math.floor((Number(session.expires_at) - now) / 1000))
      });
      return;
    }

    if (role === "transmitter" && type === "format_negotiation") {
      const cfg = validateAudioConfig(ctrl);
      this.sql.exec(
        "UPDATE sessions SET sample_rate = ?, channels = ?, bits_per_sample = ?, packet_ms = ?, last_activity_at = ? WHERE session_id = ?",
        cfg.sampleRate,
        cfg.channels,
        cfg.bitsPerSample,
        cfg.packetMs,
        now,
        session.session_id
      );
      const msg = { type: "format_negotiation", ...cfg };
      for (const rx of this.getAttachedSockets("receiver")) {
        this.safeSendJson(rx, msg);
      }
      this.safeSendJson(ws, { type: "format_ack", ...cfg });
      return;
    }

    // SOURCE SILENCE (transmitter -> receiver): prompt-stop signal sent the
    // moment the source pauses. Forward immediately so the receiver can flush
    // buffered audio instead of playing out its whole jitter queue.
    if (role === "transmitter" && type === "source_silence") {
      for (const rx of this.getAttachedSockets("receiver")) {
        this.safeSendJson(rx, { type: "source_silence", ts: now });
      }
      return;
    }

    // DISPLAY JSON (standard ESP32 protocol) — phone -> robot screen.
    // Forwarded verbatim to receiver sockets; never persisted.
    if (type === "display") {
      if (role !== "transmitter") {
        this.safeSendJson(ws, { type: "error", error: "FORBIDDEN_ROLE", message: "Only transmitter may send display messages." });
        return;
      }
      if (typeof message === "string" && message.length > 16384) {
        this.safeSendJson(ws, { type: "error", error: "DISPLAY_TOO_LARGE", message: "Display JSON exceeds 16 KB limit." });
        return;
      }
      let forwarded = 0;
      for (const rx of this.getAttachedSockets("receiver")) {
        try {
          rx.send(message);
          forwarded++;
        } catch {
          // Receiver socket died; handled by webSocketClose/Error.
        }
      }
      this.safeSendJson(ws, { type: "display_ack", forwarded, ts: now });
      return;
    }

    if (role === "transmitter" && type === "stop") {
      const reason = coerceOptionalString(ctrl?.reason) || "Streaming stopped";
      this.flushPendingStats(now);
      this.sql.exec(
        "UPDATE sessions SET status = 'stopped', ended_at = ?, last_activity_at = ? WHERE session_id = ?",
        now,
        now,
        session.session_id
      );
      session.status = "stopped";
      this.sessionCache = null;
      for (const rx of this.getAttachedSockets("receiver")) {
        this.safeSendJson(rx, { type: "stop", reason });
      }
      this.safeSendJson(ws, { type: "stopped", reason });
      return;
    }

    // REMOTE KOKORO TTS CONTROL (ESP32 receiver -> Android transmitter)
    // Allows ESP32-S3 to request on-device Kokoro synthesis from the paired phone
    // across completely different networks (zero Spotify changes, binary LBRA unchanged).
    if (role === "receiver" && (type === "tts_request" || type === "tts_cancel")) {
      if (typeof message === "string" && message.length > 8192) {
        this.safeSendJson(ws, { type: "error", error: "CONTROL_TOO_LARGE", message: "TTS control JSON exceeds 8 KB limit." });
        return;
      }
      const payload =
        type === "tts_request"
          ? {
              type: "tts_request",
              sessionId: session.session_id,
              requestId: coerceOptionalString(ctrl?.requestId) || crypto.randomUUID().slice(0, 12),
              text: coerceOptionalString(ctrl?.text).slice(0, 2000),
              voiceId: coerceOptionalString(ctrl?.voiceId) || "",
              language: coerceOptionalString(ctrl?.language) || "en-US",
              sampleRate: ALLOWED_SAMPLE_RATES.has(Number(ctrl?.sampleRate))
                ? Number(ctrl.sampleRate)
                : 24000,
              ts: now
            }
          : {
              type: "tts_cancel",
              sessionId: session.session_id,
              requestId: coerceOptionalString(ctrl?.requestId) || "",
              reason: coerceOptionalString(ctrl?.reason) || "cancelled",
              ts: now
            };
      if (type === "tts_request" && !payload.text) {
        this.safeSendJson(ws, { type: "error", error: "EMPTY_TTS_TEXT", message: "tts_request requires non-empty text." });
        return;
      }
      let forwarded = 0;
      for (const tx of this.getAttachedSockets("transmitter")) {
        this.safeSendJson(tx, payload);
        forwarded++;
      }
      this.safeSendJson(ws, { type: `${type}_ack`, requestId: payload.requestId, forwarded, ts: now });
      return;
    }

    // REMOTE KOKORO TTS STATUS & VOICE SYNC (Android transmitter -> ESP32 receiver)
    if (
      role === "transmitter" &&
      (type === "voice_sync" || type === "tts_start" || type === "tts_end" || type === "tts_error")
    ) {
      let payload;
      if (type === "voice_sync") {
        payload = {
          type: "voice_sync",
          voiceId: coerceOptionalString(ctrl?.voiceId) || "",
          voiceName: coerceOptionalString(ctrl?.voiceName) || "",
          languageTag: coerceOptionalString(ctrl?.languageTag) || "en-US",
          speed: Number.isFinite(Number(ctrl?.speed)) ? Number(ctrl.speed) : 1.0,
          pitch: Number.isFinite(Number(ctrl?.pitch)) ? Number(ctrl.pitch) : 1.0,
          ts: now
        };
      } else {
        payload = {
          type,
          requestId: coerceOptionalString(ctrl?.requestId) || "",
          voiceId: coerceOptionalString(ctrl?.voiceId) || "",
          sampleRate: ALLOWED_SAMPLE_RATES.has(Number(ctrl?.sampleRate))
            ? Number(ctrl.sampleRate)
            : 24000,
          error: coerceOptionalString(ctrl?.error) || null,
          ts: now
        };
      }
      let forwarded = 0;
      for (const rx of this.getAttachedSockets("receiver")) {
        this.safeSendJson(rx, payload);
        forwarded++;
      }
      this.safeSendJson(ws, { type: `${type}_ack`, forwarded, ts: now });
      return;
    }

    if (role === "receiver" && type === "receiver_telemetry") {
      const telemetry = {
        type: "receiver_telemetry",
        receiving: Boolean(ctrl.receiving),
        playing: Boolean(ctrl.playing),
        bufferFillPct: Math.min(100, Math.max(0, Number(ctrl.bufferFillPct || 0))),
        underruns: Math.max(0, Number(ctrl.underruns || 0)),
        packetsRx: Math.max(0, Number(ctrl.packetsRx || 0)),
        packetsDropped: Math.max(0, Number(ctrl.packetsDropped || 0)),
        sampleRate: Number(ctrl.sampleRate || session.sample_rate || 48000),
        error: coerceOptionalString(ctrl.error) || null
      };
      for (const tx of this.getAttachedSockets("transmitter")) {
        this.safeSendJson(tx, telemetry);
      }
      return;
    }
  }

  async webSocketClose(ws) {
    this.handleSocketDisconnect(ws);
  }

  async webSocketError(ws) {
    this.handleSocketDisconnect(ws);
  }

  handleSocketDisconnect(ws) {
    this.ensureSchema();
    this.flushPendingStats(this.nowMs());
    const role = this.getSocketRole(ws);
    const session = this.getCachedSession();
    if (!session) return;

    const txCount = this.getAttachedSockets("transmitter").filter((s) => s !== ws).length;
    const rxCount = this.getAttachedSockets("receiver").filter((s) => s !== ws).length;
    this.sql.exec(
      "UPDATE sessions SET transmitter_connected = ?, receiver_connected = ?, last_activity_at = ? WHERE session_id = ?",
      txCount > 0 ? 1 : 0,
      rxCount > 0 ? 1 : 0,
      this.nowMs(),
      session.session_id
    );

    const statusPayload = {
      type: "peer_status",
      sessionId: session.session_id,
      disconnectedRole: role,
      transmitterConnected: txCount > 0,
      receiverConnected: rxCount > 0
    };
    const peerRole = role === "transmitter" ? "receiver" : "transmitter";
    for (const peerWs of this.getAttachedSockets(peerRole)) {
      if (peerWs !== ws) {
        this.safeSendJson(peerWs, statusPayload);
      }
    }
  }

  async alarm() {
    this.ensureSchema();
    const now = this.nowMs();
    const session = this.queryOne("SELECT * FROM sessions LIMIT 1");
    if (!session) return;
    if (now >= Number(session.expires_at) && session.status === "active") {
      this.sql.exec(
        "UPDATE sessions SET status = 'expired', ended_at = ?, transmitter_connected = 0, receiver_connected = 0 WHERE session_id = ?",
        now,
        session.session_id
      );
      this.sessionCache = null;
      for (const ws of this.getAttachedSockets()) {
        this.safeSendJson(ws, {
          type: "quota_exceeded",
          error: "SESSION_EXPIRED",
          message: "Relay session expired after maximum duration limit."
        });
        try {
          ws.close(1008, "Session expired");
        } catch {}
      }
    }
  }
}
