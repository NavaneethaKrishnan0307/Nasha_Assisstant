import assert from "node:assert/strict";
import { test } from "node:test";
import {
  extractHeaderToken,
  generateOpaqueToken,
  generatePairingCode,
  hasCredentialsInUrl,
  hashSecret,
  isValidDeviceId,
  normalizePairingCode,
  verifySecretHash,
} from "../src/auth.ts";
import {
  ALLOWED_CONTROL_TYPES,
  encodeBinaryFrame,
  FLAG_END_OF_UTTERANCE,
  FLAG_NON_SILENT,
  fnv1a32,
  isBinaryAnimFrame,
  STREAM_MIC_UPLINK_16K,
  STREAM_MUSIC_DOWNLINK_24K,
  STREAM_TTS_DOWNLINK_24K,
  validateBinaryAnimFrame,
  validateBinaryAudioFrame,
  validateControlMessage,
} from "../src/protocol.ts";

test("all 42 control message types validate cleanly", () => {
  assert.equal(ALLOWED_CONTROL_TYPES.length, 42);
  for (const type of ALLOWED_CONTROL_TYPES) {
    const res = validateControlMessage(JSON.stringify({ type, sessionId: "sess-1" }));
    assert.equal(res.ok, true, `expected ${type} to be valid`);
  }
});

test("music downlink 24kHz binary frame validates and rejects bad rate", () => {
  const pcm24 = new Uint8Array(960);
  const music = encodeBinaryFrame(STREAM_MUSIC_DOWNLINK_24K, 1, 24000, "music", pcm24, FLAG_NON_SILENT);
  const parsed = validateBinaryAudioFrame(music);
  assert.equal(parsed.ok, true);
  if (parsed.ok) {
    assert.equal(parsed.header.streamType, STREAM_MUSIC_DOWNLINK_24K);
    assert.equal(parsed.header.sampleRateHz, 24000);
  }
  const bad = encodeBinaryFrame(STREAM_MUSIC_DOWNLINK_24K, 1, 16000, "music", pcm24, FLAG_NON_SILENT);
  assert.equal(validateBinaryAudioFrame(bad).ok, false);
});

test("unknown or malformed control messages are rejected", () => {
  assert.equal(validateControlMessage("{not-json").ok, false);
  assert.equal(validateControlMessage("[]").ok, false);
  assert.equal(validateControlMessage(JSON.stringify({ type: "hack" })).ok, false);
  assert.equal(validateControlMessage(JSON.stringify({ type: "ping", sessionId: "a".repeat(200) })).ok, false);
});

test("binary NSHR uplink 16kHz and downlink 24kHz round-trip", () => {
  const pcm16 = new Uint8Array(640); // 20 ms @ 16 kHz mono s16le
  pcm16[0] = 0x12;
  pcm16[1] = 0x34;
  const up = encodeBinaryFrame(STREAM_MIC_UPLINK_16K, 7, 16000, "conv-abc", pcm16, FLAG_NON_SILENT);
  const parsedUp = validateBinaryAudioFrame(up);
  assert.equal(parsedUp.ok, true);
  if (parsedUp.ok) {
    assert.equal(parsedUp.header.streamType, STREAM_MIC_UPLINK_16K);
    assert.equal(parsedUp.header.sequenceNumber, 7);
    assert.equal(parsedUp.header.sampleRateHz, 16000);
    assert.equal(parsedUp.header.sessionHash, fnv1a32("conv-abc"));
    assert.equal(parsedUp.header.payloadBytes, 640);
  }

  const pcm24 = new Uint8Array(960); // 20 ms @ 24 kHz mono s16le
  const down = encodeBinaryFrame(
    STREAM_TTS_DOWNLINK_24K,
    42,
    24000,
    "conv-abc",
    pcm24,
    FLAG_NON_SILENT | FLAG_END_OF_UTTERANCE
  );
  const parsedDown = validateBinaryAudioFrame(down);
  assert.equal(parsedDown.ok, true);
  if (parsedDown.ok) {
    assert.equal(parsedDown.header.sampleRateHz, 24000);
    assert.equal(parsedDown.header.flags, FLAG_NON_SILENT | FLAG_END_OF_UTTERANCE);
  }
});

test("invalid binary frames are rejected", () => {
  const badMagic = encodeBinaryFrame(STREAM_MIC_UPLINK_16K, 1, 16000, "s", new Uint8Array(10));
  new Uint8Array(badMagic)[0] = 0x58; // 'X'
  assert.equal(validateBinaryAudioFrame(badMagic).ok, false);

  const badRate = encodeBinaryFrame(STREAM_MIC_UPLINK_16K, 1, 24000, "s", new Uint8Array(10));
  assert.equal(validateBinaryAudioFrame(badRate).ok, false);

  const truncated = encodeBinaryFrame(STREAM_MIC_UPLINK_16K, 1, 16000, "s", new Uint8Array(32)).slice(0, 40);
  assert.equal(validateBinaryAudioFrame(truncated).ok, false);
});

test("binary animation LBST/LBDT/LBED frames validate and reject invalid packets", () => {
  // 28-byte LBST with flags bit 1 (0x02) set for fg/bg RGB565
  const lbst = new ArrayBuffer(28);
  const v = new DataView(lbst);
  new Uint8Array(lbst).set([0x4c, 0x42, 0x53, 0x54]); // "LBST"
  v.setUint16(4, 160, true);  // width
  v.setUint16(6, 120, true);  // height
  v.setUint8(8, 10);          // fps
  v.setUint16(9, 2, true);    // frameCount
  v.setUint32(11, 76800, true); // totalBytes
  v.setUint32(15, 0x12345678, true); // crc32
  v.setUint16(19, 10, true);  // totalChunks
  v.setUint8(21, 0);          // TFT
  v.setUint8(22, 1);          // RGB565
  v.setUint8(23, 0x03);       // loop + colors
  assert.equal(isBinaryAnimFrame(lbst), true);
  assert.equal(validateBinaryAnimFrame(lbst).ok, true);

  // Reject truncated LBST when color flag is set
  assert.equal(validateBinaryAnimFrame(lbst.slice(0, 24)).ok, false);

  // Valid 4096-byte LBDT chunk
  const lbdt = new ArrayBuffer(12 + 4096 + 4);
  const dv = new DataView(lbdt);
  new Uint8Array(lbdt).set([0x4c, 0x42, 0x44, 0x54]); // "LBDT"
  dv.setUint16(4, 0, true);
  dv.setUint16(6, 19, true);
  dv.setUint16(8, 4096, true);
  assert.equal(isBinaryAnimFrame(lbdt), true);
  assert.equal(validateBinaryAnimFrame(lbdt).ok, true);

  // Reject LBDT payload length mismatch
  assert.equal(validateBinaryAnimFrame(lbdt.slice(0, 100)).ok, false);

  // Reject LBDT payload > 8192 bytes
  const tooBig = new ArrayBuffer(12 + 9000 + 4);
  const tv = new DataView(tooBig);
  new Uint8Array(tooBig).set([0x4c, 0x42, 0x44, 0x54]);
  tv.setUint16(8, 9000, true);
  assert.equal(validateBinaryAnimFrame(tooBig).ok, false);

  // Valid 12-byte LBED
  const lbed = new ArrayBuffer(12);
  new Uint8Array(lbed).set([0x4c, 0x42, 0x45, 0x44]); // "LBED"
  assert.equal(isBinaryAnimFrame(lbed), true);
  assert.equal(validateBinaryAnimFrame(lbed).ok, true);
  assert.equal(validateBinaryAnimFrame(lbed.slice(0, 8)).ok, false);

  // Audio NSHR frame is NOT classified as anim
  const nshr = encodeBinaryFrame(STREAM_MIC_UPLINK_16K, 1, 16000, "s", new Uint8Array(10));
  assert.equal(isBinaryAnimFrame(nshr), false);
});

test("auth helpers reject URL credentials and verify SHA-256 hashes", async () => {
  assert.equal(hasCredentialsInUrl(new URL("https://example.com/v1/device/dev1/ws?token=abc")), true);
  assert.equal(hasCredentialsInUrl(new URL("https://example.com/v1/device/dev1/ws")), false);

  const req = new Request("https://example.com", { headers: { Authorization: "Bearer mytok123" } });
  assert.equal(extractHeaderToken(req), "mytok123");

  assert.equal(isValidDeviceId("nasha-esp32-ad152f30"), true);
  assert.equal(isValidDeviceId("a"), false);
  assert.equal(isValidDeviceId("bad id!"), false);

  const code = generatePairingCode(6);
  assert.equal(code.length, 6);
  assert.equal(normalizePairingCode(" ab-cd 23 "), "ABCD23");

  const secret = generateOpaqueToken(32);
  const hash = await hashSecret(secret, "pepper-1");
  assert.equal(await verifySecretHash(secret, hash, "pepper-1"), true);
  assert.equal(await verifySecretHash(secret, hash, "wrong"), false);
  assert.equal(await verifySecretHash("wrong", hash, "pepper-1"), false);
});
