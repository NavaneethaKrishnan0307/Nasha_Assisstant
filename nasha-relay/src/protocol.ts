/**
 * Shared Nasha Remote Relay Protocol (v1)
 * Used identically by:
 *   - Cloudflare Worker + Durable Object (nasha-relay)
 *   - ESP32-S3 ESP-IDF 5.x firmware
 *   - Android Kotlin app (com.lovebot.connect)
 *
 * Binary Audio Frame Header (24 bytes, Little-Endian):
 *   0..3   : Magic ASCII "NSHR" (0x4E, 0x53, 0x48, 0x52)
 *   4      : Version (uint8, currently 1)
 *   5      : StreamType (uint8):
 *              1 = MIC_UPLINK_16K   (ESP32 -> Android, 16 kHz mono s16le)
 *              2 = TTS_DOWNLINK_24K (Android -> ESP32, 24 kHz mono s16le)
 *              3 = STREAM_SYNC      (reset jitter buffer / start of utterance)
 *              4 = STREAM_STOP      (cancel / end of utterance)
 *              5 = STREAM_MUSIC_24K (Android -> ESP32, 24 kHz mono s16le music stream)
 *   6      : Channels (uint8, always 1 = mono)
 *   7      : BitsPerSample (uint8, always 16 = signed 16-bit LE PCM)
 *   8..11  : SequenceNumber (uint32 LE, monotonic per stream)
 *   12..15 : SampleRateHz (uint32 LE, 16000 or 24000)
 *   16..19 : SessionHash (uint32 LE, FNV-1a 32-bit hash of sessionId)
 *   20..21 : PayloadBytes (uint16 LE, must equal frame.byteLength - 24)
 *   22..23 : Flags (uint16 LE, bit 0 = non-silent, bit 1 = end-of-utterance)
 *   24..   : Raw signed 16-bit LE PCM payload bytes
 */

export const PROTOCOL_VERSION = 1;
export const BINARY_HEADER_SIZE = 24;
export const BINARY_MAGIC = "NSHR";

export const STREAM_MIC_UPLINK_16K = 1;
export const STREAM_TTS_DOWNLINK_24K = 2;
export const STREAM_SYNC = 3;
export const STREAM_STOP = 4;
export const STREAM_MUSIC_DOWNLINK_24K = 5;

export const FLAG_NON_SILENT = 0x0001;
export const FLAG_END_OF_UTTERANCE = 0x0002;

export const DEFAULT_MAX_CONTROL_BYTES = 16_384;
export const DEFAULT_MAX_AUDIO_FRAME_BYTES = 32_768;
export const DEFAULT_MAX_ANIM_CHUNK_BYTES = 8_192;
export const DEFAULT_MAX_ANIM_TOTAL_BYTES = 6 * 1024 * 1024;
export const DEFAULT_RATE_LIMIT_PER_SEC = 120;

export const ANIM_MAGIC_START = "LBST";
export const ANIM_MAGIC_CHUNK = "LBDT";
export const ANIM_MAGIC_END = "LBED";

export const ALLOWED_CONTROL_TYPES = [
  "hello",
  "ready",
  "wake_detected",
  "audio_start",
  "audio_end",
  "thinking",
  "transcript",
  "tts_start",
  "tts_ready",
  "tts_end",
  "cancel",
  "ping",
  "pong",
  "error",
  "disconnect",
  // Reminders sync
  "reminders_request",
  "reminders_sync",
  "reminder_upsert",
  "reminder_delete",
  "reminder_complete",
  "reminder_fired",
  // Chat history sync
  "chat_history_request",
  "chat_history_sync",
  "chat_history_append",
  "chat_history_delete",
  "chat_history_clear",
  // Dashboard telemetry & remote control
  "device_status_request",
  "device_status",
  "device_command",
  "find_phone",
  "phone_status",
  "env_sync",
  "env_request",
  "planner_sync",
  // Identity & notifications
  "identity_sync",
  "notification_prefs_sync",
  "notification_alert",
  // Wi-Fi provisioning
  "wifi_provision",
  "wifi_status",
  // Media, display & animation control
  "media_control",
  "display",
  "anim_control",
] as const;

export type ControlMessageType = (typeof ALLOWED_CONTROL_TYPES)[number];
export type ClientRole = "device" | "app";

const CONTROL_TYPE_SET = new Set<string>(ALLOWED_CONTROL_TYPES);

export interface ControlMessage {
  type: ControlMessageType;
  sessionId?: string;
  ts?: number;
  role?: ClientRole;
  deviceId?: string;
  sampleRate?: number;
  channels?: number;
  bitsPerSample?: number;
  text?: string;
  reason?: string;
  code?: string;
  message?: string;
  peerOnline?: boolean;
  seq?: number;
  [key: string]: unknown;
}

export interface ParsedBinaryHeader {
  version: number;
  streamType: number;
  channels: number;
  bitsPerSample: number;
  sequenceNumber: number;
  sampleRateHz: number;
  sessionHash: number;
  payloadBytes: number;
  flags: number;
}

/**
 * Deterministic 32-bit FNV-1a hash shared across TypeScript, C++, and Kotlin
 * to map string sessionIds into the 4-byte binary header field.
 */
export function fnv1a32(input: string): number {
  let hash = 0x811c9dc5;
  for (let i = 0; i < input.length; i++) {
    hash ^= input.charCodeAt(i) & 0xff;
    hash = Math.imul(hash, 0x01000193);
  }
  return hash >>> 0;
}

export function validateControlMessage(
  raw: string,
  maxBytes: number = DEFAULT_MAX_CONTROL_BYTES
): { ok: true; msg: ControlMessage } | { ok: false; code: string; message: string } {
  const byteLen = new TextEncoder().encode(raw).byteLength;
  if (byteLen > maxBytes) {
    return {
      ok: false,
      code: "CONTROL_TOO_LARGE",
      message: `Control frame exceeds ${maxBytes} bytes.`,
    };
  }

  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return {
      ok: false,
      code: "INVALID_JSON",
      message: "Control frame must be valid JSON.",
    };
  }

  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return {
      ok: false,
      code: "INVALID_CONTROL_OBJECT",
      message: "Control frame must be a JSON object.",
    };
  }

  const obj = parsed as Record<string, unknown>;
  if (typeof obj.type !== "string" || !CONTROL_TYPE_SET.has(obj.type)) {
    return {
      ok: false,
      code: "UNKNOWN_CONTROL_TYPE",
      message: `Unsupported control type: ${String(obj.type ?? "")}`,
    };
  }

  if (obj.sessionId !== undefined && (typeof obj.sessionId !== "string" || obj.sessionId.length > 96)) {
    return {
      ok: false,
      code: "INVALID_SESSION_ID",
      message: "sessionId must be a string <= 96 characters.",
    };
  }

  return { ok: true, msg: obj as ControlMessage };
}

export function validateBinaryAudioFrame(
  buffer: ArrayBuffer,
  maxBytes: number = DEFAULT_MAX_AUDIO_FRAME_BYTES
): { ok: true; header: ParsedBinaryHeader } | { ok: false; code: string; message: string } {
  if (buffer.byteLength < BINARY_HEADER_SIZE) {
    return {
      ok: false,
      code: "BINARY_TOO_SHORT",
      message: `Binary frame must be at least ${BINARY_HEADER_SIZE} bytes.`,
    };
  }
  if (buffer.byteLength > maxBytes) {
    return {
      ok: false,
      code: "BINARY_TOO_LARGE",
      message: `Binary frame exceeds ${maxBytes} bytes.`,
    };
  }

  const view = new DataView(buffer);
  const magic =
    String.fromCharCode(view.getUint8(0)) +
    String.fromCharCode(view.getUint8(1)) +
    String.fromCharCode(view.getUint8(2)) +
    String.fromCharCode(view.getUint8(3));
  if (magic !== BINARY_MAGIC) {
    return {
      ok: false,
      code: "INVALID_MAGIC",
      message: "Binary frame magic must be NSHR.",
    };
  }

  const version = view.getUint8(4);
  if (version !== PROTOCOL_VERSION) {
    return {
      ok: false,
      code: "UNSUPPORTED_VERSION",
      message: `Unsupported binary protocol version: ${version}.`,
    };
  }

  const streamType = view.getUint8(5);
  if (
    streamType !== STREAM_MIC_UPLINK_16K &&
    streamType !== STREAM_TTS_DOWNLINK_24K &&
    streamType !== STREAM_SYNC &&
    streamType !== STREAM_STOP &&
    streamType !== STREAM_MUSIC_DOWNLINK_24K
  ) {
    return {
      ok: false,
      code: "INVALID_STREAM_TYPE",
      message: `Unknown streamType: ${streamType}.`,
    };
  }

  const channels = view.getUint8(6);
  const bitsPerSample = view.getUint8(7);
  if (channels !== 1 || bitsPerSample !== 16) {
    return {
      ok: false,
      code: "UNSUPPORTED_PCM_FORMAT",
      message: "Audio must be mono (1 channel) signed 16-bit LE PCM.",
    };
  }

  const sequenceNumber = view.getUint32(8, true);
  const sampleRateHz = view.getUint32(12, true);
  if (streamType === STREAM_MIC_UPLINK_16K && sampleRateHz !== 16000) {
    return {
      ok: false,
      code: "INVALID_UPLINK_RATE",
      message: "Mic uplink audio must be 16000 Hz.",
    };
  }
  if (
    (streamType === STREAM_TTS_DOWNLINK_24K || streamType === STREAM_MUSIC_DOWNLINK_24K) &&
    sampleRateHz !== 24000
  ) {
    return {
      ok: false,
      code: "INVALID_DOWNLINK_RATE",
      message: "Downlink audio must be 24000 Hz.",
    };
  }

  const sessionHash = view.getUint32(16, true);
  const payloadBytes = view.getUint16(20, true);
  const flags = view.getUint16(22, true);

  if (BINARY_HEADER_SIZE + payloadBytes !== buffer.byteLength) {
    return {
      ok: false,
      code: "PAYLOAD_LENGTH_MISMATCH",
      message: `Header payloadBytes (${payloadBytes}) does not match frame size (${buffer.byteLength - BINARY_HEADER_SIZE}).`,
    };
  }

  return {
    ok: true,
    header: {
      version,
      streamType,
      channels,
      bitsPerSample,
      sequenceNumber,
      sampleRateHz,
      sessionHash,
      payloadBytes,
      flags,
    },
  };
}

export function encodeBinaryFrame(
  streamType: number,
  sequenceNumber: number,
  sampleRateHz: number,
  sessionId: string,
  payload: Uint8Array,
  flags: number = FLAG_NON_SILENT
): ArrayBuffer {
  const out = new ArrayBuffer(BINARY_HEADER_SIZE + payload.byteLength);
  const view = new DataView(out);
  const bytes = new Uint8Array(out);
  for (let i = 0; i < 4; i++) {
    view.setUint8(i, BINARY_MAGIC.charCodeAt(i));
  }
  view.setUint8(4, PROTOCOL_VERSION);
  view.setUint8(5, streamType);
  view.setUint8(6, 1); // mono
  view.setUint8(7, 16); // signed 16-bit LE
  view.setUint32(8, sequenceNumber >>> 0, true);
  view.setUint32(12, sampleRateHz >>> 0, true);
  view.setUint32(16, fnv1a32(sessionId), true);
  view.setUint16(20, payload.byteLength, true);
  view.setUint16(22, flags, true);
  bytes.set(payload, BINARY_HEADER_SIZE);
  return out;
}

export interface ParsedAnimFrameInfo {
  kind: "start" | "chunk" | "end";
  payloadBytes: number;
  chunkIndex?: number;
  totalBytes?: number;
}

export function isBinaryAnimFrame(buffer: ArrayBuffer): boolean {
  if (buffer.byteLength < 4) return false;
  const view = new DataView(buffer);
  const magic =
    String.fromCharCode(view.getUint8(0)) +
    String.fromCharCode(view.getUint8(1)) +
    String.fromCharCode(view.getUint8(2)) +
    String.fromCharCode(view.getUint8(3));
  return magic === ANIM_MAGIC_START || magic === ANIM_MAGIC_CHUNK || magic === ANIM_MAGIC_END;
}

/**
 * Validates raw Animation Studio binary frames (LBST / LBDT / LBED) so the
 * relay can forward them across networks without touching NSHR audio rules.
 */
export function validateBinaryAnimFrame(
  buffer: ArrayBuffer,
  maxBytes: number = DEFAULT_MAX_AUDIO_FRAME_BYTES,
  maxChunkPayloadBytes: number = DEFAULT_MAX_ANIM_CHUNK_BYTES,
  maxTotalBytes: number = DEFAULT_MAX_ANIM_TOTAL_BYTES
): { ok: true; info: ParsedAnimFrameInfo } | { ok: false; code: string; message: string } {
  if (buffer.byteLength < 12) {
    return {
      ok: false,
      code: "ANIM_FRAME_TOO_SHORT",
      message: "Animation frame must be at least 12 bytes.",
    };
  }
  if (buffer.byteLength > maxBytes) {
    return {
      ok: false,
      code: "ANIM_FRAME_TOO_LARGE",
      message: `Animation frame exceeds ${maxBytes} bytes.`,
    };
  }

  const view = new DataView(buffer);
  const magic =
    String.fromCharCode(view.getUint8(0)) +
    String.fromCharCode(view.getUint8(1)) +
    String.fromCharCode(view.getUint8(2)) +
    String.fromCharCode(view.getUint8(3));

  if (magic === ANIM_MAGIC_START) {
    if (buffer.byteLength < 24) {
      return { ok: false, code: "INVALID_LBST_LENGTH", message: "LBST header must be 24 or 28 bytes." };
    }
    const flags = view.getUint8(23);
    const expectedLen = (flags & 0x02) !== 0 ? 28 : 24;
    if (buffer.byteLength !== expectedLen) {
      return {
        ok: false,
        code: "INVALID_LBST_LENGTH",
        message: `Expected ${expectedLen}-byte LBST packet, got ${buffer.byteLength}.`,
      };
    }
    const width = view.getUint16(4, true);
    const height = view.getUint16(6, true);
    const totalBytes = view.getUint32(11, true);
    if (width === 0 || height === 0 || width > 640 || height > 640) {
      return { ok: false, code: "INVALID_ANIM_DIMENSIONS", message: `Invalid animation size ${width}x${height}.` };
    }
    if (totalBytes === 0 || totalBytes > maxTotalBytes) {
      return {
        ok: false,
        code: "INVALID_ANIM_TOTAL_BYTES",
        message: `Animation size (${totalBytes} B) exceeds relay limit (${maxTotalBytes} B).`,
      };
    }
    return { ok: true, info: { kind: "start", payloadBytes: 0, totalBytes } };
  }

  if (magic === ANIM_MAGIC_CHUNK) {
    if (buffer.byteLength < 16) {
      return { ok: false, code: "INVALID_LBDT_LENGTH", message: "LBDT packet must be at least 16 bytes." };
    }
    const chunkIndex = view.getUint16(4, true);
    const payloadBytes = view.getUint16(8, true);
    if (payloadBytes === 0 || payloadBytes > maxChunkPayloadBytes) {
      return {
        ok: false,
        code: "INVALID_LBDT_PAYLOAD",
        message: `LBDT payloadBytes (${payloadBytes}) out of range (1..${maxChunkPayloadBytes}).`,
      };
    }
    if (12 + payloadBytes + 4 !== buffer.byteLength) {
      return {
        ok: false,
        code: "LBDT_LENGTH_MISMATCH",
        message: `LBDT length mismatch: expected ${12 + payloadBytes + 4}, got ${buffer.byteLength}.`,
      };
    }
    return { ok: true, info: { kind: "chunk", payloadBytes, chunkIndex } };
  }

  if (magic === ANIM_MAGIC_END) {
    if (buffer.byteLength !== 12) {
      return { ok: false, code: "INVALID_LBED_LENGTH", message: `LBED packet must be 12 bytes, got ${buffer.byteLength}.` };
    }
    return { ok: true, info: { kind: "end", payloadBytes: 0 } };
  }

  return { ok: false, code: "INVALID_ANIM_MAGIC", message: "Animation frame magic must be LBST, LBDT, or LBED." };
}

export function makeControlJson(msg: ControlMessage): string {
  return JSON.stringify({
    ...msg,
    ts: msg.ts ?? Date.now(),
  });
}
