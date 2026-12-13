import {
  AUDIO_RELAY_CONSTANTS,
  resolveRelaySigningSecret,
  signWsTicket,
  verifyWsTicket
} from "./audioRelayDO.js";
import { coerceOptionalString } from "./utils.js";

const FORBIDDEN_URL_CREDENTIAL_PARAMS = [
  "token",
  "ticket",
  "wsticket",
  "secret",
  "devicetoken",
  "devicesecret",
  "apikey",
  "key",
  "auth"
];

export function hasCredentialsInUrl(url) {
  for (const [key] of url.searchParams.entries()) {
    if (FORBIDDEN_URL_CREDENTIAL_PARAMS.includes(String(key).toLowerCase())) {
      return true;
    }
  }
  return false;
}

function getBearerToken(request) {
  const auth = request.headers.get("Authorization") || "";
  const match = auth.match(/^Bearer\s+(.+)$/i);
  return match ? match[1].trim() : "";
}

function getDeviceTokenFromHeaders(request) {
  const explicit = coerceOptionalString(request.headers.get("X-LoveBot-Device-Token"));
  if (explicit) return explicit;
  return getBearerToken(request);
}

function getCoordinatorStub(env) {
  if (!env?.AUDIO_RELAY) {
    return null;
  }
  const id = env.AUDIO_RELAY.idFromName("audio-relay-coordinator");
  return env.AUDIO_RELAY.get(id);
}

function getSessionStub(env, sessionId) {
  if (!env?.AUDIO_RELAY || !sessionId) {
    return null;
  }
  const id = env.AUDIO_RELAY.idFromName(`relay:${sessionId}`);
  return env.AUDIO_RELAY.get(id);
}

async function callDoJson(stub, path, body = {}, method = "POST") {
  const init =
    method === "GET"
      ? { method: "GET" }
      : {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(body)
        };
  const res = await stub.fetch(new Request(`https://do.local${path}`, init));
  const json = await res.json().catch(() => ({ ok: false, error: "DO_INVALID_RESPONSE" }));
  return { status: res.status, json };
}

export async function handleAudioRelayRequest({
  request,
  url,
  pathname,
  env,
  accountStore,
  corsHeaders,
  nowProvider = () => new Date()
}) {
  const nowMs = nowProvider().getTime();

  if (hasCredentialsInUrl(url)) {
    return Response.json(
      {
        ok: false,
        error: "CREDENTIALS_IN_URL_FORBIDDEN",
        message: "Do not pass tokens or secrets in URL query parameters. Use HTTP headers instead."
      },
      { status: 400, headers: corsHeaders }
    );
  }

  const coordinator = getCoordinatorStub(env);
  if (!coordinator) {
    return Response.json(
      {
        ok: false,
        error: "AUDIO_RELAY_UNAVAILABLE",
        message: "Durable Object AUDIO_RELAY binding is not configured."
      },
      { status: 503, headers: corsHeaders }
    );
  }

  // -------------------------------------------------------------------------
  // 1. WebSocket /audio/connect
  // -------------------------------------------------------------------------
  if (pathname === "/audio/connect") {
    if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
      return Response.json(
        {
          ok: false,
          error: "WEBSOCKET_UPGRADE_REQUIRED",
          message: "Use WebSocket (wss://) with Authorization: Bearer <wsTicket>."
        },
        { status: 426, headers: corsHeaders }
      );
    }

    const wsTicket =
      getBearerToken(request) ||
      coerceOptionalString(request.headers.get("X-Audio-Ws-Ticket"));
    if (!wsTicket) {
      return Response.json(
        {
          ok: false,
          error: "MISSING_WS_TICKET",
          message: "Authorization: Bearer <wsTicket> header is required."
        },
        { status: 401, headers: corsHeaders }
      );
    }

    const signingSecret = resolveRelaySigningSecret(env);
    const verified = await verifyWsTicket(wsTicket, signingSecret, nowMs);
    if (!verified.ok) {
      return Response.json(
        { ok: false, error: verified.error, message: verified.message },
        { status: verified.status || 401, headers: corsHeaders }
      );
    }

    const { claims } = verified;
    const headerSessionId = coerceOptionalString(request.headers.get("X-Audio-Session-Id"));
    if (headerSessionId && headerSessionId !== claims.sessionId) {
      return Response.json(
        {
          ok: false,
          error: "SESSION_ID_MISMATCH",
          message: "X-Audio-Session-Id does not match ticket sessionId."
        },
        { status: 403, headers: corsHeaders }
      );
    }

    const sessionStub = getSessionStub(env, claims.sessionId);
    if (!sessionStub) {
      return Response.json(
        { ok: false, error: "SESSION_NOT_FOUND" },
        { status: 404, headers: corsHeaders }
      );
    }

    const doUrl = new URL("https://do.local/ws");
    doUrl.searchParams.set("role", claims.role);
    doUrl.searchParams.set("deviceId", claims.deviceId);
    doUrl.searchParams.set("profileId", claims.profileId);

    // Preserve Upgrade + Sec-WebSocket-* headers cleanly for the Durable Object
    const forwardReq = new Request(doUrl.toString(), {
      method: "GET",
      headers: request.headers
    });
    return sessionStub.fetch(forwardReq);
  }

  // Parse JSON body for POST endpoints
  let body = {};
  if (request.method === "POST") {
    try {
      body = await request.json();
    } catch {
      return Response.json(
        { ok: false, error: "INVALID_JSON", message: "Invalid JSON request body." },
        { status: 400, headers: corsHeaders }
      );
    }
  }

  // Helper to authenticate Android user via existing profile + deviceSecret headers
  async function authenticateMobileUser() {
    const profileId = coerceOptionalString(
      request.headers.get("X-LoveBot-Profile-Id") || body?.profileId
    );
    const deviceSecret = coerceOptionalString(
      request.headers.get("X-LoveBot-Device-Secret")
    );
    return accountStore.authenticateUser(profileId, deviceSecret);
  }

  // -------------------------------------------------------------------------
  // 2. GET / POST /audio/pair
  // -------------------------------------------------------------------------
  if (pathname === "/audio/pair") {
    const deviceToken = getDeviceTokenFromHeaders(request);

    // ESP32-S3 device registration / code fetch / heartbeat
    if (deviceToken) {
      const deviceId = coerceOptionalString(
        body?.deviceId ||
          request.headers.get("X-LoveBot-Device-Id") ||
          url.searchParams.get("deviceId")
      );
      if (request.method === "GET" || body?.action === "poll") {
        const hb = await callDoJson(coordinator, "/coordinator/device-heartbeat", {
          deviceId,
          deviceToken
        });
        return Response.json(hb.json, { status: hb.status, headers: corsHeaders });
      }
      if (request.method === "POST") {
        const reg = await callDoJson(coordinator, "/coordinator/device-register", {
          deviceId,
          deviceToken,
          deviceName: body?.deviceName || "LoveBot ESP32-S3",
          refreshCode: Boolean(body?.refreshCode)
        });
        return Response.json(reg.json, { status: reg.status, headers: corsHeaders });
      }
      return Response.json(
        { ok: false, error: "METHOD_NOT_ALLOWED" },
        { status: 405, headers: corsHeaders }
      );
    }

    // Mobile 1 Android user operations (list, claim pairing code, unpair)
    const auth = await authenticateMobileUser();
    if (!auth.ok) {
      return Response.json(
        { ok: false, error: auth.error, message: auth.message },
        { status: auth.status || 401, headers: corsHeaders }
      );
    }

    if (request.method === "GET" || body?.action === "list") {
      const list = await callDoJson(coordinator, "/coordinator/pair-list", {
        profileId: auth.profileId
      });
      return Response.json(list.json, { status: list.status, headers: corsHeaders });
    }

    if (request.method === "POST") {
      if (body?.action === "unpair") {
        const res = await callDoJson(coordinator, "/coordinator/pair-unpair", {
          profileId: auth.profileId,
          deviceId: body?.deviceId
        });
        return Response.json(res.json, { status: res.status, headers: corsHeaders });
      }
      const claim = await callDoJson(coordinator, "/coordinator/pair-claim", {
        profileId: auth.profileId,
        pairingCode: body?.pairingCode || body?.code,
        deviceName: body?.deviceName
      });
      return Response.json(claim.json, { status: claim.status, headers: corsHeaders });
    }

    return Response.json(
      { ok: false, error: "METHOD_NOT_ALLOWED" },
      { status: 405, headers: corsHeaders }
    );
  }

  // -------------------------------------------------------------------------
  // 3. POST /audio/session/create
  // -------------------------------------------------------------------------
  if (pathname === "/audio/session/create") {
    if (request.method !== "POST") {
      return Response.json(
        { ok: false, error: "METHOD_NOT_ALLOWED" },
        { status: 405, headers: corsHeaders }
      );
    }

    const auth = await authenticateMobileUser();
    if (!auth.ok) {
      return Response.json(
        { ok: false, error: auth.error, message: auth.message },
        { status: auth.status || 401, headers: corsHeaders }
      );
    }

    const signingSecret = resolveRelaySigningSecret(env);
    if (!signingSecret) {
      return Response.json(
        {
          ok: false,
          error: "RELAY_SECRET_NOT_CONFIGURED",
          message: "Worker secret AUDIO_RELAY_TOKEN_SECRET is required."
        },
        { status: 500, headers: corsHeaders }
      );
    }

    const authorized = await callDoJson(coordinator, "/coordinator/session-authorize-create", {
      profileId: auth.profileId,
      deviceId: body?.deviceId,
      deviceIds: body?.deviceIds,
      sampleRate: body?.sampleRate,
      channels: body?.channels,
      bitsPerSample: body?.bitsPerSample,
      packetMs: body?.packetMs
    });
    if (!authorized.json?.ok) {
      return Response.json(authorized.json, {
        status: authorized.status || 400,
        headers: corsHeaders
      });
    }

    const {
      sessionId,
      previousSessionId,
      deviceId,
      deviceName,
      audioFormat,
      maxDurationSec,
      dailyRemainingSec,
      receiverOnline
    } = authorized.json;
    const deviceIds = Array.isArray(authorized.json.deviceIds) && authorized.json.deviceIds.length > 0
      ? authorized.json.deviceIds
      : [deviceId];

    // Cleanly terminate previous active sessions for these devices if replaced
    const previousSessionIds = [...new Set(
      [...(Array.isArray(authorized.json.previousSessionIds) ? authorized.json.previousSessionIds : []), previousSessionId]
        .filter(Boolean)
    )];
    for (const prevSessionId of previousSessionIds) {
      if (prevSessionId === sessionId) continue;
      const prevStub = getSessionStub(env, prevSessionId);
      if (prevStub) {
        const prevTerm = await callDoJson(prevStub, "/session/terminate", {
          reason: "Replaced by a new streaming session"
        }).catch(() => null);
        if (prevTerm?.json?.durationSec > 0) {
          await callDoJson(coordinator, "/coordinator/session-mark-stopped", {
            sessionId: prevSessionId,
            profileId: auth.profileId,
            durationSec: prevTerm.json.durationSec
          }).catch(() => null);
        }
      }
    }

    const sessionStub = getSessionStub(env, sessionId);
    const initRes = await callDoJson(sessionStub, "/session/init", {
      sessionId,
      deviceId,
      profileId: auth.profileId,
      audioFormat,
      maxDurationSec
    });
    if (!initRes.json?.ok) {
      return Response.json(initRes.json, { status: initRes.status || 500, headers: corsHeaders });
    }

    const ticketExp = nowMs + AUDIO_RELAY_CONSTANTS.WS_TICKET_TTL_SEC * 1000;
    const wsTicket = await signWsTicket(
      {
        sessionId,
        deviceId,
        profileId: auth.profileId,
        role: "transmitter",
        iat: nowMs,
        exp: ticketExp,
        jti: crypto.randomUUID()
      },
      signingSecret
    );

    return Response.json(
      {
        ok: true,
        sessionId,
        deviceId,
        deviceIds,
        deviceName,
        wsPath: "/audio/connect",
        wsTicket,
        ticketExpiresAt: ticketExp,
        expiresAt: initRes.json.expiresAt,
        maxDurationSec,
        dailyRemainingSec,
        receiverOnline,
        audioFormat
      },
      { status: 200, headers: corsHeaders }
    );
  }

  // -------------------------------------------------------------------------
  // 4. POST /audio/session/join (Receiver join/poll, Transmitter reconnect, or Stop)
  // -------------------------------------------------------------------------
  if (pathname === "/audio/session/join") {
    if (request.method !== "POST") {
      return Response.json(
        { ok: false, error: "METHOD_NOT_ALLOWED" },
        { status: 405, headers: corsHeaders }
      );
    }

    const signingSecret = resolveRelaySigningSecret(env);
    if (!signingSecret) {
      return Response.json(
        {
          ok: false,
          error: "RELAY_SECRET_NOT_CONFIGURED",
          message: "Worker secret AUDIO_RELAY_TOKEN_SECRET is required."
        },
        { status: 500, headers: corsHeaders }
      );
    }

    const deviceToken = getDeviceTokenFromHeaders(request);

    // Role A: ESP32-S3 Receiver join/poll
    if (deviceToken) {
      const deviceId = coerceOptionalString(
        body?.deviceId || request.headers.get("X-LoveBot-Device-Id")
      );
      const authJoin = await callDoJson(coordinator, "/coordinator/session-authorize-join", {
        role: "receiver",
        deviceId,
        deviceToken,
        sessionId: body?.sessionId
      });
      if (!authJoin.json?.ok) {
        return Response.json(authJoin.json, { status: authJoin.status || 401, headers: corsHeaders });
      }
      if (!authJoin.json.hasActiveSession) {
        return Response.json(authJoin.json, { status: 200, headers: corsHeaders });
      }

      const { sessionId, profileId } = authJoin.json;
      const sessionStub = getSessionStub(env, sessionId);
      const statusRes = await callDoJson(sessionStub, "/session/status", {}, "GET");
      if (!statusRes.json?.ok) {
        await callDoJson(coordinator, "/coordinator/session-mark-stopped", {
          sessionId,
          profileId,
          durationSec: 0
        }).catch(() => null);
        return Response.json(
          { ok: true, hasActiveSession: false, status: "waiting_for_transmitter", deviceId },
          { status: 200, headers: corsHeaders }
        );
      }

      const ticketExp = nowMs + AUDIO_RELAY_CONSTANTS.WS_TICKET_TTL_SEC * 1000;
      const wsTicket = await signWsTicket(
        {
          sessionId,
          deviceId,
          profileId,
          role: "receiver",
          iat: nowMs,
          exp: ticketExp,
          jti: crypto.randomUUID()
        },
        signingSecret
      );

      return Response.json(
        {
          ok: true,
          hasActiveSession: true,
          sessionId,
          deviceId,
          wsPath: "/audio/connect",
          wsTicket,
          ticketExpiresAt: ticketExp,
          expiresAt: statusRes.json.expiresAt,
          maxDurationSec: statusRes.json.maxDurationSec,
          remainingSec: statusRes.json.remainingSec,
          audioFormat: statusRes.json.audioFormat
        },
        { status: 200, headers: corsHeaders }
      );
    }

    // Role B: Mobile 1 Transmitter ticket refresh / status / stop
    const auth = await authenticateMobileUser();
    if (!auth.ok) {
      return Response.json(
        { ok: false, error: auth.error, message: auth.message },
        { status: auth.status || 401, headers: corsHeaders }
      );
    }

    const requestedSessionId = coerceOptionalString(body?.sessionId);
    const authJoin = await callDoJson(coordinator, "/coordinator/session-authorize-join", {
      role: "transmitter",
      profileId: auth.profileId,
      sessionId: requestedSessionId
    });
    if (!authJoin.json?.ok) {
      if (String(body?.action || "").toLowerCase() === "stop") {
        return Response.json({ ok: true, stopped: true }, { status: 200, headers: corsHeaders });
      }
      return Response.json(authJoin.json, { status: authJoin.status || 404, headers: corsHeaders });
    }

    const { sessionId, deviceId, receiverOnline } = authJoin.json;
    const sessionStub = getSessionStub(env, sessionId);

    if (String(body?.action || "").toLowerCase() === "stop") {
      const term = await callDoJson(sessionStub, "/session/terminate", {
        reason: body?.reason || "Stopped by user"
      });
      await callDoJson(coordinator, "/coordinator/session-mark-stopped", {
        sessionId,
        profileId: auth.profileId,
        durationSec: term.json?.durationSec || 0
      });
      return Response.json(
        { ok: true, stopped: true, sessionId, durationSec: term.json?.durationSec || 0 },
        { status: 200, headers: corsHeaders }
      );
    }

    const statusRes = await callDoJson(sessionStub, "/session/status", {}, "GET");
    if (!statusRes.json?.ok) {
      return Response.json(statusRes.json, { status: 410, headers: corsHeaders });
    }

    const ticketExp = nowMs + AUDIO_RELAY_CONSTANTS.WS_TICKET_TTL_SEC * 1000;
    const wsTicket = await signWsTicket(
      {
        sessionId,
        deviceId,
        profileId: auth.profileId,
        role: "transmitter",
        iat: nowMs,
        exp: ticketExp,
        jti: crypto.randomUUID()
      },
      signingSecret
    );

    return Response.json(
      {
        ok: true,
        hasActiveSession: true,
        sessionId,
        deviceId,
        wsPath: "/audio/connect",
        wsTicket,
        ticketExpiresAt: ticketExp,
        expiresAt: statusRes.json.expiresAt,
        maxDurationSec: statusRes.json.maxDurationSec,
        remainingSec: statusRes.json.remainingSec,
        receiverOnline,
        transmitterConnected: statusRes.json.transmitterConnected,
        receiverConnected: statusRes.json.receiverConnected,
        audioFormat: statusRes.json.audioFormat
      },
      { status: 200, headers: corsHeaders }
    );
  }

  return null;
}
