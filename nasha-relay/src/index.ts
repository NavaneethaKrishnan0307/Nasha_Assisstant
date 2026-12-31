import {
  extractHeaderToken,
  hasCredentialsInUrl,
  isValidDeviceId,
} from "./auth.ts";
import { Env, NashaRelay } from "./nasha-relay.ts";
import { AuthVerifyResponse } from "./pairing.ts";

export { NashaRelay };

const CORS_HEADERS: Record<string, string> = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, PUT, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, Authorization, X-Nasha-Token",
};

function jsonResponse(body: unknown, status: number = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json",
      ...CORS_HEADERS,
    },
  });
}

function getRegistryStub(env: Env): DurableObjectStub<NashaRelay> {
  return env.NASHA_RELAY.get(env.NASHA_RELAY.idFromName("pairing:global"));
}

function getRoomStub(env: Env, deviceId: string): DurableObjectStub<NashaRelay> {
  return env.NASHA_RELAY.get(env.NASHA_RELAY.idFromName(`device:${deviceId}`));
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: CORS_HEADERS });
    }

    const url = new URL(request.url);
    const pathname = url.pathname;

    // Never allow credentials in URL query strings
    if (hasCredentialsInUrl(url)) {
      return jsonResponse(
        {
          ok: false,
          error: "CREDENTIALS_IN_URL_FORBIDDEN",
          message: "Pass tokens in the Authorization: Bearer <token> or X-Nasha-Token header.",
        },
        400
      );
    }

    if (pathname === "/health" && request.method === "GET") {
      return jsonResponse({
        ok: true,
        service: "nasha-relay",
        protocolVersion: 1,
        timestamp: Date.now(),
      });
    }

    // ------------------------------------------------------------------
    // Pairing API
    // ------------------------------------------------------------------
    if (pathname === "/v1/pair/start" && request.method === "POST") {
      const registry = getRegistryStub(env);
      const res = await registry.fetch("https://do.local/internal/pair/start", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: request.body,
      });
      const data = await res.json();
      return jsonResponse(data, res.status);
    }

    if (pathname === "/v1/pair/claim" && request.method === "POST") {
      const registry = getRegistryStub(env);
      const res = await registry.fetch("https://do.local/internal/pair/claim", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: request.body,
      });
      const data = await res.json();
      return jsonResponse(data, res.status);
    }

    if (pathname === "/v1/pair/revoke" && request.method === "POST") {
      const token = extractHeaderToken(request);
      const body = (await request.json().catch(() => null)) as { deviceId?: string } | null;
      const deviceId = (body?.deviceId ?? "").trim();
      if (!isValidDeviceId(deviceId) || !token) {
        return jsonResponse(
          { ok: false, error: "UNAUTHORIZED", message: "Valid deviceId and Authorization header required." },
          401
        );
      }

      const registry = getRegistryStub(env);
      // Accept either the device's token OR the paired app's token to revoke
      const devCheck = await registry.fetch("https://do.local/internal/auth/verify", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ deviceId, role: "device", token }),
      });
      const appCheck =
        devCheck.ok
          ? devCheck
          : await registry.fetch("https://do.local/internal/auth/verify", {
              method: "POST",
              headers: { "Content-Type": "application/json" },
              body: JSON.stringify({ deviceId, role: "app", token }),
            });

      if (!appCheck.ok) {
        return jsonResponse({ ok: false, error: "INVALID_CREDENTIALS" }, 401);
      }

      const revokeRes = await registry.fetch("https://do.local/internal/pair/revoke", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ deviceId }),
      });
      const room = getRoomStub(env, deviceId);
      await room.fetch("https://do.local/internal/room/disconnect", { method: "POST" });

      const data = await revokeRes.json();
      return jsonResponse(data, revokeRes.status);
    }

    // ------------------------------------------------------------------
    // Ephemeral HTTPS TTS Clip Relay (single-shot cross-network delivery)
    //   PUT /v1/tts/{deviceId}/{clipId}  (role: app)
    //   GET /v1/tts/{deviceId}/{clipId}  (role: device)
    // ------------------------------------------------------------------
    const ttsMatch = pathname.match(/^\/v1\/tts\/([a-zA-Z0-9][a-zA-Z0-9_-]{3,63})\/([a-zA-Z0-9_-]{4,64})$/);
    if (ttsMatch && (request.method === "PUT" || request.method === "GET")) {
      const deviceId = ttsMatch[1];
      const clipId = ttsMatch[2];
      const role = request.method === "PUT" ? "app" : "device";
      const token = extractHeaderToken(request);
      if (!token) {
        return jsonResponse({ ok: false, error: "MISSING_TOKEN" }, 401);
      }

      const registry = getRegistryStub(env);
      const authRes = await registry.fetch("https://do.local/internal/auth/verify", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ deviceId, role, token }),
      });
      const authJson = (await authRes.json()) as AuthVerifyResponse;
      if (!authRes.ok || !authJson.ok) {
        return jsonResponse({ ok: false, error: authJson.error ?? "UNAUTHORIZED" }, 401);
      }

      const room = getRoomStub(env, deviceId);
      const res = await room.fetch(`https://do.local/internal/tts/${clipId}`, {
        method: request.method,
        headers: request.method === "PUT" ? { "Content-Type": "application/octet-stream" } : undefined,
        body: request.method === "PUT" ? request.body : undefined,
      });
      if (request.method === "GET" && res.ok) {
        return new Response(res.body, {
          status: 200,
          headers: {
            "Content-Type": "application/octet-stream",
            "Content-Length": res.headers.get("Content-Length") ?? "",
            "Cache-Control": "no-store",
            ...CORS_HEADERS,
          },
        });
      }
      const data = await res.json();
      return jsonResponse(data, res.status);
    }

    // ------------------------------------------------------------------
    // WebSocket Routes:
    //   GET /v1/device/{deviceId}/ws
    //   GET /v1/app/{deviceId}/ws
    // ------------------------------------------------------------------
    const wsMatch = pathname.match(/^\/v1\/(device|app)\/([a-zA-Z0-9][a-zA-Z0-9_-]{3,63})\/ws$/);
    if (wsMatch) {
      if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
        return jsonResponse(
          { ok: false, error: "WEBSOCKET_UPGRADE_REQUIRED", message: "Connect via wss:// WebSocket Upgrade." },
          426
        );
      }

      const role = wsMatch[1] as "device" | "app";
      const deviceId = wsMatch[2];
      const token = extractHeaderToken(request);
      if (!token) {
        return jsonResponse(
          { ok: false, error: "MISSING_TOKEN", message: "Authorization: Bearer <token> header is required." },
          401
        );
      }

      const registry = getRegistryStub(env);
      const authRes = await registry.fetch("https://do.local/internal/auth/verify", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ deviceId, role, token }),
      });
      const authJson = (await authRes.json()) as AuthVerifyResponse;
      if (!authRes.ok || !authJson.ok) {
        return jsonResponse(
          { ok: false, error: authJson.error ?? "UNAUTHORIZED" },
          401
        );
      }

      const room = getRoomStub(env, deviceId);
      const upgradeHeaders = new Headers(request.headers);
      return room.fetch(`https://do.local/internal/room/ws?role=${role}&deviceId=${encodeURIComponent(deviceId)}`, {
        method: "GET",
        headers: upgradeHeaders,
      });
    }

    return jsonResponse({ ok: false, error: "NOT_FOUND" }, 404);
  },
} satisfies ExportedHandler<Env>;
