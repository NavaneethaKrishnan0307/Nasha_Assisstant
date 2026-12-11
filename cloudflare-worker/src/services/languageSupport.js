const LANGUAGE_CATALOG = [
  {
    key: "en-us",
    tag: "en-US",
    name: "English (US)",
    isEnglish: true,
    aliases: ["en", "en-us", "english", "english (us)", "american english", "us english"],
    scriptInstruction: "Respond in natural American English."
  },
  {
    key: "en-gb",
    tag: "en-GB",
    name: "English (UK)",
    isEnglish: true,
    aliases: ["en-gb", "english (uk)", "british english", "uk english"],
    scriptInstruction: "Respond in natural British English."
  },
  {
    key: "es",
    tag: "es-ES",
    name: "Spanish",
    isEnglish: false,
    aliases: ["es", "es-es", "es-419", "spanish", "espanol", "español"],
    scriptInstruction:
      "Respond strictly in natural Spanish (Español). Do NOT reply in English."
  },
  {
    key: "fr",
    tag: "fr-FR",
    name: "French",
    isEnglish: false,
    aliases: ["fr", "fr-fr", "french", "français", "francais"],
    scriptInstruction:
      "Respond strictly in natural French (Français). Do NOT reply in English."
  },
  {
    key: "de",
    tag: "de-DE",
    name: "German",
    isEnglish: false,
    aliases: ["de", "de-de", "german", "deutsch"],
    scriptInstruction:
      "Respond strictly in natural German (Deutsch). Do NOT reply in English."
  },
  {
    key: "ja",
    tag: "ja-JP",
    name: "Japanese",
    isEnglish: false,
    aliases: ["ja", "ja-jp", "jp", "japanese", "nihongo", "日本語"],
    scriptInstruction:
      "Respond strictly in natural Japanese using Japanese script (kana and kanji, NOT romaji and NOT English)."
  },
  {
    key: "ko",
    tag: "ko-KR",
    name: "Korean",
    isEnglish: false,
    aliases: ["ko", "ko-kr", "kr", "korean", "한국어"],
    scriptInstruction:
      "Respond strictly in natural Korean using Hangul script (한국어, NOT romanized Korean and NOT English)."
  },
  {
    key: "hi",
    tag: "hi-IN",
    name: "Hindi",
    isEnglish: false,
    aliases: ["hi", "hi-in", "hindi", "हिन्दी", "हिंदी"],
    scriptInstruction:
      "Respond strictly in natural Hindi using Devanagari script (हिन्दी, NOT romanized Hinglish and NOT English)."
  },
  {
    key: "ta",
    tag: "ta-IN",
    name: "Tamil",
    isEnglish: false,
    aliases: ["ta", "ta-in", "tamil", "தமிழ்"],
    scriptInstruction:
      "Respond strictly in natural spoken Tamil using Tamil script (தமிழ், NOT romanized Tanglish and NOT English)."
  },
  {
    key: "te",
    tag: "te-IN",
    name: "Telugu",
    isEnglish: false,
    aliases: ["te", "te-in", "telugu", "తెలుగు"],
    scriptInstruction:
      "Respond strictly in natural spoken Telugu using Telugu script (తెలుగు, NOT romanized text and NOT English)."
  },
  {
    key: "it",
    tag: "it-IT",
    name: "Italian",
    isEnglish: false,
    aliases: ["it", "it-it", "italian", "italiano"],
    scriptInstruction:
      "Respond strictly in natural Italian (Italiano). Do NOT reply in English."
  },
  {
    key: "pt",
    tag: "pt-BR",
    name: "Portuguese",
    isEnglish: false,
    aliases: ["pt", "pt-br", "pt-pt", "portuguese", "português", "portugues"],
    scriptInstruction:
      "Respond strictly in natural Portuguese (Português). Do NOT reply in English."
  },
  {
    key: "pl",
    tag: "pl-PL",
    name: "Polish",
    isEnglish: false,
    aliases: ["pl", "pl-pl", "polish", "polski"],
    scriptInstruction:
      "Respond strictly in natural Polish (Polski). Do NOT reply in English."
  },
  {
    key: "ru",
    tag: "ru-RU",
    name: "Russian",
    isEnglish: false,
    aliases: ["ru", "ru-ru", "russian", "русский"],
    scriptInstruction:
      "Respond strictly in natural Russian using Cyrillic script (Русский, NOT transliteration and NOT English)."
  },
  {
    key: "ar",
    tag: "ar-SA",
    name: "Arabic",
    isEnglish: false,
    aliases: ["ar", "ar-sa", "arabic", "العربية"],
    scriptInstruction:
      "Respond strictly in natural Arabic using Arabic script (العربية, NOT transliteration and NOT English)."
  },
  {
    key: "zh",
    tag: "zh-CN",
    name: "Chinese",
    isEnglish: false,
    aliases: ["zh", "zh-cn", "zh-hans", "zh-tw", "chinese", "mandarin", "中文"],
    scriptInstruction:
      "Respond strictly in natural Mandarin Chinese using Simplified Chinese characters (中文, NOT pinyin and NOT English)."
  }
];

const ALIAS_LOOKUP = new Map();
for (const entry of LANGUAGE_CATALOG) {
  ALIAS_LOOKUP.set(entry.key, entry);
  ALIAS_LOOKUP.set(entry.tag.toLowerCase(), entry);
  ALIAS_LOOKUP.set(entry.name.toLowerCase(), entry);
  for (const alias of entry.aliases) {
    ALIAS_LOOKUP.set(alias.toLowerCase(), entry);
  }
}

export function resolveLanguageConfig(languageOrTag = "") {
  const raw = typeof languageOrTag === "string" ? languageOrTag.trim() : "";
  if (!raw) {
    return LANGUAGE_CATALOG[0];
  }
  const normalized = raw.toLowerCase().replace(/_/g, "-");
  const exact = ALIAS_LOOKUP.get(normalized);
  if (exact) return exact;

  const primarySubtag = normalized.split("-")[0];
  const byPrimary = ALIAS_LOOKUP.get(primarySubtag);
  if (byPrimary) return byPrimary;

  return LANGUAGE_CATALOG[0];
}

export function buildLanguageInstruction(languageOrTag = "") {
  const lang = typeof languageOrTag === "object" && languageOrTag?.key
    ? languageOrTag
    : resolveLanguageConfig(languageOrTag);

  if (lang.key === "en-us") {
    return "";
  }
  if (lang.isEnglish) {
    return `LANGUAGE REQUIREMENT: ${lang.scriptInstruction}`;
  }
  return `LANGUAGE REQUIREMENT: You MUST answer strictly in ${lang.name} (${lang.tag}). ${lang.scriptInstruction} Even if the user writes in English (including greetings like "Hello" or "Hi"), still respond 100% in ${lang.name} so the TTS engine speaks ${lang.name}. Never switch back to English unless explicitly asked to translate an English word.`;
}

export function getSupportedLanguageList() {
  return LANGUAGE_CATALOG.slice();
}
