/**
 * Phase 3 Live End-to-End Test for nasha-relay
 * Tests the deployed Cloudflare Worker + Durable Object with TWO independent WSS clients
 * using Node's built-in node:tls (zero external dependencies, supports Authorization headers).
 */

import assert from "node:assert/strict";
import crypto from "node:crypto";
import tls from "node:tls";

const BASE_URL = (process.env.NASHA_RELAY_URL || "https://nasha-relay.navaneethakrishnan0307.workers.dev").replace(/\/$/, "");
const parsedBase = new URL(BASE_URL);
const HOST = parsedBase.hostname;
const PORT = parsedBase.port ? Number(parsedBase.port) : 443;

const BINARY_MAGIC = "NSHR";

function fnv1a32(input) {
  let hash = 0x811c9dc5;
  for (let i = 0; i < input.length; i++) {
    hash ^= input.charCodeAt(i) & 0xff;
    hash = Math.imul(hash, 0x01000193);
  }
  return hash >>> 0;
}

function encodeNshr(streamType, seq, sampleRate, sessionId, payload) {
  const buf = Buffer.alloc(24 + payload.length);
  buf.write(BINARY_MAGIC, 0, "ascii");
  buf.writeUInt8(1, 4);
  buf.writeUInt8(streamType, 5);
  buf.writeUInt8(1, 6);
  buf.writeUInt8(16, 7);
  buf.writeUInt32LE(seq >>> 0, 8);
  buf.writeUInt32LE(sampleRate >>> 0, 12);
  buf.writeUInt32LE(fnv1a32(sessionId), 16);
  buf.writeUInt16LE(payload.length, 20);
  buf.writeUInt16LE(1, 22);
  Buffer.from(payload).copy(buf, 24);
  return buf;
}

function encodeClientFrame(opcode, payloadBuf) {
  const mask = crypto.randomBytes(4);
  const len = payloadBuf.length;
  let header;
  if (len < 126) {
    header = Buffer.alloc(2);
    header[0] = 0x80 | opcode;
    header[1] = 0x80 | len;
  } else if (len < 65536) {
    header = Buffer.alloc(4);
    header[0] = 0x80 | opcode;
    header[1] = 0x80 | 126;
    header.writeUInt16BE(len, 2);
  } else {
    throw new Error("payload too large for test helper");
  }
  const masked = Buffer.alloc(len);
  for (let i = 0; i < len; i++) {
    masked[i] = payloadBuf[i] ^ mask[i & 3];
  }
  return Buffer.concat([header, mask, masked]);
}

function connectWs(path, token) {
  return new Promise((resolve, reject) => {
    const key = crypto.randomBytes(16).toString("base64");
    const socket = tls.connect({ host: HOST, port: PORT, servername: HOST }, () => {
      const req = [
        `GET ${path} HTTP/1.1`,
        `Host: ${HOST}`,
        "Upgrade: websocket",
        "Connection: Upgrade",
        `Sec-WebSocket-Key: ${key}`,
        "Sec-WebSocket-Version: 13",
        ...(token ? [`Authorization: Bearer ${token}`] : []),
        "",
        "",
      ].join("\r\n");
      socket.write(req);
    });

    let raw = Buffer.alloc(0);
    let upgraded = false;
    const queue = [];
    const waiters = [];

    function pushMessage(msg) {
      if (waiters.length > 0) {
        waiters.shift().resolve(msg);
      } else {
        queue.push(msg);
      }
    }

    function parseFrames() {
      while (raw.length >= 2) {
        const opcode = raw[0] & 0x0f;
        const masked = (raw[1] & 0x80) !== 0;
        let len = raw[1] & 0x7f;
        let offset = 2;
        if (len === 126) {
          if (raw.length < 4) return;
          len = raw.readUInt16BE(2);
          offset = 4;
        } else if (len === 127) {
          if (raw.length < 10) return;
          len = Number(raw.readBigUInt64BE(2));
          offset = 10;
        }
        const total = offset + (masked ? 4 : 0) + len;
        if (raw.length < total) return;
        const payload = raw.subarray(offset + (masked ? 4 : 0), total);
        raw = raw.subarray(total);
        if (opcode === 0x01) {
          pushMessage({ type: "text", data: payload.toString("utf8") });
        } else if (opcode === 0x02) {
          pushMessage({ type: "binary", data: Buffer.from(payload) });
        } else if (opcode === 0x08) {
          pushMessage({ type: "close" });
        }
      }
    }

    socket.on("data", (chunk) => {
      raw = Buffer.concat([raw, chunk]);
      if (!upgraded) {
        const idx = raw.indexOf("\r\n\r\n");
        if (idx === -1) return;
        const head = raw.subarray(0, idx).toString("utf8");
        raw = raw.subarray(idx + 4);
        const statusLine = head.split("\r\n")[0];
        if (!statusLine.includes(" 101 ")) {
          socket.destroy();
          return reject(new Error(`WS upgrade failed: ${statusLine}`));
        }
        upgraded = true;
        parseFrames();
        resolve({
          sendText(objOrStr) {
            const s = typeof objOrStr === "string" ? objOrStr : JSON.stringify(objOrStr);
            socket.write(encodeClientFrame(0x01, Buffer.from(s, "utf8")));
          },
          sendBinary(buf) {
            socket.write(encodeClientFrame(0x02, buf));
          },
          nextMessage(timeoutMs = 6000) {
            if (queue.length > 0) return Promise.resolve(queue.shift());
            return new Promise((res, rej) => {
              const t = setTimeout(() => rej(new Error("WS receive timeout")), timeoutMs);
              waiters.push({
                resolve(v) {
                  clearTimeout(t);
                  res(v);
                },
              });
            });
          },
          close() {
            try { socket.end(); } catch {}
          },
        });
        return;
      }
      parseFrames();
    });

    socket.on("error", reject);
  });
}

async function run() {
  console.log(`Testing live relay: ${BASE_URL}`);

  // 1. Health check
  const healthRes = await fetch(`${BASE_URL}/health`);
  assert.equal(healthRes.status, 200);
  const health = await healthRes.json();
  assert.equal(health.ok, true);
  console.log("✔ 1. /health OK:", health);

  // 2. Reject credentials in URL query string
  const badUrlRes = await fetch(`${BASE_URL}/v1/device/test-dev-01/ws?token=leak`);
  assert.equal(badUrlRes.status, 400);
  console.log("✔ 2. Query-string credentials rejected (HTTP 400)");

  // 3. Pair start (ESP32) + Pair claim (Android)
  const deviceId = `nasha-test-${crypto.randomBytes(4).toString("hex")}`;
  const startRes = await fetch(`${BASE_URL}/v1/pair/start`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId, deviceName: "Phase3 Test ESP32" }),
  });
  assert.equal(startRes.status, 200);
  const start = await startRes.json();
  assert.equal(start.pairingCode.length, 6);
  console.log(`✔ 3. /v1/pair/start OK (deviceId=${deviceId}, code=${start.pairingCode})`);

  const claimRes = await fetch(`${BASE_URL}/v1/pair/claim`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ pairingCode: start.pairingCode, appLabel: "Phase3 Test Android" }),
  });
  assert.equal(claimRes.status, 200);
  const claim = await claimRes.json();
  assert.equal(claim.deviceId, deviceId);
  assert.notEqual(claim.appToken, start.deviceToken);
  console.log("✔ 4. /v1/pair/claim OK (separate deviceToken & appToken issued)");

  // 4. Reject invalid token on WS upgrade
  let rejected = false;
  try {
    await connectWs(`/v1/device/${deviceId}/ws`, "invalid-token-xyz");
  } catch (e) {
    rejected = String(e.message).includes("401");
  }
  assert.equal(rejected, true, "expected HTTP 401 for invalid token");
  console.log("✔ 5. Invalid WS credentials rejected (HTTP 401)");

  // 5. Connect TWO independent WSS clients
  const esp = await connectWs(`/v1/device/${deviceId}/ws`, start.deviceToken);
  const espReady = JSON.parse((await esp.nextMessage()).data);
  assert.equal(espReady.type, "ready");
  assert.equal(espReady.peerOnline, false);

  const app = await connectWs(`/v1/app/${deviceId}/ws`, claim.appToken);
  const appReady = JSON.parse((await app.nextMessage()).data);
  assert.equal(appReady.type, "ready");
  assert.equal(appReady.peerOnline, true);

  const espPeerOnline = JSON.parse((await esp.nextMessage()).data);
  assert.equal(espPeerOnline.type, "ready");
  assert.equal(espPeerOnline.peerOnline, true);
  console.log("✔ 6. Both WSS clients connected & notified peerOnline=true");

  // 6. Ping/pong
  esp.sendText({ type: "ping", sessionId: "s-phase3" });
  const pong = JSON.parse((await esp.nextMessage()).data);
  assert.equal(pong.type, "pong");
  console.log("✔ 7. ping -> pong verified");

  // 7. Bidirectional JSON control forwarding
  const sessionId = "sess-phase3-001";
  esp.sendText({ type: "wake_detected", sessionId });
  const rxWake = JSON.parse((await app.nextMessage()).data);
  assert.equal(rxWake.type, "wake_detected");
  assert.equal(rxWake.sessionId, sessionId);

  app.sendText({ type: "thinking", sessionId });
  const rxThink = JSON.parse((await esp.nextMessage()).data);
  assert.equal(rxThink.type, "thinking");
  console.log("✔ 8. Bidirectional JSON control frames forwarded cleanly");

  // 8. Binary NSHR audio forwarding (16 kHz uplink + 24 kHz downlink)
  const micPayload = crypto.randomBytes(640); // 20ms @ 16kHz mono s16le
  esp.sendBinary(encodeNshr(1, 1, 16000, sessionId, micPayload));
  const rxMic = await app.nextMessage();
  assert.equal(rxMic.type, "binary");
  assert.equal(Buffer.compare(rxMic.data.subarray(24), micPayload), 0);

  const ttsPayload = crypto.randomBytes(960); // 20ms @ 24kHz mono s16le
  app.sendBinary(encodeNshr(2, 1, 24000, sessionId, ttsPayload));
  const rxTts = await esp.nextMessage();
  assert.equal(rxTts.type, "binary");
  assert.equal(Buffer.compare(rxTts.data.subarray(24), ttsPayload), 0);
  console.log("✔ 9. Binary NSHR 16kHz uplink & 24kHz downlink forwarded byte-for-byte");

  // 9. Revoke credentials & verify disconnect + 401 on reconnect
  const revokeRes = await fetch(`${BASE_URL}/v1/pair/revoke`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${claim.appToken}`,
    },
    body: JSON.stringify({ deviceId }),
  });
  assert.equal(revokeRes.status, 200);
  esp.close();
  app.close();

  let postRevokeRejected = false;
  try {
    await connectWs(`/v1/device/${deviceId}/ws`, start.deviceToken);
  } catch (e) {
    postRevokeRejected = String(e.message).includes("401");
  }
  assert.equal(postRevokeRejected, true);
  console.log("✔ 10. Revocation invalidated tokens (HTTP 401 on reconnect)");

  console.log("\nALL 10 PHASE 3 LIVE RELAY CHECKS PASSED!");
}

run().catch((err) => {
  console.error("PHASE 3 TEST FAILED:", err);
  process.exit(1);
});
