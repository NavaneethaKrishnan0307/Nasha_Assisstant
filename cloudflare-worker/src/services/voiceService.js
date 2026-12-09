import { normalizeProfileId } from "../preferenceStore.js";
import { coerceOptionalString } from "../utils.js";

const VOICE_PREFS_TTL_SECONDS = 365 * 24 * 60 * 60;

export const ALLOWED_VOICE_EFFECTS = new Set([
  "natural",
  "soft_whisper",
  "cute_robot",
  "deep",
  "high_child",
  "warm_radio"
]);

export const DEFAULT_VOICE_PREFERENCES = {
  selectedVoiceId: "kokoro_af_heart",
  selectedVoiceName: "Nasha Female (Heart)",
  selectedVoiceEngine: "kokoro",
  voiceEffect: "natural",
  pitch: 1.0,
  speed: 1.0,
  languageName: "English (US)"
};

function normalizeBaseUrl(rawUrl) {
  const s = coerceOptionalString(rawUrl);
  if (!s) return "";
  return s.replace(/\/+$/, "");
}

function clampFloat(value, min, max, fallback) {
  const num = Number(value);
  if (!Number.isFinite(num)) return fallback;
  return Math.max(min, Math.min(max, num));
}

function normalizeVoiceEffect(raw) {
  const clean = String(raw || "natural").trim().toLowerCase();
  return ALLOWED_VOICE_EFFECTS.has(clean) ? clean : "natural";
}

export function createVoiceService({
  kv = null,
  env = {},
  fetchImpl = fetch,
  nowProvider = () => new Date()
} = {}) {
  const memoryStore = new Map();

  function prefsKey(profileId) {
    return `voice_prefs:${normalizeProfileId(profileId)}`;
  }

  async function readJson(key) {
    if (kv && typeof kv.get === "function") {
      const val = await kv.get(key, { type: "json" });
      if (val !== null && val !== undefined) return val;
    }
    const raw = memoryStore.get(key);
    return raw ? JSON.parse(raw) : null;
  }

  async function writeJson(key, value) {
    const serialized = JSON.stringify(value);
    memoryStore.set(key, serialized);
    if (kv && typeof kv.put === "function") {
      await kv.put(key, serialized, { expirationTtl: VOICE_PREFS_TTL_SECONDS });
    }
  }

  function getSpaceConfig() {
    return {
      spaceUrl: normalizeBaseUrl(env?.HF_TTS_SPACE_URL || env?.CLOUD_TTS_URL || ""),
      hfToken: coerceOptionalString(env?.HF_TOKEN || ""),
      ttsApiKey: coerceOptionalString(env?.LOVEBOT_TTS_API_KEY || "")
    };
  }

  function buildUpstreamHeaders(extra = {}) {
    const { hfToken, ttsApiKey } = getSpaceConfig();
    const headers = { ...extra };
    if (hfToken) {
      headers.Authorization = `Bearer ${hfToken}`;
    }
    if (ttsApiKey) {
      headers["X-LoveBot-Token"] = ttsApiKey;
    }
    return headers;
  }

  async function getVoicePreferences(profileId) {
    const norm = normalizeProfileId(profileId);
    if (!norm || norm === "default") {
      return { ...DEFAULT_VOICE_PREFERENCES };
    }
    const stored = await readJson(prefsKey(norm));
    if (!stored || typeof stored !== "object") {
      return { ...DEFAULT_VOICE_PREFERENCES, profileId: norm };
    }
    return {
      profileId: norm,
      selectedVoiceId: coerceOptionalString(stored.selectedVoiceId) || DEFAULT_VOICE_PREFERENCES.selectedVoiceId,
      selectedVoiceName: coerceOptionalString(stored.selectedVoiceName) || DEFAULT_VOICE_PREFERENCES.selectedVoiceName,
      selectedVoiceEngine: coerceOptionalString(stored.selectedVoiceEngine) || DEFAULT_VOICE_PREFERENCES.selectedVoiceEngine,
      voiceEffect: normalizeVoiceEffect(stored.voiceEffect),
      pitch: clampFloat(stored.pitch, 0.5, 2.0, 1.0),
      speed: clampFloat(stored.speed, 0.5, 2.0, 1.0),
      languageName: coerceOptionalString(stored.languageName) || DEFAULT_VOICE_PREFERENCES.languageName,
      updatedAt: stored.updatedAt || null
    };
  }

  async function saveVoicePreferences(profileId, updates = {}) {
    const norm = normalizeProfileId(profileId);
    if (!norm || norm === "default") {
      return {
        ok: false,
        status: 400,
        error: "INVALID_PROFILE_ID",
        message: "A valid profileId is required to store voice preferences."
      };
    }

    const current = await getVoicePreferences(norm);
    const next = {
      profileId: norm,
      selectedVoiceId:
        coerceOptionalString(updates.selectedVoiceId ?? updates.voiceId) ||
        current.selectedVoiceId,
      selectedVoiceName:
        coerceOptionalString(updates.selectedVoiceName ?? updates.voiceName) ||
        current.selectedVoiceName,
      selectedVoiceEngine:
        coerceOptionalString(updates.selectedVoiceEngine ?? updates.voiceEngine) ||
        current.selectedVoiceEngine,
      voiceEffect:
        updates.voiceEffect !== undefined
          ? normalizeVoiceEffect(updates.voiceEffect)
          : current.voiceEffect,
      pitch:
        updates.pitch !== undefined
          ? clampFloat(updates.pitch, 0.5, 2.0, current.pitch)
          : current.pitch,
      speed:
        updates.speed !== undefined
          ? clampFloat(updates.speed, 0.5, 2.0, current.speed)
          : current.speed,
      languageName:
        coerceOptionalString(updates.languageName ?? updates.language) ||
        current.languageName,
      updatedAt: nowProvider().toISOString()
    };

    await writeJson(prefsKey(norm), next);
    return { ok: true, preferences: next };
  }

  async function checkTtsHealth() {
    const { spaceUrl } = getSpaceConfig();
    if (!spaceUrl) {
      return {
        ok: true,
        voiceboxConnected: false,
        cloudConfigured: false,
        downloadedModels: [],
        summary: {
          totalVoices: 20,
          synthesizableVoices: 20,
          audioSamplesOnly: 0
        },
        voiceboxError:
          "Cloud TTS Space (HF_TTS_SPACE_URL) is not configured yet on the Worker."
      };
    }

    try {
      const resp = await fetchImpl(`${spaceUrl}/health`, {
        method: "GET",
        headers: buildUpstreamHeaders({ Accept: "application/json" }),
        signal: AbortSignal.timeout(8000)
      });
      if (!resp.ok) {
        return {
          ok: true,
          voiceboxConnected: false,
          cloudConfigured: true,
          wakingUp: resp.status === 503 || resp.status === 502,
          downloadedModels: [],
          summary: {
            totalVoices: 20,
            synthesizableVoices: 20,
            audioSamplesOnly: 0
          },
          voiceboxError:
            resp.status === 503 || resp.status === 502
              ? "Cloud Kokoro-82M Space is waking up (~15-25s). Tap refresh or speak again shortly."
              : `Cloud TTS Space returned HTTP ${resp.status}.`
        };
      }
      const data = await resp.json();
      return {
        ...data,
        ok: true,
        cloudConfigured: true,
        voiceboxConnected: Boolean(data?.voiceboxConnected ?? true)
      };
    } catch (err) {
      return {
        ok: true,
        voiceboxConnected: false,
        cloudConfigured: true,
        wakingUp: true,
        downloadedModels: [],
        summary: {
          totalVoices: 20,
          synthesizableVoices: 20,
          audioSamplesOnly: 0
        },
        voiceboxError: `Unable to reach Cloud TTS Space (${err?.message || "timeout/waking up"}).`
      };
    }
  }

  async function fetchVoices() {
    const { spaceUrl } = getSpaceConfig();
    if (!spaceUrl) {
      return {
        status: 503,
        body: {
          ok: false,
          error: "cloud_tts_not_configured",
          detail: "HF_TTS_SPACE_URL is not configured on the Worker."
        }
      };
    }
    const resp = await fetchImpl(`${spaceUrl}/voices`, {
      method: "GET",
      headers: buildUpstreamHeaders({ Accept: "application/json" }),
      signal: AbortSignal.timeout(12000)
    });
    const text = await resp.text();
    let parsed = null;
    try {
      parsed = JSON.parse(text);
    } catch {
      parsed = { detail: text || `Upstream returned HTTP ${resp.status}` };
    }
    return { status: resp.status, body: parsed };
  }

  async function previewVoice(voiceId) {
    const { spaceUrl } = getSpaceConfig();
    if (!spaceUrl) {
      return {
        ok: false,
        status: 503,
        body: {
          error: "cloud_tts_not_configured",
          detail: "HF_TTS_SPACE_URL is not configured on the Worker."
        }
      };
    }
    const resp = await fetchImpl(
      `${spaceUrl}/voices/${encodeURIComponent(String(voiceId || ""))}/preview`,
      {
        method: "GET",
        headers: buildUpstreamHeaders(),
        signal: AbortSignal.timeout(45000)
      }
    );
    const bytes = new Uint8Array(await resp.arrayBuffer());
    return {
      ok: resp.ok,
      status: resp.status,
      contentType: resp.headers.get("Content-Type") || "audio/wav",
      bytes
    };
  }

  async function synthesizeSpeech({
    text,
    voiceId = "",
    voiceEffect,
    pitch,
    speed,
    language = "en-US",
    format = "wav",
    targetSampleRate = 0,
    normalize = true,
    profileId = ""
  }) {
    const cleanText = coerceOptionalString(text);
    if (!cleanText) {
      return {
        ok: false,
        status: 400,
        body: { error: "empty_text", detail: "text is required for TTS synthesis." }
      };
    }

    const { spaceUrl } = getSpaceConfig();
    if (!spaceUrl) {
      return {
        ok: false,
        status: 503,
        body: {
          error: "cloud_tts_not_configured",
          detail:
            "Cloud TTS Space (HF_TTS_SPACE_URL) is not configured yet. Deploy huggingface-tts-space and set HF_TTS_SPACE_URL + HF_TOKEN secrets on nasha-ai."
        }
      };
    }

    const storedPrefs = profileId ? await getVoicePreferences(profileId) : DEFAULT_VOICE_PREFERENCES;
    const effectiveVoiceId = coerceOptionalString(voiceId) || storedPrefs.selectedVoiceId;
    const effectiveEffect = normalizeVoiceEffect(voiceEffect ?? storedPrefs.voiceEffect);
    const effectivePitch = clampFloat(pitch, 0.5, 2.0, storedPrefs.pitch ?? 1.0);
    const effectiveSpeed = clampFloat(speed, 0.5, 2.0, storedPrefs.speed ?? 1.0);

    const payload = {
      text: cleanText,
      voiceId: effectiveVoiceId,
      voiceEffect: effectiveEffect,
      pitch: effectivePitch,
      speed: effectiveSpeed,
      language: coerceOptionalString(language) || "en-US",
      format: String(format || "wav").toLowerCase() === "pcm" ? "pcm" : "wav",
      targetSampleRate: Number(targetSampleRate) || 0,
      normalize: normalize !== false
    };

    try {
      const resp = await fetchImpl(`${spaceUrl}/tts`, {
        method: "POST",
        headers: buildUpstreamHeaders({
          "Content-Type": "application/json"
        }),
        body: JSON.stringify(payload),
        signal: AbortSignal.timeout(55000)
      });

      if (!resp.ok) {
        const rawErr = await resp.text();
        let detail = `Cloud TTS engine returned HTTP ${resp.status}.`;
        if (resp.status === 503 || resp.status === 502) {
          detail =
            "Cloud Kokoro-82M voice server is waking up from sleep (~15-25s). Please try again in a few seconds.";
        } else if (rawErr) {
          try {
            const parsed = JSON.parse(rawErr);
            if (parsed?.detail) detail = String(parsed.detail);
          } catch {
            detail = rawErr.slice(0, 240);
          }
        }
        return {
          ok: false,
          status: resp.status,
          body: { error: "tts_upstream_error", detail }
        };
      }

      const bytes = new Uint8Array(await resp.arrayBuffer());
      return {
        ok: true,
        status: 200,
        contentType:
          resp.headers.get("Content-Type") ||
          (payload.format === "pcm" ? "audio/pcm" : "audio/wav"),
        voiceId: resp.headers.get("X-Voice-Id") || effectiveVoiceId,
        sampleRate: resp.headers.get("X-Audio-Sample-Rate") || String(payload.targetSampleRate || 24000),
        bytes
      };
    } catch (err) {
      return {
        ok: false,
        status: 504,
        body: {
          error: "tts_timeout",
          detail: `Cloud TTS Space did not respond in time (${err?.message || "timeout"}). If it was sleeping, retry in 15s.`
        }
      };
    }
  }

  return {
    getVoicePreferences,
    saveVoicePreferences,
    checkTtsHealth,
    fetchVoices,
    previewVoice,
    synthesizeSpeech
  };
}
