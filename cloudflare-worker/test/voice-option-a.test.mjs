import test from "node:test";
import assert from "node:assert/strict";
import { createWorkerHandler } from "../src/worker.js";

function createMemoryKv() {
  const map = new Map();
  return {
    async get(key, opts) {
      if (!map.has(key)) return null;
      const val = map.get(key);
      if (opts && opts.type === "json") {
        return JSON.parse(val);
      }
      return val;
    },
    async put(key, value) {
      map.set(key, String(value));
    },
    async delete(key) {
      map.delete(key);
    }
  };
}

function makeFakeWav() {
  const header = new Uint8Array(48);
  header.set([0x52, 0x49, 0x46, 0x46], 0); // RIFF
  header.set([0x57, 0x41, 0x56, 0x45], 8); // WAVE
  return header;
}

test("GET /health reports cloudConfigured=false cleanly when HF_TTS_SPACE_URL is unset", async () => {
  const worker = createWorkerHandler();
  const resp = await worker.fetch(new Request("https://worker.local/health"), {});
  assert.equal(resp.status, 200);
  const body = await resp.json();
  assert.equal(body.ok, true);
  assert.equal(body.cloudConfigured, false);
  assert.equal(body.voiceboxConnected, false);
});

test("Voice preferences require valid auth headers and persist per profileId", async () => {
  const kv = createMemoryKv();
  const worker = createWorkerHandler();
  const env = { USER_PREFERENCES_KV: kv };

  // Missing secret rejected with 401
  const unauthResp = await worker.fetch(
    new Request("https://worker.local/voice/preferences", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-LoveBot-Profile-Id": "user-1234" },
      body: JSON.stringify({ selectedVoiceId: "kokoro_bm_george_jarvis" })
    }),
    env
  );
  assert.equal(unauthResp.status, 401);

  const authHeaders = {
    "Content-Type": "application/json",
    "X-LoveBot-Profile-Id": "user-1234",
    "X-LoveBot-Device-Secret": "super-secret-device-key-01"
  };

  // Save voice preference
  const saveResp = await worker.fetch(
    new Request("https://worker.local/voice/preferences", {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({
        selectedVoiceId: "kokoro_bm_george_jarvis",
        selectedVoiceName: "LoveBot - JARVIS AI",
        voiceEffect: "warm_radio",
        pitch: 0.95,
        speed: 1.05
      })
    }),
    env
  );
  assert.equal(saveResp.status, 200);
  const savedJson = await saveResp.json();
  assert.equal(savedJson.ok, true);
  assert.equal(savedJson.preferences.selectedVoiceId, "kokoro_bm_george_jarvis");
  assert.equal(savedJson.preferences.voiceEffect, "warm_radio");

  // Mismatched secret rejected with 403
  const wrongSecretResp = await worker.fetch(
    new Request("https://worker.local/voice/preferences", {
      method: "GET",
      headers: {
        "X-LoveBot-Profile-Id": "user-1234",
        "X-LoveBot-Device-Secret": "wrong-device-secret-999"
      }
    }),
    env
  );
  assert.equal(wrongSecretResp.status, 403);

  // Reading back with matching secret returns saved voice
  const getResp = await worker.fetch(
    new Request("https://worker.local/voice/preferences", {
      method: "GET",
      headers: authHeaders
    }),
    env
  );
  assert.equal(getResp.status, 200);
  const fetched = await getResp.json();
  assert.equal(fetched.preferences.selectedVoiceId, "kokoro_bm_george_jarvis");
  assert.equal(fetched.preferences.voiceEffect, "warm_radio");
});

test("POST /tts forwards securely with HF_TOKEN and LOVEBOT_TTS_API_KEY to Private HF Space", async () => {
  const kv = createMemoryKv();
  const capturedCalls = [];
  const fakeWav = makeFakeWav();

  const worker = createWorkerHandler({
    fetchImpl: async (url, init) => {
      capturedCalls.push({ url: String(url), init });
      return new Response(fakeWav, {
        status: 200,
        headers: {
          "Content-Type": "audio/wav",
          "X-Voice-Id": "kokoro_af_jessica",
          "X-Audio-Sample-Rate": "24000"
        }
      });
    }
  });

  const env = {
    USER_PREFERENCES_KV: kv,
    HF_TTS_SPACE_URL: "https://navan-lovebot-kokoro-tts.hf.space/",
    HF_TOKEN: "hf_private_token_abc",
    LOVEBOT_TTS_API_KEY: "tts_shared_secret_xyz"
  };

  const resp = await worker.fetch(
    new Request("https://worker.local/tts", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-LoveBot-Profile-Id": "phone-01",
        "X-LoveBot-Device-Secret": "device-secret-123456"
      },
      body: JSON.stringify({
        text: "Hello Captain!",
        voiceId: "kokoro_af_jessica",
        voiceEffect: "cute_robot",
        pitch: 1.1,
        speed: 1.0,
        format: "wav"
      })
    }),
    env
  );

  assert.equal(resp.status, 200);
  assert.equal(resp.headers.get("Content-Type"), "audio/wav");
  assert.equal(resp.headers.get("X-Voice-Id"), "kokoro_af_jessica");
  const outBytes = new Uint8Array(await resp.arrayBuffer());
  assert.equal(outBytes.length, fakeWav.length);

  assert.equal(capturedCalls.length, 1);
  assert.equal(capturedCalls[0].url, "https://navan-lovebot-kokoro-tts.hf.space/tts");
  assert.equal(capturedCalls[0].init.headers.Authorization, "Bearer hf_private_token_abc");
  assert.equal(capturedCalls[0].init.headers["X-LoveBot-Token"], "tts_shared_secret_xyz");
  const upstreamPayload = JSON.parse(capturedCalls[0].init.body);
  assert.equal(upstreamPayload.voiceId, "kokoro_af_jessica");
  assert.equal(upstreamPayload.voiceEffect, "cute_robot");
});

test("POST /esp32/talk uses saved profile voiceId and returns 16kHz PCM audio", async () => {
  const kv = createMemoryKv();
  const capturedCalls = [];
  const fakePcm = new Uint8Array([1, 2, 3, 4, 5, 6, 7, 8]);

  const worker = createWorkerHandler({
    createAiRunner: () => ({
      async run() {
        return { response: "Systems nominal, Captain." };
      }
    }),
    fetchImpl: async (url, init) => {
      capturedCalls.push({ url: String(url), init });
      return new Response(fakePcm, {
        status: 200,
        headers: {
          "Content-Type": "audio/pcm",
          "X-Voice-Id": "kokoro_bm_george_jarvis",
          "X-Audio-Sample-Rate": "16000"
        }
      });
    }
  });

  const env = {
    USER_PREFERENCES_KV: kv,
    HF_TTS_SPACE_URL: "https://navan-lovebot-kokoro-tts.hf.space",
    HF_TOKEN: "hf_tok",
    LOVEBOT_TTS_API_KEY: "tts_key"
  };

  const authHeaders = {
    "Content-Type": "application/json",
    "X-LoveBot-Profile-Id": "shared-bot-profile",
    "X-LoveBot-Device-Secret": "device-secret-shared-1"
  };

  // Phone sets JARVIS voice
  await worker.fetch(
    new Request("https://worker.local/voice/preferences", {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ selectedVoiceId: "kokoro_bm_george_jarvis" })
    }),
    env
  );

  // ESP32 sends talk prompt without specifying voiceId
  const espResp = await worker.fetch(
    new Request("https://worker.local/esp32/talk", {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ message: "Status report" })
    }),
    env
  );

  assert.equal(espResp.status, 200);
  assert.equal(espResp.headers.get("Content-Type"), "audio/pcm");
  assert.equal(espResp.headers.get("X-LoveBot-Reply"), "Systems nominal, Captain.");
  const sentToSpace = JSON.parse(capturedCalls[0].init.body);
  assert.equal(sentToSpace.voiceId, "kokoro_bm_george_jarvis");
  assert.equal(sentToSpace.targetSampleRate, 16000);
  assert.equal(sentToSpace.format, "pcm");
});
