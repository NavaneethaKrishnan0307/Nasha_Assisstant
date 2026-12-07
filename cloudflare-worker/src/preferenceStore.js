import { coerceOptionalString } from "./utils.js";

export const FOOD_LOCATION_TTL_DAYS = 28;
export const FOOD_LOCATION_TTL_MS = FOOD_LOCATION_TTL_DAYS * 24 * 60 * 60 * 1000;
export const TOOL_TRIM_TTL_DAYS = 7;
export const TOOL_TRIM_TTL_SECONDS = TOOL_TRIM_TTL_DAYS * 24 * 60 * 60;
export const TOOL_TRIM_TTL_MS = TOOL_TRIM_TTL_SECONDS * 1000;
export const FOOD_LOCATION_REQUIRED_REPLY =
  "Please tell me your state or city so I can suggest food popular in your region.";

const PREFS_KEY_PREFIX = "prefs:";
const FOOD_LOCATION_KEY_PREFIX = "food_location:";
const PENDING_FOOD_KEY_PREFIX = "food_pending:";
const TOOL_TRIM_KEY_PREFIX = "tool_trim:";

const INDIAN_STATES_AND_UTS = [
  { name: "Andhra Pradesh", kind: "state", region: "south", aliases: ["andhra", "andhrapradesh", "ap"] },
  { name: "Arunachal Pradesh", kind: "state", region: "northeast", aliases: ["arunachal"] },
  { name: "Assam", kind: "state", region: "northeast", aliases: [] },
  { name: "Bihar", kind: "state", region: "east", aliases: [] },
  { name: "Chhattisgarh", kind: "state", region: "central", aliases: ["chattisgarh"] },
  { name: "Goa", kind: "state", region: "west", aliases: [] },
  { name: "Gujarat", kind: "state", region: "west", aliases: ["gujrat"] },
  { name: "Haryana", kind: "state", region: "north", aliases: [] },
  { name: "Himachal Pradesh", kind: "state", region: "north", aliases: ["himachal"] },
  { name: "Jharkhand", kind: "state", region: "east", aliases: [] },
  { name: "Karnataka", kind: "state", region: "south", aliases: [] },
  { name: "Kerala", kind: "state", region: "south", aliases: ["keralam"] },
  { name: "Madhya Pradesh", kind: "state", region: "central", aliases: ["mp"] },
  { name: "Maharashtra", kind: "state", region: "west", aliases: ["maharastra"] },
  { name: "Manipur", kind: "state", region: "northeast", aliases: [] },
  { name: "Meghalaya", kind: "state", region: "northeast", aliases: [] },
  { name: "Mizoram", kind: "state", region: "northeast", aliases: [] },
  { name: "Nagaland", kind: "state", region: "northeast", aliases: [] },
  { name: "Odisha", kind: "state", region: "east", aliases: ["orissa"] },
  { name: "Punjab", kind: "state", region: "north", aliases: [] },
  { name: "Rajasthan", kind: "state", region: "north", aliases: [] },
  { name: "Sikkim", kind: "state", region: "northeast", aliases: [] },
  { name: "Tamil Nadu", kind: "state", region: "south", aliases: ["tamilnadu", "tn"] },
  { name: "Telangana", kind: "state", region: "south", aliases: [] },
  { name: "Tripura", kind: "state", region: "northeast", aliases: [] },
  { name: "Uttar Pradesh", kind: "state", region: "north", aliases: ["up"] },
  { name: "Uttarakhand", kind: "state", region: "north", aliases: ["uttaranchal"] },
  { name: "West Bengal", kind: "state", region: "east", aliases: ["bengal"] },
  { name: "Andaman and Nicobar Islands", kind: "union_territory", region: "south", aliases: ["andaman", "andaman and nicobar"] },
  { name: "Chandigarh", kind: "union_territory", region: "north", aliases: [] },
  { name: "Dadra and Nagar Haveli and Daman and Diu", kind: "union_territory", region: "west", aliases: ["daman", "diu", "dadra"] },
  { name: "Delhi", kind: "union_territory", region: "north", aliases: ["new delhi", "ncr"] },
  { name: "Jammu and Kashmir", kind: "union_territory", region: "north", aliases: ["jammu", "kashmir", "j&k"] },
  { name: "Ladakh", kind: "union_territory", region: "north", aliases: ["leh"] },
  { name: "Lakshadweep", kind: "union_territory", region: "south", aliases: [] },
  { name: "Puducherry", kind: "union_territory", region: "south", aliases: ["pondicherry", "pondy"] }
];

const INDIAN_CITIES = [
  // Tamil Nadu
  { city: "Chennai", state: "Tamil Nadu", region: "south", aliases: ["madras"] },
  { city: "Madurai", state: "Tamil Nadu", region: "south", aliases: [] },
  { city: "Coimbatore", state: "Tamil Nadu", region: "south", aliases: ["kovai"] },
  { city: "Tiruchirappalli", state: "Tamil Nadu", region: "south", aliases: ["trichy", "tiruchy"] },
  { city: "Salem", state: "Tamil Nadu", region: "south", aliases: [] },
  { city: "Tirunelveli", state: "Tamil Nadu", region: "south", aliases: [] },
  { city: "Vellore", state: "Tamil Nadu", region: "south", aliases: [] },
  { city: "Erode", state: "Tamil Nadu", region: "south", aliases: [] },
  { city: "Thanjavur", state: "Tamil Nadu", region: "south", aliases: ["tanjore"] },
  { city: "Thoothukudi", state: "Tamil Nadu", region: "south", aliases: ["tuticorin"] },
  { city: "Kanyakumari", state: "Tamil Nadu", region: "south", aliases: [] },
  { city: "Ooty", state: "Tamil Nadu", region: "south", aliases: ["udhagamandalam"] },
  // Kerala
  { city: "Kochi", state: "Kerala", region: "south", aliases: ["cochin"] },
  { city: "Thiruvananthapuram", state: "Kerala", region: "south", aliases: ["trivandrum"] },
  { city: "Kozhikode", state: "Kerala", region: "south", aliases: ["calicut"] },
  { city: "Thrissur", state: "Kerala", region: "south", aliases: ["trichur"] },
  { city: "Kollam", state: "Kerala", region: "south", aliases: [] },
  { city: "Kannur", state: "Kerala", region: "south", aliases: [] },
  { city: "Alappuzha", state: "Kerala", region: "south", aliases: ["alleppey"] },
  { city: "Palakkad", state: "Kerala", region: "south", aliases: [] },
  // Karnataka
  { city: "Bengaluru", state: "Karnataka", region: "south", aliases: ["bangalore", "blr"] },
  { city: "Mysuru", state: "Karnataka", region: "south", aliases: ["mysore"] },
  { city: "Mangaluru", state: "Karnataka", region: "south", aliases: ["mangalore"] },
  { city: "Hubballi", state: "Karnataka", region: "south", aliases: ["hubli"] },
  { city: "Udupi", state: "Karnataka", region: "south", aliases: [] },
  { city: "Belagavi", state: "Karnataka", region: "south", aliases: ["belgaum"] },
  // Telangana & Andhra Pradesh
  { city: "Hyderabad", state: "Telangana", region: "south", aliases: ["secunderabad", "hyd"] },
  { city: "Warangal", state: "Telangana", region: "south", aliases: [] },
  { city: "Visakhapatnam", state: "Andhra Pradesh", region: "south", aliases: ["vizag"] },
  { city: "Vijayawada", state: "Andhra Pradesh", region: "south", aliases: [] },
  { city: "Tirupati", state: "Andhra Pradesh", region: "south", aliases: [] },
  { city: "Guntur", state: "Andhra Pradesh", region: "south", aliases: [] },
  // Maharashtra & Goa
  { city: "Mumbai", state: "Maharashtra", region: "west", aliases: ["bombay"] },
  { city: "Pune", state: "Maharashtra", region: "west", aliases: ["poona"] },
  { city: "Nagpur", state: "Maharashtra", region: "west", aliases: [] },
  { city: "Nashik", state: "Maharashtra", region: "west", aliases: [] },
  { city: "Thane", state: "Maharashtra", region: "west", aliases: [] },
  { city: "Aurangabad", state: "Maharashtra", region: "west", aliases: ["chhatrapati sambhajinagar"] },
  { city: "Kolhapur", state: "Maharashtra", region: "west", aliases: [] },
  { city: "Panaji", state: "Goa", region: "west", aliases: ["panjim"] },
  // Gujarat
  { city: "Ahmedabad", state: "Gujarat", region: "west", aliases: [] },
  { city: "Surat", state: "Gujarat", region: "west", aliases: [] },
  { city: "Vadodara", state: "Gujarat", region: "west", aliases: ["baroda"] },
  { city: "Rajkot", state: "Gujarat", region: "west", aliases: [] },
  // North India
  { city: "Noida", state: "Uttar Pradesh", region: "north", aliases: [] },
  { city: "Gurugram", state: "Haryana", region: "north", aliases: ["gurgaon"] },
  { city: "Faridabad", state: "Haryana", region: "north", aliases: [] },
  { city: "Jaipur", state: "Rajasthan", region: "north", aliases: [] },
  { city: "Udaipur", state: "Rajasthan", region: "north", aliases: [] },
  { city: "Jodhpur", state: "Rajasthan", region: "north", aliases: [] },
  { city: "Kota", state: "Rajasthan", region: "north", aliases: [] },
  { city: "Lucknow", state: "Uttar Pradesh", region: "north", aliases: [] },
  { city: "Kanpur", state: "Uttar Pradesh", region: "north", aliases: [] },
  { city: "Varanasi", state: "Uttar Pradesh", region: "north", aliases: ["banaras", "kashi"] },
  { city: "Agra", state: "Uttar Pradesh", region: "north", aliases: [] },
  { city: "Prayagraj", state: "Uttar Pradesh", region: "north", aliases: ["allahabad"] },
  { city: "Amritsar", state: "Punjab", region: "north", aliases: [] },
  { city: "Ludhiana", state: "Punjab", region: "north", aliases: [] },
  { city: "Jalandhar", state: "Punjab", region: "north", aliases: [] },
  { city: "Shimla", state: "Himachal Pradesh", region: "north", aliases: [] },
  { city: "Manali", state: "Himachal Pradesh", region: "north", aliases: [] },
  { city: "Dehradun", state: "Uttarakhand", region: "north", aliases: [] },
  { city: "Haridwar", state: "Uttarakhand", region: "north", aliases: [] },
  { city: "Rishikesh", state: "Uttarakhand", region: "north", aliases: [] },
  { city: "Srinagar", state: "Jammu and Kashmir", region: "north", aliases: [] },
  // Central & East & Northeast
  { city: "Bhopal", state: "Madhya Pradesh", region: "central", aliases: [] },
  { city: "Indore", state: "Madhya Pradesh", region: "central", aliases: [] },
  { city: "Gwalior", state: "Madhya Pradesh", region: "central", aliases: [] },
  { city: "Jabalpur", state: "Madhya Pradesh", region: "central", aliases: [] },
  { city: "Raipur", state: "Chhattisgarh", region: "central", aliases: [] },
  { city: "Kolkata", state: "West Bengal", region: "east", aliases: ["calcutta"] },
  { city: "Howrah", state: "West Bengal", region: "east", aliases: [] },
  { city: "Siliguri", state: "West Bengal", region: "east", aliases: [] },
  { city: "Darjeeling", state: "West Bengal", region: "east", aliases: [] },
  { city: "Patna", state: "Bihar", region: "east", aliases: [] },
  { city: "Gaya", state: "Bihar", region: "east", aliases: [] },
  { city: "Ranchi", state: "Jharkhand", region: "east", aliases: [] },
  { city: "Jamshedpur", state: "Jharkhand", region: "east", aliases: [] },
  { city: "Bhubaneswar", state: "Odisha", region: "east", aliases: [] },
  { city: "Cuttack", state: "Odisha", region: "east", aliases: [] },
  { city: "Puri", state: "Odisha", region: "east", aliases: [] },
  { city: "Guwahati", state: "Assam", region: "northeast", aliases: [] },
  { city: "Shillong", state: "Meghalaya", region: "northeast", aliases: [] },
  { city: "Imphal", state: "Manipur", region: "northeast", aliases: [] },
  { city: "Agartala", state: "Tripura", region: "northeast", aliases: [] },
  { city: "Gangtok", state: "Sikkim", region: "northeast", aliases: [] },
  { city: "Aizawl", state: "Mizoram", region: "northeast", aliases: [] },
  { city: "Kohima", state: "Nagaland", region: "northeast", aliases: [] },
  { city: "Itanagar", state: "Arunachal Pradesh", region: "northeast", aliases: [] },
  { city: "Port Blair", state: "Andaman and Nicobar Islands", region: "south", aliases: [] }
];

const LOCATION_LOOKUP = [];
for (const entry of INDIAN_CITIES) {
  const keys = [entry.city, ...entry.aliases];
  for (const k of keys) {
    LOCATION_LOOKUP.push({
      term: k.toLowerCase(),
      normalized: {
        location: entry.city,
        displayLocation: `${entry.city}, ${entry.state}`,
        kind: "city",
        city: entry.city,
        state: entry.state,
        region: entry.region
      }
    });
  }
}
for (const entry of INDIAN_STATES_AND_UTS) {
  const keys = [entry.name, ...entry.aliases];
  for (const k of keys) {
    // Skip short 2-letter codes like "ap", "up", "mp", "tn" in free-form extraction unless exact standalone or state-qualified
    LOCATION_LOOKUP.push({
      term: k.toLowerCase(),
      shortCodeOnly: k.length <= 2,
      normalized: {
        location: entry.name,
        displayLocation: entry.name,
        kind: entry.kind,
        city: null,
        state: entry.name,
        region: entry.region
      }
    });
  }
}

// Match longer multi-word names first (e.g., "New Delhi", "Tamil Nadu", "Andhra Pradesh")
LOCATION_LOOKUP.sort((a, b) => b.term.length - a.term.length);

function escapeRegex(value) {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

export function parseIndianLocation(rawInput) {
  const cleaned = coerceOptionalString(rawInput)
    .replace(/^(?:i\s+(?:am\s+)?(?:from|in|live\s+in|stay\s+in)|from|in|my\s+(?:state|city|location)\s+is)\s+/i, "")
    .replace(/[.,!?]+$/g, "")
    .replace(/\s+/g, " ")
    .trim();
  if (!cleaned) return null;

  const lower = cleaned.toLowerCase();
  const exact = LOCATION_LOOKUP.find((item) => item.term === lower);
  if (exact) {
    return exact.normalized;
  }

  for (const item of LOCATION_LOOKUP) {
    if (item.shortCodeOnly) continue;
    const regex = new RegExp(`\\b${escapeRegex(item.term)}\\b`, "i");
    if (regex.test(cleaned)) {
      return item.normalized;
    }
  }
  return null;
}

export function extractIndianLocationFromText(text) {
  const cleaned = coerceOptionalString(text).replace(/\s+/g, " ").trim();
  if (!cleaned) return null;

  // Reject dish-name adjectives so phrases like "Kerala style" vs "in Kerala" don't misclassify?
  // Wait: if the user explicitly says "Suggest dinner in Kerala" or "Tamil Nadu." -> match!
  const lower = cleaned.replace(/[.,!?]+$/g, "").trim().toLowerCase();
  const exact = LOCATION_LOOKUP.find((item) => item.term === lower);
  if (exact) {
    return exact.normalized;
  }

  // Prefer explicit prepositional phrasing first ("in Chennai", "from Tamil Nadu", "state is Kerala")
  const prepRegex =
    /\b(?:in|from|at|near|across|for)\s+([a-zA-Z][a-zA-Z .&-]{1,35}?)(?=[.,;!?]|$|\s+(?:and|for|to|with|today|tonight|tomorrow|style)\b)/gi;
  for (const m of cleaned.matchAll(prepRegex)) {
    const candidate = parseIndianLocation(m[1]);
    if (candidate) return candidate;
  }

  for (const item of LOCATION_LOOKUP) {
    if (item.shortCodeOnly) continue;
    const regex = new RegExp(`\\b${escapeRegex(item.term)}\\b`, "i");
    if (regex.test(cleaned)) {
      return item.normalized;
    }
  }

  return null;
}

export function createDefaultPreferences() {
  return {
    favouriteClothingColours: [],
    clothingPreferences: [],
    foodPreferences: [],
    dietaryType: "",
    allergies: [],
    dislikedIngredients: [],
    skinType: "",
    hairType: "",
    cosmeticPreferences: [],
    preferredBrands: [],
    productBudget: "",
    currency: "INR",
    country: "India",
    genderPreference: "",
    updatedAt: null
  };
}

function normalizeStringArray(value) {
  if (!value) return [];
  const rawList = Array.isArray(value)
    ? value
    : String(value)
        .split(/[,;/]+/)
        .map((s) => s.trim());
  const out = [];
  const seen = new Set();
  for (const item of rawList) {
    const cleaned = coerceOptionalString(item);
    if (!cleaned) continue;
    const key = cleaned.toLowerCase();
    if (!seen.has(key)) {
      seen.add(key);
      out.push(cleaned);
    }
  }
  return out;
}

export function sanitizePreferencesPatch(rawPatch = {}) {
  const patch = {};
  const arrayFields = [
    "favouriteClothingColours",
    "clothingPreferences",
    "foodPreferences",
    "allergies",
    "dislikedIngredients",
    "cosmeticPreferences",
    "preferredBrands"
  ];
  for (const field of arrayFields) {
    if (field in rawPatch && rawPatch[field] !== undefined && rawPatch[field] !== null) {
      patch[field] = normalizeStringArray(rawPatch[field]);
    }
  }

  const stringFields = [
    "dietaryType",
    "skinType",
    "hairType",
    "productBudget",
    "currency",
    "country",
    "genderPreference"
  ];
  for (const field of stringFields) {
    if (field in rawPatch && rawPatch[field] !== undefined && rawPatch[field] !== null) {
      const cleaned = coerceOptionalString(rawPatch[field]);
      if (cleaned) {
        patch[field] = field === "currency" ? cleaned.toUpperCase() : cleaned;
      }
    }
  }
  return patch;
}

export function normalizeProfileId(rawId) {
  const cleaned = coerceOptionalString(rawId).replace(/[^a-zA-Z0-9._-]/g, "");
  return cleaned ? cleaned.slice(0, 80) : "default";
}

export function createPreferenceStore({
  kv = null,
  nowProvider = () => new Date()
} = {}) {
  const memoryFallback = new Map();

  async function readJson(key) {
    if (kv && typeof kv.get === "function") {
      try {
        const raw = await kv.get(key, { type: "json" });
        if (raw && typeof raw === "object") return raw;
      } catch {
        try {
          const text = await kv.get(key);
          if (text) return JSON.parse(text);
        } catch {
          return null;
        }
      }
      return null;
    }
    const local = memoryFallback.get(key);
    return local ? structuredClone(local) : null;
  }

  async function writeJson(key, value, options = {}) {
    if (kv && typeof kv.put === "function") {
      await kv.put(key, JSON.stringify(value), options);
      return;
    }
    memoryFallback.set(key, structuredClone(value));
  }

  async function deleteKey(key) {
    if (kv && typeof kv.delete === "function") {
      await kv.delete(key);
      return;
    }
    memoryFallback.delete(key);
  }

  return {
    async getPreferences(profileId = "default") {
      const pid = normalizeProfileId(profileId);
      const stored = await readJson(`${PREFS_KEY_PREFIX}${pid}`);
      return {
        ...createDefaultPreferences(),
        ...(stored && typeof stored === "object" ? stored : {})
      };
    },

    async updatePreferences(profileId = "default", rawUpdates = {}, { mergeArrays = true } = {}) {
      const pid = normalizeProfileId(profileId);
      const current = await this.getPreferences(pid);
      const patch = sanitizePreferencesPatch(rawUpdates);
      const next = { ...current };

      const arrayFields = new Set([
        "favouriteClothingColours",
        "clothingPreferences",
        "foodPreferences",
        "allergies",
        "dislikedIngredients",
        "cosmeticPreferences",
        "preferredBrands"
      ]);

      for (const [key, val] of Object.entries(patch)) {
        if (arrayFields.has(key) && mergeArrays) {
          next[key] = normalizeStringArray([...(current[key] || []), ...val]);
        } else {
          next[key] = val;
        }
      }

      next.updatedAt = nowProvider().toISOString();
      await writeJson(`${PREFS_KEY_PREFIX}${pid}`, next);
      return next;
    },

    async deletePreferences(profileId = "default", fields = []) {
      const pid = normalizeProfileId(profileId);
      const current = await this.getPreferences(pid);
      const defaults = createDefaultPreferences();
      const targetFields = normalizeStringArray(fields);

      if (targetFields.length === 0) {
        return current;
      }

      const next = { ...current };
      for (const field of targetFields) {
        if (field in defaults) {
          next[field] = Array.isArray(defaults[field]) ? [] : defaults[field];
        }
      }
      next.updatedAt = nowProvider().toISOString();
      await writeJson(`${PREFS_KEY_PREFIX}${pid}`, next);
      return next;
    },

    async clearPreferences(profileId = "default") {
      const pid = normalizeProfileId(profileId);
      await deleteKey(`${PREFS_KEY_PREFIX}${pid}`);
      return createDefaultPreferences();
    },

    async getFoodLocation(profileId = "default") {
      const pid = normalizeProfileId(profileId);
      const key = `${FOOD_LOCATION_KEY_PREFIX}${pid}`;
      const record = await readJson(key);
      if (!record || typeof record !== "object" || !record.location) {
        return { valid: false, expired: false, record: null };
      }

      const nowMs = nowProvider().getTime();
      const expiresAtMs =
        typeof record.expiresAtMs === "number"
          ? record.expiresAtMs
          : Date.parse(record.expiresAt || "");

      if (!Number.isFinite(expiresAtMs) || nowMs >= expiresAtMs) {
        // Automatic 28-day expiry: invalidate / delete expired location without touching other preferences
        await deleteKey(key);
        return { valid: false, expired: true, record: null, expiredLocation: record.location };
      }

      // Strictly do NOT extend expiresAt on read
      return { valid: true, expired: false, record };
    },

    async setFoodLocation(profileId = "default", parsedLocation) {
      const pid = normalizeProfileId(profileId);
      const parsed =
        typeof parsedLocation === "string" ? parseIndianLocation(parsedLocation) : parsedLocation;
      if (!parsed || !parsed.location) {
        return null;
      }

      const now = nowProvider();
      const savedAtMs = now.getTime();
      const expiresAtMs = savedAtMs + FOOD_LOCATION_TTL_MS;
      const record = {
        location: parsed.location,
        displayLocation: parsed.displayLocation || parsed.location,
        kind: parsed.kind || "state",
        city: parsed.city || null,
        state: parsed.state || parsed.location,
        region: parsed.region || "south",
        savedAt: new Date(savedAtMs).toISOString(),
        savedAtMs,
        expiresAt: new Date(expiresAtMs).toISOString(),
        expiresAtMs
      };

      // Note: Do not rely on KV expirationTtl alone; we enforce exact server-side timestamp checks on read.
      await writeJson(`${FOOD_LOCATION_KEY_PREFIX}${pid}`, record);
      return record;
    },

    async clearFoodLocation(profileId = "default") {
      const pid = normalizeProfileId(profileId);
      await deleteKey(`${FOOD_LOCATION_KEY_PREFIX}${pid}`);
    },

    async getPendingFoodPrompt(profileId = "default") {
      try {
        const pid = normalizeProfileId(profileId);
        const key = `${PENDING_FOOD_KEY_PREFIX}${pid}`;
        const record = await readJson(key);
        if (!record || typeof record !== "object") return null;
        const nowMs = nowProvider().getTime();
        if (typeof record.expiresAtMs === "number" && nowMs >= record.expiresAtMs) {
          await deleteKey(key).catch(() => {});
          return null;
        }
        return record;
      } catch {
        return null;
      }
    },

    async setPendingFoodPrompt(profileId = "default", data = {}) {
      try {
        const pid = normalizeProfileId(profileId);
        const nowMs = nowProvider().getTime();
        const record = {
          mealType: coerceOptionalString(data.mealType) || "general",
          originalMessage: coerceOptionalString(data.originalMessage).slice(0, 300),
          savedAtMs: nowMs,
          expiresAtMs: nowMs + 15 * 60 * 1000
        };
        await writeJson(`${PENDING_FOOD_KEY_PREFIX}${pid}`, record);
        return record;
      } catch {
        return null;
      }
    },

    async clearPendingFoodPrompt(profileId = "default") {
      try {
        const pid = normalizeProfileId(profileId);
        await deleteKey(`${PENDING_FOOD_KEY_PREFIX}${pid}`);
      } catch {
        // Ignore KV transient delete failures
      }
    },

    async getToolTrimDecision(trimKeyHash) {
      if (!trimKeyHash) return null;
      try {
        const key = `${TOOL_TRIM_KEY_PREFIX}${trimKeyHash}`;
        const record = await readJson(key);
        if (!record || typeof record !== "object" || !Array.isArray(record.tools)) {
          return null;
        }
        const nowMs = nowProvider().getTime();
        if (typeof record.expiresAtMs === "number" && nowMs >= record.expiresAtMs) {
          await deleteKey(key).catch(() => {});
          return null;
        }
        return record.tools.filter((t) => typeof t === "string" && t.length > 0);
      } catch {
        return null;
      }
    },

    async setToolTrimDecision(trimKeyHash, tools, ttlSeconds = TOOL_TRIM_TTL_SECONDS) {
      if (!trimKeyHash || !Array.isArray(tools)) return;
      try {
        const safeTtlSec = Math.max(60, Math.round(ttlSeconds));
        const nowMs = nowProvider().getTime();
        const record = {
          tools: tools.filter((t) => typeof t === "string" && t.length > 0),
          savedAtMs: nowMs,
          expiresAtMs: nowMs + safeTtlSec * 1000
        };
        await writeJson(`${TOOL_TRIM_KEY_PREFIX}${trimKeyHash}`, record, {
          expirationTtl: safeTtlSec
        });
      } catch {
        // Ignore KV write failures so routing never fails
      }
    },

    async deleteToolTrimDecision(trimKeyHash) {
      if (!trimKeyHash) return;
      try {
        await deleteKey(`${TOOL_TRIM_KEY_PREFIX}${trimKeyHash}`);
      } catch {
        // Ignore KV delete failures
      }
    }
  };
}

export function formatPreferencesSummary(prefs = {}, foodLocationRecord = null) {
  const parts = [];
  if (prefs.favouriteClothingColours?.length) {
    parts.push(`Favourite clothing colours: ${prefs.favouriteClothingColours.join(", ")}`);
  }
  if (prefs.clothingPreferences?.length) {
    parts.push(`Clothing style preferences: ${prefs.clothingPreferences.join(", ")}`);
  }
  if (prefs.dietaryType) {
    parts.push(`Dietary preference: ${prefs.dietaryType}`);
  }
  if (prefs.foodPreferences?.length) {
    parts.push(`Food preferences: ${prefs.foodPreferences.join(", ")}`);
  }
  if (prefs.allergies?.length) {
    parts.push(`STRICT FOOD ALLERGIES (NEVER suggest these): ${prefs.allergies.join(", ")}`);
  }
  if (prefs.dislikedIngredients?.length) {
    parts.push(`Disliked ingredients (avoid): ${prefs.dislikedIngredients.join(", ")}`);
  }
  if (prefs.skinType) {
    parts.push(`Skin type: ${prefs.skinType}`);
  }
  if (prefs.hairType) {
    parts.push(`Hair type: ${prefs.hairType}`);
  }
  if (prefs.cosmeticPreferences?.length) {
    parts.push(`Cosmetic preferences: ${prefs.cosmeticPreferences.join(", ")}`);
  }
  if (prefs.preferredBrands?.length) {
    parts.push(`Preferred brands: ${prefs.preferredBrands.join(", ")}`);
  }
  if (prefs.productBudget) {
    parts.push(`Product budget: ${prefs.productBudget}`);
  }
  if (prefs.currency || prefs.country) {
    parts.push(`Currency/Country: ${prefs.currency || "INR"} / ${prefs.country || "India"}`);
  }
  if (prefs.genderPreference) {
    parts.push(`Saved styling preference: ${prefs.genderPreference}`);
  }
  if (foodLocationRecord?.location) {
    parts.push(
      `Saved food region (valid until ${foodLocationRecord.expiresAt?.slice(0, 10) || "28 days"}): ${
        foodLocationRecord.displayLocation || foodLocationRecord.location
      }`
    );
  }
  return parts.join("; ");
}
