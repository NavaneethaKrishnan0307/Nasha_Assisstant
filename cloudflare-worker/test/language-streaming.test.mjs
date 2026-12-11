import test from "node:test";
import assert from "node:assert/strict";
import { buildLanguageInstruction, getSupportedLanguageList, resolveLanguageConfig } from "../src/services/languageSupport.js";
import { createHybridTrimFunction } from "../src/router.js";
import { createAdvancedTools } from "../src/tools/advancedTools.js";
import { createBasicTools } from "../src/tools/basicTools.js";
import { createWorkerHandler } from "../src/worker.js";

function createSseResponse(events = []) {
  const encoder = new TextEncoder();
  const stream = new ReadableStream({
    start(controller) {
      for (const evt of events) {
        controller.enqueue(encoder.encode(`data: ${typeof evt === "string" ? evt : JSON.stringify(evt)}\n\n`));
      }
      controller.enqueue(encoder.encode("data: [DONE]\n\n"));
      controller.close();
    }
  });
  return new Response(stream, {
    status: 200,
    headers: { "Content-Type": "text/event-stream" }
  });
}

async function readSsePayloadEvents(response) {
  const text = await response.text();
  const blocks = text.split(/\r?\n\r?\n/).map((b) => b.trim()).filter(Boolean);
  return blocks.map((block) => {
    let event = "message";
    let data = "";
    for (const line of block.split(/\r?\n/)) {
      if (line.startsWith("event:")) event = line.slice(6).trim();
      else if (line.startsWith("data:")) data += line.slice(5).trim();
    }
    return { event, data: JSON.parse(data) };
  });
}

test("All 16 app languages resolve and produce strict native-script system instructions", () => {
  const supported = getSupportedLanguageList();
  assert.equal(supported.length, 16);

  const expectedTags = [
    ["English (US)", "en-US", true],
    ["English (UK)", "en-GB", true],
    ["Spanish", "es-ES", false],
    ["French", "fr-FR", false],
    ["German", "de-DE", false],
    ["Japanese", "ja-JP", false],
    ["Korean", "ko-KR", false],
    ["Hindi", "hi-IN", false],
    ["Tamil", "ta-IN", false],
    ["Telugu", "te-IN", false],
    ["Italian", "it-IT", false],
    ["Portuguese", "pt-BR", false],
    ["Polish", "pl-PL", false],
    ["Russian", "ru-RU", false],
    ["Arabic", "ar-SA", false],
    ["Chinese", "zh-CN", false]
  ];

  for (const [name, tag, isEnglish] of expectedTags) {
    const byName = resolveLanguageConfig(name);
    const byTag = resolveLanguageConfig(tag);
    assert.equal(byName.tag, tag);
    assert.equal(byTag.name, name);
    assert.equal(byName.isEnglish, isEnglish);
    const instr = buildLanguageInstruction(byName);
    if (!isEnglish) {
      assert.match(instr, new RegExp(name));
      assert.match(instr, /Do NOT reply in English|NOT English/i);
    }
  }
});

test("Short greetings like 'Hello' fast-path to CONVERSATIONAL_DIRECT without chooseTool or webSearch", async () => {
  let trimCalls = 0;
  const routes = [];
  const trimFn = createHybridTrimFunction({
    basicTools: createBasicTools(),
    advancedTools: createAdvancedTools(),
    autoTrimToolsFn: async () => {
      trimCalls++;
      return [];
    },
    onRouteSelected: (r) => routes.push(r)
  });

  const selected = await trimFn([], {}, "model", [{ role: "user", content: "Hello" }]);
  assert.deepEqual(selected, []);
  assert.equal(trimCalls, 0);
  assert.equal(routes[0].tier, "CONVERSATIONAL_DIRECT");
});

test("POST / with stream=true emits SSE delta chunks and done event in Japanese without Wikipedia search", async () => {
  const aiCalls = [];
  const handler = createWorkerHandler({
    fetchImpl: async (url, options = {}) => {
      const u = String(url);
      if (u.includes("api.cloudflare.com/client/v4/accounts/")) {
        const body = JSON.parse(options.body || "{}");
        aiCalls.push(body);
        assert.equal(body.stream, true);
        assert.equal("tools" in body, false);
        const sys = body.messages[0].content;
        assert.match(sys, /Japanese \(ja-JP\)/);
        assert.match(sys, /kana and kanji/);
        return createSseResponse([
          { response: "こんにちは！" },
          { response: "今日はお手伝いできることはありますか？" }
        ]);
      }
      throw new Error(`Unexpected external fetch: ${u}`);
    }
  });

  const res = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      headers: { "Content-Type": "application/json", Accept: "text/event-stream" },
      body: JSON.stringify({
        message: "Hello",
        language: "Japanese",
        languageTag: "ja-JP",
        stream: true
      })
    }),
    { Nasha_Assistant: "cf-secret" }
  );

  assert.equal(res.status, 200);
  assert.match(res.headers.get("Content-Type"), /text\/event-stream/);
  assert.equal(res.headers.get("X-Nasha-Language"), "ja-JP");

  const events = await readSsePayloadEvents(res);
  const deltas = events.filter((e) => e.event === "delta").map((e) => e.data.delta);
  const done = events.find((e) => e.event === "done");
  assert.deepEqual(deltas, ["こんにちは！", "今日はお手伝いできることはありますか？"]);
  assert.equal(done.data.reply, "こんにちは！今日はお手伝いできることはありますか？");
  assert.equal(aiCalls.length, 1);
});

test("Response cache is strictly isolated per language (English reply never served to Japanese or Tamil)", async () => {
  const seenPrompts = [];
  const handler = createWorkerHandler({
    fetchImpl: async (url, options = {}) => {
      const body = JSON.parse(options.body || "{}");
      const toolNames = (body.tools || []).map((t) => t.function?.name || t.name);
      if (toolNames.includes("chooseTool")) {
        return Response.json({
          success: true,
          result: {
            choices: [
              {
                message: {
                  role: "assistant",
                  content: "",
                  tool_calls: [{ id: "c1", type: "function", function: { name: "chooseTool", arguments: JSON.stringify({ tools: [] }) } }]
                }
              }
            ]
          }
        });
      }
      const sys = body.messages[0].content;
      seenPrompts.push(sys);
      if (sys.includes("Japanese")) {
        return Response.json({ success: true, result: { response: "人工知能は人間の知能を模倣する技術です。" } });
      }
      if (sys.includes("Tamil")) {
        return Response.json({ success: true, result: { response: "செயற்கை நுண்ணறிவு என்பது மனித அறிவைப் போல செயல்படும் தொழில்நுட்பம்." } });
      }
      return Response.json({ success: true, result: { response: "Artificial intelligence simulates human thinking." } });
    }
  });

  const enRes = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What is artificial intelligence?", language: "English (US)", languageTag: "en-US" })
    }),
    { Nasha_Assistant: "cf-secret" }
  );
  assert.match((await enRes.json()).reply, /Artificial intelligence/);

  const jaRes = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What is artificial intelligence?", language: "Japanese", languageTag: "ja-JP" })
    }),
    { Nasha_Assistant: "cf-secret" }
  );
  assert.equal(jaRes.headers.get("X-Nasha-Cache"), "MISS");
  assert.match((await jaRes.json()).reply, /人工知能/);

  const taRes = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({ message: "What is artificial intelligence?", language: "Tamil", languageTag: "ta-IN" })
    }),
    { Nasha_Assistant: "cf-secret" }
  );
  assert.equal(taRes.headers.get("X-Nasha-Cache"), "MISS");
  assert.match((await taRes.json()).reply, /செயற்கை நுண்ணறிவு/);
});

test("SSE stream falls back cleanly to Google Gemini SSE when Cloudflare returns 4006 quota exceeded", async () => {
  const handler = createWorkerHandler({
    fetchImpl: async (url) => {
      const u = String(url);
      if (u.includes("api.cloudflare.com")) {
        return Response.json(
          { success: false, errors: [{ code: 4006, message: "Quota exceeded" }] },
          { status: 400 }
        );
      }
      if (u.includes("generativelanguage.googleapis.com") && u.includes("streamGenerateContent")) {
        return createSseResponse([
          { candidates: [{ content: { parts: [{ text: "नमस्ते! " }] } }] },
          { candidates: [{ content: { parts: [{ text: "मैं आपकी क्या मदद कर सकती हूँ?" }] }, finishReason: "STOP" }] }
        ]);
      }
      throw new Error(`Unexpected URL: ${u}`);
    }
  });

  const res = await handler.fetch(
    new Request("https://example.com/", {
      method: "POST",
      body: JSON.stringify({
        message: "Hello",
        language: "Hindi",
        languageTag: "hi-IN",
        stream: true
      })
    }),
    { Nasha_Assistant: "cf-secret", GEMINI_API_KEY: "AIzaFakeBackupKeyForTestingOnly1234" }
  );

  assert.equal(res.status, 200);
  const events = await readSsePayloadEvents(res);
  const deltas = events.filter((e) => e.event === "delta").map((e) => e.data.delta);
  const done = events.find((e) => e.event === "done");
  assert.deepEqual(deltas, ["नमस्ते! ", "मैं आपकी क्या मदद कर सकती हूँ?"]);
  assert.equal(done.data.reply, "नमस्ते! मैं आपकी क्या मदद कर सकती हूँ?");
});
