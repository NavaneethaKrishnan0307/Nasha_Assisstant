import test from "node:test";
import assert from "node:assert/strict";
import { DatabaseSync } from "node:sqlite";
import { createWorkerHandler } from "../src/worker.js";
import { AudioRelay, AUDIO_RELAY_CONSTANTS, signWsTicket } from "../src/audioRelayDO.js";

function createMemoryKv() {
  const map = new Map();
  return {
    async get(key, opts) {
      if (!map.has(key)) return null;
      const val = map.get(key);
      return opts && opts.type === "json" ? JSON.parse(val) : val;
    },
    async put(key, value) {
      map.set(key, String(value));
    },
    async delete(key) {
      map.delete(key);
    }
  };
}

function createFakeWebSocketPair() {
  const clientMessages = [];
  const serverMessages = [];
  let clientClosed = null;
  let serverClosed = null;

  const client = {
    sent: clientMessages,
    get closed() { return clientClosed; },
    send(data) { serverMessages.push(data); },
    close(code = 1000, reason = "") { clientClosed = { code, reason }; },
    accept() {}
  };
  const server = {
    sent: serverMessages,
    get closed() { return serverClosed; },
    send(data) { clientMessages.push(data); },
    close(code = 1000, reason = "") { serverClosed = { code, reason }; },
    accept() {}
  };
  return [client, server];
}

function createDurableObjectTestHarness({ nowFn }) {
  const instances = new Map();
  const socketsByInstance = new Map();

  function getOrCreateInstance(name) {
    if (instances.has(name)) return instances.get(name);

    const db = new DatabaseSync(":memory:");
    const attachedSockets = new Map(); // ws -> tags[]
    socketsByInstance.set(name, attachedSockets);

    const sqlAdapter = {
      exec(query, ...params) {
        const trimmed = String(query || "").trim();
        if (params.length === 0 && trimmed.includes(";") && /^CREATE\s+TABLE/i.test(trimmed)) {
          db.exec(trimmed);
          return { toArray: () => [] };
        }
        const stmt = db.prepare(trimmed);
        if (/^\s*SELECT/i.test(trimmed)) {
          const rows = stmt.all(...params);
          return { toArray: () => rows };
        }
        stmt.run(...params);
        return { toArray: () => [] };
      }
    };

    const ctx = {
      storage: {
        sql: sqlAdapter,
        async setAlarm(ts) {
          ctx.__alarmAt = ts;
        }
      },
      acceptWebSocket(ws, tags = []) {
        attachedSockets.set(ws, tags);
        ws.__role = tags[0];
      },
      getWebSockets(tag) {
        const out = [];
        for (const [ws, tags] of attachedSockets.entries()) {
          if (ws.closed) continue;
          if (!tag || tags.includes(tag)) out.push(ws);
        }
        return out;
      },
      getTags(ws) {
        return attachedSockets.get(ws) || [];
      }
    };

    const envProxy = {
      __nowProvider: nowFn,
      __createWebSocketPair: createFakeWebSocketPair,
      __createWebSocketResponse: (client, headers) => ({
        status: 101,
        webSocket: client,
        headers
      })
    };

    const instance = new AudioRelay(ctx, envProxy);
    instance.__db = db;
    instance.__ctx = ctx;
    instances.set(name, instance);
    return instance;
  }

  const binding = {
    idFromName(name) {
      return { toString: () => name, name };
    },
    get(id) {
      const instance = getOrCreateInstance(id.name || String(id));
      return {
        async fetch(request) {
          const res = await instance.fetch(request);
          // Attach handle so tests can simulate client frames arriving on server socket
          if (res.status === 101 && res.webSocket) {
            const sockets = Array.from(socketsByInstance.get(id.name).keys());
            res.__serverWs = sockets[sockets.length - 1];
            res.__doInstance = instance;
          }
          return res;
        }
      };
    }
  };

  return { binding, getOrCreateInstance, instances };
}

function buildLbraPacket({ seq = 1, sampleRate = 48000, payloadBytes = new Uint8Array([1, 2, 3, 4]) } = {}) {
  const pkt = new Uint8Array(24 + payloadBytes.length);
  const view = new DataView(pkt.buffer);
  pkt.set([0x4c, 0x42, 0x52, 0x41], 0); // LBRA
  view.setUint8(4, 1); // version
  view.setUint8(5, 1); // AUDIO_PCM
  view.setUint8(6, 1); // mono
  view.setUint8(7, 16); // 16-bit
  view.setUint32(8, seq, true);
  view.setUint32(12, sampleRate, true);
  view.setUint32(16, 100, true);
  view.setUint16(20, payloadBytes.length, true);
  view.setUint8(22, 0); // uncompressed PCM
  view.setUint8(23, 1); // non-silent
  pkt.set(payloadBytes, 24);
  return pkt;
}

const TEST_RELAY_SECRET = "test-audio-relay-signing-secret-99887766";
const MOBILE_HEADERS = {
  "Content-Type": "application/json",
  "X-LoveBot-Profile-Id": "mobile-profile-uuid-1001",
  "X-LoveBot-Device-Secret": "mobile-device-secret-token-123456"
};
const ESP_HEADERS = {
  "Content-Type": "application/json",
  "Authorization": "Bearer esp32-device-secret-token-abcdef123456"
};

test("Pairing, device auth, session creation, WebSocket ticket security, and binary LBRA relay end-to-end", async () => {
  let nowMs = 1_750_000_000_000;
  const nowProvider = () => new Date(nowMs);
  const kv = createMemoryKv();
  const harness = createDurableObjectTestHarness({ nowFn: () => nowMs });
  const worker = createWorkerHandler({ nowProvider });
  const env = {
    USER_PREFERENCES_KV: kv,
    AUDIO_RELAY: harness.binding,
    AUDIO_RELAY_TOKEN_SECRET: TEST_RELAY_SECRET
  };

  // 1. ESP32-S3 registers and receives 6-char pairing code
  const regResp = await worker.fetch(
    new Request("https://worker.local/audio/pair", {
      method: "POST",
      headers: ESP_HEADERS,
      body: JSON.stringify({ deviceId: "lovebot-s3-aabbcc", deviceName: "Living Room LoveBot" })
    }),
    env
  );
  assert.equal(regResp.status, 200);
  const regJson = await regResp.json();
  assert.equal(regJson.ok, true);
  assert.equal(regJson.pairingCode.length, 6);
  assert.equal(regJson.paired, false);

  // Mismatched ESP32 token must be rejected with 403
  const badEspResp = await worker.fetch(
    new Request("https://worker.local/audio/pair", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "Authorization": "Bearer wrong-esp32-device-token-00000000"
      },
      body: JSON.stringify({ deviceId: "lovebot-s3-aabbcc" })
    }),
    env
  );
  assert.equal(badEspResp.status, 403);

  // 2. Reject credentials in URL query parameters
  const querySecretResp = await worker.fetch(
    new Request("https://worker.local/audio/connect?ticket=abc123", {
      headers: { Upgrade: "websocket" }
    }),
    env
  );
  assert.equal(querySecretResp.status, 400);
  const querySecretJson = await querySecretResp.json();
  assert.equal(querySecretJson.error, "CREDENTIALS_IN_URL_FORBIDDEN");

  // 3. Before pairing, Mobile 1 cannot create a session for the device
  const unownedSessionResp = await worker.fetch(
    new Request("https://worker.local/audio/session/create", {
      method: "POST",
      headers: MOBILE_HEADERS,
      body: JSON.stringify({ deviceId: "lovebot-s3-aabbcc" })
    }),
    env
  );
  assert.equal(unownedSessionResp.status, 403);

  // 4. Mobile 1 claims pairing code and lists paired device
  const claimResp = await worker.fetch(
    new Request("https://worker.local/audio/pair", {
      method: "POST",
      headers: MOBILE_HEADERS,
      body: JSON.stringify({ pairingCode: regJson.pairingCode })
    }),
    env
  );
  assert.equal(claimResp.status, 200);
  const claimJson = await claimResp.json();
  assert.equal(claimJson.ok, true);
  assert.equal(claimJson.device.deviceId, "lovebot-s3-aabbcc");

  const listResp = await worker.fetch(
    new Request("https://worker.local/audio/pair", {
      method: "GET",
      headers: MOBILE_HEADERS
    }),
    env
  );
  assert.equal(listResp.status, 200);
  const listJson = await listResp.json();
  assert.equal(listJson.devices.length, 1);
  assert.equal(listJson.devices[0].receiverOnline, true);

  // 5. Before transmitter creates session, ESP32 poll on /audio/session/join waits cleanly
  const waitJoinResp = await worker.fetch(
    new Request("https://worker.local/audio/session/join", {
      method: "POST",
      headers: ESP_HEADERS,
      body: JSON.stringify({ deviceId: "lovebot-s3-aabbcc" })
    }),
    env
  );
  assert.equal(waitJoinResp.status, 200);
  const waitJoinJson = await waitJoinResp.json();
  assert.equal(waitJoinJson.hasActiveSession, false);

  // 6. Mobile 1 creates relay session -> defaults to 48kHz, 16-bit mono, 100ms
  const createResp = await worker.fetch(
    new Request("https://worker.local/audio/session/create", {
      method: "POST",
      headers: MOBILE_HEADERS,
      body: JSON.stringify({ deviceId: "lovebot-s3-aabbcc" })
    }),
    env
  );
  assert.equal(createResp.status, 200);
  const createJson = await createResp.json();
  assert.equal(createJson.ok, true);
  assert.equal(createJson.audioFormat.sampleRate, 48000);
  assert.equal(createJson.audioFormat.channels, 1);
  assert.equal(createJson.audioFormat.bitsPerSample, 16);
  assert.equal(createJson.audioFormat.packetMs, 100);
  assert.ok(createJson.wsTicket);

  // 7. ESP32-S3 joins active session -> receives receiver wsTicket
  const rxJoinResp = await worker.fetch(
    new Request("https://worker.local/audio/session/join", {
      method: "POST",
      headers: ESP_HEADERS,
      body: JSON.stringify({ deviceId: "lovebot-s3-aabbcc" })
    }),
    env
  );
  assert.equal(rxJoinResp.status, 200);
  const rxJoinJson = await rxJoinResp.json();
  assert.equal(rxJoinJson.hasActiveSession, true);
  assert.equal(rxJoinJson.sessionId, createJson.sessionId);
  assert.ok(rxJoinJson.wsTicket);

  // 8. Tampered or expired WebSocket ticket is rejected before upgrade
  const badWsResp = await worker.fetch(
    new Request("https://worker.local/audio/connect", {
      headers: {
        Upgrade: "websocket",
        Authorization: `Bearer ${createJson.wsTicket}tampered`
      }
    }),
    env
  );
  assert.equal(badWsResp.status, 401);

  const expiredTicket = await signWsTicket(
    {
      sessionId: createJson.sessionId,
      deviceId: "lovebot-s3-aabbcc",
      profileId: "mobile-profile-uuid-1001",
      role: "transmitter",
      exp: nowMs - 1000
    },
    TEST_RELAY_SECRET
  );
  const expiredWsResp = await worker.fetch(
    new Request("https://worker.local/audio/connect", {
      headers: {
        Upgrade: "websocket",
        Authorization: `Bearer ${expiredTicket}`
      }
    }),
    env
  );
  assert.equal(expiredWsResp.status, 401);

  // 9. Connect transmitter and receiver WebSockets to /audio/connect
  const txUpgrade = await worker.fetch(
    new Request("https://worker.local/audio/connect", {
      headers: {
        Upgrade: "websocket",
        Authorization: `Bearer ${createJson.wsTicket}`,
        "X-Audio-Session-Id": createJson.sessionId
      }
    }),
    env
  );
  assert.equal(txUpgrade.status, 101);
  const txServerWs = txUpgrade.__serverWs;
  const sessionDo = txUpgrade.__doInstance;

  const rxUpgrade = await worker.fetch(
    new Request("https://worker.local/audio/connect", {
      headers: {
        Upgrade: "websocket",
        Authorization: `Bearer ${rxJoinJson.wsTicket}`,
        "X-Audio-Session-Id": createJson.sessionId
      }
    }),
    env
  );
  assert.equal(rxUpgrade.status, 101);
  const rxServerWs = rxUpgrade.__serverWs;

  // Both sides receive peer_status showing transmitter & receiver connected
  const txNotices = txUpgrade.webSocket.sent.map((m) => JSON.parse(m));
  assert.ok(txNotices.some((m) => m.type === "peer_status" && m.receiverConnected === true));

  // 10. Transmitter sends format_negotiation + binary LBRA audio packet
  await sessionDo.webSocketMessage(
    txServerWs,
    JSON.stringify({ type: "format_negotiation", sampleRate: 48000, channels: 1, bitsPerSample: 16, packetMs: 150 })
  );
  const rxFormatNotice = JSON.parse(rxUpgrade.webSocket.sent.at(-1));
  assert.equal(rxFormatNotice.type, "format_negotiation");
  assert.equal(rxFormatNotice.packetMs, 150);

  const pcmSample = new Uint8Array([0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88]);
  const lbraPacket = buildLbraPacket({ seq: 7, sampleRate: 48000, payloadBytes: pcmSample });
  await sessionDo.webSocketMessage(txServerWs, lbraPacket);

  const rxForwarded = rxUpgrade.webSocket.sent.at(-1);
  assert.ok(rxForwarded instanceof Uint8Array);
  assert.deepEqual(Array.from(rxForwarded), Array.from(lbraPacket));

  // Flush batched in-memory stats before asserting SQLite snapshot
  sessionDo.flushPendingStats(Date.now());
  // Verify NO audio bytes were written to Durable Object SQLite tables
  const sessionRow = sessionDo.__db.prepare("SELECT * FROM sessions WHERE session_id = ?").get(createJson.sessionId);
  assert.equal(sessionRow.packets_forwarded, 1);
  assert.equal(sessionRow.bytes_forwarded, lbraPacket.byteLength);
  const tableNames = sessionDo.__db
    .prepare("SELECT name FROM sqlite_master WHERE type='table'")
    .all()
    .map((r) => r.name);
  assert.deepEqual(tableNames.includes("audio_chunks"), false);

  // 11. Receiver sends telemetry back to transmitter
  await sessionDo.webSocketMessage(
    rxServerWs,
    JSON.stringify({ type: "receiver_telemetry", receiving: true, playing: true, bufferFillPct: 45, underruns: 0, packetsRx: 1, packetsDropped: 0, sampleRate: 48000 })
  );
  const txTelemetry = JSON.parse(txUpgrade.webSocket.sent.at(-1));
  assert.equal(txTelemetry.type, "receiver_telemetry");
  assert.equal(txTelemetry.playing, true);
  assert.equal(txTelemetry.bufferFillPct, 45);

  // 11b. Transmitter source_silence control frame is forwarded to receiver
  await sessionDo.webSocketMessage(txServerWs, JSON.stringify({ type: "source_silence" }));
  const rxSilenceNotice = JSON.parse(rxUpgrade.webSocket.sent.at(-1));
  assert.equal(rxSilenceNotice.type, "source_silence");

  // 12. Receiver attempting to send binary audio must be rejected
  await sessionDo.webSocketMessage(rxServerWs, lbraPacket);
  const rxErr = JSON.parse(rxUpgrade.webSocket.sent.at(-1));
  assert.equal(rxErr.error, "FORBIDDEN_ROLE");

  // 13. Non-LBRA or oversized binary frames must be rejected cleanly
  await sessionDo.webSocketMessage(txServerWs, new Uint8Array([1, 2, 3, 4, 5]));
  const txErr = JSON.parse(txUpgrade.webSocket.sent.at(-1));
  assert.equal(txErr.error, "INVALID_AUDIO_PACKET");

  // 13b. Transmitter forwards standard ESP32 display JSON to the receiver
  await sessionDo.webSocketMessage(
    txServerWs,
    JSON.stringify({
      type: "display",
      status: "success",
      title: "Grocery Prices",
      requestId: "req-display-1",
      results: [{ name: "Amul Taaza Milk 500 ml", price: "₹30", platform: "Zepto" }],
      speech: "Milk is 30 rupees on Zepto",
      expression: "happy"
    })
  );
  const rxDisplay = JSON.parse(rxUpgrade.webSocket.sent.at(-1));
  assert.equal(rxDisplay.type, "display");
  assert.equal(rxDisplay.results[0].price, "₹30");
  const txDisplayAck = JSON.parse(txUpgrade.webSocket.sent.at(-1));
  assert.equal(txDisplayAck.type, "display_ack");
  assert.equal(txDisplayAck.forwarded, 1);

  // Receiver attempting to send display JSON must be rejected (transmitter only)
  await sessionDo.webSocketMessage(rxServerWs, JSON.stringify({ type: "display", title: "x" }));
  const rxDisplayErr = JSON.parse(rxUpgrade.webSocket.sent.at(-1));
  assert.equal(rxDisplayErr.error, "FORBIDDEN_ROLE");

  // Oversized display JSON must be rejected
  await sessionDo.webSocketMessage(
    txServerWs,
    JSON.stringify({ type: "display", speech: "x".repeat(17000) })
  );
  const txDisplayErr = JSON.parse(txUpgrade.webSocket.sent.at(-1));
  assert.equal(txDisplayErr.error, "DISPLAY_TOO_LARGE");

  // 14. Stop session via /audio/session/join action=stop notifies receiver & closes sockets
  const stopResp = await worker.fetch(
    new Request("https://worker.local/audio/session/join", {
      method: "POST",
      headers: MOBILE_HEADERS,
      body: JSON.stringify({ action: "stop", sessionId: createJson.sessionId })
    }),
    env
  );
  assert.equal(stopResp.status, 200);
  const stopJson = await stopResp.json();
  assert.equal(stopJson.stopped, true);
  assert.ok(rxServerWs.closed);
});

test("Group session fans out one transmitter stream to multiple paired receivers", async () => {
  let nowMs = 1_750_200_000_000;
  const nowProvider = () => new Date(nowMs);
  const kv = createMemoryKv();
  const harness = createDurableObjectTestHarness({ nowFn: () => nowMs });
  const worker = createWorkerHandler({ nowProvider });
  const env = {
    USER_PREFERENCES_KV: kv,
    AUDIO_RELAY: harness.binding,
    AUDIO_RELAY_TOKEN_SECRET: TEST_RELAY_SECRET
  };
  const post = async (path, headers, body) => {
    const res = await worker.fetch(
      new Request(`https://worker.local${path}`, { method: "POST", headers, body: JSON.stringify(body) }),
      env
    );
    return { status: res.status, json: await res.json() };
  };

  // Register + pair two receivers to the same transmitter profile
  const deviceIds = ["lovebot-s3-group-a", "lovebot-s3-group-b"];
  for (const devId of deviceIds) {
    const reg = await post("/audio/pair", ESP_HEADERS, { deviceId: devId, deviceName: devId });
    assert.equal(reg.json.ok, true);
    const pair = await post("/audio/pair", MOBILE_HEADERS, { pairingCode: reg.json.pairingCode });
    assert.equal(pair.json.ok, true);
  }

  // One group session for both receivers
  const created = await post("/audio/session/create", MOBILE_HEADERS, {
    deviceIds,
    sampleRate: 48000,
    channels: 1,
    bitsPerSample: 16,
    packetMs: 100
  });
  assert.equal(created.status, 200);
  assert.equal(created.json.ok, true);
  assert.deepEqual(created.json.deviceIds, deviceIds);

  const connect = async (joinJson) => {
    const up = await worker.fetch(
      new Request("https://worker.local/audio/connect", {
        headers: {
          Upgrade: "websocket",
          Authorization: `Bearer ${joinJson.wsTicket}`,
          "X-Audio-Session-Id": joinJson.sessionId
        }
      }),
      env
    );
    assert.equal(up.status, 101);
    return up;
  };

  const rxUpgrades = [];
  for (const devId of deviceIds) {
    const join = await post(
      "/audio/session/join",
      { "Content-Type": "application/json", Authorization: ESP_HEADERS.Authorization, "X-LoveBot-Device-Id": devId },
      { deviceId: devId }
    );
    assert.equal(join.json.hasActiveSession, true);
    assert.equal(join.json.sessionId, created.json.sessionId);
    rxUpgrades.push(await connect(join.json));
  }

  const txUpgrade = await connect(created.json);
  const sessionDo = txUpgrade.__doInstance;
  const txServerWs = txUpgrade.__serverWs;

  await sessionDo.webSocketMessage(
    txServerWs,
    JSON.stringify({ type: "format_negotiation", sampleRate: 48000, channels: 1, bitsPerSample: 16, packetMs: 100 })
  );
  for (const rx of rxUpgrades) {
    assert.equal(JSON.parse(rx.webSocket.sent.at(-1)).type, "format_negotiation");
  }

  const pkt = buildLbraPacket({ seq: 3 });
  await sessionDo.webSocketMessage(txServerWs, pkt);
  for (const rx of rxUpgrades) {
    const forwarded = rx.webSocket.sent.at(-1);
    assert.ok(forwarded instanceof Uint8Array);
    assert.deepEqual(Array.from(forwarded), Array.from(pkt));
  }

  const stop = await post("/audio/session/join", MOBILE_HEADERS, { action: "stop", sessionId: created.json.sessionId });
  assert.equal(stop.json.stopped, true);
  for (const rx of rxUpgrades) {
    assert.ok(rx.__serverWs.closed);
  }
});

test("Free-plan rate limiting, session alarm expiry, and preserving existing Gemma AI POST / endpoint", async () => {
  let nowMs = 1_750_100_000_000;
  const nowProvider = () => new Date(nowMs);
  const kv = createMemoryKv();
  const harness = createDurableObjectTestHarness({ nowFn: () => nowMs });
  const worker = createWorkerHandler({
    nowProvider,
    runHybridRouterFn: async ({ message }) => ({
      reply: `Gemma echo: ${message}`,
      routeInfo: { intent: "general", directExecution: false }
    })
  });
  const env = {
    USER_PREFERENCES_KV: kv,
    AUDIO_RELAY: harness.binding,
    AUDIO_RELAY_TOKEN_SECRET: TEST_RELAY_SECRET,
    AI: { async run() { return { response: "ok" }; } }
  };

  // Existing Gemma AI endpoint POST / remains completely intact
  const aiResp = await worker.fetch(
    new Request("https://worker.local/", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ message: "Hello LoveBot" })
    }),
    env
  );
  assert.equal(aiResp.status, 200);
  const aiJson = await aiResp.json();
  assert.equal(aiJson.reply, "Gemma echo: Hello LoveBot");

  // Register + pair + start session
  const reg = await (await worker.fetch(
    new Request("https://worker.local/audio/pair", {
      method: "POST",
      headers: ESP_HEADERS,
      body: JSON.stringify({ deviceId: "lovebot-s3-quota01" })
    }),
    env
  )).json();
  await worker.fetch(
    new Request("https://worker.local/audio/pair", {
      method: "POST",
      headers: MOBILE_HEADERS,
      body: JSON.stringify({ pairingCode: reg.pairingCode })
    }),
    env
  );
  const session = await (await worker.fetch(
    new Request("https://worker.local/audio/session/create", {
      method: "POST",
      headers: MOBILE_HEADERS,
      body: JSON.stringify({ deviceId: "lovebot-s3-quota01" })
    }),
    env
  )).json();

  const txUpgrade = await worker.fetch(
    new Request("https://worker.local/audio/connect", {
      headers: {
        Upgrade: "websocket",
        Authorization: `Bearer ${session.wsTicket}`
      }
    }),
    env
  );
  const txServerWs = txUpgrade.__serverWs;
  const sessionDo = txUpgrade.__doInstance;

  // Burst beyond MAX_PACKETS_PER_SEC triggers PACKET_RATE_EXCEEDED
  const pkt = buildLbraPacket({ seq: 1 });
  for (let i = 0; i < AUDIO_RELAY_CONSTANTS.MAX_PACKETS_PER_SEC + 2; i++) {
    await sessionDo.webSocketMessage(txServerWs, pkt);
  }
  const notices = txUpgrade.webSocket.sent.map((m) => JSON.parse(m));
  assert.ok(notices.some((m) => m.error === "PACKET_RATE_EXCEEDED"));

  // Advance clock past session maxDurationSec and trigger DO alarm()
  nowMs += (AUDIO_RELAY_CONSTANTS.MAX_SESSION_DURATION_SEC + 5) * 1000;
  await sessionDo.alarm();
  const afterAlarm = JSON.parse(txUpgrade.webSocket.sent.at(-1));
  assert.equal(afterAlarm.type, "quota_exceeded");
  assert.equal(afterAlarm.error, "SESSION_EXPIRED");
  assert.ok(txServerWs.closed);
});
