import { coerceOptionalString } from "../utils.js";

/**
 * Per-profile conversation selection state (spec §8): remembers the active
 * bus route/operator/date, movie/city/date, and last purchase product so
 * follow-ups like "Select KPN Travels" or "Select seats U1 and U2" don't
 * force the user to repeat information. Stored in KV (7-day TTL) with an
 * in-memory fallback. Contains NO credentials — only search context.
 */
const STATE_PREFIX = "selection_state:";
const STATE_TTL_SECONDS = 7 * 24 * 60 * 60;

export function createSelectionStateStore({ kv = null, nowProvider = () => new Date() } = {}) {
  const memory = new Map();

  function keyFor(profileId) {
    return `${STATE_PREFIX}${coerceOptionalString(profileId) || "default"}`;
  }

  async function get(profileId = "default") {
    const key = keyFor(profileId);
    try {
      if (kv && typeof kv.get === "function") {
        const val = await kv.get(key, { type: "json" });
        if (val && typeof val === "object") return val;
      }
    } catch {
      // fall through to memory
    }
    return memory.get(key) || null;
  }

  async function update(profileId = "default", patch = {}) {
    if (!patch || typeof patch !== "object") return null;
    const key = keyFor(profileId);
    const current = (await get(profileId)) || {};
    const next = { ...current, ...patch, updatedAt: nowProvider().toISOString() };
    try {
      if (kv && typeof kv.put === "function") {
        await kv.put(key, JSON.stringify(next), { expirationTtl: STATE_TTL_SECONDS });
      }
    } catch {
      // memory fallback below still records the state for this instance
    }
    memory.set(key, next);
    return next;
  }

  async function clear(profileId = "default") {
    const key = keyFor(profileId);
    memory.delete(key);
    try {
      if (kv && typeof kv.delete === "function") await kv.delete(key);
    } catch {
      // ignore
    }
  }

  return { get, update, clear };
}
