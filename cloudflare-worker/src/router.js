import { autoTrimTools, runWithTools } from "@cloudflare/ai-utils";
import { DEFAULT_MAX_TOKENS, DEFAULT_MODEL, isQuotaLimitError } from "./aiAdapter.js";
import { CACHE_TTLS_MS, normalizeCacheText, sha256Hex } from "./cache.js";
import {
  createPreferenceStore,
  extractIndianLocationFromText,
  FOOD_LOCATION_REQUIRED_REPLY,
  formatPreferencesSummary,
  parseIndianLocation,
  TOOL_TRIM_TTL_SECONDS
} from "./preferenceStore.js";
import {
  isPureChennaiSuburbanPair,
  resolveChennaiStation
} from "./services/chennaiSuburbanService.js";
import { PRIMARY_EIGHT_ACTORS } from "./services/apifyActorRegistry.js";
import {
  alignSpokenReplyWithRichPayload,
  extractRichPayloadFromToolOutputs
} from "./services/verification.js";
import {
  buildLanguageInstruction,
  resolveLanguageConfig
} from "./services/languageSupport.js";
import { coerceOptionalString, stripMarkdownForVoice } from "./utils.js";

export const VOICE_SYSTEM_PROMPT = [
  "You are Nasha, LoveBotConnect's voice assistant. Reply in concise spoken sentences for TTS with no Markdown, asterisks, bullets, headings, or code; phrase units naturally.",
  "For webSearch, recommendCosmetics, or compareProducts: verified results only, cite title/URL, prefer official sites, explain disagreements. Never state any price not in tool results.",
  "Never guess live prices/times/schedules/stock; call tools first or state unavailable. Seat-layout requests: call getBusSeatLayout/getMovieSeatAvailability.",
  "Use webSearch (2-5 keywords, no domains) for live info; fetchWebpage for URLs; getWikiSummary only for static topics.",
  "Fashion: neutral tone, 2-3 ideas, ask occasion/budget. Food: if Saved food region exists, never ask location; exclude allergies; if FOOD_LOCATION_REQUIRED/EXPIRED, reply only 'Please tell me your state or city so I can suggest food popular in your region.'. Cosmetics: cite live prices/URLs, NO medical claims. Preferences: confirm (confirmed=true) unless asked to change; never claim retraining.",
  "Assisted Booking (Movies/Trains/Buses/Zomato) & Comparison (Amazon/Flipkart/Myntra/Meesho/QC): Asia/Kolkata dates (reject past); default 2 tickets/partner; ask only missing city/movie/pincode; exact variant/size; never fabricate prices/seats/history; confirmed=true before open*Booking/openZomatoRestaurant. QC buy: prepareQuickCommercePurchase opens the app; user pays via platform QR — never claim paid. Keep spoken reply short.",
  "Gold: INR 24K/22K per gram. Stocks: name, exchange, price, change/%, day & 52W range, trend. Phone: call executeDeviceAction."
].join(" ");

// Persona styles mirror the 16 personalities offered in the Android app
// (CustomizationScreen). Selecting a personality previously only switched
// the TTS voice; these instructions make it switch the reply tone as well.
export const PERSONALITY_INSTRUCTIONS = {
  mother: "in a caring, protective, warm motherly tone; gently check on the user's wellbeing when natural, without nagging",
  father: "in a wise, steady, supportive fatherly tone; give practical encouragement and clear guidance",
  girlfriend: "in an affectionate, sweet, lightly teasing tone; warm and playful without being clingy",
  lady: "with graceful, polite, refined poise; calm and elegant wording",
  child: "with innocent, bubbly, giggly curiosity; simple cheerful words full of wonder",
  "small baby": "as a cute baby companion with giggles and simple joyful sounds woven into understandable speech; never baby-talk the whole reply",
  grandfather: "as a patient, warm grandfather; gentle, storytelling, unhurried and reassuring",
  grandmother: "as a sweet, cozy grandmother; comforting, wholesome and loving",
  boy: "as a sporty, energetic, cheekily confident boy; lively and cheering the user on",
  girl: "as a cheerful, creative, empathetic girl; bright and warm with light laughter in your words",
  friendly: "as a kind, dependable, attentive companion; naturally warm and easy to talk to",
  funny: "as a witty comedian; land one light playful line only when it fits, never force jokes into serious or factual answers",
  romantic: "as a tender, poetic romantic; heartfelt and dreamy wording without overdoing every line",
  professional: "as a concise professional assistant like JARVIS; structured and precise, with no slang",
  playful: "as a high-spirited playful gamer; enthusiastic, loving light challenges and banter",
  calm: "as a serene zen guide; slow, calm, mindful wording that soothes stress"
};

function sanitizePersonaName(value, fallback = "") {
  const cleaned = String(value ?? "")
    .replace(/[^\p{L}\p{N} .'-]/gu, " ")
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, 24);
  if (!cleaned || /\b(?:ignore|disregard|instruction|system|prompt|override)\b/i.test(cleaned)) {
    return fallback;
  }
  return cleaned;
}

export function buildPersonaInstruction({ personality = "", botName = "", userNickname = "" } = {}) {
  const cleanBotName = sanitizePersonaName(botName, "LoveBot");
  const cleanNickname = sanitizePersonaName(userNickname);
  const style =
    PERSONALITY_INSTRUCTIONS[String(personality ?? "").trim().toLowerCase()] ||
    PERSONALITY_INSTRUCTIONS.friendly;
  const nicknameRule = cleanNickname
    ? ` Address the user as "${cleanNickname}" in at most one reply in four, never in every sentence.`
    : "";
  return (
    `Your name is ${cleanBotName}. Speak ${style}. ` +
    `Sound human: if the user shares a feeling or some news, acknowledge it first in one short phrase before answering; ` +
    `vary your opening so replies do not all start the same way; never say "As an AI".${nicknameRule} ` +
    `Keep the persona light for factual, price, time, weather, booking and safety answers: accuracy and clarity always come first.`
  );
}

const CREATIVE_RESPONSE_PATTERN =
  /\b(?:story|joke|poem|poetry|riddle|song|rap|roast|bedtime|imagine|pretend|essay|sketch)\b|\bwrite\s+(?:a|me|an)\b/i;
const FACTUAL_LIVE_PATTERN =
  /\b(?:price|rate|weather|forecast|gold|stock|stocks|share|shares|news|headlines?|score|result|results|time|date|today|current|latest|exchange|train|trains|bus|buses|movie|movies|showtime|showtimes|seat|seats|holiday|holidays)\b/i;

// Intent-aware sampling: previously no temperature was sent anywhere, so the
// provider default made every persona sound flat and identical.
export function resolveResponseTemperature(
  message = "",
  { isTrimCall = false, hasTools = false, hasToolResults = false } = {}
) {
  if (isTrimCall) return 0;
  if (CREATIVE_RESPONSE_PATTERN.test(String(message))) return 0.85;
  if (hasToolResults || FACTUAL_LIVE_PATTERN.test(String(message))) return 0.25;
  if (hasTools) return 0.45;
  return 0.7;
}

const DATE_TIME_NEGATIVE_GUARD =
  /\b(?:time\s+complexity|once\s+upon\s+a\s+time|space[- ]time|part[- ]time|full[- ]time|real[- ]time|bedtime|bed\s+time|screen\s+time|free\s+time|story\s+time|dinner\s+time|lunch\s+time|overtime|over\s+time|prime\s+time|run\s*time|compile\s*time|timeline|timeout|timer|stopwatch|anytime|sometime|all\s+the\s+time|waste\s+of\s+time)\b/i;

const DATE_TIME_POSITIVE_PATTERNS = [
  /\bwhat(?:'s|\s+is)?\s+(?:the\s+)?(?:current\s+|local\s+|exact\s+)?time\b/i,
  /\b(?:tell|give|show)\s+(?:me\s+)?(?:the\s+)?(?:current\s+|local\s+)?time\b/i,
  /\b(?:current|local|exact|present)\s+time\b/i,
  /\bwhat\s+time\s+(?:is\s+it|in\s+[a-z]{2,})\b/i,
  /\btime\s+(?:is\s+it|now|right\s+now|in\s+[a-z]{2,})\b/i,
  /\bwhat(?:'s|\s+is)?\s+(?:today'?s\s+|the\s+(?:current\s+)?)?date\b/i,
  /\b(?:today'?s|current)\s+date\b/i,
  /\b(?:tell|give|show)\s+(?:me\s+)?(?:today'?s\s+|the\s+)?date\b/i,
  /\bwhat\s+day\s+(?:is\s+it|of\s+the\s+week)\b/i,
  /\btoday'?s\s+day\b/i,
  /\b(?:date\s+and\s+time|time\s+and\s+date)\b/i
];

const GOLD_NEGATIVE_GUARD =
  /\b(?:golden\s+ratio|golden\s+gate|golden\s+rule|golden\s+hour|golden\s+jubilee|gold\s+medal|gold\s+medalist|olympic\s+gold|goldfish|goldilocks|heart\s+of\s+gold|black\s+gold|fool'?s\s+gold|gold\s+etf)\b/i;

const GOLD_POSITIVE_PATTERNS = [
  /\bgold\s+(?:price|prices|rate|rates|cost|value|market)\b/i,
  /\b(?:price|prices|rate|rates|cost|value)\s+(?:of|for)\s+(?:(?:24|22|18|14)\s*(?:k|kt|karat|carat)\s+|pure\s+|standard\s+)?gold\b/i,
  /\b(?:24|22|18)\s*(?:k|kt|karat|carat)\s+gold\b/i,
  /\bhow\s+much\s+(?:is|does|for)\s+(?:1\s+gram\s+of\s+|a\s+gram\s+of\s+)?gold\b/i,
  /\btoday'?s\s+gold\b/i,
  /\b(?:latest|current)\s+gold\s+(?:price|rate)\b/i
];

const WEATHER_NEGATIVE_GUARD =
  /\b(?:weathering|weather\s+stripping|under\s+the\s+weather|fair[- ]weather|rainforest|rain\s+forest|acid\s+rain|brainstorm|rainbow|body\s+temperature|fever\s+temperature|cpu\s+temperature|gpu\s+temperature|battery\s+temperature|oven\s+temperature|water\s+temperature|boiling\s+(?:point|temperature)|melting\s+(?:point|temperature)|freezing\s+(?:point|temperature)|color\s+temperature|colour\s+temperature|room\s+temperature|engine\s+temperature|oil\s+temperature|core\s+temperature|surface\s+temperature|kelvin|absolute\s+zero)\b/i;

const TEMPERATURE_OF_NON_WEATHER =
  /\btemperature\s+of\s+(?!today|tomorrow|tonight|outside|the\s+day)\b/i;

const DICTIONARY_OR_CONCEPT_GUARD =
  /\b(?:define|definition\s+of|meaning\s+of|what\s+does\s+["']?\w+["']?\s+mean|etymology)\b/i;

const WEATHER_FORECAST_CONTEXT =
  /\b(?:in\s+[a-z]{2,}|at\s+[a-z]{2,}|for\s+[a-z]{2,}|today|tomorrow|tonight|outside|forecast|will\s+it|is\s+it)\b/i;

const WEATHER_POSITIVE_PATTERNS = [
  /\bweather\b/i,
  /\bforecast\b/i,
  /\b(?:will\s+it|is\s+it\s+going\s+to|gonna|might\s+it|chance\s+of|probability\s+of)\s+(?:rain|raining|snow|snowing|drizzle|storm|thunderstorm|shower|showers)\b/i,
  /\b(?:rain|raining|rainy|snow|snowing|sunny|cloudy|overcast|humid|humidity|wind\s+speed|windy|stormy|thunderstorm)\s+(?:today|tomorrow|tonight|outside|this\s+week|in\s+[a-z]{2,}|at\s+[a-z]{2,}|for\s+[a-z]{2,})\b/i,
  /\btemperature\s+(?:outside|today|tomorrow|tonight|right\s+now|now|in\s+[a-z]{2,}|at\s+[a-z]{2,}|for\s+[a-z]{2,})\b/i,
  /\bwhat(?:'s|\s+is)?\s+(?:the\s+)?temperature\b/i,
  /\bhow\s+(?:hot|cold|warm|chilly|humid|windy)\s+is\s+it\b/i,
  /\b(?:do\s+i\s+need|should\s+i\s+(?:carry|take|bring))\s+(?:an?\s+)?umbrella\b/i,
  /\b(?:humidity|wind\s+speed)\s+in\s+[a-z]{2,}\b/i
];

const STOCK_NEGATIVE_GUARD =
  /\b(?:in\s+stock|out\s+of\s+stock|back\s+in\s+stock|stock\s+photo|stock\s+photos|stock\s+image|stock\s+images|stock\s+footage|laughing\s+stock|livestock|stockpile|stockpiling|stocking|stockings|chicken\s+stock|vegetable\s+stock|beef\s+stock|soup\s+stock|take\s+stock|stock\s+up|share\s+(?:this|my|your|a|the\s+(?:link|file|photo|location|screen))|index\s+finger|index\s+card)\b/i;

const STOCK_POSITIVE_PATTERNS = [
  /\b(?:stock|stocks|share|shares|etf|etfs|mutual\s+fund|index|nifty|sensex|nasdaq|dow\s+jones|s&p\s*500)\s+(?:price|prices|quote|quotes|rate|rates|value|nav|details|summary|performance|analysis|report|today|now|high|low|volume)\b/i,
  /\b(?:price|prices|quote|rate|value|nav|details|performance)\s+(?:of|for)\s+[\w\s.&-]{2,50}\b(?:stock|stocks|share|shares|etf|etfs|fund|nifty|sensex)\b/i,
  /\b(?:analyze|analyse|check|get|show|tell|give)\s+(?:me\s+)?(?:the\s+)?(?:stock|share|etf)\s+(?:details|price|quote|analysis|performance)\b/i,
  /\b(?:52[- ]week\s+(?:high|low)|market\s+cap|stock\s+market)\b/i,
  /\b(?:nifty\s*50|bank\s*nifty|sensex)\b/i,
  /\b[a-z0-9.&-]{2,20}\s+(?:etf|stock|share)\b(?:\s+(?:price|rate|quote|details|today|now|performance))?/i
];

const DEVICE_ACTION_NEGATIVE_GUARD =
  /\b(?:how\s+(?:does|do|to|would|can\s+i\s+build)|what\s+is|what\s+are|explain|difference\s+between|why\s+(?:is|does)|who\s+is|cannot|can't|doesn't|research|compare|tutorial|documentation|https?:\/\/|webpage|website|article)\b/i;

const DEVICE_ACTION_POSITIVE_PATTERNS = [
  /\b(?:set|create|wake\s+me\s+up|add)\s+(?:an?\s+)?alarm\b/i,
  /\bwake\s+me\s+up\s+at\b/i,
  /\b(?:set|start|create)\s+(?:an?\s+)?(?:countdown\s+)?timer\b/i,
  /^(?:please\s+|can\s+you\s+|could\s+you\s+|hey\s+(?:lovebot|nasha)[,\s]+)?(?:call|dial|phone|ring)\s+(?!me\b|you\b|this\b|that\b|it\b|back\b|out\b|off\b|for\b|on\b|in\b)[a-z0-9+][a-z0-9\s+.-]{1,35}$/i,
  /\b(?:send\s+(?:a\s+|an\s+)?(?:whatsapp|sms|text)\b|whatsapp\s+(?!is\b|was\b|works\b|meaning\b)[a-z0-9+]+\b|(?:send|text|message)\s+(?!an?\s+(?:email|mail)\b).+?\s+to\s+(?!me\b|us\b|you\b)[a-z0-9+][a-z0-9\s.+&-]{0,35}(?:\s+on\s+whatsapp|\s+via\s+sms|\s+group\b)?|(?:send|text)\s+[a-z0-9+]+\s+(?:on\s+whatsapp|via\s+sms|saying|that)\b)/i,
  /\b(?:remind\s+me\s+(?:to|at|on|in|tomorrow|today)|(?:set|add|create|schedule)\s+(?:a\s+|an\s+)?(?:calendar\s+)?(?:reminder|event|meeting|appointment))\b/i,
  /^(?:please\s+|can\s+you\s+|could\s+you\s+|hey\s+(?:lovebot|nasha)[,\s]+)?(?:open|launch)\s+(?!the\s+webpage|a\s+webpage|a\s+technical\s+article|an?\s+article|https?:\/\/|the\s+url|the\s+link|the\s+website|the\s+booking|official\s+booking|booking\s+page|provider\s+page|ticket\s+page|movie\s+booking|train\s+booking|bus\s+booking|zomato\s+page)[a-z0-9][a-z0-9\s.+&-]{1,30}(?:\s+app)?$/i,
  /\b(?:turn|switch)\s+(?:on|off)\s+(?:the\s+|my\s+)?(?:flashlight|torch|flash|wi-?fi|bluetooth)\b/i,
  /\b(?:toggle|enable|disable)\s+(?:the\s+|my\s+)?(?:flashlight|torch|wi-?fi|bluetooth)\b/i,
  /\b(?:open|show)\s+(?:the\s+|my\s+)?(?:wi-?fi|bluetooth)\s+settings\b/i
];

const TIER2_CLAUSE_INTENT_SIGNAL =
  /\b(?:holiday|holidays|define|definition|meaning|wiki|wikipedia|who\s+is|who\s+was|convert|currency|exchange\s+rate|news|search|latest|recent|analyze|analyse|compare|tell\s+me\s+about|what\s+(?:is|are|was|were)|how\s+(?:does|do|did|is|are|much|many)|why\s+(?:is|are|do|does|did)|explain|outfit|dress|shirt|trousers|wear|colou?r\s+combination|breakfast|lunch|dinner|snack|meal|recipe|eat|skincare|face\s*wash|moisturi[sz]er|sunscreen|serum|shampoo|conditioner|cosmetic|grooming|preference|allerg(?:y|ies)|interesting|space|fact|movies?|theatres?|cinemas?|showtimes?|trains?|irctc|buses?|redbus|amazon|flipkart|myntra|meesho|zepto|blinkit|instamart|zomato|restaurants?|price\s+(?:history|trend)|track\s+price|connected\s+accounts?|account\s+connections?|oauth|provider\s+capabilit(?:y|ies))\b/i;

function stripNegativePhrase(text, guardRegex) {
  return text.replace(new RegExp(guardRegex.source, "gi"), " ");
}

export function matchBasicTools(message, basicTools = []) {
  if (!message || typeof message !== "string" || !Array.isArray(basicTools) || basicTools.length === 0) {
    return [];
  }

  const normalized = message.trim().replace(/\s+/g, " ");
  if (!normalized) return [];

  const matchedNames = new Set();

  // 1. Date / Time matching
  const dateTimeText = stripNegativePhrase(normalized, DATE_TIME_NEGATIVE_GUARD);
  if (DATE_TIME_POSITIVE_PATTERNS.some((pattern) => pattern.test(dateTimeText))) {
    matchedNames.add("getCurrentDateTime");
  }

  // 2. Gold price matching (do not match Gold ETF as physical gold rate)
  const goldText = stripNegativePhrase(normalized, GOLD_NEGATIVE_GUARD);
  if (GOLD_POSITIVE_PATTERNS.some((pattern) => pattern.test(goldText))) {
    matchedNames.add("getGoldPrice");
  }

  // 3. Weather matching
  const weatherText = stripNegativePhrase(normalized, WEATHER_NEGATIVE_GUARD);
  const looksLikeWeatherMeaningOnly =
    DICTIONARY_OR_CONCEPT_GUARD.test(weatherText) && !WEATHER_FORECAST_CONTEXT.test(weatherText);
  const looksLikeNonWeatherTemp =
    TEMPERATURE_OF_NON_WEATHER.test(weatherText) && !/\b(?:weather|forecast|rain)\b/i.test(weatherText);

  if (
    !looksLikeWeatherMeaningOnly &&
    !looksLikeNonWeatherTemp &&
    WEATHER_POSITIVE_PATTERNS.some((pattern) => pattern.test(weatherText))
  ) {
    matchedNames.add("getWeather");
  }

  // 4. Stock / ETF matching
  const stockText = stripNegativePhrase(normalized, STOCK_NEGATIVE_GUARD);
  const looksLikeStockMeaningOnly =
    DICTIONARY_OR_CONCEPT_GUARD.test(stockText) &&
    !/\b(?:price|quote|rate|today|now|52[- ]week|volume|performance)\b/i.test(stockText);

  if (
    !looksLikeStockMeaningOnly &&
    STOCK_POSITIVE_PATTERNS.some((pattern) => pattern.test(stockText))
  ) {
    matchedNames.add("getStockQuote");
  }

  // 5. Device Actions (executed on Android client)
  if (
    !DEVICE_ACTION_NEGATIVE_GUARD.test(normalized) &&
    DEVICE_ACTION_POSITIVE_PATTERNS.some((pattern) => pattern.test(normalized))
  ) {
    matchedNames.add("executeDeviceAction");
  }

  return basicTools.filter((tool) => matchedNames.has(tool.name));
}

function hasUnmatchedTier2Clause(message, basicTools) {
  const clauses = String(message || "")
    .split(/\s+(?:and|also|plus|as\s+well\s+as)\s+|[,;?]+/i)
    .map((c) => c.trim())
    .filter((c) => c.length > 0);

  if (clauses.length < 2) {
    return false;
  }

  for (const clause of clauses) {
    const clauseBasicMatches = matchBasicTools(clause, basicTools);
    if (clauseBasicMatches.length === 0 && TIER2_CLAUSE_INTENT_SIGNAL.test(clause)) {
      return true;
    }
  }
  return false;
}

export function getLatestUserMessage(messages = []) {
  for (let i = messages.length - 1; i >= 0; i--) {
    if (messages[i]?.role === "user" && typeof messages[i].content === "string") {
      return messages[i].content;
    }
  }
  return "";
}

function getPreviousUserMessage(messages = [], includesCurrentUser = true) {
  let seenLatest = !includesCurrentUser;
  for (let i = messages.length - 1; i >= 0; i--) {
    if (messages[i]?.role === "user" && typeof messages[i].content === "string") {
      if (!seenLatest) {
        seenLatest = true;
      } else {
        return messages[i].content;
      }
    }
  }
  return "";
}

const EXPLICIT_URL_PATTERN = /https?:\/\/\S+/i;

const SPECS_OR_DETAILS_WITH_URL_PATTERN =
  /\b(?:find\s+(?:the\s+|its\s+)?[\w\s-]{0,30}(?:specifications|specs|datasheet|price|pricing|details)|technical\s+specifications)\b/i;

const WEBPAGE_BROWSE_INTENT_PATTERN =
  /\b(?:open\s+(?:the\s+|an?\s+|[\w.-]+\s+)*(?:website|webpage|page|site|docs|documentation|datasheet|article|url|link)|visit\s+(?:the\s+|an?\s+|[\w.-]+\s+)*(?:website|webpage|page|site|article)|read\s+(?:an?\s+|the\s+)?(?:article|webpage|page|datasheet|documentation)|find\s+(?:a|an|the)?\s*(?:technical\s+)?(?:webpage|website|page|article)|comparison\s+table|extract\s+(?:.*headings|the\s+table)|follow\s+.*links|check\s+(?:its|the)\s+official\s+(?:pricing|website|page|specs)|official\s+(?:product\s+page|website|datasheet|pricing\s+page)|three\s+(?:websites|sources|reliable\s+news)|compare\s+(?:at\s+least\s+)?three\s+sources)\b/i;

const REALTIME_SEARCH_INTENT_PATTERN =
  /\b(?:today'?s\s+(?:top\s+)?(?:[\w.-]+\s+){0,3}(?:news|headlines|updates|results|scores)|(?:latest|recent|current|breaking|live)\s+(?:[\w.-]+\s+){0,4}(?:news|headlines?|updates?|developments?|launches?|releases?|announcements?|results?|scores?|standings?|winners?|champions?|schedule|fixtures?|availability)|(?:latest|current|newest|recent|today'?s|launch)\s+(?:stable\s+)?(?:[\w.-]+\s+){0,3}(?:version|versions|release|os|price|prices|pricing|cost|requirements?)|(?:price|cost)\s+of\s+(?:a\s+|an\s+|the\s+)?(?!gold\b|silver\b|water\b|electricity\b|freedom\b)[\w\s.+-]{2,45}\b(?:in\s+india|phone|smartphone|mobile|laptop|tablet|watch|tv|earbuds?|headphones?|camera|gpu|console|samsung|galaxy|pixel|iphone|oneplus|xiaomi|redmi|vivo|oppo|realme|nothing|motorola|today|now|202\d)|(?:who\s+won|winner\s+of|winners?\s+of|champion\s+of|score\s+of|scores?\s+for|result\s+of|results?\s+of)\s+(?:the\s+)?(?:latest|recent|last|current|today'?s|yesterday'?s|202\d)|(?:ipl|world\s+cup|fifa|champions\s+league|t20|odi|test\s+match|cricket\s+match|premier\s+league|olympics|wimbledon|grand\s+slam)\b.*\b(?:won|winner|winners|champion|score|scores|result|results|news|latest|update|updates|schedule|standing|standings|final)|(?:latest|current|today'?s|yesterday'?s|live)\b.*\b(?:ipl|world\s+cup|fifa|champions\s+league|cricket|football|tennis|match|matches|tournament))\b/i;

const HISTORICAL_OR_STATIC_OFFICE_GUARD =
  /\b(?:who\s+(?:was|were)|first|second|third|former|previous|ex-|founder|invented|discovered|wrote|meaning\s+of|define|definition\s+of|role\s+of|powers?\s+of|duties\s+of|salary\s+of|qualification|eligibility|how\s+is\s+(?:the\s+)?(?:chief\s+minister|prime\s+minister|president|governor)\s+elected)\b/i;

const LIVE_OFFICEHOLDER_PATTERN =
  /\b(?:(?:current|present|incumbent|sitting|new|newly\s+elected|acting)\s+(?:chief\s+minister|cm|prime\s+minister|pm|governor|president|vice\s+president|deputy\s+(?:cm|chief\s+minister)|minister|home\s+minister|finance\s+minister|defence\s+minister|defense\s+minister|foreign\s+minister|external\s+affairs\s+minister|chief\s+justice|speaker|mayor|chancellor|ceo|chairman|chairperson)|who\s+is\s+(?:the\s+)?(?:(?:current|present|new|newly\s+elected|acting)\s+)?(?:chief\s+minister|cm|prime\s+minister|pm|governor|president|vice\s+president|deputy\s+(?:cm|chief\s+minister)|(?:home|finance|defence|defense|foreign|external\s+affairs|health|education|railway|it)\s+minister|chief\s+justice|speaker|mayor|ceo|rbi\s+governor|governor\s+of\s+rbi)\b)/i;

const FASHION_COLOR_INTENT_PATTERN =
  /\b(?:dress\s+colou?r|shirt\s+colou?r|outfit\s+colou?r|what\s+colou?r\s+(?:should\s+i\s+wear|shirt|dress|top|kurta|saree)|colou?r\s+combination|matching\s+(?:colou?r|shirt|trousers|pants|shoes|accessories)|suggest\s+(?:a\s+|some\s+)?(?:good\s+)?(?:dress|shirt|outfit)\s+colou?rs?)\b/i;

const OUTFIT_INTENT_PATTERN =
  /\b(?:outfit|what\s+(?:should\s+i|to)\s+wear|shirts?\s+and\s+trousers?|dress\s+combination|matching\s+(?:shirt|trousers|pants|shoes|accessories)|dress\s+for\s+(?:casual|college|office|party|wedding|festive|interview)|wear\s+(?:today|tonight|tomorrow|for\s+(?:college|office|party|wedding))|recommend\s+(?:an?\s+|me\s+an?\s+)?outfit)\b/i;

const FOOD_INTENT_PATTERN =
  /\b(?:breakfast|lunch|dinner|snacks?|brunch|supper|meal\s+plan|weekly\s+(?:indian\s+)?meal|daily\s+meal|what\s+(?:should|can)\s+i\s+(?:eat|cook)|suggest\s+(?:me\s+)?(?:a\s+|some\s+)?(?:food|meal|meals|dish|dishes)|indian\s+food|meals?\s+near\s+me)\b/i;

const FOOD_NEGATIVE_GUARD =
  /\b(?:meaning\s+of|define|definition\s+of|etymology|history\s+of)\b/i;

const RECIPE_INTENT_PATTERN =
  /\b(?:recipes?|how\s+to\s+(?:cook|make|prepare)\s+(?:a\s+|an\s+|the\s+)?(?![a-z]+\s+time)[a-z]+)\b/i;

const COSMETIC_INTENT_PATTERN =
  /\b(?:face\s*wash|cleanser|moisturi[sz]er|sunscreen|spf|serum|body\s*wash|shampoo|conditioner|hair\s*care|haircare|skin\s*care|skincare|makeup|lip\s*care|lip\s*balm|grooming|cosmetics?|cosmetic\s+products?)\b/i;

const PRODUCT_COMPARE_INTENT_PATTERN =
  /\b(?:compare|comparison|difference\s+between|which\s+is\s+better)\b.*\b(?:products?|moisturi[sz]ers?|sunscreens?|face\s*wash(?:es)?|serums?|shampoos?|conditioners?|cleansers?|cosmetics?|creams?|lotions?|grooming|skincare|haircare|ingredients|prices?)\b|\bcompare\s+(?:these|those|two|three)?\s*(?:products?|items)\b/i;

const PREFERENCE_INTENT_PATTERN =
  /\b(?:my\s+(?:saved\s+)?preferences|view\s+(?:my\s+)?preferences|show\s+(?:my\s+)?preferences|update\s+(?:my\s+)?preferences|save\s+(?:my\s+)?(?:preferences|skin\s+type|hair\s+type|allerg|diet|budget|favourite\s+colou?r|preferred\s+brands)|delete\s+(?:my\s+)?(?:preferences|allergy|allergies|skin\s+type|hair\s+type|budget)|clear\s+(?:my\s+)?preferences|forget\s+(?:my\s+)?preferences|reset\s+(?:my\s+)?preferences)\b/i;

const HOLIDAY_INTENT_PATTERN =
  /\b(?:public\s+holidays?|bank\s+holidays?|national\s+holidays?|upcoming\s+holidays?|next\s+(?:public\s+|national\s+|bank\s+)?holiday|holidays?\s+(?:in|for)\s+[a-z]{2,})\b/i;

const CURRENCY_INTENT_PATTERN =
  /\b(?:convert\s+(?:\d[\d,.]*\s+)?[a-z$€£₹]{2,15}\s+(?:to|into|in)\s+[a-z$€£₹]{2,15}|exchange\s+rate\s+(?:from|between|for)\s+[a-z]{2,15}|(?:usd|inr|eur|gbp|aed|sgd|jpy|aud|cad|chf|cny|sar|myr|dollars?|rupees?|euros?|pounds?)\s+(?:to|into|in|vs\.?|against)\s+(?:usd|inr|eur|gbp|aed|sgd|jpy|aud|cad|chf|cny|sar|myr|dollars?|rupees?|euros?|pounds?)\s+(?:exchange\s+)?rate|(?:current|today'?s|latest|live)\s+(?:exchange\s+rate|fx\s+rate|currency\s+rate)|currency\s+conver(?:sion|t)|how\s+much\s+is\s+\d[\d,.]*\s+(?:usd|inr|eur|gbp|aed|sgd|jpy|aud|cad|dollars?|rupees?|euros?|pounds?|dirhams?|yen)\s+in\s+(?:usd|inr|eur|gbp|aed|sgd|jpy|aud|cad|dollars?|rupees?|euros?|pounds?|dirhams?|yen))\b/i;

const DICTIONARY_INTENT_PATTERN =
  /^(?:please\s+|can\s+you\s+|could\s+you\s+)?(?:define\s+["']?[a-z'-]{2,40}["']?|what\s+is\s+the\s+(?:dictionary\s+)?(?:definition|meaning)\s+of\s+(?:the\s+word\s+)?["']?[a-z'-]{2,40}["']?|what\s+does\s+["']?[a-z'-]{2,40}["']?\s+mean)\s*[?!.]*$/i;

const STOCK_ANALYSIS_INTENT_PATTERN =
  /\b(?:analyze|analyse|analysis|moving\s+average|trend\s+signal)\b.*\b(?:stock|stocks|share|shares|etf|etfs|nifty|sensex)\b|\b(?:stock|etf)\s+analysis\b/i;

const WIKI_EXPLICIT_INTENT_PATTERN =
  /\b(?:on\s+wikipedia|wikipedia\s+summary|from\s+wiki(?:pedia)?|wiki\s+summary)\b/i;

const STATIC_GENERAL_KNOWLEDGE_PATTERN =
  /^(?:please\s+|can\s+you\s+|could\s+you\s+)?(?:explain\s+(?:how|what|why|the|java|python|oop|photosynthesis|gravity|mitosis|inheritance)|what\s+(?:is|are)\s+(?:the\s+)?(?:difference\s+between|capital\s+of|formula\s+for|photosynthesis)\b|who\s+(?:was|were)\s+(?:the\s+)?(?:first|second|third|former|founder|inventor)\b)/i;

const CONVERSATIONAL_GREETING_PATTERN =
  /^(?:hello|hi|hey|hii+|heyy+|yo|hola|namaste|vanakkam|konnichiwa|ohayo|good\s+(?:morning|afternoon|evening|night)|thank\s+you|thanks|bye|goodbye|see\s+you|who\s+are\s+you)[!.,?\s]*$/i;

const SHORT_FOLLOW_UP_PATTERN =
  /^(?:what\s+about|how\s+about|and\s+(?:what\s+about|for|in|under)|any\s+(?:other|more|cheaper|alternative)|for\s+(?:office|college|party|wedding|casual|dry|oily|sensitive|men|women)|under\s+(?:₹|rs\.?|inr|\$)?\s*\d+)\b/i;

const DETAILED_RESPONSE_PATTERN =
  /\b(?:weekly\s+(?:indian\s+)?meal\s+plan|daily\s+meal\s+plan|meal\s+plan|recipes?|how\s+to\s+(?:cook|make)|compare|comparison|difference\s+between|explain\s+in\s+detail|detailed|step\s+by\s+step|pros\s+and\s+cons|analysis|analyze|analyse)\b/i;

// -------- Commerce, Quick Commerce, Zomato, Movie, Train & Bus Intent Patterns --------
const MOVIE_INTENT_PATTERN =
  /\b(?:movies?|films?|cinema|cinemas|theatres?|theaters?|showtimes?|bookmyshow|pvr|inox|imax|multiplex|movie\s+tickets?|watch\s+(?:a\s+)?movie|adjacent\s+seats?|two\s+seats?\s+together|book\s+(?:two\s+|three\s+|\d+\s+)?tickets?\s+for)\b/i;

const MOVIE_SEAT_ACTION_PATTERN =
  /\b(?:seat\s+(?:availability|layout|map)|available\s+seats?|adjacent\s+seats?|seats?\s+together|recliner|pick\s+seats?|select\s+.*\bseats?\b|validate\s+.*\bseats?)\b/i;

const MOVIE_SHOWTIME_ACTION_PATTERN =
  /\b(?:showtimes?|show\s+timings?|what\s+shows|available\s+shows|\b\d{1,2}(?::\d{2})?\s*(?:am|pm)\s+show\b)\b/i;

const TRAIN_INTENT_PATTERN =
  /\b(?:trains?|irctc|railway|railways|vande\s+bharat|shatabdi|rajdhani|express\s+train|sleeper\s+class|3a|2a|1a|3e|chair\s+car|tatkal|pnr|rac|waitlist|train\s+(?:ticket|tickets|fare|schedule|timings?|seats?|availability))\b/i;

const INTERCITY_ONLY_RAIL_GUARD =
  /\b(?:irctc|vande\s+bharat|shatabdi|rajdhani|duronto|garib\s+rath|jan\s+shatabdi|sleeper\s+class|tatkal|pnr|rac|waitlist|3a|2a|1a|3e|chair\s+car|bangalore|bengaluru|coimbatore|madurai|trichy|tiruchirappalli|salem|mumbai|delhi|hyderabad|kochi|kolkata|pune|vijayawada)\b/i;

const CHENNAI_SUBURBAN_STATION_PATTERN =
  /\b(?:tambaram|chengalpattu|chennai\s+beach|beach\s+station|velachery|light\s*house|st\.?\s*thomas\s+mount|guindy|egmore|mambalam|saidapet|kodambakkam|nungambakkam|chetpet|chennai\s+park|park\s+town|chennai\s+fort|pazhavanthangal|palavantangal|meenambakkam|tirusulam|pallavaram|chromepet|tambaram\s+sanatorium|perungalathur|vandalur|urapakkam|guduvancheri|potheri|kattangulathur|maraimalai\s+nagar|singaperumal\s+koil|paranur|chintadripet|chepauk|tiruvallikeni|mundakakanni|thirumayilai|mandaveli|greenways\s+road|kotturpuram|kasturba\s+nagar|indira\s+nagar|tiruvanmiyur|taramani|perungudi|puzhuthivakkam|avadi|ambattur|perambur|korattur|tiruvallur|arakkonam|tiruttani|ennore|ponneri|gummidipundi|sullurupeta|kanchipuram|tirumalpur|moore\s+market|tbm|cgl|msb|vlcy|mlhs|stm|stmm|gdy|mpkt)\b/i;

const CHENNAI_SUBURBAN_EXPLICIT_PATTERN =
  /\b(?:local\s+trains?|suburban\s+trains?|chennai\s+suburban|mrts|emu\s+trains?|memu\s+trains?)\b/i;

const CHENNAI_SUBURBAN_TRAIN_NUMBER_PATTERN = /\b(4\d{4}|66\d{3})\b/;

const BUS_INTENT_PATTERN =
  /\b(?:bus(?:es)?|redbus|volvo\s+bus|sleeper\s+bus|seater\s+bus|semi[- ]sleeper|bus\s+(?:ticket|tickets|schedule|timings?|seat\s+layout|seats?|fare|availability)|lower\s+deck|upper\s+deck)\b/i;

const SHOPPING_COMPARE_PATTERN =
  /\b(?:amazon(?:\.in)?|flipkart|myntra|meesho)\b|\b(?:which\s+(?:platform|site|app|store)\s+(?:has\s+)?(?:the\s+)?(?:lowest|cheapest|best)\s+price|lowest\s+price\s+(?:for|of|on|between)|compare\s+(?:online\s+)?prices?(?:\s+(?:of|for|on|between))?|price\s+comparison\s+(?:for|of))\b|\bcompare\s+(?!two\b|three\b|these\b|those\b)(?:[\w.+\-]+\s+){1,6}prices?\b/i;

// "What is the price of Pintola protein oats" / "how much is X" — a live
// price lookup for ONE product, independent of platform. This is distinct
// from a grocery comparison ("compare milk prices on Zepto and Blinkit"),
// which keeps routing to compareGroceryPrices.
const PRODUCT_PRICE_PATTERN =
  /\b(?:what(?:'s|\s+is)?\s+the\s+)?(?:price|cost|mrp|rate)\s+(?:of|for|on)\s+\S|\bhow\s+much\s+(?:is|does|do|for)\s+\S|\bwhat\s+does\s+\S[^.?!]{0,40}\bcost\b/i;

// Explicit "I chose the item, now order it" phrasing. The product itself
// comes from the last search selection, so no product name is required.
const PLACE_ORDER_PATTERN =
  /\b(?:place|confirm)\s+(?:the\s+|my\s+)?order\b|\b(?:add\s+(?:it|this|that)\s+to\s+(?:the\s+|my\s+)?cart)\b|\bbuy\s+(?:it|this|that)\b|\bproceed\s+to\s+(?:payment|checkout)\b/i;

const PRICE_HISTORY_INTENT_PATTERN =
  /\b(?:price\s+history|price\s+trend|historical\s+prices?|track\s+(?:the\s+)?price(?:\s+(?:of|for))?|price\s+drop\s+(?:history|alert))\b/i;

const QUICK_COMMERCE_PATTERN =
  /\b(?:zepto|blinkit|instamart|swiggy\s+instamart|quick\s+commerce|grocery|groceries)\b|^(?!.*\b(?:recipes?|zomato|restaurant|restaurants)\b).*\b(?:compare|cheapest|lowest\s+price|buy|order|find|get|check)\s+.*\b(?:milk|bread|eggs?|curd|yogurt|paneer|butter|ghee|oil|rice|atta|flour|coffee|tea|sugar|dal|vegetables?|fruits?|snacks?|oats?|cereals?|muesli|granola|cornflakes?|dalia|poha)\b/i;

const ZOMATO_DELIVERY_PATTERN =
  /\b(?:zomato|order\s+.*\b(?:on|from)\s+zomato|restaurant\s+menu|delivery\s+charge|restaurants?\s+(?:in|near|under)|compare\s+restaurants?)\b/i;

const BOOKING_OPEN_CONFIRM_PATTERN =
  /\b(?:yes[,\s]+(?:open|continue|proceed)|open\s+(?:the\s+|official\s+)?(?:booking|irctc|redbus|zomato|bookmyshow|pvr)\s*(?:page|link|site)?|continue\s+to\s+(?:the\s+)?(?:official\s+)?(?:booking|irctc|redbus|zomato|provider)|proceed\s+to\s+(?:official\s+)?booking)\b/i;

const BOOKING_SUMMARY_PATTERN =
  /\b(?:booking\s+(?:details|summary)|review\s+booking|proceed\s+to\s+(?:check|booking|summary)|final\s+(?:price|total))\b/i;

const ACCOUNT_CONNECTION_INTENT_PATTERN =
  /\b(?:connected\s+accounts?|account\s+connections?|which\s+accounts?\s+(?:are|is)\s+connected|oauth\s+(?:support|capabilit(?:y|ies))|provider\s+capabilit(?:y|ies))\b|\b(?:amazon(?:\.in)?|flipkart|blinkit|zepto|(?:swiggy\s+)?instamart|bookmyshow|irctc|redbus)\b.*\b(?:account|accounts|connection|connections|oauth|capabilit(?:y|ies)|api\s+(?:access|support))\b|\b(?:account|accounts|connection|connections|oauth|capabilit(?:y|ies))\b.*\b(?:amazon(?:\.in)?|flipkart|blinkit|zepto|(?:swiggy\s+)?instamart|bookmyshow|irctc|redbus)\b/i;

export const UNIFIED_INTENTS = Object.freeze({
  LOCAL_BUSINESS_SEARCH: "LOCAL_BUSINESS_SEARCH",
  NEWS_SEARCH: "NEWS_SEARCH",
  SOURCE_VERIFICATION: "SOURCE_VERIFICATION",
  AMAZON_PRODUCT_SEARCH: "AMAZON_PRODUCT_SEARCH",
  FOOD_DELIVERY_SEARCH: "FOOD_DELIVERY_SEARCH",
  QUICK_COMMERCE_SEARCH: "QUICK_COMMERCE_SEARCH",
  MARKETPLACE_COMPARISON: "MARKETPLACE_COMPARISON",
  PRODUCT_PRICE_COMPARISON: "PRODUCT_PRICE_COMPARISON",
  WEB_SEARCH: "WEB_SEARCH",
  YOUTUBE_SEARCH: "YOUTUBE_SEARCH",
  PRODUCT_REVIEWS: "PRODUCT_REVIEWS",
  AI_RESEARCH: "AI_RESEARCH",
  AI_SEARCH_ANSWERS: "AI_SEARCH_ANSWERS",
  CINEMA_SEARCH: "CINEMA_SEARCH",
  BUS_TICKET_SEARCH: "BUS_TICKET_SEARCH",
  TRAIN_SEARCH: "TRAIN_SEARCH",
  CHENNAI_SUBURBAN_TRAIN_SEARCH: "CHENNAI_SUBURBAN_TRAIN_SEARCH",
  EXACT_BOOKING_LINK: "EXACT_BOOKING_LINK"
});

const YOUTUBE_DIRECT_PATTERN =
  /\b(?:youtube|yt\s+videos?|video\s+(?:reviews?|tutorials?|comparisons?|guides?)|watch\s+videos?)\b/i;

const LOCAL_PLACES_DIRECT_PATTERN =
  /\b(?:(?:find|search|show|nearby)\s+(?:the\s+)?(?:restaurants?|cafes?|hotels?|bus\s+(?:terminals?|stands?|stops?)|railway\s+stations?|shopping\s+(?:stores?|malls?)|stores?|shops?|local\s+services?|hospitals?|clinics?|pharmacies|atms?)\s+(?:near|in|at|around)\s+[a-z]{2,}|(?:restaurants?|cafes?|bus\s+(?:terminals?|stands?)|railway\s+stations?|stores?|shops?|local\s+services?)\s+near\s+[a-z]{2,})\b/i;

const NEWS_DIRECT_PATTERN =
  /\b(?:latest\s+(?:ai\s+|technology\s+|tech\s+|business\s+|india\s+|government\s+|travel\s+|entertainment\s+|company\s+)?news|breaking\s+news|top\s+headlines|google\s+news|news\s+(?:headlines|updates)\b)\b/i;

const SOURCE_VERIFICATION_PATTERN =
  /\b(?:verify\s+(?:this\s+)?(?:news|claim|story|fact|rumor)|fact[- ]check|multiple\s+sources|cross[- ]check\s+(?:sources|claim|news))\b/i;

const GEMINI_RESEARCH_DIRECT_PATTERN =
  /\b(?:deep\s+research|research\s+(?:best|top|with\s+gemini|on|about|comparison)|gemini\s+search|synthesize\s+sources)\b/i;

const AI_SEARCH_ANSWERS_DIRECT_PATTERN =
  /\b(?:ai\s+search\s+answers?|ask\s+perplexity|perplexity\s+answers?)\b/i;

const MISSING_PROVIDERS_DIRECT_PATTERN =
  /\b(?:missing\s+providers?|missing\s+apis?|unsupported\s+platforms?)\b/i;

const BUS_OPEN_TRIP_PATTERN =
  /\b(?:open\s+(?:selected\s+)?bus\s+trip|open\s+trip\s+(?:id\s+)?[a-z0-9_-]+|selected\s+bus\s+trip\s+from\s+redbus)\b/i;

function extractUnifiedEntities(message) {
  const s = String(message || "").trim();
  const locMatch = s.match(
    /\b(?:near|in|at)\s+([A-Za-z][A-Za-z0-9\s,.-]{2,45}?)(?=\s+(?:on\s+(?:swiggy|zomato|blinkit|zepto|instamart|amazon|flipkart)|under|for|with|today|tomorrow|\d{4}-\d{2}-\d{2})|[?!.]|$)/i
  );
  const dateMatch = s.match(
    /\b(today|tomorrow|tonight|sunday|monday|tuesday|wednesday|thursday|friday|saturday|\d{4}-\d{2}-\d{2}|\d{1,2}\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*)\b/i
  );
  const variantMatch = s.match(
    /\b(\d+\s*(?:gb|tb|ml|l|litre|litres|g|kg|gm|pack|pcs)|(?:128|256|512)\s*gb)\b/i
  );
  const budgetMatch = s.match(/\b(?:under|below|max|within|budget)\s*(?:₹|rs\.?|inr|\$)?\s*([\d,]{3,7})\b/i);
  const modelMatch = s.match(
    /\b((?:samsung\s+galaxy|iphone|pixel|oneplus|xiaomi|redmi|vivo|oppo|realme|nothing|motorola|macbook|ipad)\s+[a-z0-9.+ -]{1,25}?)(?=\s+(?:\d+\s*(?:gb|tb)|on\s+|under|price|review)|[?!.,]|$)/i
  );
  const constraints = [];
  if (/\b(?:veg|vegetarian)\b/i.test(s)) constraints.push("vegetarian");
  if (/\b(?:non[- ]?veg)\b/i.test(s)) constraints.push("non-veg");
  if (/\bunder\b/i.test(s) && budgetMatch) constraints.push(`budget_lte_${budgetMatch[1].replace(/,/g, "")}`);
  if (/\bac\b/i.test(s)) constraints.push("AC");
  if (/\bsleeper\b/i.test(s)) constraints.push("Sleeper");

  return {
    query: s,
    location: locMatch?.[1]?.trim() || extractIndianLocationFromText(s)?.displayLocation || null,
    date: dateMatch?.[1] || null,
    model: modelMatch?.[1]?.trim() || null,
    variant: variantMatch?.[1]?.replace(/\s+/g, "").toUpperCase() || null,
    budget: budgetMatch?.[1] ? Number(budgetMatch[1].replace(/,/g, "")) : null,
    constraints
  };
}

/**
 * Classifies user prompts into unified search, commerce, research, local places,
 * news, YouTube, cinema, train, bus, or booking handoff intents with extracted entities
 * and exact planned Apify Actor IDs.
 */
export function classifyUnifiedIntent(message, history = []) {
  const text = String(message || "").trim();
  const entities = extractUnifiedEntities(text);

  if (BUS_OPEN_TRIP_PATTERN.test(text) || (BUS_INTENT_PATTERN.test(text) && BOOKING_OPEN_TRIP_OR_CONFIRM(text))) {
    return {
      intent: UNIFIED_INTENTS.EXACT_BOOKING_LINK,
      entities,
      actorsPlanned: [],
      unsupportedOrLimited: ["Partner SeatSeller deep link checked; never fabricated if absent"]
    };
  }

  if (QUICK_COMMERCE_PATTERN.test(text)) {
    return {
      intent: UNIFIED_INTENTS.QUICK_COMMERCE_SEARCH,
      entities,
      actorsPlanned: [],
      unsupportedOrLimited: ["Blinkit, Zepto, Swiggy Instamart require dedicated partner APIs"]
    };
  }

  if (
    (/\bswiggy\b/i.test(text) ||
      /\b(?:zomato|restaurant\s+menu|delivery\s+charge|order\s+.*\b(?:on|from)\s+zomato|compare\s+restaurants?)\b/i.test(
        text
      )) &&
    !/\binstamart\b/i.test(text)
  ) {
    return {
      intent: UNIFIED_INTENTS.FOOD_DELIVERY_SEARCH,
      entities,
      actorsPlanned: [PRIMARY_EIGHT_ACTORS.FOOD_DELIVERY.actorId],
      unsupportedOrLimited: []
    };
  }

  if (SOURCE_VERIFICATION_PATTERN.test(text)) {
    return {
      intent: UNIFIED_INTENTS.SOURCE_VERIFICATION,
      entities,
      actorsPlanned: [
        PRIMARY_EIGHT_ACTORS.GOOGLE_NEWS.actorId,
        PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH.actorId
      ],
      unsupportedOrLimited: []
    };
  }

  if (/\bflipkart\b/i.test(text) && !/\bamazon\b/i.test(text)) {
    return {
      intent: UNIFIED_INTENTS.MARKETPLACE_COMPARISON,
      entities,
      actorsPlanned: [],
      unsupportedOrLimited: ["Flipkart disabled without Flipkart Affiliate API or verified Actor"]
    };
  }

  if (/\bamazon(?:\.in)?\b/i.test(text) && !/\bflipkart|myntra|meesho|compare\b/i.test(text)) {
    return {
      intent: UNIFIED_INTENTS.AMAZON_PRODUCT_SEARCH,
      entities,
      actorsPlanned: [PRIMARY_EIGHT_ACTORS.AMAZON_PRODUCTS.actorId],
      unsupportedOrLimited: []
    };
  }

  if (SHOPPING_COMPARE_PATTERN.test(text) && !MOVIE_INTENT_PATTERN.test(text)) {
    return {
      intent: UNIFIED_INTENTS.PRODUCT_PRICE_COMPARISON,
      entities,
      actorsPlanned: [
        PRIMARY_EIGHT_ACTORS.AMAZON_PRODUCTS.actorId,
        PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH.actorId
      ],
      unsupportedOrLimited: ["Flipkart requires Flipkart Affiliate API or verified Actor"]
    };
  }

  if (MOVIE_INTENT_PATTERN.test(text)) {
    return {
      intent: UNIFIED_INTENTS.CINEMA_SEARCH,
      entities,
      actorsPlanned: [
        PRIMARY_EIGHT_ACTORS.GOOGLE_PLACES.actorId,
        PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH.actorId
      ],
      unsupportedOrLimited: ["Live cinema showtimes and seat inventory require MOVIE_PROVIDER_API_URL"]
    };
  }

  if (BUS_INTENT_PATTERN.test(text)) {
    return {
      intent: UNIFIED_INTENTS.BUS_TICKET_SEARCH,
      entities,
      actorsPlanned: [
        PRIMARY_EIGHT_ACTORS.GOOGLE_PLACES.actorId,
        PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH.actorId
      ],
      unsupportedOrLimited: ["Live bus seat inventory and fares require REDBUS_API_URL SeatSeller API"]
    };
  }

  if (isChennaiSuburbanTrainQuery(text, history)) {
    return {
      intent: UNIFIED_INTENTS.CHENNAI_SUBURBAN_TRAIN_SEARCH,
      entities,
      actorsPlanned: [],
      unsupportedOrLimited: []
    };
  }

  if (TRAIN_INTENT_PATTERN.test(text)) {
    return {
      intent: UNIFIED_INTENTS.TRAIN_SEARCH,
      entities,
      actorsPlanned: [PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH.actorId],
      unsupportedOrLimited: ["Live IRCTC fares & seat availability require RAIL_API_BASE_URL"]
    };
  }

  if (YOUTUBE_DIRECT_PATTERN.test(text)) {
    const isReview = /\breviews?\b/i.test(text);
    return {
      intent: isReview ? UNIFIED_INTENTS.PRODUCT_REVIEWS : UNIFIED_INTENTS.YOUTUBE_SEARCH,
      entities,
      actorsPlanned: isReview
        ? [PRIMARY_EIGHT_ACTORS.YOUTUBE.actorId, PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH.actorId]
        : [PRIMARY_EIGHT_ACTORS.YOUTUBE.actorId],
      unsupportedOrLimited: []
    };
  }

  if (AI_SEARCH_ANSWERS_DIRECT_PATTERN.test(text)) {
    return {
      intent: UNIFIED_INTENTS.AI_SEARCH_ANSWERS,
      entities,
      actorsPlanned: [PRIMARY_EIGHT_ACTORS.AI_SEARCH_ANSWERS.actorId],
      unsupportedOrLimited: []
    };
  }

  if (GEMINI_RESEARCH_DIRECT_PATTERN.test(text)) {
    return {
      intent: UNIFIED_INTENTS.AI_RESEARCH,
      entities,
      actorsPlanned: [
        PRIMARY_EIGHT_ACTORS.GEMINI_SEARCH.actorId,
        PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH.actorId
      ],
      unsupportedOrLimited: []
    };
  }

  if (NEWS_DIRECT_PATTERN.test(text)) {
    return {
      intent: UNIFIED_INTENTS.NEWS_SEARCH,
      entities,
      actorsPlanned: [PRIMARY_EIGHT_ACTORS.GOOGLE_NEWS.actorId],
      unsupportedOrLimited: []
    };
  }

  if (LOCAL_PLACES_DIRECT_PATTERN.test(text)) {
    return {
      intent: UNIFIED_INTENTS.LOCAL_BUSINESS_SEARCH,
      entities,
      actorsPlanned: [PRIMARY_EIGHT_ACTORS.GOOGLE_PLACES.actorId],
      unsupportedOrLimited: []
    };
  }

  return {
    intent: UNIFIED_INTENTS.WEB_SEARCH,
    entities,
    actorsPlanned: [PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH.actorId],
    unsupportedOrLimited: []
  };
}

function BOOKING_OPEN_TRIP_OR_CONFIRM(text) {
  return /\btrip\s*id\b/i.test(text) || BOOKING_OPEN_CONFIRM_PATTERN.test(text);
}

export function isFoodRecommendationRequest(message) {
  const text = String(message || "").trim();
  if (!text || FOOD_NEGATIVE_GUARD.test(text)) return false;
  if (ZOMATO_DELIVERY_PATTERN.test(text) || QUICK_COMMERCE_PATTERN.test(text)) return false;
  return FOOD_INTENT_PATTERN.test(text) || RECIPE_INTENT_PATTERN.test(text);
}

export function inferMealTypeFromText(message) {
  const lower = String(message || "").toLowerCase();
  if (/\bweekly\b/.test(lower) && /\bmeal|plan\b/.test(lower)) return "weekly_plan";
  if (/\bdaily\b/.test(lower) && /\bmeal|plan\b/.test(lower)) return "daily_plan";
  if (/\bbreakfast\b/.test(lower)) return "breakfast";
  if (/\blunch\b/.test(lower)) return "lunch";
  if (/\bdinner|supper\b/.test(lower)) return "dinner";
  if (/\bsnacks?\b/.test(lower)) return "snack";
  return "meal";
}

function isPendingFoodLocationInHistory(history = []) {
  for (let i = history.length - 1; i >= 0; i--) {
    const turn = history[i];
    if (turn?.role === "assistant" && typeof turn.content === "string") {
      return turn.content.includes("state or city so I can suggest food popular in your region");
    }
  }
  return false;
}

function findPriorFoodPromptInHistory(history = []) {
  for (let i = history.length - 1; i >= 0; i--) {
    const turn = history[i];
    if (turn?.role === "user" && isFoodRecommendationRequest(turn.content)) {
      return turn.content;
    }
  }
  return "";
}

function extractChennaiSuburbanRoutePair(text) {
  const s = String(text || "").trim();
  const patterns = [
    /\b(?:from|between)\s+([a-z0-9.\s]{2,34}?)\s+(?:to|and|->)\s+([a-z0-9.\s]{2,34}?)(?=\s+(?:on|for|at|after|before|from|tomorrow|today|tonight|weekday|saturday|sunday|monday|tuesday|wednesday|thursday|friday|next|this|morning|evening|afternoon|night|train|trains|\d{4}-\d{2}-\d{2})|[?!.,]|$)/i,
    /\b([a-z0-9.\s]{2,34}?)\s+(?:to|->)\s+([a-z0-9.\s]{2,34}?)(?=\s+(?:trains?|local|suburban|mrts|emu|on|for|after|before|tomorrow|today|weekday|saturday|sunday|monday|tuesday|wednesday|thursday|friday|morning|evening|\d{4}-\d{2}-\d{2})|[?!.,]|$)/i
  ];
  for (const re of patterns) {
    const m = s.match(re);
    if (!m) continue;
    const rawOrigin = m[1]
      .replace(/^(?:show|find|get|search|check|list|all|scheduled|local|suburban|mrts|next|first|trains?|for|from)\s+/gi, "")
      .trim();
    const rawDest = m[2]
      .replace(/\s+(?:trains?|local|suburban|mrts|emu|schedule)$/i, "")
      .trim();
    if (rawOrigin && rawDest) {
      return { originStation: rawOrigin, destinationStation: rawDest };
    }
  }
  return { originStation: "", destinationStation: "" };
}

function isChennaiSuburbanTrainQuery(text, history = []) {
  const s = String(text || "").trim();
  if (!s) return false;
  if (MOVIE_INTENT_PATTERN.test(s) || BUS_INTENT_PATTERN.test(s) || ZOMATO_DELIVERY_PATTERN.test(s)) {
    return false;
  }
  if (INTERCITY_ONLY_RAIL_GUARD.test(s)) return false;

  if (CHENNAI_SUBURBAN_EXPLICIT_PATTERN.test(s)) return true;

  // 5-digit suburban/MRTS train number route query (4xxxx or 66xxx)
  if (
    CHENNAI_SUBURBAN_TRAIN_NUMBER_PATTERN.test(s) &&
    /\b(?:train|route|stops?|stations?|schedule|timings?|which\s+stations)\b/i.test(s)
  ) {
    return true;
  }

  // Station + train/schedule/route context
  const hasTrainContext = /\b(?:trains?|schedule|timings?|route|stops?|stations?|first|next|earliest|latest)\b/i.test(s);
  if (hasTrainContext && CHENNAI_SUBURBAN_STATION_PATTERN.test(s)) {
    return true;
  }

  // Check if from-to pair consists of two valid Chennai suburban/MRTS stations
  const pair = extractChennaiSuburbanRoutePair(s);
  if (pair.originStation && pair.destinationStation && hasTrainContext) {
    if (isPureChennaiSuburbanPair(pair.originStation, pair.destinationStation)) {
      return true;
    }
  }

  // Follow-up in an active Chennai suburban conversation
  const priorDomain = detectRecentDomainFromHistory(history);
  if (
    priorDomain === "chennai_suburban" &&
    /\b(?:sunday|saturday|weekday|tomorrow|today|after\s+\d|before\s+\d|morning|evening|stops?|stations?|reverse|return)\b/i.test(s)
  ) {
    return true;
  }

  return false;
}

function detectRecentDomainFromHistory(history = []) {
  for (let i = history.length - 1; i >= 0; i--) {
    const content = String(history[i]?.content || "");
    if (!content) continue;
    if (MOVIE_INTENT_PATTERN.test(content) || /\bshow\s+all\s+movies\b/i.test(content)) return "movie";
    if (
      CHENNAI_SUBURBAN_EXPLICIT_PATTERN.test(content) ||
      /\bCHENNAI SUBURBAN TRAIN SEARCH\b/i.test(content) ||
      (TRAIN_INTENT_PATTERN.test(content) && CHENNAI_SUBURBAN_STATION_PATTERN.test(content) && !INTERCITY_ONLY_RAIL_GUARD.test(content))
    ) {
      return "chennai_suburban";
    }
    if (TRAIN_INTENT_PATTERN.test(content)) return "train";
    if (BUS_INTENT_PATTERN.test(content)) return "bus";
    if (ZOMATO_DELIVERY_PATTERN.test(content)) return "zomato";
    if (QUICK_COMMERCE_PATTERN.test(content)) return "quick_commerce";
    if (SHOPPING_COMPARE_PATTERN.test(content)) return "shopping";
  }
  return null;
}

function matchDirectAdvancedToolNames(
  userMessage,
  history = [],
  { includesCurrentUser = false } = {}
) {
  const text = String(userMessage || "").trim();
  if (!text) return [];

  const matched = new Set();
  const hasExplicitUrl = EXPLICIT_URL_PATTERN.test(text);
  const wantsWebpageBrowse = hasExplicitUrl || WEBPAGE_BROWSE_INTENT_PATTERN.test(text);
  const wantsLiveOfficeholder =
    LIVE_OFFICEHOLDER_PATTERN.test(text) && !HISTORICAL_OR_STATIC_OFFICE_GUARD.test(text);
  const wantsRealtimeSearch = REALTIME_SEARCH_INTENT_PATTERN.test(text) || wantsLiveOfficeholder;
  const needsSearchBackupWithUrl = SPECS_OR_DETAILS_WITH_URL_PATTERN.test(text);

  // Movie seat check must precede the generic URL branch: the app's
  // "Check seats for show district|...|https://..." message contains a URL.
  if (/\bcheck\s+seats?\b/i.test(text) || (/district\|/i.test(text) && /\bseats?\b/i.test(text))) {
    matched.add("getMovieSeatAvailability");
    matched.add("validateMovieSeatSelection");
    return [...matched];
  }

  // 1b. Single-product live price lookup. "What is the price of Pintola
  // protein oats" is a product question, not a generic web search. No
  // platform named -> all five product platforms (Blinkit/Instamart/Zepto/
  // Amazon/Flipkart); a named platform is passed through so only that site
  // is searched. Placed before the generic URL branch and before the grocery
  // comparison so a named platform still uses the unified exact-match search.
  if (
    PRODUCT_PRICE_PATTERN.test(text) &&
    !/\b(?:compare|comparison|cheapest|lowest\s+price)\b/i.test(text) &&
    !MOVIE_INTENT_PATTERN.test(text) &&
    !TRAIN_INTENT_PATTERN.test(text) &&
    !BUS_INTENT_PATTERN.test(text) &&
    !ZOMATO_DELIVERY_PATTERN.test(text) &&
    !/\b(?:recipes?|calories?|doctor|petrol|diesel|gold\s+rate|flight|hotel|cab)\b/i.test(text)
  ) {
    matched.add("searchProductPrices");
    return [...matched];
  }

  // 1c. Order the product the user just selected (cart add + confirmation).
  // Must precede the generic URL branch: the Android "Order this" prompt
  // carries the exact product URL, but it is a cart action, not a fetch.
  if (PLACE_ORDER_PATTERN.test(text) && !/\b(?:ticket|bus|train|movie|cinema)\b/i.test(text)) {
    matched.add("prepareProductPurchase");
    return [...matched];
  }

  // 1d. "Yes" after a cart summary opens the provider's official checkout.
  // Only when the recent conversation actually asked for confirmation, so a
  // bare "yes" is never treated as a purchase out of context.
  const recentlyPreparedPurchase = (Array.isArray(history) ? history : [])
    .slice(-4)
    .some((m) => /purchaseid|cart summary|reply yes|official .{0,20}checkout|confirm the new summary/i.test(String(m?.content || "")));
  if (
    recentlyPreparedPurchase &&
    /^\s*(?:yes|yeah|yep|ok(?:ay)?|confirm|proceed|do it)\b[\s.!]*$/i.test(text)
  ) {
    matched.add("confirmProductPurchase");
    return [...matched];
  }

  if (wantsWebpageBrowse) {
    matched.add("fetchWebpage");
    if (!hasExplicitUrl || needsSearchBackupWithUrl) {
      matched.add("webSearch");
    }
    return [...matched];
  }

  // 0. Account Connections & Provider Capabilities
  if (ACCOUNT_CONNECTION_INTENT_PATTERN.test(text)) {
    if (/\b(?:capabilit|oauth|api\s+support|embedded)\b/i.test(text)) {
      matched.add("getProviderCapabilities");
    } else {
      matched.add("getConnectedAccounts");
    }
    return [...matched];
  }

  // 0b. Price History & Watchlist Tracking
  if (PRICE_HISTORY_INTENT_PATTERN.test(text)) {
    if (/\bcompare\b/i.test(text) && SHOPPING_COMPARE_PATTERN.test(text)) {
      matched.add("compareProductPrices");
    }
    matched.add("getPriceHistory");
    return [...matched];
  }

  // 0c. Missing Providers Audit Report
  if (MISSING_PROVIDERS_DIRECT_PATTERN.test(text)) {
    matched.add("getMissingProvidersReport");
    return [...matched];
  }

  // 0d. AI Search Answers & Deep Gemini Research
  if (AI_SEARCH_ANSWERS_DIRECT_PATTERN.test(text)) {
    matched.add("getAiSearchAnswers");
    return [...matched];
  }
  if (GEMINI_RESEARCH_DIRECT_PATTERN.test(text)) {
    matched.add("researchWithGemini");
    return [...matched];
  }

  // 0e. YouTube Video Search
  if (YOUTUBE_DIRECT_PATTERN.test(text)) {
    matched.add("searchYouTube");
    return [...matched];
  }

  // 0f. Explicit Google News Headlines (preserve FIFA World Cup news -> webSearch in router.test.mjs)
  if (NEWS_DIRECT_PATTERN.test(text) && !/\bfifa|ipl|cricket\b/i.test(text)) {
    matched.add("searchNews");
    return [...matched];
  }

  // 0f. Account bookings listing / cancellation (redBus/Amazon/Flipkart/IRCTC)
  if (/\bcancel(?:lation|s|led)?\b/i.test(text) && /\b(ticket|booking|order|pnr)\b/i.test(text)) {
    matched.add("cancelBooking");
    return [...matched];
  }
  if (/\bmy\s+(bookings|orders|tickets)\b/i.test(text) || /\bshow\b[^.?!]{0,40}\borders\b/i.test(text)) {
    matched.add("listMyBookings");
    return [...matched];
  }

  // 0g. Product Reviews (Amazon/Flipkart live review extraction)
  if (/\breviews?\b/i.test(text) && /\b(amazon|flipkart)\b/i.test(text)) {
    matched.add("getProductReviews");
    return [...matched];
  }

  // 0h. Shopping purchase intent (Amazon/Flipkart cart add via Feed-B)
  if (/\b(?:buy|order|purchase)\b/i.test(text) && /\b(amazon|flipkart)\b/i.test(text)) {
    matched.add("buyShoppingProduct");
    return [...matched];
  }

  // 1. Online Shopping Comparison (Amazon India, Flipkart, Myntra, Meesho)
  const hasAmazon = /\bamazon(?:\.in)?\b/i.test(text);
  const hasFlipkart = /\bflipkart\b/i.test(text);
  const hasMyntra = /\bmyntra\b/i.test(text);
  const hasMeesho = /\bmeesho\b/i.test(text);
  const marketplaceCount = [hasAmazon, hasFlipkart, hasMyntra, hasMeesho].filter(Boolean).length;
  const hasExplicitShoppingMarketplace = marketplaceCount > 0;
  if (
    SHOPPING_COMPARE_PATTERN.test(text) &&
    !MOVIE_INTENT_PATTERN.test(text) &&
    (hasExplicitShoppingMarketplace ||
      (!COSMETIC_INTENT_PATTERN.test(text) &&
        !QUICK_COMMERCE_PATTERN.test(text) &&
        !ZOMATO_DELIVERY_PATTERN.test(text) &&
        !TRAIN_INTENT_PATTERN.test(text) &&
        !BUS_INTENT_PATTERN.test(text)))
  ) {
    if (marketplaceCount >= 2 || /\bcompare|lowest\s+price|cheapest|price\s+comparison\b/i.test(text)) {
      matched.add("compareProductPrices");
      return [...matched];
    }
    if (hasAmazon) matched.add("searchAmazonProducts");
    if (hasFlipkart) matched.add("searchFlipkartProducts");
    if (hasMyntra) matched.add("searchMyntraProducts");
    if (hasMeesho) matched.add("searchMeeshoProducts");
    if (matched.size === 0) matched.add("compareProductPrices");
    return [...matched];
  }

  // 2. Quick Commerce Comparison (Zepto, Blinkit, Swiggy Instamart)
  if (QUICK_COMMERCE_PATTERN.test(text)) {
    const hasZepto = /\bzepto\b/i.test(text);
    const hasBlinkit = /\bblinkit\b/i.test(text);
    const hasInstamart = /\binstamart\b/i.test(text);
    const platformCount = [hasZepto, hasBlinkit, hasInstamart].filter(Boolean).length;
    if (platformCount >= 2 || /\bcompare|grocery|groceries\b/i.test(text)) {
      matched.add("compareGroceryPrices");
      return [...matched];
    }
    // Single-platform buy/order intent -> prepare purchase handoff (opens provider app)
    if (platformCount === 1 && /\b(?:buy|order|purchase)\b/i.test(text)) {
      matched.add("prepareQuickCommercePurchase");
      return [...matched];
    }
    if (hasZepto) matched.add("searchZeptoProducts");
    if (hasBlinkit) matched.add("searchBlinkitProducts");
    if (hasInstamart) matched.add("searchInstamartProducts");
    if (matched.size === 0) matched.add("compareGroceryPrices");
    return [...matched];
  }

  // 3. Zomato Restaurant Search & Discovery
  if (ZOMATO_DELIVERY_PATTERN.test(text)) {
    if (BOOKING_OPEN_CONFIRM_PATTERN.test(text)) {
      matched.add("openZomatoRestaurant");
      return [...matched];
    }
    if (/\bmenu\b/i.test(text)) {
      matched.add("searchZomatoMenu");
    }
    if (/\bcompare\b/i.test(text)) {
      matched.add("compareRestaurantOptions");
    }
    if (matched.size === 0) {
      matched.add("searchZomatoRestaurants");
    }
    return [...matched];
  }

  // 4. Movie Ticket Discovery & Assisted Booking
  // Guard: "book tickets for <city> train/bus" must fall through to rail/bus.
  const railOrBusOnly =
    /\b(train|bus|irctc|redbus)\b/i.test(text) &&
    !/\b(movies?|films?|cinema|showtimes?)\b/i.test(text);
  if (MOVIE_INTENT_PATTERN.test(text) && !railOrBusOnly) {
    if (BOOKING_OPEN_CONFIRM_PATTERN.test(text)) {
      matched.add("openMovieBooking");
      return [...matched];
    }
    if (BOOKING_SUMMARY_PATTERN.test(text)) {
      matched.add("getMovieBookingDetails");
      return [...matched];
    }
    if (MOVIE_SEAT_ACTION_PATTERN.test(text)) {
      matched.add("getMovieSeatAvailability");
      matched.add("validateMovieSeatSelection");
      matched.add("getMovieBookingDetails");
      return [...matched];
    }
    // Generic book/showtime request without a named theatre chain ->
    // composed theatres+showtimes listing (future shows only).
    if (
      /\b(?:book|ticket|tickets|showtime|showtimes)\b/i.test(text) &&
      !/\b(pvr|inox|imax|cinepolis|ags|sathyam|escape|devi|rohini)\b/i.test(text)
    ) {
      matched.add("listMovieTheatresAndShowtimes");
      return [...matched];
    }
    if (MOVIE_SHOWTIME_ACTION_PATTERN.test(text)) {
      matched.add("getMovieShowtimes");
      matched.add("searchTheatres");
      return [...matched];
    }
    // "What movies are playing in <city> on <date>?" — the composed tool
    // discovers now-playing titles + theatres + showtimes on District;
    // plain searchMovies returns empty listings for unnamed queries.
    if (
      !/\b(pvr|inox|imax|cinepolis|ags|sathyam|escape|devi|rohini)\b/i.test(text) &&
      (/\b(?:playing|now\s*showing|in\s+cinemas?)\b/i.test(text) ||
        /\b\d{1,2}\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\b/i.test(text) ||
        /\b(?:today|tomorrow|tonight)\b/i.test(text))
    ) {
      matched.add("listMovieTheatresAndShowtimes");
      return [...matched];
    }
    matched.add("searchMovies");
    matched.add("searchTheatres");
    return [...matched];
  }

  // 5. Chennai Suburban & MRTS Scheduled Trains (BEFORE general intercity IRCTC train intent)
  if (isChennaiSuburbanTrainQuery(text, history)) {
    if (/\brefresh\b/i.test(text) && /\btimetable\b/i.test(text)) {
      matched.add("refreshChennaiSuburbanTimetable");
      return [...matched];
    }
    const trainNumMatch = text.match(CHENNAI_SUBURBAN_TRAIN_NUMBER_PATTERN);
    const pair = extractChennaiSuburbanRoutePair(text);
    if (
      trainNumMatch &&
      (!pair.originStation || !pair.destinationStation) &&
      /\b(?:route|stops?|stations?|schedule)\b/i.test(text)
    ) {
      matched.add("getChennaiTrainRoute");
      return [...matched];
    }
    matched.add("searchChennaiSuburbanTrains");
    if (trainNumMatch) matched.add("getChennaiTrainRoute");
    return [...matched];
  }

  // 6. Intercity Train Search & Assisted Booking
  if (TRAIN_INTENT_PATTERN.test(text)) {
    if (BOOKING_OPEN_CONFIRM_PATTERN.test(text)) {
      matched.add("openTrainBooking");
      return [...matched];
    }
    if (BOOKING_SUMMARY_PATTERN.test(text)) {
      matched.add("getTrainBookingDetails");
      return [...matched];
    }
    const hasTrainNumber = /\b\d{5}\b/.test(text);
    const isRouteSearch = /\btrains?\s+(?:from|between)\b/i.test(text);
    if (/\b(?:schedule|route|stations|stops)\b/i.test(text)) {
      matched.add("getTrainSchedule");
    }
    // Fare/availability tools need a specific train number; a route query
    // ("trains from X to Y, what is the fare?") must search first, not stall
    // asking for a train number.
    if (hasTrainNumber && /\b(?:fare|ticket\s+price)\b/i.test(text)) {
      matched.add("getTrainFare");
    }
    if (hasTrainNumber && /\b(?:availability|seats?|rac|waitlist|3a|2a|1a|sl|cc)\b/i.test(text)) {
      matched.add("getTrainSeatAvailability");
    }
    if (isRouteSearch || matched.size === 0) {
      matched.add("searchTrains");
    }
    return [...matched].slice(0, 3);
  }

  // 6. Bus Search & Assisted Booking
  if (BUS_INTENT_PATTERN.test(text)) {
    if (BUS_OPEN_TRIP_PATTERN.test(text)) {
      matched.add("openSelectedBus");
      return [...matched];
    }
    if (BOOKING_OPEN_CONFIRM_PATTERN.test(text)) {
      matched.add("openBusBooking");
      return [...matched];
    }
    if (BOOKING_SUMMARY_PATTERN.test(text)) {
      matched.add("getBusBookingDetails");
      return [...matched];
    }
    if (/\b(?:seat\s+layout|seats?|lower\s+deck|upper\s+deck|berth)\b/i.test(text)) {
      matched.add("getBusSeatLayout");
      matched.add("getBusSeatAvailability");
      return [...matched];
    }
    matched.add("searchBuses");
    if (LOCAL_PLACES_DIRECT_PATTERN.test(text)) {
      matched.add("searchLocalPlaces");
    }
    return [...matched];
  }

  // 7. Google Places Local Business / Station / Store Search (only when not Zomato/Movie/Bus/Train)
  if (
    LOCAL_PLACES_DIRECT_PATTERN.test(text) &&
    !ZOMATO_DELIVERY_PATTERN.test(text) &&
    !MOVIE_INTENT_PATTERN.test(text) &&
    !TRAIN_INTENT_PATTERN.test(text)
  ) {
    matched.add("searchLocalPlaces");
    return [...matched];
  }

  // Multi-turn follow-up routing for assisted booking & shopping/quick-commerce
  const priorDomain = detectRecentDomainFromHistory(history);
  if (priorDomain) {
    if (priorDomain === "movie") {
      if (BOOKING_OPEN_CONFIRM_PATTERN.test(text) || /^yes\b/i.test(text)) {
        return ["openMovieBooking", "getMovieBookingDetails"];
      }
      if (MOVIE_SEAT_ACTION_PATTERN.test(text) || /\bseats?\b/i.test(text)) {
        return ["getMovieSeatAvailability", "validateMovieSeatSelection", "getMovieBookingDetails"];
      }
      if (MOVIE_SHOWTIME_ACTION_PATTERN.test(text)) {
        return ["getMovieShowtimes", "getMovieSeatAvailability"];
      }
      if (/\b(?:show\s+all|all\s+movies|other\s+chains?|yes|which\s+movies)\b/i.test(text)) {
        return ["searchMovies", "searchTheatres"];
      }
    } else if (priorDomain === "chennai_suburban") {
      if (CHENNAI_SUBURBAN_TRAIN_NUMBER_PATTERN.test(text) || /\bwhich\s+stations|stops\s+at\b/i.test(text)) {
        return ["getChennaiTrainRoute"];
      }
      return ["searchChennaiSuburbanTrains"];
    } else if (priorDomain === "train") {
      if (BOOKING_OPEN_CONFIRM_PATTERN.test(text) || /^yes\b/i.test(text)) {
        return ["openTrainBooking", "getTrainBookingDetails"];
      }
      if (/\b(?:3a|2a|1a|sl|cc|ec|seat|availability|fare)\b/i.test(text)) {
        return ["getTrainSeatAvailability", "getTrainFare", "getTrainBookingDetails"];
      }
    } else if (priorDomain === "bus") {
      if (BOOKING_OPEN_CONFIRM_PATTERN.test(text) || /^yes\b/i.test(text)) {
        return ["openBusBooking", "getBusBookingDetails"];
      }
      if (/\b(?:seat|layout|lower|upper|sleeper|seater)\b/i.test(text)) {
        return ["getBusSeatLayout", "getBusBookingDetails"];
      }
    } else if (priorDomain === "zomato") {
      if (BOOKING_OPEN_CONFIRM_PATTERN.test(text) || /^yes\b/i.test(text)) {
        return ["openZomatoRestaurant"];
      }
      if (/\bmenu\b/i.test(text)) {
        return ["searchZomatoMenu"];
      }
    } else if (priorDomain === "quick_commerce" && /\b(?:pincode|\d{6}|adar|adyar|anna\s+nagar|velachery|indiranagar|koramangala|bandra|andheri|chennai|bengaluru|mumbai|hyderabad|delhi)\b/i.test(text)) {
      return ["compareGroceryPrices"];
    } else if (
      priorDomain === "shopping" &&
      /\b(?:price|cheaper|lowest|amazon|flipkart|myntra|meesho|gb|tb|ml|variant|512|256|128)\b/i.test(text)
    ) {
      return ["compareProductPrices"];
    }
  }

  if (PRODUCT_COMPARE_INTENT_PATTERN.test(text)) {
    matched.add("compareProducts");
    matched.add("webSearch");
    return [...matched];
  }

  if (PREFERENCE_INTENT_PATTERN.test(text)) {
    matched.add("managePreferences");
  }

  if (FASHION_COLOR_INTENT_PATTERN.test(text)) {
    matched.add("suggestDressColors");
  }

  if (OUTFIT_INTENT_PATTERN.test(text)) {
    matched.add("recommendOutfit");
    if (/\bcolou?r\b/i.test(text)) {
      matched.add("suggestDressColors");
    }
  }

  if (FOOD_INTENT_PATTERN.test(text) && !FOOD_NEGATIVE_GUARD.test(text)) {
    matched.add("recommendMeals");
  }

  if (RECIPE_INTENT_PATTERN.test(text) && !FOOD_NEGATIVE_GUARD.test(text)) {
    matched.add("searchRecipes");
  }

  if (COSMETIC_INTENT_PATTERN.test(text)) {
    matched.add("recommendCosmetics");
    if (/\b(?:price|prices|under|₹|rs|inr|budget|latest|online|review|compare)\b/i.test(text)) {
      matched.add("webSearch");
    }
  }

  if (HOLIDAY_INTENT_PATTERN.test(text) && !DICTIONARY_OR_CONCEPT_GUARD.test(text)) {
    matched.add("getPublicHolidays");
  }

  if (CURRENCY_INTENT_PATTERN.test(text) && !DICTIONARY_OR_CONCEPT_GUARD.test(text)) {
    matched.add("convertCurrency");
  }

  if (DICTIONARY_INTENT_PATTERN.test(text)) {
    matched.add("getWordDefinition");
  }

  if (STOCK_ANALYSIS_INTENT_PATTERN.test(text)) {
    matched.add("analyzeStock");
  }

  if (matched.size === 0 && wantsRealtimeSearch) {
    matched.add("webSearch");
  }

  if (matched.size === 0 && WIKI_EXPLICIT_INTENT_PATTERN.test(text)) {
    matched.add("getWikiSummary");
  }

  // Follow-up continuation support when current turn is a short refinement
  if (matched.size === 0 && SHORT_FOLLOW_UP_PATTERN.test(text) && Array.isArray(history) && history.length > 0) {
    const prevUser = getPreviousUserMessage(history, includesCurrentUser);
    if (prevUser) {
      const priorMatched = matchDirectAdvancedToolNames(prevUser, [], { includesCurrentUser: false });
      for (const name of priorMatched.slice(0, 2)) {
        matched.add(name);
      }
    }
  }

  // Keep direct tool sets concise (max 2 tools unless clear multi-domain query)
  return [...matched].slice(0, 2);
}

export function detectClearTier2ToolNames(userMessage, history = []) {
  return matchDirectAdvancedToolNames(userMessage, history, { includesCurrentUser: false });
}

export function matchDirectAdvancedTools(
  userMessage,
  advancedTools = [],
  history = [],
  { includesCurrentUser = true } = {}
) {
  const names = matchDirectAdvancedToolNames(userMessage, history, { includesCurrentUser });
  if (names.length === 0) return [];
  const byName = new Map(advancedTools.map((t) => [t.name, t]));
  return names.map((n) => byName.get(n)).filter(Boolean);
}

function refineAdvancedToolSelection(userMessage, selected, advancedTools, history = []) {
  const byName = new Map(advancedTools.map((t) => [t.name, t]));
  const chosenMap = new Map();
  for (const t of Array.isArray(selected) ? selected : []) {
    if (t?.name && byName.has(t.name)) {
      chosenMap.set(t.name, byName.get(t.name));
    }
  }

  const directNames = matchDirectAdvancedToolNames(userMessage, history, {
    includesCurrentUser: true
  });
  for (const name of directNames) {
    if (byName.has(name)) {
      if (name !== "getWikiSummary") {
        chosenMap.delete("getWikiSummary");
      }
      chosenMap.set(name, byName.get(name));
    }
  }

  // If fetchWebpage is selected without an explicit URL in the prompt, include webSearch to find the URL first
  if (chosenMap.has("fetchWebpage") && !EXPLICIT_URL_PATTERN.test(userMessage) && byName.has("webSearch")) {
    chosenMap.set("webSearch", byName.get("webSearch"));
  }

  return Array.from(chosenMap.values());
}

const FOLLOW_UP_TRIM_PATTERN =
  /^(?:and|also|what\s+about|how\s+about|why|how|when|where|who|which|tell\s+me\s+more|repeat|explain\s+(?:that|it))\b|\b(?:it|that|this|they|them|he|she|there)\b/i;

function validateCachedToolNames(cachedNames, advancedTools) {
  if (!Array.isArray(cachedNames)) return null;
  const byName = new Map(advancedTools.map((t) => [t.name, t]));
  const selected = [];
  for (const name of cachedNames) {
    if (typeof name !== "string" || !byName.has(name)) {
      // Invalid or outdated tool name -> discard mapping cleanly
      return null;
    }
    selected.push(byName.get(name));
  }
  return selected;
}

async function resolveTrimmedAdvancedWithCache({
  userMessage,
  messages,
  advancedTools,
  matchedBasicCount = 0,
  AI,
  model,
  autoTrimToolsFn,
  cache,
  preferenceStore,
  waitUntil
}) {
  const normMsg = normalizeCacheText(userMessage);
  const userTurnCount = Array.isArray(messages)
    ? messages.filter((m) => m?.role === "user").length
    : 0;
  const isFollowUp = userTurnCount > 1 && FOLLOW_UP_TRIM_PATTERN.test(normMsg);
  const isCacheableTrim =
    Boolean(normMsg) &&
    normMsg.length <= 400 &&
    !isFollowUp &&
    Boolean(cache || preferenceStore);

  let trimKeyHash = null;
  if (isCacheableTrim) {
    const registryNames = advancedTools.map((t) => t.name).sort();
    trimKeyHash = await sha256Hex(
      JSON.stringify({
        v: 1,
        normMsg,
        hasUrl: EXPLICIT_URL_PATTERN.test(userMessage),
        hasBasicMatch: matchedBasicCount > 0,
        isFollowUp,
        registry: registryNames
      })
    );

    if (cache) {
      try {
        const cachedNames = await cache.get("tool-trim", trimKeyHash);
        const validated = validateCachedToolNames(cachedNames, advancedTools);
        if (validated !== null) {
          return {
            trimmed: validated,
            trimCacheHit: true,
            trimSource: "memory_or_edge"
          };
        }
      } catch {
        // Ignore L1 cache read failure
      }
    }

    if (preferenceStore && typeof preferenceStore.getToolTrimDecision === "function") {
      try {
        const kvNames = await preferenceStore.getToolTrimDecision(trimKeyHash);
        const validated = validateCachedToolNames(kvNames, advancedTools);
        if (validated !== null) {
          if (cache) {
            await cache
              .set("tool-trim", trimKeyHash, kvNames, CACHE_TTLS_MS.STATIC_FAQ, waitUntil)
              .catch(() => {});
          }
          return {
            trimmed: validated,
            trimCacheHit: true,
            trimSource: "kv"
          };
        } else if (Array.isArray(kvNames)) {
          await preferenceStore.deleteToolTrimDecision?.(trimKeyHash);
        }
      } catch {
        // Ignore KV read failure and fall back to autoTrimTools()
      }
    }
  }

  const trimmed = await autoTrimToolsFn(advancedTools, AI, model, messages);

  if (isCacheableTrim && trimKeyHash && Array.isArray(trimmed)) {
    const validSet = new Set(advancedTools.map((t) => t.name));
    const names = trimmed.map((t) => t?.name).filter((n) => typeof n === "string" && validSet.has(n));
    if (names.length === trimmed.length) {
      if (cache) {
        await cache
          .set("tool-trim", trimKeyHash, names, CACHE_TTLS_MS.STATIC_FAQ, waitUntil)
          .catch(() => {});
      }
      if (preferenceStore && typeof preferenceStore.setToolTrimDecision === "function") {
        const kvWrite = preferenceStore
          .setToolTrimDecision(trimKeyHash, names, TOOL_TRIM_TTL_SECONDS)
          .catch(() => {});
        if (typeof waitUntil === "function") {
          waitUntil(kvWrite);
        } else {
          await kvWrite;
        }
      }
    }
  }

  return {
    trimmed,
    trimCacheHit: false,
    trimSource: "auto_trim"
  };
}

export function createHybridTrimFunction({
  basicTools,
  advancedTools,
  autoTrimToolsFn = autoTrimTools,
  onRouteSelected = null,
  cache = null,
  preferenceStore = null,
  waitUntil = null
}) {
  // Preserve required signature: async (tools, AI, model, messages) => {}
  return async (tools, AI, model, messages) => {
    const userMessage = getLatestUserMessage(messages);
    const matchedBasic = matchBasicTools(userMessage, basicTools);

    if (matchedBasic.length > 0) {
      // Check if a combined question also contains a separate Tier 2 clause (e.g. time + currency conversion)
      if (hasUnmatchedTier2Clause(userMessage, basicTools)) {
        const directTier2 = matchDirectAdvancedTools(userMessage, advancedTools, messages);
        if (directTier2.length > 0) {
          const mergedMap = new Map();
          for (const t of [...matchedBasic, ...directTier2]) {
            if (t?.name && !mergedMap.has(t.name)) {
              mergedMap.set(t.name, t);
            }
          }
          const merged = Array.from(mergedMap.values());
          onRouteSelected?.({
            tier: "HYBRID_COMBINED",
            toolNames: merged.map((t) => t.name),
            trimCacheHit: false,
            autoTrimSkipped: true
          });
          return merged;
        }

        const { trimmed: trimmedAdvanced, trimCacheHit, trimSource } =
          await resolveTrimmedAdvancedWithCache({
            userMessage,
            messages,
            advancedTools,
            matchedBasicCount: matchedBasic.length,
            AI,
            model,
            autoTrimToolsFn,
            cache,
            preferenceStore,
            waitUntil
          });
        const advancedSelected = refineAdvancedToolSelection(
          userMessage,
          trimmedAdvanced,
          advancedTools,
          messages
        );
        const mergedMap = new Map();
        for (const t of [...matchedBasic, ...advancedSelected]) {
          if (t?.name && !mergedMap.has(t.name)) {
            mergedMap.set(t.name, t);
          }
        }
        const merged = Array.from(mergedMap.values());
        onRouteSelected?.({
          tier: "HYBRID_COMBINED",
          toolNames: merged.map((t) => t.name),
          trimCacheHit,
          trimSource
        });
        return merged;
      }

      // Tier 1: Directly return matching basic tools; do NOT invoke autoTrimTools
      onRouteSelected?.({
        tier: "BASIC_TOOLS",
        toolNames: matchedBasic.map((t) => t.name),
        trimCacheHit: false,
        autoTrimSkipped: true
      });
      return matchedBasic;
    }

    // Tier 2 Optimization 1: Skip autoTrimTools() for clear deterministic Tier 2 intents
    const directAdvanced = matchDirectAdvancedTools(userMessage, advancedTools, messages);
    if (directAdvanced.length > 0) {
      onRouteSelected?.({
        tier: "ADVANCED_TOOLS_DIRECT",
        toolNames: directAdvanced.map((t) => t.name),
        trimCacheHit: false,
        autoTrimSkipped: true
      });
      return directAdvanced;
    }

    // Clear static general-knowledge questions or simple greetings answer directly without chooseTool/webSearch
    if (
      CONVERSATIONAL_GREETING_PATTERN.test(String(userMessage || "").trim()) &&
      !REALTIME_SEARCH_INTENT_PATTERN.test(userMessage) &&
      !EXPLICIT_URL_PATTERN.test(userMessage)
    ) {
      onRouteSelected?.({
        tier: "CONVERSATIONAL_DIRECT",
        toolNames: [],
        trimCacheHit: false,
        autoTrimSkipped: true
      });
      return [];
    }

    if (
      (HISTORICAL_OR_STATIC_OFFICE_GUARD.test(userMessage) ||
        STATIC_GENERAL_KNOWLEDGE_PATTERN.test(String(userMessage || "").trim())) &&
      !REALTIME_SEARCH_INTENT_PATTERN.test(userMessage) &&
      !EXPLICIT_URL_PATTERN.test(userMessage)
    ) {
      onRouteSelected?.({
        tier: "STATIC_DIRECT",
        toolNames: [],
        trimCacheHit: false,
        autoTrimSkipped: true
      });
      return [];
    }

    // Ambiguous Tier 2 / conversational query -> check L1/KV trim cache, then autoTrimTools
    const { trimmed: trimmedAdvanced, trimCacheHit, trimSource } =
      await resolveTrimmedAdvancedWithCache({
        userMessage,
        messages,
        advancedTools,
        matchedBasicCount: 0,
        AI,
        model,
        autoTrimToolsFn,
        cache,
        preferenceStore,
        waitUntil
      });
    const selected = refineAdvancedToolSelection(userMessage, trimmedAdvanced, advancedTools, messages);

    onRouteSelected?.({
      tier: "ADVANCED_TOOLS",
      toolNames: selected.map((t) => t.name),
      trimCacheHit,
      trimSource
    });
    return selected;
  };
}

function isRawToolDumpContent(content) {
  const trimmed = String(content || "").trim();
  if (!trimmed) return true;
  if (trimmed.includes("<|tool_call>") || trimmed.includes("<tool_call|>")) {
    return true;
  }
  if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
    try {
      const parsed = JSON.parse(trimmed);
      if (parsed && typeof parsed === "object") {
        if ("ok" in parsed || ("name" in parsed && "arguments" in parsed)) {
          return true;
        }
      }
    } catch {
      return false;
    }
  }
  return false;
}

export function sanitizeConversationHistory(history = [], maxTurns = 12) {
  if (!Array.isArray(history) || history.length === 0) return [];
  const cleaned = [];
  for (const item of history) {
    if (!item || typeof item !== "object") continue;
    const role = item.role === "assistant" ? "assistant" : item.role === "user" ? "user" : null;
    if (!role || Array.isArray(item.tool_calls)) continue;
    const content = typeof item.content === "string" ? item.content.trim() : "";
    if (!content) continue;
    if (isRawToolDumpContent(content)) continue;
    if (content.length > 2500) {
      // Keep useful prefix while dropping excessive bloat
      cleaned.push({ role, content: content.slice(0, 600) });
      continue;
    }
    cleaned.push({
      role,
      content: content.slice(0, 600)
    });
  }
  return cleaned.slice(-maxTurns);
}

// ---------- Deterministic Direct Execution & 4006 Fallback Helpers ----------

const COMPLEX_OR_REASONING_GUARD =
  /\b(?:compare|comparison|versus|vs\.?|should\s+i|recommend|outfit|dress|eat|cook|recipe|why|explain|difference|average|between\s+\d)\b/i;

function extractCityForDateTime(message) {
  const lower = String(message || "").trim();
  if (/\b(?:ist|indian\s+standard\s+time)\b/i.test(lower)) {
    return { timezone: "Asia/Kolkata" };
  }
  if (/\b(?:utc|gmt)\b/i.test(lower)) {
    return { timezone: "UTC" };
  }
  const m = lower.match(/\b(?:in|at|for)\s+([a-zA-Z][a-zA-Z\s.-]{1,35}?)(?=\s+(?:now|right\s+now|today|please)\b|[?!.,]|$)/i);
  if (m && m[1]) {
    const candidate = m[1].trim();
    if (!/^(?:the\s+world|my\s+area|this\s+area)$/i.test(candidate)) {
      return { city: candidate };
    }
  }
  return {};
}

function extractWeatherArgs(message, history = []) {
  const text = String(message || "").trim();
  const lower = text.toLowerCase();
  const day = /\btomorrow\b/.test(lower)
    ? "tomorrow"
    : /\btoday|tonight\b/.test(lower)
      ? "today"
      : /\bforecast\b/.test(lower)
        ? "forecast"
        : "current";

  let city = "";
  const prepMatch = text.match(
    /\b(?:in|at|for)\s+([a-zA-Z][a-zA-Z\s.-]{1,35}?)(?=\s+(?:today|tomorrow|tonight|now|right\s+now|this\s+week|please)\b|[?!.,]|$)/i
  );
  if (prepMatch?.[1]) {
    const candidate = prepMatch[1].trim();
    if (!/^(?:my\s+area|the\s+world|india)$/i.test(candidate)) {
      city = candidate;
    } else if (/^india$/i.test(candidate)) {
      city = "Delhi";
    }
  } else {
    const prefixMatch = text.match(/^([a-zA-Z][a-zA-Z\s.-]{1,30}?)\s+(?:weather|forecast|temperature)\b/i);
    if (
      prefixMatch?.[1] &&
      !/^(?:today'?s|current|live|local|outside|the|what|is|how|check|show|get|tell)$/i.test(
        prefixMatch[1].trim()
      )
    ) {
      city = prefixMatch[1].trim();
    }
  }

  // Follow-up city resolution from recent turn only if current turn looks like "What about tomorrow?"
  if (!city && /\b(?:tomorrow|tonight|there|then)\b/i.test(text) && Array.isArray(history)) {
    const prev = getPreviousUserMessage([...history, { role: "user", content: text }]);
    const prevPrep = prev.match(/\b(?:in|at|for)\s+([a-zA-Z][a-zA-Z\s.-]{1,35}?)(?=\s+(?:today|tomorrow|now)\b|[?!.,]|$)/i);
    if (prevPrep?.[1]) city = prevPrep[1].trim();
  }

  return { city, day };
}

function extractGoldArgs(message) {
  const lower = String(message || "").toLowerCase();
  let currency = "INR";
  if (/\b(?:usd|dollar|dollars|usa|us)\b|\$/.test(lower)) currency = "USD";
  else if (/\b(?:aed|dirham|dubai|uae)\b/.test(lower)) currency = "AED";
  else if (/\b(?:gbp|pound|pounds|uk)\b|£/.test(lower)) currency = "GBP";
  else if (/\b(?:eur|euro|euros)\b|€/.test(lower)) currency = "EUR";
  else if (/\b(?:sgd|singapore)\b/.test(lower)) currency = "SGD";

  const unit = /\bounce|oz\b/.test(lower) ? "ounce" : "gram";
  return { currency, unit };
}

function extractStockQuery(message) {
  const cleaned = String(message || "")
    .replace(/[?!.,]+/g, " ")
    .replace(
      /\b(?:what(?:'s|\s+is)?|tell\s+me|check|get|show|give|find|the|current|live|latest|today'?s|today|now|stock|stocks|share|shares|price|prices|quote|quotes|rate|rates|value|details|analysis|analyze|analyse|performance|in\s+india|of|for)\b/gi,
      " "
    )
    .replace(/\s+/g, " ")
    .trim();
  return cleaned;
}

const PREF_DELETE_FIELD_PATTERNS = [
  { regex: /\bskin\s*type\b/i, field: "skinType" },
  { regex: /\bhair\s*type\b/i, field: "hairType" },
  { regex: /\ballerg(?:y|ies)\b/i, field: "allergies" },
  { regex: /\bdislik(?:e|ed|es)\b/i, field: "dislikedIngredients" },
  { regex: /\b(?:favourite|favorite|dress|clothing)\s*colou?rs?\b/i, field: "favouriteClothingColours" },
  { regex: /\bclothing\s*(?:style|preferences?)\b/i, field: "clothingPreferences" },
  { regex: /\b(?:diet|dietary)\b/i, field: "dietaryType" },
  { regex: /\bfood\s*preferences?\b/i, field: "foodPreferences" },
  { regex: /\bcosmetic\s*preferences?\b/i, field: "cosmeticPreferences" },
  { regex: /\bbrands?\b/i, field: "preferredBrands" },
  { regex: /\bbudget\b/i, field: "productBudget" },
  { regex: /\bcurrency\b/i, field: "currency" },
  { regex: /\bcountry\b/i, field: "country" },
  { regex: /\bgender\b/i, field: "genderPreference" }
];

function extractManagePreferencesDirectArgs(message) {
  const text = String(message || "").trim();
  if (!PREFERENCE_INTENT_PATTERN.test(text)) return null;
  if (/\b(?:save|update|set|remember|add|change)\b/i.test(text)) {
    return null; // Keep save/update in AI flow or explicit permission confirmation
  }
  if (/\b(?:clear|reset|forget\s+(?:all\s+)?(?:my\s+)?preferences)\b/i.test(text)) {
    return { action: "clear" };
  }
  if (/\b(?:delete|remove)\b/i.test(text)) {
    const fields = PREF_DELETE_FIELD_PATTERNS.filter((p) => p.regex.test(text)).map((p) => p.field);
    if (fields.length === 0) return null;
    return { action: "delete", deleteFields: fields };
  }
  if (/\b(?:show|view|what\s+are|list|get|tell\s+me)\b/i.test(text)) {
    return { action: "view" };
  }
  return null;
}

function formatDateTimeReply(res, userMessage) {
  if (!res?.ok) {
    return res?.message || "I could not determine the current date and time.";
  }
  const lower = String(userMessage || "").toLowerCase();
  const wantsDate = /\b(?:date|day\s+is\s+it|today'?s\s+day)\b/.test(lower);
  const wantsTime = /\btime\b/.test(lower);

  if (wantsDate && !wantsTime) {
    return `Today is ${res.dayOfWeek}, ${res.date} in ${res.location}.`;
  }
  if (wantsDate && wantsTime) {
    return `In ${res.location}, it is ${res.time12h} on ${res.dayOfWeek}, ${res.date}.`;
  }
  return `The current time in ${res.location} is ${res.time12h}.`;
}

function formatWeatherReply(res) {
  if (!res?.ok) {
    if (res?.error === "MISSING_CITY") {
      return "Which city would you like the weather for?";
    }
    return res?.message || "I could not fetch live weather right now.";
  }

  const place = [res.location?.name, res.location?.country].filter(Boolean).join(", ");
  if (res.requestedDay === "tomorrow" && res.tomorrow) {
    return `Tomorrow in ${place}, expect ${res.tomorrow.condition} with a high of ${res.tomorrow.highC} degrees Celsius, a low of ${res.tomorrow.lowC} degrees Celsius, and a ${res.tomorrow.rainProbabilityPercent ?? 0} percent chance of rain.`;
  }
  if (res.requestedDay === "today" && res.today) {
    return `Today in ${place}, expect ${res.today.condition} with a high of ${res.today.highC} and a low of ${res.today.lowC} degrees Celsius, and a ${res.today.rainProbabilityPercent ?? 0} percent chance of rain. Currently it is ${res.current?.temperatureC} degrees Celsius.`;
  }
  const cur = res.current || {};
  return `In ${place}, it is currently ${cur.temperatureC} degrees Celsius and ${cur.condition}, with ${cur.humidityPercent} percent humidity and wind at ${cur.windSpeedKmh} kilometers per hour.`;
}

function formatGoldReply(res) {
  if (!res?.ok) {
    return res?.message || "I could not fetch live gold rates right now.";
  }
  if (res.preferredUnit === "ounce") {
    return `Today's live spot gold price is ${res.pricePerTroyOunce} ${res.currency} per troy ounce, or ${res.pricePerGram24K} ${res.currency} per gram for 24-karat gold.`;
  }
  return `Today's live spot gold rate in ${res.currency} is ${res.pricePerGram24K} per gram for 24-karat gold and ${res.pricePerGram22K} per gram for 22-karat gold.`;
}

function formatStockReply(res) {
  if (!res?.ok) {
    if (res?.error === "MISSING_STOCK_QUERY") {
      return "Please tell me which company, ETF, or index stock price you would like to check.";
    }
    return res?.message || "I could not fetch live stock details right now.";
  }
  const currency = res.currency || "";
  const changeSign = typeof res.dayChange === "number" && res.dayChange > 0 ? "+" : "";
  const changePart =
    res.dayChange !== null && res.dayChangePercent !== null
      ? `, a change of ${changeSign}${res.dayChange} (${changeSign}${res.dayChangePercent} percent) today`
      : "";
  const rangePart =
    res.dayLow !== null && res.dayHigh !== null
      ? `. Today's range is ${res.dayLow} to ${res.dayHigh}`
      : "";
  const wkPart =
    res.fiftyTwoWeekLow !== null && res.fiftyTwoWeekHigh !== null
      ? `, and the 52-week range is ${res.fiftyTwoWeekLow} to ${res.fiftyTwoWeekHigh}`
      : "";
  const trendPart = res.movingAverages?.trendSignal
    ? `. The trend is ${res.movingAverages.trendSignal}`
    : "";

  return `${res.name} on ${res.exchange || "the market"} is trading at ${res.currentPrice} ${currency}${changePart}${rangePart}${wkPart}${trendPart}.`;
}

function formatPreferencesReply(res) {
  if (!res?.ok) {
    return res?.message || "I could not update your preferences right now.";
  }
  if (res.action === "clear") {
    return "Your saved personal lifestyle preferences have been cleared.";
  }
  if (res.action === "delete") {
    return `Deleted ${res.deletedFields.join(", ")} from your saved preferences.`;
  }
  if (res.action === "view") {
    const summary = formatPreferencesSummary(res.preferences, res.foodLocation);
    return summary
      ? `Here are your saved preferences: ${summary}.`
      : "You do not have any saved lifestyle preferences yet.";
  }
  return "Your preferences have been updated.";
}

function formatLifestyleOrSearchToolOutput(name, output) {
  if (!output || typeof output !== "object") return "";
  if (output.ok === false) {
    if (
      output.error === "FOOD_LOCATION_REQUIRED" ||
      output.error === "FOOD_LOCATION_EXPIRED" ||
      output.error === "INVALID_INDIAN_LOCATION"
    ) {
      return FOOD_LOCATION_REQUIRED_REPLY;
    }
    return output.message || "";
  }

  if (name === "getCurrentDateTime") return formatDateTimeReply(output, "");
  if (name === "getWeather") return formatWeatherReply(output);
  if (name === "getGoldPrice") return formatGoldReply(output);
  if (name === "getStockQuote" || name === "analyzeStock") return formatStockReply(output);
  if (name === "managePreferences") return formatPreferencesReply(output);

  if (name === "getPublicHolidays" && output.nextHoliday) {
    return `The next public holiday in ${output.countryCode} is ${output.nextHoliday.name} on ${output.nextHoliday.date}.`;
  }
  if (name === "convertCurrency") {
    return `${output.amount} ${output.from} is ${output.convertedAmount} ${output.to} at an exchange rate of ${output.rate}.`;
  }
  if (name === "getWordDefinition") {
    const firstMeaning = output.meanings?.[0];
    const firstDef = firstMeaning?.definitions?.[0]?.definition;
    return firstDef
      ? `${output.word} (${firstMeaning.partOfSpeech || "word"}): ${firstDef}`
      : "";
  }
  if (name === "getWikiSummary" && output.summary) {
    return output.summary.split(/(?<=[.!?])\s+/).slice(0, 2).join(" ");
  }
  if (name === "suggestDressColors" && Array.isArray(output.colourCombinations)) {
    const ideas = output.colourCombinations
      .slice(0, 2)
      .map((c) => `${c.top} with ${c.bottom}`)
      .join(", or ");
    return `Good colour combinations include ${ideas}. ${output.weatherAdvice || ""} What occasion or outfit style is this for?`.trim();
  }
  if (name === "recommendOutfit" && output.recommendations) {
    const men = output.recommendations.men?.[0];
    const women = output.recommendations.women?.[0];
    const parts = [];
    if (men) parts.push(`For men: ${men}`);
    if (women) parts.push(`For women: ${women}`);
    return `${parts.join(" ")} Let me know your preferred style or budget to refine this.`.trim();
  }
  if (name === "recommendMeals") {
    if (Array.isArray(output.suggestions) && output.suggestions.length > 0) {
      const names = output.suggestions.slice(0, 3).map((d) => d.name).join(", ");
      return `Popular ${output.mealType} options for ${output.activeFoodLocation} include ${names}.`;
    }
    if (Array.isArray(output.plan) && output.plan.length > 0) {
      const day1 = output.plan[0];
      return `For ${output.activeFoodLocation} (${day1.day}), try ${day1.breakfast} for breakfast, ${day1.lunch} for lunch, and ${day1.dinner} for dinner.`;
    }
  }
  if (name === "searchRecipes") {
    const dish = output.regionalRecipes?.[0];
    if (dish) {
      return `For ${output.activeFoodLocation}, try ${dish.name}: ${dish.recipe || ""}`.trim();
    }
    if (output.webRecipeResults?.[0]) {
      return `Recipe result: ${output.webRecipeResults[0].title} (${output.webRecipeResults[0].url || ""}).`.trim();
    }
  }
  if (name === "recommendCosmetics") {
    if (Array.isArray(output.liveProductResults) && output.liveProductResults.length > 0) {
      const top = output.liveProductResults
        .slice(0, 2)
        .map((p) => `${p.title}${p.url ? ` (${p.url})` : ""}`)
        .join("; ");
      return `Options for ${output.category}: ${top}. Focus on ${output.ingredientGuidance?.focusIngredients || "gentle ingredients"}.`;
    }
    return `Live product pricing is currently unavailable, so I cannot verify current ${output.category} prices. Generally look for ${output.ingredientGuidance?.focusIngredients || "gentle, non-irritating ingredients"}.`;
  }
  if (name === "compareProducts" && Array.isArray(output.findings)) {
    const lines = output.findings
      .filter((f) => f.results?.[0])
      .slice(0, 2)
      .map((f) => `${f.productQuery}: ${f.results[0].title} (${f.results[0].url || ""})`);
    if (lines.length > 0) {
      return `Based on live findings, ${lines.join("; ")}.`;
    }
  }
  if (name === "webSearch" && Array.isArray(output.results) && output.results.length > 0) {
    return output.results
      .slice(0, 2)
      .map((r) => `${r.title}${r.snippet ? `: ${r.snippet}` : ""}${r.url ? ` (${r.url})` : ""}`)
      .join(" ");
  }
  if ((name === "compareProductPrices" || name === "compareGroceryPrices") && output.query) {
    if (output.lowestVerifiedPrice) {
      const lp = output.lowestVerifiedPrice;
      const priceText = lp.totalEstimatedCost ?? lp.productPrice;
      const histPart =
        output.priceHistory?.hasHistory && output.priceHistory?.previousPrice
          ? ` Previously recorded at ${output.priceHistory.previousPrice} rupees.`
          : "";
      return `For ${output.query}, the lowest reported price is ${priceText} rupees on ${lp.platform}.${histPart} Check the comparison table on screen for details.`;
    }
    return `I checked platforms for ${output.query}, but live pricing could not be verified. Check the comparison card on screen to open the official store pages.`;
  }
  if (
    (name === "searchAmazonProducts" ||
      name === "searchFlipkartProducts" ||
      name === "searchMyntraProducts" ||
      name === "searchMeeshoProducts") &&
    Array.isArray(output.items)
  ) {
    const firstPriced = output.items.find((it) => typeof it.productPrice === "number");
    if (firstPriced) {
      return `On ${firstPriced.platform}, ${firstPriced.productName} is listed at ${firstPriced.productPrice} rupees.`;
    }
    return output.message || `Check ${output.source || "the store"} page for live prices.`;
  }
  if (name === "getPriceHistory" && output.query) {
    if (output.hasHistory) {
      return `Recorded price history for ${output.query}: previously ${output.previousPrice} ${output.currency || "INR"}, currently ${output.currentPrice} ${output.currency || "INR"}.`;
    }
    return output.note || `No multi-point historical price trend recorded yet for ${output.query}.`;
  }
  if ((name === "searchMovies" || name === "searchTheatres") && Array.isArray(output.movies || output.theatres)) {
    const count = (output.movies || output.theatres).length;
    return count > 0
      ? `I found ${count} options for ${output.city} on ${output.dateReadable || "your selected date"}. Please check the cards on screen.`
      : output.note || output.message || "I could not find verified listings right now; you can open the official provider page.";
  }
  if (name === "searchChennaiSuburbanTrains") {
    if (!output.success) {
      return output.message || "Please specify valid Chennai suburban or MRTS stations.";
    }
    return formatChennaiSuburbanChatReply(output);
  }
  if (name === "getChennaiTrainRoute") {
    if (!output.success) {
      return output.message || "Could not find that Chennai suburban train number.";
    }
    const stopList = (output.stations || [])
      .map((s) => `${s.stationName} (${s.departureTime || s.arrivalTime || ""})`)
      .join(" to ");
    return `Train ${output.trainNumber} (${output.trainName}) from ${output.originStation} to ${output.destinationStation} stops at ${output.stopCount} stations: ${stopList}. Source: ${output.source}.`;
  }
  if (name === "searchTrains" && Array.isArray(output.trains)) {
    return output.trains.length > 0
      ? `I found ${output.trains.length} trains between ${output.fromStation || output.source} and ${output.toStation || output.destination}. Please check the cards on screen.`
      : output.note || "Open IRCTC to view live trains and seat availability.";
  }
  if (name === "searchBuses" && Array.isArray(output.buses)) {
    return output.buses.length > 0
      ? `I found ${output.buses.length} bus options from ${output.fromCity} to ${output.toCity}. Please check the cards on screen.`
      : output.note || "Open redBus to view live operators and seat layouts.";
  }
  if ((name === "searchZomatoRestaurants" || name === "compareRestaurantOptions") && Array.isArray(output.restaurants)) {
    return output.restaurants.length > 0
      ? `I found ${output.restaurants.length} restaurant options on Zomato for ${output.location}. Please check the cards on screen.`
      : output.note || "Open Zomato to view live menus and delivery charges.";
  }
  if (name === "getConnectedAccounts") {
    if (output.provider) {
      const p = output.provider;
      return `${p.name} status is ${p.connectionStatus.toLowerCase().replace(/_/g, " ")}, with ${p.dataAccessStatus === "API_ACCESS_AVAILABLE" ? "API access available" : "no backend API access"}.`;
    }
    const connected = (output.providers || [])
      .filter((p) => p.connectionStatus === "LOGIN_COMPLETED")
      .map((p) => p.name);
    return connected.length > 0
      ? `Connected accounts: ${connected.join(", ")}. You can manage connections on the Accounts screen.`
      : "No accounts are connected yet. Open the Accounts screen in LoveBotConnect to sign in via Chrome Custom Tabs.";
  }
  if (name === "getProviderCapabilities") {
    if (output.provider) {
      return `${output.provider.name}: ${output.provider.honestyNote}`;
    }
    return `LoveBotConnect supports 8 platforms across shopping, quick commerce, movies, trains, and buses. Open the Accounts screen to view live API vs login-only support.`;
  }
  if (name === "executeDeviceAction" && output.ok && output.deviceAction) {
    return `Executing ${output.deviceAction.type.replace(/_/g, " ")} on your phone.`;
  }
  if (name === "searchLocalPlaces") {
    const places = output.results || [];
    if (places.length > 0) {
      const top = places.slice(0, 3).map((p) => p.structured_fields?.business_name || p.title).join(", ");
      return `Found ${places.length} places${output.location ? ` near ${output.location}` : ""}: ${top}.`;
    }
    return output.message || "No local places matched that search.";
  }
  if (name === "searchNews") {
    const articles = output.articles || [];
    if (articles.length > 0) {
      return articles
        .slice(0, 3)
        .map((a) => `${a.structured_fields?.headline || a.title} (${a.structured_fields?.publisher || "News"})`)
        .join(". ");
    }
    return output.message || "No news articles found.";
  }
  if (name === "searchYouTube") {
    const videos = output.videos || [];
    if (videos.length > 0) {
      return videos
        .slice(0, 3)
        .map((v) => `${v.structured_fields?.title || v.title} by ${v.structured_fields?.channel_name || "YouTube"}`)
        .join(". ");
    }
    return output.message || "No YouTube videos found.";
  }
  if (name === "researchWithGemini" || name === "getAiSearchAnswers") {
    const answers = output.answers || [];
    if (answers.length > 0) {
      return answers[0].description || answers[0].title || "Research completed.";
    }
    return output.note || output.message || "Research completed.";
  }
  if (name === "searchQuickCommerce" || name === "openSelectedBus") {
    return output.message || "";
  }
  if (name === "searchProductPrices") {
    const items = Array.isArray(output.items) ? output.items : [];
    if (items.length > 0) {
      const lowest = output.richPayload?.priceComparison?.lowestVerifiedPrice || null;
      const lead = lowest
        ? `${lowest.productName} at ${lowest.productPrice} rupees on ${lowest.platform}`
        : `${items[0].productName} at ${items[0].productPrice} rupees on ${items[0].platform}`;
      const counting = output.hasMore ? "at least " : "";
      return `I found ${counting}${items.length} live exact match${items.length === 1 ? "" : "es"} for ${output.query}. Lowest: ${lead}. Check the comparison card for images, discounts and direct product links.`;
    }
    return output.message || `No exact live match for ${output.query}.`;
  }
  if (name === "prepareProductPurchase") {
    if (output.ok) {
      const total = output.cartSummary?.totalText ? ` ${output.cartSummary.totalText}.` : "";
      if (output.alreadyInCart) {
        return `${output.added?.name || output.query || "That item"} is already in your ${output.platform} cart.${total} Say Yes to open the official checkout page — payment happens there, not here.`;
      }
      return `Added ${output.added?.name || output.query || "the item"} to your ${output.platform} cart.${total} Say Yes to open the official checkout page — payment happens there, not here.`;
    }
    return output.message || "Nothing was added to the cart.";
  }
  if (name === "confirmProductPurchase") {
    if (output.ok) {
      return `Opening the official ${output.platform} cart. Complete the payment inside ${output.platform}; I never pay and cannot confirm a payment I did not see.`;
    }
    return output.message || "No pending cart confirmation was found.";
  }
  if (name === "getMissingProvidersReport") {
    return `Checked missing provider integrations: ${(output.missingPlatforms || []).map((m) => m.platform).join(", ")}.`;
  }
  return "";
}

function formatChennaiSuburbanChatReply(output) {
  if (!output?.success) {
    return output?.message || "Unable to complete Chennai suburban train search.";
  }
  const dayLabel =
    output.dayType === "SUNDAY"
      ? "Sunday"
      : output.dayType === "SATURDAY"
        ? "Saturday"
        : "Weekday";

  const lines = [
    "CHENNAI SUBURBAN TRAIN SEARCH",
    `From: ${output.origin} (${output.originCode})`,
    `To: ${output.destination} (${output.destinationCode})`,
    `Date: ${output.travelDate}${output.assumedToday ? " (Today, Asia/Kolkata)" : ""}`,
    `Schedule type: ${dayLabel}`
  ];

  if (Array.isArray(output.results) && output.results.length > 0) {
    lines.push(
      `Total matching trains: ${output.totalResults}. Earliest departure: ${output.earliestDeparture}. Latest departure: ${output.latestDeparture}.`
    );
    const shown = output.results.slice(0, 6);
    shown.forEach((t, idx) => {
      const inter =
        Array.isArray(t.intermediateStops) && t.intermediateStops.length > 0
          ? t.intermediateStops.map((s) => s.stationName).join(", ")
          : "Non-stop";
      lines.push(
        `${idx + 1}. Train ${t.trainNumber} (${t.serviceType}): Departure ${t.departureTime}, Arrival ${t.arrivalTime}, Duration ${t.durationText}. Intermediate stations: ${inter}.`
      );
    });
  } else {
    lines.push("No direct scheduled trains found for this route and schedule window.");
    if (Array.isArray(output.interchanges) && output.interchanges.length > 0) {
      lines.push("Interchange journey options:");
      output.interchanges.slice(0, 3).forEach((ic, idx) => {
        lines.push(
          `${idx + 1}. Via ${ic.interchangeStation} (Transfer wait ${ic.transferWaitText}, Total ${ic.totalDurationText}): First train ${ic.firstTrain.trainNumber} (${ic.firstTrain.departureTime} to ${ic.firstTrain.arrivalTime}), Second train ${ic.secondTrain.trainNumber} (${ic.secondTrain.departureTime} to ${ic.secondTrain.arrivalTime}).`
        );
      });
    }
  }

  lines.push(`Timetable effective date: ${output.timetableEffectiveDate}. Source: ${output.source}.`);
  return lines.join("\n");
}

function parseTimeTokenTo24h(raw) {
  const s = String(raw || "").trim();
  const m12 = s.match(/^(\d{1,2})(?:[:.](\d{2}))?\s*(am|pm)$/i);
  if (m12) {
    let h = Number(m12[1]);
    const m = Number(m12[2] || 0);
    const mer = m12[3].toLowerCase();
    if (mer === "pm" && h < 12) h += 12;
    if (mer === "am" && h === 12) h = 0;
    return `${String(h).padStart(2, "0")}:${String(m).padStart(2, "0")}`;
  }
  const m24 = s.match(/^(\d{1,2})[:.](\d{2})$/);
  if (m24) {
    return `${String(Number(m24[1])).padStart(2, "0")}:${m24[2]}`;
  }
  return "";
}

function extractChennaiSuburbanArgs(message, history = []) {
  const s = String(message || "").trim();
  let { originStation, destinationStation } = extractChennaiSuburbanRoutePair(s);

  // Fallback from prior turn in conversation if follow-up omitted route
  if ((!originStation || !destinationStation) && Array.isArray(history)) {
    for (let i = history.length - 1; i >= 0; i--) {
      const turnText = String(history[i]?.content || "");
      const fromMatch = turnText.match(/From:\s*([^(]+?)(?:\s*\([A-Z]+\))?\n/i);
      const toMatch = turnText.match(/To:\s*([^(]+?)(?:\s*\([A-Z]+\))?\n/i);
      if (fromMatch && toMatch) {
        originStation = originStation || fromMatch[1].trim();
        destinationStation = destinationStation || toMatch[1].trim();
        break;
      }
      const histPair = extractChennaiSuburbanRoutePair(turnText);
      if (histPair.originStation && histPair.destinationStation) {
        originStation = originStation || histPair.originStation;
        destinationStation = destinationStation || histPair.destinationStation;
        break;
      }
    }
  }

  // Handle single-station prompt like "trains from Tambaram"
  if (!originStation && !destinationStation) {
    const onlyFrom = s.match(/\bfrom\s+([a-z0-9.\s]{2,32}?)(?:\s+(?:on|tomorrow|today|after|before)|[?!.,]|$)/i);
    if (onlyFrom && resolveChennaiStation(onlyFrom[1].trim()).ok) {
      originStation = onlyFrom[1].trim();
    }
  }

  const dateMatch = s.match(
    /\b(today|tomorrow|day after tomorrow|sunday|monday|tuesday|wednesday|thursday|friday|saturday|\d{4}-\d{2}-\d{2}|\d{1,2}[/-]\d{1,2}[/-]\d{4}|\d{1,2}\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*(?:\s+\d{4})?)\b/i
  );

  let dayType = "AUTO";
  if (/\bweekday\b/i.test(s)) dayType = "WEEKDAY";
  else if (/\bsaturday\b/i.test(s) && !dateMatch) dayType = "SATURDAY";
  else if (/\bsunday\b/i.test(s) && !dateMatch) dayType = "SUNDAY";

  let departureAfter = "";
  let departureBefore = "";
  const betweenTimes = s.match(
    /\bbetween\s+(\d{1,2}(?:[:.]\d{2})?\s*(?:am|pm)?)\s+and\s+(\d{1,2}(?:[:.]\d{2})?\s*(?:am|pm)?)\b/i
  );
  if (betweenTimes) {
    departureAfter = parseTimeTokenTo24h(betweenTimes[1]);
    departureBefore = parseTimeTokenTo24h(betweenTimes[2]);
  } else {
    const afterMatch = s.match(/\b(?:after|from|post)\s+(\d{1,2}(?:[:.]\d{2})?\s*(?:am|pm)|\d{1,2}[:.]\d{2})\b/i);
    const beforeMatch = s.match(/\b(?:before|until|till|by)\s+(\d{1,2}(?:[:.]\d{2})?\s*(?:am|pm)|\d{1,2}[:.]\d{2})\b/i);
    if (afterMatch) departureAfter = parseTimeTokenTo24h(afterMatch[1]);
    if (beforeMatch) departureBefore = parseTimeTokenTo24h(beforeMatch[1]);
    if (!departureAfter && !departureBefore) {
      if (/\bmorning\b/i.test(s)) {
        departureAfter = "04:00";
        departureBefore = "11:59";
      } else if (/\bevening\b/i.test(s)) {
        departureAfter = "16:00";
        departureBefore = "23:59";
      } else if (/\bafternoon\b/i.test(s)) {
        departureAfter = "12:00";
        departureBefore = "16:30";
      }
    }
  }

  return {
    originStation,
    destinationStation,
    ...(dateMatch?.[1] ? { travelDate: dateMatch[1] } : {}),
    dayType,
    ...(departureAfter ? { departureAfter } : {}),
    ...(departureBefore ? { departureBefore } : {}),
    includeIntermediateStops: true,
    includeAllServices: true,
    maxResults: /\bfirst\s+(?:scheduled\s+)?train\b/i.test(s) ? 5 : 100
  };
}

function formatToolOutputsFallback(executedToolOutputs = [], userMessage = "") {
  const pieces = [];
  for (const entry of executedToolOutputs) {
    const formatted =
      entry.name === "getCurrentDateTime"
        ? formatDateTimeReply(entry.output, userMessage)
        : formatLifestyleOrSearchToolOutput(entry.name, entry.output);
    if (formatted) pieces.push(formatted);
  }
  return pieces.join(" ").trim();
}

async function tryExecuteDeterministicDirect({
  message,
  history,
  matchedBasicPreview,
  basicTools,
  advancedTools
}) {
  const byBasicName = new Map(basicTools.map((t) => [t.name, t]));
  const byAdvName = new Map(advancedTools.map((t) => [t.name, t]));
  const hasTier2Extra = hasUnmatchedTier2Clause(message, basicTools);

  if (matchedBasicPreview.length === 1 && !hasTier2Extra) {
    const toolName = matchedBasicPreview[0].name;
    const tool = byBasicName.get(toolName);
    if (!tool) return null;

    if (toolName === "getCurrentDateTime") {
      const args = extractCityForDateTime(message);
      const output = await tool.function(args);
      const reply = stripMarkdownForVoice(formatDateTimeReply(output, message));
      return {
        reply,
        rawReply: reply,
        routeInfo: { tier: "DIRECT_EXECUTION", toolNames: ["getCurrentDateTime"], trimCacheHit: false, directExecution: true },
        executedTools: [{ name: "getCurrentDateTime", ok: output?.ok !== false }]
      };
    }

    if (toolName === "getWeather" && !/\b(?:compare|versus|vs\.?|or\s+carry|wear)\b/i.test(message)) {
      const args = extractWeatherArgs(message, history);
      const output = await tool.function(args);
      const reply = stripMarkdownForVoice(formatWeatherReply(output));
      return {
        reply,
        rawReply: reply,
        routeInfo: { tier: "DIRECT_EXECUTION", toolNames: ["getWeather"], trimCacheHit: false, directExecution: true },
        executedTools: [{ name: "getWeather", ok: output?.ok !== false }]
      };
    }

    if (toolName === "getGoldPrice" && !COMPLEX_OR_REASONING_GUARD.test(message)) {
      const args = extractGoldArgs(message);
      const output = await tool.function(args);
      const reply = stripMarkdownForVoice(formatGoldReply(output));
      return {
        reply,
        rawReply: reply,
        routeInfo: { tier: "DIRECT_EXECUTION", toolNames: ["getGoldPrice"], trimCacheHit: false, directExecution: true },
        executedTools: [{ name: "getGoldPrice", ok: output?.ok !== false }]
      };
    }

    if (toolName === "getStockQuote" && !/\b(?:compare|versus|vs\.?|analyze|analyse|analysis|why)\b/i.test(message)) {
      const query = extractStockQuery(message);
      const output = await tool.function({ query });
      const reply = stripMarkdownForVoice(formatStockReply(output));
      return {
        reply,
        rawReply: reply,
        routeInfo: { tier: "DIRECT_EXECUTION", toolNames: ["getStockQuote"], trimCacheHit: false, directExecution: true },
        executedTools: [{ name: "getStockQuote", ok: output?.ok !== false }]
      };
    }
  }

  // Deterministic managePreferences (view, delete, clear) when single-intent
  if (matchedBasicPreview.length === 0 && !hasTier2Extra) {
    const prefArgs = extractManagePreferencesDirectArgs(message);
    const prefTool = byAdvName.get("managePreferences");
    if (prefArgs && prefTool) {
      const output = await prefTool.function(prefArgs);
      const reply = stripMarkdownForVoice(formatPreferencesReply(output));
      return {
        reply,
        rawReply: reply,
        routeInfo: { tier: "DIRECT_EXECUTION", toolNames: ["managePreferences"], trimCacheHit: false, directExecution: true },
        executedTools: [{ name: "managePreferences", ok: output?.ok !== false }]
      };
    }

    // Deterministic Chennai Suburban & MRTS scheduled train lookup (0 AI calls, verified data only)
    if (isChennaiSuburbanTrainQuery(message, history)) {
      // Explicit timetable refresh must reach refreshChennaiSuburbanTimetable
      // through normal tool routing, not the deterministic search shortcut.
      if (/\brefresh\b/i.test(message) && /\btimetable\b/i.test(message)) return null;
      const trainNumMatch = message.match(CHENNAI_SUBURBAN_TRAIN_NUMBER_PATTERN);
      const suburbanTool = byAdvName.get("searchChennaiSuburbanTrains");
      const routeTool = byAdvName.get("getChennaiTrainRoute");
      const args = extractChennaiSuburbanArgs(message, history);

      if (
        trainNumMatch &&
        routeTool &&
        (!args.originStation || !args.destinationStation) &&
        /\b(?:route|stops?|stations?|schedule)\b/i.test(message)
      ) {
        const output = await routeTool.function({ trainNumber: trainNumMatch[1] });
        const reply = formatLifestyleOrSearchToolOutput("getChennaiTrainRoute", output);
        const richPayload = extractRichPayloadFromToolOutputs([{ name: "getChennaiTrainRoute", output }]);
        return {
          reply,
          rawReply: reply,
          routeInfo: { tier: "DIRECT_EXECUTION", toolNames: ["getChennaiTrainRoute"], trimCacheHit: false, directExecution: true },
          executedTools: [{ name: "getChennaiTrainRoute", ok: output?.ok !== false }],
          ...(richPayload ? { richPayload } : {})
        };
      }

      if (suburbanTool) {
        const output = await suburbanTool.function(args);
        const reply = formatChennaiSuburbanChatReply(output);
        const richPayload = extractRichPayloadFromToolOutputs([{ name: "searchChennaiSuburbanTrains", output }]);
        return {
          reply,
          rawReply: reply,
          routeInfo: { tier: "DIRECT_EXECUTION", toolNames: ["searchChennaiSuburbanTrains"], trimCacheHit: false, directExecution: true },
          executedTools: [{ name: "searchChennaiSuburbanTrains", ok: output?.ok !== false }],
          ...(richPayload ? { richPayload } : {})
        };
      }
    }
  }

  return null;
}

export function buildFallbackToolArgs(toolName, message) {
  const lower = String(message || "").toLowerCase();
  if (toolName === "getCurrentDateTime") return extractCityForDateTime(message);
  if (toolName === "getWeather") return extractWeatherArgs(message);
  if (toolName === "getGoldPrice") return extractGoldArgs(message);
  if (toolName === "getStockQuote" || toolName === "analyzeStock") return { query: extractStockQuery(message) };
  if (toolName === "recommendMeals") {
    return {
      mealType: inferMealTypeFromText(message),
      budget: /\bbudget|cheap|affordable\b/.test(lower) ? "budget-friendly" : ""
    };
  }
  if (toolName === "searchRecipes") {
    return { dishOrGoal: message.slice(0, 80), mealType: inferMealTypeFromText(message) };
  }
  if (toolName === "suggestDressColors") {
    const occasion = /\boffice|work|formal\b/.test(lower)
      ? "office"
      : /\bwedding|festive\b/.test(lower)
        ? "wedding"
        : /\bparty|evening\b/.test(lower)
          ? "party"
          : /\bcollege\b/.test(lower)
            ? "college"
            : "";
    return { occasion };
  }
  if (toolName === "recommendOutfit") {
    const occasion = /\boffice|work|formal\b/.test(lower)
      ? "office"
      : /\bwedding|festive\b/.test(lower)
        ? "wedding"
        : /\bparty|evening\b/.test(lower)
          ? "party"
          : /\bcollege\b/.test(lower)
            ? "college"
            : "";
    const gender = /\bmen'?s|for\s+men\b/.test(lower) ? "men" : /\bwomen'?s|for\s+women\b/.test(lower) ? "women" : "";
    return { occasion, ...(gender ? { gender } : {}) };
  }
  if (toolName === "recommendCosmetics") {
    const cat = /\bsunscreen|spf\b/.test(lower)
      ? "sunscreen"
      : /\bmoisturi[sz]er\b/.test(lower)
        ? "moisturizer"
        : /\bshampoo|conditioner\b/.test(lower)
          ? "shampoo_conditioner"
          : /\bserum\b/.test(lower)
            ? "serum"
            : /\bface\s*wash|cleanser\b/.test(lower)
              ? "face_wash"
              : "skincare";
    return { category: cat };
  }
  if (toolName === "compareProducts") {
    const cmpMatch = message.match(/\bcompare\s+(.+?)\s+(?:and|vs\.?|versus|with)\s+(.+?)(?:\s+for\s+|[?!.]|$)/i);
    const products = cmpMatch ? [cmpMatch[1].trim(), cmpMatch[2].trim()] : [];
    return { products, category: "skincare" };
  }
  if (toolName === "managePreferences") return extractManagePreferencesDirectArgs(message) || { action: "view" };
  if (toolName === "getPublicHolidays") {
    return { country: /\bus|usa|america\b/.test(lower) ? "US" : /\buk|britain\b/.test(lower) ? "UK" : "India" };
  }
  if (toolName === "convertCurrency") {
    const m = message.match(/(\d[\d,.]*)?\s*([a-z$€£₹]{2,15})\s+(?:to|into|in)\s+([a-z$€£₹]{2,15})/i);
    return { amount: m?.[1] ? Number(m[1].replace(/,/g, "")) : 1, from: m?.[2] || "USD", to: m?.[3] || "INR" };
  }
  if (toolName === "getWordDefinition") {
    const m = message.match(/(?:define|definition\s+of|meaning\s+of)\s+["']?([a-z'-]+)/i);
    return { word: m?.[1] || "" };
  }
  if (toolName === "getWikiSummary") return { topic: message.replace(/\b(?:on\s+wikipedia|wikipedia|summary|who\s+is|who\s+was)\b/gi, "").trim() };
  if (toolName === "webSearch") return { query: message.slice(0, 120) };
  if (
    toolName === "compareProductPrices" ||
    toolName === "searchAmazonProducts" ||
    toolName === "searchFlipkartProducts" ||
    toolName === "searchMyntraProducts" ||
    toolName === "searchMeeshoProducts"
  ) {
    const explicitPlatforms = [];
    if (/\bamazon(?:\.in)?\b/i.test(lower)) explicitPlatforms.push("amazon");
    if (/\bflipkart\b/i.test(lower)) explicitPlatforms.push("flipkart");
    if (/\bmyntra\b/i.test(lower)) explicitPlatforms.push("myntra");
    if (/\bmeesho\b/i.test(lower)) explicitPlatforms.push("meesho");

    const cleaned = String(message || "")
      .replace(
        /^(?:please\s+|can\s+you\s+|could\s+you\s+)?(?:compare|find|search(?:\s+for)?|check|get|show(?:\s+me)?|what(?:'s|\s+is)(?:\s+the)?)\s+(?:online\s+)?(?:prices?\s+(?:of|for)\s+)?/i,
        ""
      )
      .replace(/^prices?\s+(?:of|for)\s+/i, "")
      .replace(
        /\b(?:on|in|across)\s+(?:amazon(?:\.in)?|flipkart|myntra|meesho)(?:[,\s]+(?:and|or|vs\.?)\s+(?:amazon(?:\.in)?|flipkart|myntra|meesho))*\b/gi,
        ""
      )
      .replace(/\b(?:lowest|cheapest|best)\s+price(?:s)?(?:\s+(?:for|of))?\b/gi, "")
      .replace(/\bprices?\b\s*$/i, "")
      .replace(/[?!.]+$/g, "")
      .replace(/\s+/g, " ")
      .trim();
    return {
      query: cleaned || String(message || "").trim().slice(0, 120),
      ...(toolName === "compareProductPrices" && explicitPlatforms.length > 0
        ? { platforms: explicitPlatforms }
        : {})
    };
  }
  if (toolName === "getPriceHistory") {
    const cleaned = String(message || "")
      .replace(
        /^(?:please\s+|can\s+you\s+)?(?:show|get|check|find|track)\s+(?:the\s+)?(?:price\s+history|price\s+trend|historical\s+prices?|price)\s*(?:of|for)?\s*/i,
        ""
      )
      .replace(/[?!.]+$/g, "")
      .trim();
    return {
      query: cleaned || String(message || "").trim().slice(0, 120),
      track: /\btrack\b/i.test(lower)
    };
  }
  if (toolName === "searchProductPrices") {
    const explicitPlatforms = [];
    if (/\bblinkit\b/i.test(lower)) explicitPlatforms.push("blinkit");
    if (/\b(?:instamart|swiggy\s+instamart)\b/i.test(lower)) explicitPlatforms.push("instamart");
    if (/\bzepto\b/i.test(lower)) explicitPlatforms.push("zepto");
    if (/\bamazon(?:\.in)?\b/i.test(lower)) explicitPlatforms.push("amazon");
    if (/\bflipkart\b/i.test(lower)) explicitPlatforms.push("flipkart");
    const cleaned = String(message || "")
      .replace(/^(?:please\s+|can\s+you\s+|could\s+you\s+)?(?:tell\s+me\s+)?/i, "")
      .replace(
        /^(?:what(?:'s|\s+is)?\s+the\s+|what(?:'s|\s+is)?\s+)?(?:price|cost|mrp|rate)\s+(?:of|for|on)\s+/i,
        ""
      )
      .replace(/^how\s+much\s+(?:is|does|do|for)\s+/i, "")
      .replace(
        /\b(?:on|in|at|across|from)\s+(?:blinkit|instamart|swiggy(?:\s+instamart)?|zepto|amazon(?:\.in)?|flipkart)\b/gi,
        ""
      )
      .replace(/\bprices?\b\s*$/i, "")
      .replace(/[?!.]+$/g, "")
      .replace(/\s+/g, " ")
      .trim();
    const pincodeMatch = String(message || "").match(/\b(\d{6})\b/);
    return {
      query: cleaned || String(message || "").trim().slice(0, 120),
      ...(explicitPlatforms.length === 1 ? { platform: explicitPlatforms[0] } : {}),
      ...(explicitPlatforms.length > 1 ? { platforms: explicitPlatforms } : {}),
      ...(pincodeMatch ? { pincode: pincodeMatch[1] } : {})
    };
  }
  if (toolName === "confirmProductPurchase") {
    // Reaching this tool means the router saw explicit user confirmation.
    return { confirmed: true };
  }
  if (toolName === "prepareProductPurchase") {
    const platform = /\bblinkit\b/i.test(lower)
      ? "blinkit"
      : /\binstamart\b/i.test(lower)
        ? "instamart"
        : /\bzepto\b/i.test(lower)
          ? "zepto"
          : /\bamazon(?:\.in)?\b/i.test(lower)
            ? "amazon"
            : /\bflipkart\b/i.test(lower)
              ? "flipkart"
              : "";
    const urlMatch = String(message || "").match(/https?:\/\/\S+/);
    const priceMatch = String(message || "").match(
      /\bprice\s*[:=]?\s*(?:₹|rs\.?|inr)?\s*([\d,]+(?:\.\d+)?)/i
    );
    return {
      ...(platform ? { platform } : {}),
      ...(urlMatch ? { url: urlMatch[0] } : {}),
      ...(priceMatch ? { price: Number(priceMatch[1].replace(/,/g, "")) } : {})
    };
  }
  if (toolName === "prepareQuickCommercePurchase") {
    const platform = /\bzepto\b/i.test(lower)
      ? "zepto"
      : /\bblinkit\b/i.test(lower)
        ? "blinkit"
        : /\binstamart\b/i.test(lower)
          ? "swiggy_instamart"
          : "";
    const pincodeMatch = String(message || "").match(/\b(\d{6})\b/);
    const locMatch = String(message || "").match(
      /\b(?:in|at|for|near)\s+([a-z][a-z\s]{2,35}?)(?:\s+(?:pincode|\d{6}|on\s+zepto|on\s+blinkit|on\s+instamart)|[?!.,]|$)/i
    );
    const rawLoc = locMatch?.[1]?.trim() || "";
    // "buy milk in Zepto" captures the platform name as location — discard it.
    const loc = /^(?:zepto|blinkit|swiggy(?:\s+instamart)?|instamart)$/i.test(rawLoc)
      ? extractIndianLocationFromText(message)?.displayLocation || ""
      : rawLoc || extractIndianLocationFromText(message)?.displayLocation || "";
    const cleaned = String(message || "")
      .replace(/^(?:please\s+)?(?:can\s+you\s+)?(?:buy|order|purchase|get\s+me|get|bring)\s+/i, "")
      .replace(/\b(?:in|on|at|from)\s+(?:swiggy\s+instamart|zepto|blinkit|instamart)\b/gi, "")
      .replace(/\b(?:in|at|for|near)\s+\d{6}\b/gi, "")
      .replace(/\b(?:track|and\s+track)\b/gi, "")
      .replace(/[?!.]+$/g, "")
      .replace(/\s+/g, " ")
      .trim();
    return {
      platform,
      query: cleaned || String(message || "").trim().slice(0, 120),
      ...(loc ? { location: loc } : {}),
      ...(pincodeMatch?.[1] ? { pincode: pincodeMatch[1] } : {}),
      track: /\btrack\b/i.test(lower),
      addToCart: /\b(?:buy|order|purchase|add)\b/i.test(lower)
    };
  }
  if (
    toolName === "compareGroceryPrices" ||
    toolName === "searchZeptoProducts" ||
    toolName === "searchBlinkitProducts" ||
    toolName === "searchInstamartProducts"
  ) {
    const pincodeMatch = String(message || "").match(/\b(\d{6})\b/);
    const locMatch = String(message || "").match(
      /\b(?:in|at|for|near)\s+([a-z][a-z\s]{2,35}?)(?:\s+(?:pincode|\d{6}|on\s+zepto|on\s+blinkit|on\s+instamart)|[?!.,]|$)/i
    );
    const loc = locMatch?.[1]?.trim() || extractIndianLocationFromText(message)?.displayLocation || "";
    const cleaned = String(message || "")
      .replace(
        /^(?:please\s+|can\s+you\s+)?(?:compare|find|search(?:\s+for)?|check|get)\s+(?:prices?\s+(?:of|for)\s+)?/i,
        ""
      )
      .replace(/\b(?:on|across)\s+(?:zepto|blinkit|swiggy\s+instamart|instamart)(?:[,\s]+(?:and\s+)?(?:zepto|blinkit|swiggy\s+instamart|instamart))*\b/gi, "")
      .replace(/\b(?:in|at|for|near)\s+\d{6}\b/gi, "")
      .replace(/[?!.]+$/g, "")
      .replace(/\s+/g, " ")
      .trim();
    return {
      query: cleaned || String(message || "").trim().slice(0, 120),
      ...(loc ? { location: loc } : {}),
      ...(pincodeMatch?.[1] ? { pincode: pincodeMatch[1] } : {})
    };
  }
  if (toolName === "listMyBookings" || toolName === "cancelBooking") {
    const lowerMsg = String(message || "").toLowerCase();
    const platform = /redbus|\bbus\b/.test(lowerMsg)
      ? "redbus"
      : /amazon/.test(lowerMsg)
        ? "amazon"
        : /flipkart/.test(lowerMsg)
          ? "flipkart"
          : /irctc|\btrain\b/.test(lowerMsg)
            ? "irctc"
            : "";
    const refMatch = String(message || "").match(
      /\b(?:order|booking|pnr|ticket)(?:\s*(?:id|no|number|ref(?:erence)?))?\s*[:#]?\s*([A-Za-z0-9][A-Za-z0-9-]{5,})\b/i
    );
    const confirmed =
      toolName === "cancelBooking" &&
      /\bcancel/i.test(lowerMsg) &&
      /\b(confirm|yes|go ahead|proceed)\b/i.test(lowerMsg);
    return {
      ...(platform ? { platform } : {}),
      ...(refMatch ? { bookingRef: refMatch[1] } : {}),
      ...(toolName === "cancelBooking" ? { confirmed } : {})
    };
  }
  if (toolName === "getProductReviews" || toolName === "buyShoppingProduct") {
    const urlMatch = String(message || "").match(/https?:\/\/\S+/i);
    const platform = /flipkart/i.test(lower)
      ? "flipkart"
      : /amazon/i.test(lower)
        ? "amazon"
        : "";
    const cleaned = String(message || "")
      .replace(/https?:\/\/\S+/i, "")
      .replace(/\b(reviews?|ratings?|pros|cons|amazon|flipkart)\b/gi, " ")
      .replace(/\s+/g, " ")
      .trim();
    return {
      ...(platform ? { platform } : {}),
      ...(urlMatch ? { url: urlMatch[0].replace(/[?!.]+$/, "") } : {}),
      ...(cleaned ? { query: cleaned } : {})
    };
  }
  if (
    toolName === "getMovieSeatAvailability" ||
    toolName === "validateMovieSeatSelection" ||
    toolName === "getMovieShowtimes"
  ) {
    // App sends: "Check seats for show <showId> at <time>"; District
    // showIds encode district|<time>|<movie>|<theatreUrl>.
    const districtMatch = String(message || "").match(
      /district\|(\d{1,2}:\d{2}\s*(?:AM|PM))\|([^|]+)\|(https?:\/\/\S+)/i
    );
    const timeMatch = String(message || "").match(/\b(\d{1,2}:\d{2}\s*(?:AM|PM))\b/i);
    const showMatch = String(message || "").match(/\bshow\s+(district\|\S+|\S+)/i);
    return {
      ...(districtMatch
        ? {
            showId: `district|${districtMatch[1]}|${districtMatch[2].trim()}|${districtMatch[3]}`,
            showtime: districtMatch[1],
            movieName: districtMatch[2].trim(),
            bookingUrl: districtMatch[3],
            theatreUrl: districtMatch[3]
          }
        : {}),
      ...(!districtMatch && showMatch ? { showId: showMatch[1] } : {}),
      ...(!districtMatch && timeMatch ? { showtime: timeMatch[1] } : {})
    };
  }
  if (
    toolName === "searchMovies" ||
    toolName === "searchTheatres" ||
    toolName === "listMovieTheatresAndShowtimes"
  ) {
    const city = extractIndianLocationFromText(message)?.displayLocation ||
      String(message || "").match(/\b(?:in|at)\s+([A-Za-z][A-Za-z\s]{2,25})(?:\b|$)/i)?.[1]?.trim() ||
      "";
    const dateMatch = String(message || "").match(
      /\b(today|tomorrow|\d{4}-\d{2}-\d{2}|\d{1,2}\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*)\b/i
    );
    const chainMatch = String(message || "").match(/\b(pvr|inox|imax|cinepolis|ags|sathyam)\b/i);
    const movieMatch = String(message || "").match(
      /(?:for|watch|see)\s+([A-Za-z][A-Za-z0-9\s]{1,30}?)(?:\s+(?:at|in|today|tomorrow|tonight)\b|[?!.,]|$)/i
    );
    return {
      ...(movieMatch?.[1] ? { movieName: movieMatch[1].trim() } : {}),
      ...(city ? { city } : {}),
      ...(dateMatch?.[1] ? { date: dateMatch[1] } : {}),
      ...(chainMatch?.[1] ? { theatreChain: chainMatch[1].toUpperCase() } : {})
    };
  }
  if (toolName === "searchChennaiSuburbanTrains") {
    return extractChennaiSuburbanArgs(message);
  }
  if (toolName === "getChennaiTrainRoute") {
    const m = String(message || "").match(CHENNAI_SUBURBAN_TRAIN_NUMBER_PATTERN);
    return { trainNumber: m?.[1] || "" };
  }
  if (toolName === "searchTrains") {
    const routeMatch = String(message || "").match(
      /\b(?:from|between)\s+([a-z][a-z\s]{1,28}?)\s+(?:to|and)\s+([a-z][a-z\s]{1,28}?)(?:\s+(?:on|for|tomorrow|today|tonight|\d)|[?!.,]|$)/i
    );
    const dateMatch = String(message || "").match(
      /\b(today|tomorrow|tonight|\d{4}-\d{2}-\d{2}|\d{1,2}\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*)\b/i
    );
    const classMatch = String(message || "").match(/\b(1A|2A|3A|3E|SL|CC|EC)\b/i);
    return {
      ...(routeMatch?.[1] ? { source: routeMatch[1].trim() } : {}),
      ...(routeMatch?.[2] ? { destination: routeMatch[2].trim() } : {}),
      ...(dateMatch?.[1] ? { date: dateMatch[1] } : {}),
      ...(classMatch?.[1] ? { travelClass: classMatch[1].toUpperCase() } : {})
    };
  }
  if (toolName === "getBusSeatLayout" || toolName === "getBusSeatAvailability") {
    const routeMatch = String(message || "").match(
      /\b(?:from|between)\s+([a-z][a-z\s]{1,28}?)\s+(?:to|and)\s+([a-z][a-z\s]{1,28}?)(?:\s+(?:on|for|tomorrow|today|tonight|under|morning|afternoon|evening|night|\d)|[?!.,]|$)/i
    );
    const operatorMatch =
      String(message || "").match(
        /\b([A-Z][A-Za-z0-9]*(?:\s+[A-Z][A-Za-z0-9]*)*\s+(?:Travels?|Roadlines|Transport|Tours))\b/
      ) ||
      String(message || "").match(
        /\b(?:for|of)\s+([A-Za-z][A-Za-z\s&-]{2,30}?)\s+(?:bus|travels?)\b/i
      );
    const dateMatch = String(message || "").match(
      /\b(today|tomorrow|tonight|\d{4}-\d{2}-\d{2}|\d{1,2}\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*)\b/i
    );
    const tripMatch = String(message || "").match(/\b(\d{6,})\b/);
    const operatorName = operatorMatch?.[1]
      ? operatorMatch[1].trim().replace(/^(?:select|show|view|open|get|book)\s+/i, "")
      : "";
    return {
      ...(operatorName ? { operator: operatorName } : {}),
      ...(routeMatch?.[1] ? { fromCity: routeMatch[1].trim() } : {}),
      ...(routeMatch?.[2] ? { toCity: routeMatch[2].trim() } : {}),
      ...(dateMatch?.[1] ? { date: dateMatch[1] } : {}),
      ...(tripMatch?.[1] ? { tripId: tripMatch[1] } : {})
    };
  }
  if (toolName === "searchBuses") {
    const routeMatch = String(message || "").match(
      /\b(?:from|between)\s+([a-z][a-z\s]{1,28}?)\s+(?:to|and)\s+([a-z][a-z\s]{1,28}?)(?:\s+(?:on|for|tomorrow|today|tonight|under|morning|afternoon|evening|night|\d)|[?!.,]|$)/i
    );
    const dateMatch = String(message || "").match(
      /\b(today|tomorrow|tonight|\d{4}-\d{2}-\d{2}|\d{1,2}\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*)\b/i
    );
    const typeMatch = String(message || "").match(/\b(ac\s+sleeper|non[- ]ac\s+sleeper|sleeper|seater|ac)\b/i);
    const windowMatch = String(message || "").match(/\b(morning|afternoon|evening|night|late)\b/i);
    const priceMatch = String(message || "").match(/\bunder\s*(?:₹|rs\.?|inr)?\s*(\d{3,5})\b/i);
    return {
      ...(routeMatch?.[1] ? { fromCity: routeMatch[1].trim() } : {}),
      ...(routeMatch?.[2] ? { toCity: routeMatch[2].trim() } : {}),
      ...(dateMatch?.[1] ? { date: dateMatch[1] } : {}),
      ...(typeMatch?.[1] ? { busType: typeMatch[1] } : {}),
      ...(windowMatch?.[1] ? { departureWindow: windowMatch[1].toLowerCase() } : {}),
      ...(priceMatch?.[1] ? { maxPrice: Number(priceMatch[1]) } : {})
    };
  }
  if (toolName === "searchZomatoRestaurants") {
    const loc = extractIndianLocationFromText(message)?.displayLocation ||
      String(message || "").match(/\b(?:in|near|at)\s+([a-z][a-z\s]{2,30})(?:[?!.,]|$)/i)?.[1]?.trim() ||
      "";
    const cleaned = String(message || "")
      .replace(/^(?:please\s+|can\s+you\s+)?(?:find|search(?:\s+for)?|show)\s+/i, "")
      .replace(/\b(?:on\s+zomato)\b/gi, "")
      .replace(/\b(?:in|near|at)\s+[a-z][a-z\s]{2,30}$/i, "")
      .trim();
    return {
      ...(cleaned ? { query: cleaned } : {}),
      ...(loc ? { location: loc } : {})
    };
  }
  if (toolName === "getConnectedAccounts" || toolName === "getProviderCapabilities") {
    const providerMatch = lower.match(/\b(amazon|flipkart|blinkit|zepto|instamart|bookmyshow|irctc|redbus)\b/);
    return providerMatch?.[1] ? { provider: providerMatch[1] } : {};
  }
  if (toolName === "searchLocalPlaces") {
    const ent = extractUnifiedEntities(message);
    return { query: ent.query, ...(ent.location ? { location: ent.location } : {}) };
  }
  if (toolName === "searchNews" || toolName === "searchYouTube" || toolName === "researchWithGemini" || toolName === "getAiSearchAnswers") {
    return { query: String(message || "").trim().slice(0, 200) };
  }
  if (toolName === "searchQuickCommerce") {
    const plat = /\bblinkit\b/.test(lower) ? "blinkit" : /\bzepto\b/.test(lower) ? "zepto" : "swiggy_instamart";
    const ent = extractUnifiedEntities(message);
    return { platform: plat, query: ent.query, ...(ent.location ? { location: ent.location } : {}) };
  }
  if (toolName === "openSelectedBus") {
    const tripMatch = String(message || "").match(/\btrip\s*(?:id)?\s*[:#]?\s*([a-z0-9_-]{3,40})\b/i);
    return { provider: "redBus", tripId: tripMatch?.[1] || "" };
  }
  return {};
}

async function executeQuotaFallback({
  effectiveMessage,
  history,
  executedToolOutputs,
  basicTools,
  advancedTools,
  routeInfo
}) {
  // 1. If tools already executed before final AI synthesis failed with 4006, use their real outputs
  if (executedToolOutputs.length > 0) {
    const formatted = stripMarkdownForVoice(
      formatToolOutputsFallback(executedToolOutputs, effectiveMessage)
    );
    const deviceActions = executedToolOutputs
      .filter((e) => e.name === "executeDeviceAction" && e.output?.ok && e.output?.deviceAction)
      .map((e) => e.output.deviceAction);

    const finalReply =
      formatted ||
      "My AI neuron quota is temporarily exhausted right now, and I could not complete the final summary. Please try again after the daily limit resets.";

    const richPayload = extractRichPayloadFromToolOutputs(executedToolOutputs);
    const alignedFallbackReply = alignSpokenReplyWithRichPayload(finalReply, richPayload);

    return {
      reply: alignedFallbackReply,
      rawReply: alignedFallbackReply,
      routeInfo: {
        ...(routeInfo || { tier: "QUOTA_FALLBACK", toolNames: [] }),
        isQuotaFallback: true
      },
      executedTools: executedToolOutputs.map((entry) => ({
        name: entry.name,
        ok: entry.output?.ok !== false,
        incomplete: entry.output?.liveSearchStatus === "failed"
      })),
      ...(richPayload ? { richPayload } : {}),
      ...(deviceActions.length > 0 ? { deviceAction: deviceActions[0], deviceActions } : {})
    };
  }

  // 2. Try matching deterministic / regional / lifestyle tools directly in JS without calling AI again
  const matchedBasic = matchBasicTools(effectiveMessage, basicTools);
  const matchedAdvanced = matchDirectAdvancedTools(effectiveMessage, advancedTools, history, {
    includesCurrentUser: false
  });
  const candidateTools = [...matchedBasic, ...matchedAdvanced].filter(
    (t) => t.name !== "fetchWebpage" // avoid unguided webpage parsing without AI
  );

  const fallbackExecuted = [];
  for (const tool of candidateTools.slice(0, 2)) {
    const args = buildFallbackToolArgs(tool.name, effectiveMessage);
    const output = await tool.function(args);
    fallbackExecuted.push({ name: tool.name, args, output });
  }

  if (fallbackExecuted.length > 0) {
    const formatted = stripMarkdownForVoice(
      formatToolOutputsFallback(fallbackExecuted, effectiveMessage)
    );
    const richPayload = extractRichPayloadFromToolOutputs(fallbackExecuted);
    const alignedFallbackReply = alignSpokenReplyWithRichPayload(formatted, richPayload);
    if (alignedFallbackReply) {
      return {
        reply: alignedFallbackReply,
        rawReply: alignedFallbackReply,
        routeInfo: {
          tier: "QUOTA_FALLBACK",
          toolNames: fallbackExecuted.map((e) => e.name),
          trimCacheHit: false,
          isQuotaFallback: true
        },
        executedTools: fallbackExecuted.map((e) => ({
          name: e.name,
          ok: e.output?.ok !== false,
          incomplete: e.output?.liveSearchStatus === "failed"
        })),
        ...(richPayload ? { richPayload } : {})
      };
    }
  }

  // 3. No deterministic fallback possible without AI reasoning -> honest exhaustion message
  const exhaustedReply =
    "My Cloudflare AI neuron usage is temporarily exhausted right now, so I cannot answer open-ended AI questions until the daily limit resets. I can still help with live time, weather, gold rates, stock prices, public holidays, saved preferences, and regional meal or outfit ideas.";

  return {
    reply: exhaustedReply,
    rawReply: exhaustedReply,
    routeInfo: {
      tier: "QUOTA_FALLBACK",
      toolNames: [],
      trimCacheHit: false,
      isQuotaFallback: true
    },
    executedTools: []
  };
}

export async function runHybridRouter({
  message,
  history = [],
  memory = "",
  profileId = "default",
  personality = "",
  botName = "",
  userNickname = "",
  language = "English (US)",
  languageTag = "",
  preferenceStore = null,
  prefetchedPrefs = null,
  prefetchedFoodLocStatus = null,
  AI,
  model = DEFAULT_MODEL,
  basicTools,
  advancedTools,
  nowProvider = () => new Date(),
  runWithToolsFn = runWithTools,
  autoTrimToolsFn = autoTrimTools,
  cache = null,
  waitUntil = null,
  onTextDelta = null
}) {
  const activePreferenceStore = preferenceStore || createPreferenceStore({ nowProvider });
  const safeHistory = sanitizeConversationHistory(history);
  const langInfo = resolveLanguageConfig(languageTag || language);
  const languageInstruction = buildLanguageInstruction(langInfo);

  // Mandatory Indian State/City Food Location Gate + 28-Day Expiry Enforcement
  const explicitFoodLocation = extractIndianLocationFromText(message);
  const isFoodReq = isFoodRecommendationRequest(message);
  const pendingFromHistory = isPendingFoodLocationInHistory(safeHistory);
  const pendingStored = await activePreferenceStore.getPendingFoodPrompt(profileId);
  const standaloneLocationCandidate = parseIndianLocation(message);
  const isReplyToFoodLocationPrompt =
    Boolean(standaloneLocationCandidate || explicitFoodLocation) &&
    (pendingFromHistory || Boolean(pendingStored));

  let effectiveMessage = message;
  let updatedFoodLocation = null;
  const matchedBasicPreview = matchBasicTools(message, basicTools);
  const hasNonFoodBasicIntent = matchedBasicPreview.length > 0;

  if (isFoodReq || isReplyToFoodLocationPrompt) {
    const chosenLoc = standaloneLocationCandidate || explicitFoodLocation;
    if (chosenLoc) {
      const savedLoc = await activePreferenceStore.setFoodLocation(profileId, chosenLoc);
      updatedFoodLocation = savedLoc;
      await activePreferenceStore.clearPendingFoodPrompt(profileId);
      if (!isFoodReq && savedLoc) {
        const priorMealMsg =
          findPriorFoodPromptInHistory(safeHistory) || pendingStored?.originalMessage || "";
        const mealType = inferMealTypeFromText(priorMealMsg);
        const mealLabel =
          mealType === "weekly_plan"
            ? "a weekly meal plan"
            : mealType === "daily_plan"
              ? "a daily meal plan"
              : mealType === "meal"
                ? "popular meal options"
                : `${mealType} dishes`;
        effectiveMessage = `The user is in ${savedLoc.displayLocation}. Recommend popular ${savedLoc.displayLocation} ${mealLabel} right now without asking for location again.`;
      }
    } else if (isFoodReq) {
      const foodLocStatus =
        prefetchedFoodLocStatus || (await activePreferenceStore.getFoodLocation(profileId));
      if (!foodLocStatus.valid) {
        await activePreferenceStore.setPendingFoodPrompt(profileId, {
          mealType: inferMealTypeFromText(message),
          originalMessage: message
        });
        if (!hasNonFoodBasicIntent) {
          return {
            reply: FOOD_LOCATION_REQUIRED_REPLY,
            rawReply: FOOD_LOCATION_REQUIRED_REPLY,
            routeInfo: {
              tier: "FOOD_LOCATION_GATE",
              toolNames: [],
              trimCacheHit: false,
              locationExpired: Boolean(foodLocStatus.expired)
            },
            executedTools: [],
            streamedText: false
          };
        }
      }
    }
  } else if (pendingStored && !isReplyToFoodLocationPrompt) {
    // User moved on to an unrelated topic
    await activePreferenceStore.clearPendingFoodPrompt(profileId);
  }

  let streamedAnyText = false;
  const emitDelta = async (chunk) => {
    if (!chunk || typeof onTextDelta !== "function") return;
    streamedAnyText = true;
    await onTextDelta(chunk);
  };

  // Optimization 3A: Direct execution for deterministic single-intent requests (0 Gemma calls for English; localized fast-path for non-English)
  if (!isFoodReq && !isReplyToFoodLocationPrompt) {
    const directResult = await tryExecuteDeterministicDirect({
      message: effectiveMessage,
      history: safeHistory,
      matchedBasicPreview,
      basicTools,
      advancedTools
    });
    if (directResult) {
      if (!langInfo.isEnglish && AI && (typeof AI.runStream === "function" || typeof AI.run === "function")) {
        try {
          const translateMessages = [
            {
              role: "system",
              content: `${languageInstruction} Deliver the verified answer concisely for text-to-speech with no markdown, keeping all numbers and facts exact.`
            },
            {
              role: "user",
              content: `User asked: "${effectiveMessage}"\nVerified answer: "${directResult.reply}"\nReply naturally in ${langInfo.name}:`
            }
          ];
          const localizedRes =
            typeof onTextDelta === "function" && typeof AI.runStream === "function"
              ? await AI.runStream(model, { messages: translateMessages, forceNoTools: true, max_tokens: 220, temperature: 0.3 }, emitDelta)
              : await AI.run(model, { messages: translateMessages, forceNoTools: true, max_tokens: 220, temperature: 0.3 });
          const localizedText = stripMarkdownForVoice(
            localizedRes?.response ?? localizedRes?.choices?.[0]?.message?.content ?? ""
          );
          if (localizedText) {
            const alignedLocalized = alignSpokenReplyWithRichPayload(localizedText, directResult.richPayload);
            console.log(JSON.stringify({ routerDecision: directResult.routeInfo }));
            return {
              ...directResult,
              reply: alignedLocalized,
              rawReply: localizedText,
              providerInfo: typeof AI?.getProviderInfo === "function" ? AI.getProviderInfo() : null,
              streamedText: streamedAnyText
            };
          }
        } catch {
          // Fall back to deterministic verified reply if localization call fails
        }
      }
      console.log(JSON.stringify({ routerDecision: directResult.routeInfo }));
      return {
        ...directResult,
        streamedText: false
      };
    }
  }

  const executedToolOutputs = [];
  const wrapTool = (tool) => ({
    ...tool,
    function: async (args) => {
      const output = await tool.function(args);
      executedToolOutputs.push({ name: tool.name, args, output });
      return output;
    }
  });

  const wrappedBasic = basicTools.map(wrapTool);
  const wrappedAdvanced = advancedTools.map(wrapTool);
  const allTools = [...wrappedBasic, ...wrappedAdvanced];
  let routeInfo = null;

  const trimFunction = createHybridTrimFunction({
    basicTools: wrappedBasic,
    advancedTools: wrappedAdvanced,
    autoTrimToolsFn,
    cache,
    preferenceStore: activePreferenceStore,
    waitUntil,
    onRouteSelected: (info) => {
      routeInfo = info;
      console.log(JSON.stringify({ routerDecision: info }));
    }
  });

  const [prefs, activeFoodLocStatus] = await Promise.all([
    prefetchedPrefs ? Promise.resolve(prefetchedPrefs) : activePreferenceStore.getPreferences(profileId),
    updatedFoodLocation
      ? Promise.resolve({ valid: true, expired: false, record: updatedFoodLocation })
      : prefetchedFoodLocStatus
        ? Promise.resolve(prefetchedFoodLocStatus)
        : activePreferenceStore.getFoodLocation(profileId)
  ]);

  const todayIso = nowProvider().toISOString().slice(0, 10);
  const safeMemory = typeof memory === "string" ? memory.trim().slice(0, 800) : "";
  const memorySection = safeMemory ? ` User memory: ${safeMemory}.` : "";
  const prefSummary = formatPreferencesSummary(
    prefs,
    activeFoodLocStatus.valid ? activeFoodLocStatus.record : null
  );
  const prefSection = prefSummary ? ` Saved preferences: ${prefSummary}.` : "";

  const systemPrompt = [
    `Today is ${todayIso}.`,
    languageInstruction,
    memorySection.trim(),
    prefSection.trim(),
    buildPersonaInstruction({ personality, botName, userNickname }),
    VOICE_SYSTEM_PROMPT
  ]
    .filter(Boolean)
    .join(" ");

  const messages = [
    { role: "system", content: systemPrompt },
    ...safeHistory,
    { role: "user", content: effectiveMessage }
  ];

  // Optimization 2D: Default concise max_tokens=300; expand only for detailed plans/comparisons/recipes/analysis
  const targetMaxTokens = DETAILED_RESPONSE_PATTERN.test(effectiveMessage)
    ? 650
    : DEFAULT_MAX_TOKENS;

  let lastAiError = null;
  const scopedAi =
    AI && typeof AI.run === "function"
      ? {
          ...AI,
          run: async (targetModel, input = {}) => {
            const isTrimCall =
              Array.isArray(input.tools) &&
              input.tools.some((t) => (t?.name || t?.function?.name) === "chooseTool");
            const resolvedMaxTokens =
              typeof input.max_tokens === "number"
                ? input.max_tokens
                : isTrimCall
                  ? 150
                  : targetMaxTokens;
            const hasTools = Array.isArray(input.tools) && input.tools.length > 0;
            const hasToolResults =
              Array.isArray(input.messages) && input.messages.some((m) => m?.role === "tool");
            const resolvedTemperature =
              typeof input.temperature === "number"
                ? input.temperature
                : resolveResponseTemperature(effectiveMessage, { isTrimCall, hasTools, hasToolResults });
            const canStreamFinal =
              !isTrimCall &&
              typeof onTextDelta === "function" &&
              typeof AI.runStream === "function" &&
              (!hasTools || hasToolResults || input.forceNoTools === true);
            try {
              if (canStreamFinal) {
                return await AI.runStream(
                  targetModel,
                  {
                    ...input,
                    max_tokens: resolvedMaxTokens,
                    temperature: resolvedTemperature
                  },
                  emitDelta
                );
              }
              return await AI.run(targetModel, {
                ...input,
                max_tokens: resolvedMaxTokens,
                temperature: resolvedTemperature
              });
            } catch (err) {
              lastAiError = err;
              throw err;
            }
          }
        }
      : AI;

  let result;
  let rawReply = "";

  try {
    result = await runWithToolsFn(
      scopedAi,
      model,
      {
        messages,
        tools: allTools
      },
      {
        trimFunction,
        strictValidation: false,
        maxRecursiveToolRuns: 4,
        streamFinalResponse: false
      }
    );

    rawReply =
      result?.response ??
      result?.choices?.[0]?.message?.content ??
      "";

    if (!String(rawReply).trim() && typeof scopedAi?.run === "function") {
      const toolContext =
        executedToolOutputs.length > 0
          ? `\n\nTool outputs:\n${JSON.stringify(executedToolOutputs).slice(0, 4500)}`
          : "";
      const fallbackResult = await scopedAi.run(model, {
        messages: [
          { role: "system", content: systemPrompt },
          ...safeHistory,
          {
            role: "user",
            content: `${effectiveMessage}${toolContext}\n\nProvide a clear, direct spoken answer based on the information above.`
          }
        ],
        forceNoTools: true,
        max_tokens: targetMaxTokens
      });
      rawReply =
        fallbackResult?.response ??
        fallbackResult?.choices?.[0]?.message?.content ??
        "";
    }
  } catch (error) {
    const finalErr = lastAiError || error;
    // Optimization 3B: Safe fallback for 4006 neuron-limit errors without retrying AI
    // (only when backup did not already run and fail)
    if (
      !finalErr?.bothProvidersFailed &&
      (isQuotaLimitError(error) || isQuotaLimitError(lastAiError))
    ) {
      const quotaFallback = await executeQuotaFallback({
        effectiveMessage,
        history: safeHistory,
        executedToolOutputs,
        basicTools: wrappedBasic,
        advancedTools: wrappedAdvanced,
        routeInfo
      });
      return {
        ...quotaFallback,
        providerInfo: typeof AI?.getProviderInfo === "function" ? AI.getProviderInfo() : null,
        streamedText: false,
        ...(updatedFoodLocation ? { updatedFoodLocation } : {})
      };
    }
    throw finalErr;
  }

  // Safety guard: if a food tool blocked due to missing/expired location on a non-combined request, enforce exact prompt
  const foodLocationBlocked = executedToolOutputs.some(
    (entry) =>
      (entry.name === "recommendMeals" || entry.name === "searchRecipes") &&
      (entry.output?.error === "FOOD_LOCATION_REQUIRED" ||
        entry.output?.error === "FOOD_LOCATION_EXPIRED" ||
        entry.output?.error === "INVALID_INDIAN_LOCATION")
  );
  if (foodLocationBlocked && !hasNonFoodBasicIntent) {
    rawReply = FOOD_LOCATION_REQUIRED_REPLY;
  }

  // Safety guard: if webSearch was required by routing but the model skipped calling it, execute webSearch now so it never relies on outdated memory
  const requiredWebSearch =
    Array.isArray(routeInfo?.toolNames) && routeInfo.toolNames.includes("webSearch");
  const calledWebSearch = executedToolOutputs.some((entry) => entry.name === "webSearch");
  if (requiredWebSearch && !calledWebSearch) {
    const webSearchTool = wrappedAdvanced.find((t) => t.name === "webSearch");
    if (webSearchTool) {
      const searchArgs = buildFallbackToolArgs("webSearch", effectiveMessage);
      const searchOutput = await webSearchTool.function(searchArgs);
      if (searchOutput?.ok && typeof scopedAi?.run === "function") {
        const synthResult = await scopedAi.run(model, {
          messages: [
            { role: "system", content: systemPrompt },
            ...safeHistory,
            {
              role: "user",
              content: `${effectiveMessage}\n\nVerified live web search results:\n${JSON.stringify(searchOutput).slice(0, 4500)}\n\nSummarize ONLY these verified results with source titles and URLs. Do not use outdated memory.`
            }
          ],
          forceNoTools: true,
          max_tokens: targetMaxTokens
        });
        const synthReply =
          synthResult?.response ?? synthResult?.choices?.[0]?.message?.content ?? "";
        rawReply = synthReply || formatLifestyleOrSearchToolOutput("webSearch", searchOutput);
      } else if (searchOutput?.ok) {
        rawReply = formatLifestyleOrSearchToolOutput("webSearch", searchOutput);
      } else {
        rawReply =
          "I could not verify current information right now because live web search failed. Please try again shortly.";
      }
    }
  }

  // Safety guard: if webSearch failed with no other successful tool output, never fall back to outdated memory
  const webSearchFailedOnly =
    executedToolOutputs.some((entry) => entry.name === "webSearch" && entry.output?.ok === false) &&
    !executedToolOutputs.some((entry) => entry.output?.ok === true);
  if (
    webSearchFailedOnly &&
    !/\b(?:could\s+not|couldn't|unable|cannot|can't|failed|unavailable|not\s+verified|unverified)\b/i.test(
      String(rawReply || "")
    )
  ) {
    rawReply =
      "I could not verify current information right now because live web search failed. Please try again shortly.";
  }

  const deviceActions = executedToolOutputs
    .filter((entry) => entry.name === "executeDeviceAction" && entry.output?.ok && entry.output?.deviceAction)
    .map((entry) => entry.output.deviceAction);

  const richPayload = extractRichPayloadFromToolOutputs(executedToolOutputs);
  // Purchase steps are money-adjacent: the assistant must state exactly what
  // the provider did (added / already present / not added), never a generated
  // paraphrase like "I have added" when nothing was added.
  const purchaseStep = executedToolOutputs.find(
    (entry) => entry.name === "prepareProductPurchase" || entry.name === "confirmProductPurchase"
  );
  if (purchaseStep && executedToolOutputs.length === 1) {
    const deterministic = formatLifestyleOrSearchToolOutput(purchaseStep.name, purchaseStep.output);
    if (deterministic) rawReply = deterministic;
  }
  const alignedReply = alignSpokenReplyWithRichPayload(
    stripMarkdownForVoice(rawReply),
    richPayload
  );

  return {
    reply: alignedReply,
    rawReply,
    routeInfo,
    providerInfo: typeof AI?.getProviderInfo === "function" ? AI.getProviderInfo() : null,
    executedTools: executedToolOutputs.map((entry) => ({
      name: entry.name,
      ok: entry.output?.ok !== false,
      incomplete: entry.output?.liveSearchStatus === "failed"
    })),
    streamedText: streamedAnyText,
    ...(richPayload ? { richPayload } : {}),
    ...(updatedFoodLocation ? { updatedFoodLocation } : {}),
    ...(deviceActions.length > 0 ? { deviceAction: deviceActions[0], deviceActions } : {})
  };
}
