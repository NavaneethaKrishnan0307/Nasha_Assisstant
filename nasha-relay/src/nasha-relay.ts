import { DurableObject } from "cloudflare:workers";
import {
  generateOpaqueToken,
  generatePairingCode,
  hashSecret,
  isValidDeviceId,
  normalizePairingCode,
  verifySecretHash,
} from "./auth.ts";
import {
  AuthVerifyRequest,
  AuthVerifyResponse,
  DEFAULT_PAIRING_TTL_SECONDS,
  DeviceRecord,
  PairingCodeRecord,
  PairClaimRequest,
  PairRevokeRequest,
  PairStartRequest,
} from "./pairing.ts";
import {
  ClientRole,
  DEFAULT_MAX_AUDIO_FRAME_BYTES,
  DEFAULT_MAX_CONTROL_BYTES,
  DEFAULT_RATE_LIMIT_PER_SEC,
  isBinaryAnimFrame,
  makeControlJson,
  validateBinaryAnimFrame,
  validateBinaryAudioFrame,
  validateControlMessage,
} from "./protocol.ts";

export interface Env {
  NASHA_RELAY: DurableObjectNamespace<NashaRelay>;
  PAIRING_TTL_SECONDS?: string;
  MAX_CONTROL_BYTES?: string;
  MAX_AUDIO_FRAME_BYTES?: string;
  RATE_LIMIT_PER_SEC?: string;
  RELAY_PEPPER?: string;
}

interface RateWindow {
  windowStartMs: number;
  count: number;
}

interface LiveSocket {
  ws: WebSocket;
  role: ClientRole;
  connectedAt: number;
  rate: RateWindow;
}

const REGISTRY_DEVICE_PREFIX = "dev:";
const REGISTRY_CODE_PREFIX = "code:";
const MAX_TTS_CLIP_BYTES = 3_000_000;
const TTS_CLIP_TTL_MS = 60_000;

interface TtsClipEntry {
  data: ArrayBuffer;
  expiresAt: number;
}

/**
 * Single Durable Object class serving two isolated roles:
 *   1. Global pairing/credential registry (stub name: "pairing:global")
 *      - Stores ONLY SHA-256 hashes of device/app tokens + short-lived pairing codes.
 *   2. Per-device WebSocket relay room (stub name: "device:<deviceId>")
 *      - Maintains at most one active ESP32 socket and one active Android socket.
 *      - Forwards validated JSON control messages & binary NSHR PCM frames unchanged.
 *      - Stores ZERO audio recordings.
 */
export class NashaRelay extends DurableObject<Env> {
  private sessions = new Map<ClientRole, LiveSocket>();
  private ttsClips = new Map<string, TtsClipEntry>();
  private deviceId: string = "";

  private get maxControlBytes(): number {
    return Number(this.env.MAX_CONTROL_BYTES) || DEFAULT_MAX_CONTROL_BYTES;
  }

  private get maxAudioFrameBytes(): number {
    return Number(this.env.MAX_AUDIO_FRAME_BYTES) || DEFAULT_MAX_AUDIO_FRAME_BYTES;
  }

  private get rateLimitPerSec(): number {
    return Number(this.env.RATE_LIMIT_PER_SEC) || DEFAULT_RATE_LIMIT_PER_SEC;
  }

  private get pairingTtlMs(): number {
    const sec = Number(this.env.PAIRING_TTL_SECONDS) || DEFAULT_PAIRING_TTL_SECONDS;
    return Math.max(60, Math.min(900, sec)) * 1000;
  }

  private get pepper(): string {
    return this.env.RELAY_PEPPER ?? "";
  }

  override async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);
    const path = url.pathname;

    // ------------------------------------------------------------------
    // A. Pairing & Credential Registry internal endpoints
    // ------------------------------------------------------------------
    if (path === "/internal/pair/start" && request.method === "POST") {
      return this.handlePairStart(request);
    }
    if (path === "/internal/pair/claim" && request.method === "POST") {
      return this.handlePairClaim(request);
    }
    if (path === "/internal/pair/revoke" && request.method === "POST") {
      return this.handlePairRevoke(request);
    }
    if (path === "/internal/auth/verify" && request.method === "POST") {
      return this.handleAuthVerify(request);
    }

    // ------------------------------------------------------------------
    // B. Per-device WebSocket room endpoints
    // ------------------------------------------------------------------
    if (path === "/internal/room/disconnect" && request.method === "POST") {
      this.closeAllSockets(4003, "CREDENTIALS_REVOKED");
      return Response.json({ ok: true });
    }

    if (path === "/internal/room/status" && request.method === "GET") {
      return Response.json({
        ok: true,
        deviceId: this.deviceId,
        deviceOnline: this.sessions.has("device"),
        appOnline: this.sessions.has("app"),
      });
    }

    const ttsMatch = path.match(/^\/internal\/tts\/([a-zA-Z0-9_-]{4,64})$/);
    if (ttsMatch) {
      this.pruneExpiredTtsClips();
      const clipId = ttsMatch[1];
      if (request.method === "PUT") {
        const buf = await request.arrayBuffer();
        if (buf.byteLength === 0 || buf.byteLength > MAX_TTS_CLIP_BYTES) {
          return Response.json(
            { ok: false, error: "INVALID_TTS_CLIP_SIZE", bytes: buf.byteLength },
            { status: 400 }
          );
        }
        this.ttsClips.set(clipId, {
          data: buf,
          expiresAt: Date.now() + TTS_CLIP_TTL_MS,
        });
        return Response.json({ ok: true, clipId, bytes: buf.byteLength });
      }
      if (request.method === "GET") {
        const entry = this.ttsClips.get(clipId);
        if (!entry) {
          return Response.json({ ok: false, error: "TTS_CLIP_NOT_FOUND" }, { status: 404 });
        }
        // Keep briefly (10s) for one retry, then auto-expire; zero persistent storage.
        entry.expiresAt = Math.min(entry.expiresAt, Date.now() + 10_000);
        return new Response(entry.data, {
          status: 200,
          headers: {
            "Content-Type": "application/octet-stream",
            "Content-Length": String(entry.data.byteLength),
            "Cache-Control": "no-store",
          },
        });
      }
    }

    if (path === "/internal/room/ws") {
      if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
        return Response.json({ ok: false, error: "WEBSOCKET_REQUIRED" }, { status: 426 });
      }
      const role = url.searchParams.get("role");
      const deviceId = url.searchParams.get("deviceId") ?? "";
      if ((role !== "device" && role !== "app") || !isValidDeviceId(deviceId)) {
        return Response.json({ ok: false, error: "INVALID_ROOM_PARAMS" }, { status: 400 });
      }
      return this.acceptWebSocket(role, deviceId);
    }

    return Response.json({ ok: false, error: "NOT_FOUND" }, { status: 404 });
  }

  // ------------------------------------------------------------------
  // Pairing Registry Handlers
  // ------------------------------------------------------------------
  private async handlePairStart(request: Request): Promise<Response> {
    const body = (await request.json().catch(() => null)) as PairStartRequest | null;
    const deviceId = (body?.deviceId ?? "").trim();
    if (!isValidDeviceId(deviceId)) {
      return Response.json(
        { ok: false, error: "INVALID_DEVICE_ID", message: "deviceId must be 4-64 chars [a-zA-Z0-9_-]." },
        { status: 400 }
      );
    }

    const now = Date.now();
    const deviceName = (body?.deviceName ?? "Nasha ESP32-S3").trim().slice(0, 48) || "Nasha ESP32-S3";
    const deviceToken = generateOpaqueToken(32);
    const deviceTokenHash = await hashSecret(deviceToken, this.pepper);

    // Generate a unique 6-character pairing code
    let pairingCode = generatePairingCode(6);
    for (let i = 0; i < 5; i++) {
      const existing = await this.ctx.storage.get<PairingCodeRecord>(REGISTRY_CODE_PREFIX + pairingCode);
      if (!existing || existing.expiresAt < now || existing.claimed) break;
      pairingCode = generatePairingCode(6);
    }

    const existingDev = await this.ctx.storage.get<DeviceRecord>(REGISTRY_DEVICE_PREFIX + deviceId);
    const record: DeviceRecord = {
      deviceId,
      deviceName,
      deviceTokenHash,
      appTokenHash: existingDev?.revoked ? null : (existingDev?.appTokenHash ?? null),
      paired: existingDev?.revoked ? false : (existingDev?.paired ?? false),
      revoked: false,
      createdAt: existingDev?.createdAt ?? now,
      updatedAt: now,
      pairedAt: existingDev?.revoked ? null : (existingDev?.pairedAt ?? null),
    };

    const codeRecord: PairingCodeRecord = {
      code: pairingCode,
      deviceId,
      deviceName,
      expiresAt: now + this.pairingTtlMs,
      claimed: false,
      createdAt: now,
    };

    await this.ctx.storage.put(REGISTRY_DEVICE_PREFIX + deviceId, record);
    await this.ctx.storage.put(REGISTRY_CODE_PREFIX + pairingCode, codeRecord);

    return Response.json({
      ok: true,
      deviceId,
      deviceName,
      pairingCode,
      expiresAt: codeRecord.expiresAt,
      deviceToken,
    });
  }

  private async handlePairClaim(request: Request): Promise<Response> {
    const body = (await request.json().catch(() => null)) as PairClaimRequest | null;
    const code = normalizePairingCode(body?.pairingCode ?? "");
    if (code.length !== 6) {
      return Response.json(
        { ok: false, error: "INVALID_PAIRING_CODE", message: "pairingCode must be 6 characters." },
        { status: 400 }
      );
    }

    const now = Date.now();
    const codeRecord = await this.ctx.storage.get<PairingCodeRecord>(REGISTRY_CODE_PREFIX + code);
    if (!codeRecord || codeRecord.claimed || codeRecord.expiresAt < now) {
      return Response.json(
        { ok: false, error: "PAIRING_CODE_EXPIRED", message: "Pairing code is invalid or expired." },
        { status: 404 }
      );
    }

    const deviceRecord = await this.ctx.storage.get<DeviceRecord>(REGISTRY_DEVICE_PREFIX + codeRecord.deviceId);
    if (!deviceRecord || deviceRecord.revoked) {
      return Response.json(
        { ok: false, error: "DEVICE_NOT_AVAILABLE", message: "Device is not available for pairing." },
        { status: 404 }
      );
    }

    const appToken = generateOpaqueToken(32);
    const appTokenHash = await hashSecret(appToken, this.pepper);

    deviceRecord.appTokenHash = appTokenHash;
    deviceRecord.paired = true;
    deviceRecord.pairedAt = now;
    deviceRecord.updatedAt = now;
    codeRecord.claimed = true;

    await this.ctx.storage.put(REGISTRY_DEVICE_PREFIX + deviceRecord.deviceId, deviceRecord);
    await this.ctx.storage.delete(REGISTRY_CODE_PREFIX + code);

    return Response.json({
      ok: true,
      deviceId: deviceRecord.deviceId,
      deviceName: deviceRecord.deviceName,
      appToken,
      pairedAt: now,
      wsPath: `/v1/app/${deviceRecord.deviceId}/ws`,
    });
  }

  private async handlePairRevoke(request: Request): Promise<Response> {
    const body = (await request.json().catch(() => null)) as PairRevokeRequest | null;
    const deviceId = (body?.deviceId ?? "").trim();
    if (!isValidDeviceId(deviceId)) {
      return Response.json({ ok: false, error: "INVALID_DEVICE_ID" }, { status: 400 });
    }

    const deviceRecord = await this.ctx.storage.get<DeviceRecord>(REGISTRY_DEVICE_PREFIX + deviceId);
    if (!deviceRecord) {
      return Response.json({ ok: false, error: "DEVICE_NOT_FOUND" }, { status: 404 });
    }

    deviceRecord.revoked = true;
    deviceRecord.paired = false;
    deviceRecord.appTokenHash = null;
    deviceRecord.deviceTokenHash = "";
    deviceRecord.updatedAt = Date.now();
    await this.ctx.storage.put(REGISTRY_DEVICE_PREFIX + deviceId, deviceRecord);

    return Response.json({ ok: true, deviceId, revoked: true });
  }

  private async handleAuthVerify(request: Request): Promise<Response> {
    const body = (await request.json().catch(() => null)) as AuthVerifyRequest | null;
    if (!body || !isValidDeviceId(body.deviceId ?? "") || (body.role !== "device" && body.role !== "app")) {
      return Response.json({ ok: false, error: "INVALID_AUTH_REQUEST" } satisfies AuthVerifyResponse, { status: 400 });
    }

    const record = await this.ctx.storage.get<DeviceRecord>(REGISTRY_DEVICE_PREFIX + body.deviceId);
    if (!record || record.revoked) {
      return Response.json({ ok: false, error: "DEVICE_REVOKED_OR_NOT_FOUND" } satisfies AuthVerifyResponse, { status: 401 });
    }

    const expectedHash = body.role === "device" ? record.deviceTokenHash : (record.appTokenHash ?? "");
    const valid = await verifySecretHash(body.token, expectedHash, this.pepper);
    if (!valid) {
      return Response.json({ ok: false, error: "INVALID_CREDENTIALS" } satisfies AuthVerifyResponse, { status: 401 });
    }

    return Response.json({
      ok: true,
      deviceId: record.deviceId,
      deviceName: record.deviceName,
    } satisfies AuthVerifyResponse);
  }

  // ------------------------------------------------------------------
  // Per-Device WebSocket Relay Room
  // ------------------------------------------------------------------
  private acceptWebSocket(role: ClientRole, deviceId: string): Response {
    this.deviceId = deviceId;
    const peerRole: ClientRole = role === "device" ? "app" : "device";

    // Replace duplicate connection for the same role cleanly
    const existing = this.sessions.get(role);
    if (existing) {
      try {
        existing.ws.send(
          makeControlJson({ type: "disconnect", reason: "replaced_by_new_connection", role })
        );
        existing.ws.close(4001, "REPLACED");
      } catch {
        // ignore close errors on stale socket
      }
      this.sessions.delete(role);
    }

    const pair = new WebSocketPair();
    const clientWs = pair[0];
    const serverWs = pair[1];
    serverWs.accept();

    const session: LiveSocket = {
      ws: serverWs,
      role,
      connectedAt: Date.now(),
      rate: { windowStartMs: Date.now(), count: 0 },
    };
    this.sessions.set(role, session);

    const peerOnline = this.sessions.has(peerRole);
    this.safeSend(
      serverWs,
      makeControlJson({
        type: "ready",
        role,
        deviceId,
        peerOnline,
      })
    );

    // Notify peer that this client came online
    const peer = this.sessions.get(peerRole);
    if (peer) {
      this.safeSend(
        peer.ws,
        makeControlJson({
          type: "ready",
          role: peerRole,
          deviceId,
          peerOnline: true,
        })
      );
    }

    serverWs.addEventListener("message", (event: MessageEvent) => {
      this.handleSocketMessage(session, event.data);
    });

    serverWs.addEventListener("close", () => {
      this.handleSocketClose(session);
    });

    serverWs.addEventListener("error", () => {
      this.handleSocketClose(session);
    });

    return new Response(null, { status: 101, webSocket: clientWs });
  }

  private checkRateLimit(session: LiveSocket): boolean {
    const now = Date.now();
    if (now - session.rate.windowStartMs >= 1000) {
      session.rate.windowStartMs = now;
      session.rate.count = 0;
    }
    session.rate.count++;
    return session.rate.count <= this.rateLimitPerSec;
  }

  private handleSocketMessage(sender: LiveSocket, data: unknown): void {
    if (!this.checkRateLimit(sender)) {
      this.safeSend(
        sender.ws,
        makeControlJson({
          type: "error",
          code: "RATE_LIMITED",
          message: `Exceeded ${this.rateLimitPerSec} messages/sec.`,
        })
      );
      return;
    }

    const peerRole: ClientRole = sender.role === "device" ? "app" : "device";
    const peer = this.sessions.get(peerRole);

    if (typeof data === "string") {
      const checked = validateControlMessage(data, this.maxControlBytes);
      if (!checked.ok) {
        this.safeSend(
          sender.ws,
          makeControlJson({ type: "error", code: checked.code, message: checked.message })
        );
        return;
      }

      const msg = checked.msg;
      if (msg.type === "ping") {
        this.safeSend(
          sender.ws,
          makeControlJson({
            type: "pong",
            sessionId: msg.sessionId,
            peerOnline: Boolean(peer),
          })
        );
        return;
      }

      if (msg.type === "hello") {
        this.safeSend(
          sender.ws,
          makeControlJson({
            type: "ready",
            role: sender.role,
            deviceId: this.deviceId,
            peerOnline: Boolean(peer),
          })
        );
        return;
      }

      if (!peer) {
        this.safeSend(
          sender.ws,
          makeControlJson({
            type: "error",
            code: "PEER_OFFLINE",
            sessionId: msg.sessionId,
            message: `${peerRole} is currently offline.`,
          })
        );
        return;
      }

      // Forward validated JSON control frame to peer unchanged
      this.safeSend(peer.ws, data);
      return;
    }

    if (data instanceof ArrayBuffer) {
      if (isBinaryAnimFrame(data)) {
        const checkedAnim = validateBinaryAnimFrame(data, this.maxAudioFrameBytes);
        if (!checkedAnim.ok) {
          this.safeSend(
            sender.ws,
            makeControlJson({ type: "error", code: checkedAnim.code, message: checkedAnim.message })
          );
          return;
        }
        if (!peer) {
          this.safeSend(
            sender.ws,
            makeControlJson({
              type: "anim_control",
              event: "error",
              code: "PEER_OFFLINE",
              message: `${peerRole} is currently offline.`,
            })
          );
          return;
        }
        // Forward binary LBST/LBDT/LBED animation frame unchanged
        this.safeSendBinary(peer.ws, data);
        return;
      }

      const checked = validateBinaryAudioFrame(data, this.maxAudioFrameBytes);
      if (!checked.ok) {
        this.safeSend(
          sender.ws,
          makeControlJson({ type: "error", code: checked.code, message: checked.message })
        );
        return;
      }
      if (!peer) {
        // Drop silently when peer is offline — NEVER store audio recordings
        return;
      }
      // Forward binary NSHR audio frame unchanged
      this.safeSendBinary(peer.ws, data);
      return;
    }

    this.safeSend(
      sender.ws,
      makeControlJson({
        type: "error",
        code: "UNSUPPORTED_FRAME_TYPE",
        message: "Only UTF-8 JSON control frames and binary NSHR frames are accepted.",
      })
    );
  }

  private handleSocketClose(closed: LiveSocket): void {
    const current = this.sessions.get(closed.role);
    if (current !== closed) return;
    this.sessions.delete(closed.role);

    const peerRole: ClientRole = closed.role === "device" ? "app" : "device";
    const peer = this.sessions.get(peerRole);
    if (peer) {
      this.safeSend(
        peer.ws,
        makeControlJson({
          type: "disconnect",
          role: closed.role,
          deviceId: this.deviceId,
          peerOnline: false,
          reason: "peer_disconnected",
        })
      );
    }
  }

  private closeAllSockets(code: number, reason: string): void {
    for (const [, s] of this.sessions) {
      try {
        s.ws.send(makeControlJson({ type: "disconnect", reason }));
        s.ws.close(code, reason);
      } catch {
        // ignore
      }
    }
    this.sessions.clear();
  }

  private safeSend(ws: WebSocket, text: string): void {
    try {
      ws.send(text);
    } catch {
      // ignore send failure on closing socket
    }
  }

  private safeSendBinary(ws: WebSocket, buf: ArrayBuffer): void {
    try {
      ws.send(buf);
    } catch {
      // ignore send failure on closing socket
    }
  }

  private pruneExpiredTtsClips(): void {
    const now = Date.now();
    for (const [id, entry] of this.ttsClips) {
      if (entry.expiresAt <= now) {
        this.ttsClips.delete(id);
      }
    }
  }
}
