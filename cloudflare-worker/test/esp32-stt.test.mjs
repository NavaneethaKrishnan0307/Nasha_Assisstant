import test from "node:test";
import assert from "node:assert/strict";
import { createWorkerHandler } from "../src/worker.js";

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

function makeFakeWavBytes(payloadLen = 320) {
  const buf = new Uint8Array(44 + payloadLen);
  buf.set([0x52, 0x49, 0x46, 0x46], 0); // RIFF
  buf.set([0x57, 0x41, 0x56, 0x45], 8); // WAVE
  return buf;
}

test("POST /esp32/stt rejects unauthenticated requests with 401", async () => {
  const worker = createWorkerHandler();
  const resp = await worker.fetch(
    new Request("https://worker.local/esp32/stt", {
      method: "POST",
      headers: { "Content-Type": "audio/wav" },
      body: makeFakeWavBytes()
    }),
    { USER_PREFERENCES_KV: createMemoryKv() }
  );
  assert.equal(resp.status, 401);
});

test("POST /esp32/stt rejects tiny audio payloads with 400", async () => {
  const worker = createWorkerHandler();
  const resp = await worker.fetch(
    new Request("https://worker.local/esp32/stt", {
      method: "POST",
      headers: {
        "Content-Type": "audio/wav",
        "X-LoveBot-Profile-Id": "nasha-esp32-test1",
        "X-LoveBot-Device-Secret": "super-secret-device-key-01"
      },
      body: new Uint8Array(10)
    }),
    {
      USER_PREFERENCES_KV: createMemoryKv(),
      AI: { run: async () => ({ text: "hello" }) }
    }
  );
  assert.equal(resp.status, 400);
});

test("POST /esp32/stt transcribes WAV bytes via Workers AI Whisper", async () => {
  let calledModel = "";
  let calledAudioLen = 0;
  const worker = createWorkerHandler();
  const wav = makeFakeWavBytes(640);

  const resp = await worker.fetch(
    new Request("https://worker.local/esp32/stt", {
      method: "POST",
      headers: {
        "Content-Type": "audio/wav",
        "X-LoveBot-Profile-Id": "nasha-esp32-test2",
        "X-LoveBot-Device-Secret": "super-secret-device-key-02"
      },
      body: wav
    }),
    {
      USER_PREFERENCES_KV: createMemoryKv(),
      AI: {
        run: async (model, input) => {
          calledModel = model;
          calledAudioLen = typeof input?.audio === "string"
            ? Buffer.from(input.audio, "base64").byteLength
            : Array.isArray(input?.audio)
              ? input.audio.length
              : 0;
          return { text: "  Hello Nasha  " };
        }
      }
    }
  );

  assert.equal(resp.status, 200);
  const body = await resp.json();
  assert.equal(body.ok, true);
  assert.equal(body.text, "Hello Nasha");
  assert.equal(body.model, "@cf/openai/whisper-large-v3-turbo");
  assert.equal(calledModel, "@cf/openai/whisper-large-v3-turbo");
  assert.equal(calledAudioLen, wav.byteLength);
});
