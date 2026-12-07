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
import { coerceOptionalString, stripMarkdownForVoice } from "./utils.js";

export const VOICE_SYSTEM_PROMPT = [
  "You are Nasha, LoveBotConnect's personal voice assistant. Reply in concise, natural spoken sentences for TTS with no Markdown, asterisks, bullets, headings, or code; phrase units naturally.",
  "Cite plain URLs/sources only when asked or from webSearch, recommendCosmetics, or compareProducts.",
  "Never guess live date, time, weather, gold/stock prices, FX, holidays, product prices, or 2025+ facts; call all needed tools first with no filler text, and state tool failures honestly.",
  "Use webSearch (2-5 keywords, no domains/dates) for gadgets, launches, news, product prices, or reviews; fetchWebpage for URLs; getWikiSummary only for broad encyclopedic topics.",
  "Lifestyle: Fashion (suggestDressColors/recommendOutfit)—neutral gender/skin tone, give 2-3 ideas now and ask missing occasion/budget. Food (recommendMeals/searchRecipes)—if Saved food region exists, never ask location; exclude all allergies/dislikes; if FOOD_LOCATION_REQUIRED/EXPIRED, reply only 'Please tell me your state or city so I can suggest food popular in your region.' with no food. Cosmetics (recommendCosmetics/compareProducts)—neutral gender, cite live prices/URLs and ingredient fit, ask skin/hair type/budget, NO medical claims. Preferences (managePreferences)—confirm permission (confirmed=true) unless user asked to save/update/delete; never claim retraining.",
  "Gold: default INR, state 24K & 22K per gram. Stocks/ETFs: state name, exchange, price, change/%, day & 52W range, and trend. Phone actions: call executeDeviceAction and confirm briefly."
].join(" ");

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
  /\b(?:send\s+(?:a\s+|an\s+)?(?:whatsapp|sms|text)\b|whatsapp\s+(?!is\b|was\b|works\b|meaning\b)[a-z0-9+]+\b|(?:send|text)\s+[a-z0-9+]+\s+(?:on\s+whatsapp|via\s+sms|saying|that)\b)/i,
  /\b(?:remind\s+me\s+(?:to|at|on|in|tomorrow|today)|(?:set|add|create|schedule)\s+(?:a\s+|an\s+)?(?:calendar\s+)?(?:reminder|event|meeting|appointment))\b/i,
  /^(?:please\s+|can\s+you\s+|could\s+you\s+|hey\s+(?:lovebot|nasha)[,\s]+)?(?:open|launch)\s+(?!the\s+webpage|a\s+webpage|a\s+technical\s+article|an?\s+article|https?:\/\/|the\s+url|the\s+link|the\s+website)[a-z0-9][a-z0-9\s.+&-]{1,30}(?:\s+app)?$/i,
  /\b(?:turn|switch)\s+(?:on|off)\s+(?:the\s+|my\s+)?(?:flashlight|torch|flash|wi-?fi|bluetooth)\b/i,
  /\b(?:toggle|enable|disable)\s+(?:the\s+|my\s+)?(?:flashlight|torch|wi-?fi|bluetooth)\b/i,
  /\b(?:open|show)\s+(?:the\s+|my\s+)?(?:wi-?fi|bluetooth)\s+settings\b/i
];

const TIER2_CLAUSE_INTENT_SIGNAL =
  /\b(?:holiday|holidays|define|definition|meaning|wiki|wikipedia|who\s+is|who\s+was|convert|currency|exchange\s+rate|news|search|latest|recent|analyze|analyse|compare|tell\s+me\s+about|what\s+(?:is|are|was|were)|how\s+(?:does|do|did|is|are|much|many)|why\s+(?:is|are|do|does|did)|explain|outfit|dress|shirt|trousers|wear|colou?r\s+combination|breakfast|lunch|dinner|snack|meal|recipe|eat|skincare|face\s*wash|moisturi[sz]er|sunscreen|serum|shampoo|conditioner|cosmetic|grooming|preference|allerg(?:y|ies)|interesting|space|fact)\b/i;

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
  /\b(?:today'?s\s+top\s+.*(?:news|headlines)|latest\s+(?:news|updates|developments|launches|releases)|current\s+(?:price|version|requirements)|launch\s+price\s+of|latest\s+stable\s+\w+\s+version)\b/i;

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
  /\b(?:convert\s+(?:\d[\d,.]*\s+)?[a-z$€£₹]{2,15}\s+(?:to|into|in)\s+[a-z$€£₹]{2,15}|exchange\s+rate\s+(?:from|between|for)\s+[a-z]{2,15}|currency\s+conver(?:sion|t)|how\s+much\s+is\s+\d[\d,.]*\s+(?:usd|inr|eur|gbp|aed|sgd|jpy|aud|cad|dollars?|rupees?|euros?|pounds?|dirhams?|yen)\s+in\s+(?:usd|inr|eur|gbp|aed|sgd|jpy|aud|cad|dollars?|rupees?|euros?|pounds?|dirhams?|yen))\b/i;

const DICTIONARY_INTENT_PATTERN =
  /^(?:please\s+|can\s+you\s+|could\s+you\s+)?(?:define\s+["']?[a-z'-]{2,40}["']?|what\s+is\s+the\s+(?:dictionary\s+)?(?:definition|meaning)\s+of\s+(?:the\s+word\s+)?["']?[a-z'-]{2,40}["']?|what\s+does\s+["']?[a-z'-]{2,40}["']?\s+mean)\s*[?!.]*$/i;

const STOCK_ANALYSIS_INTENT_PATTERN =
  /\b(?:analyze|analyse|analysis|moving\s+average|trend\s+signal)\b.*\b(?:stock|stocks|share|shares|etf|etfs|nifty|sensex)\b|\b(?:stock|etf)\s+analysis\b/i;

const WIKI_EXPLICIT_INTENT_PATTERN =
  /\b(?:on\s+wikipedia|wikipedia\s+summary|from\s+wiki(?:pedia)?|wiki\s+summary)\b/i;

const SHORT_FOLLOW_UP_PATTERN =
  /^(?:what\s+about|how\s+about|and\s+(?:what\s+about|for|in|under)|any\s+(?:other|more|cheaper|alternative)|for\s+(?:office|college|party|wedding|casual|dry|oily|sensitive|men|women)|under\s+(?:₹|rs\.?|inr|\$)?\s*\d+)\b/i;

const DETAILED_RESPONSE_PATTERN =
  /\b(?:weekly\s+(?:indian\s+)?meal\s+plan|daily\s+meal\s+plan|meal\s+plan|recipes?|how\s+to\s+(?:cook|make)|compare|comparison|difference\s+between|explain\s+in\s+detail|detailed|step\s+by\s+step|pros\s+and\s+cons|analysis|analyze|analyse)\b/i;

export function isFoodRecommendationRequest(message) {
  const text = String(message || "").trim();
  if (!text || FOOD_NEGATIVE_GUARD.test(text)) return false;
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
  const wantsRealtimeSearch = REALTIME_SEARCH_INTENT_PATTERN.test(text);
  const needsSearchBackupWithUrl = SPECS_OR_DETAILS_WITH_URL_PATTERN.test(text);

  if (wantsWebpageBrowse) {
    matched.add("fetchWebpage");
    if (!hasExplicitUrl || needsSearchBackupWithUrl) {
      matched.add("webSearch");
    }
    return [...matched];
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

export function sanitizeConversationHistory(history = [], maxTurns = 6) {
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
      .map((r) => `${r.title}${r.snippet ? `: ${r.snippet}` : ""}`)
      .join(" ");
  }
  if (name === "executeDeviceAction" && output.ok && output.deviceAction) {
    return `Executing ${output.deviceAction.type.replace(/_/g, " ")} on your phone.`;
  }
  return "";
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
  }

  return null;
}

function buildFallbackToolArgs(toolName, message) {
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

    return {
      reply: finalReply,
      rawReply: finalReply,
      routeInfo: {
        ...(routeInfo || { tier: "QUOTA_FALLBACK", toolNames: [] }),
        isQuotaFallback: true
      },
      executedTools: executedToolOutputs.map((entry) => ({
        name: entry.name,
        ok: entry.output?.ok !== false,
        incomplete: entry.output?.liveSearchStatus === "failed"
      })),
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
    if (formatted) {
      return {
        reply: formatted,
        rawReply: formatted,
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
        }))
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
  waitUntil = null
}) {
  const activePreferenceStore = preferenceStore || createPreferenceStore({ nowProvider });
  const safeHistory = sanitizeConversationHistory(history);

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
            executedTools: []
          };
        }
      }
    }
  } else if (pendingStored && !isReplyToFoodLocationPrompt) {
    // User moved on to an unrelated topic
    await activePreferenceStore.clearPendingFoodPrompt(profileId);
  }

  // Optimization 3A: Direct execution for deterministic single-intent requests (0 Gemma calls)
  if (!isFoodReq && !isReplyToFoodLocationPrompt) {
    const directResult = await tryExecuteDeterministicDirect({
      message: effectiveMessage,
      history: safeHistory,
      matchedBasicPreview,
      basicTools,
      advancedTools
    });
    if (directResult) {
      console.log(JSON.stringify({ routerDecision: directResult.routeInfo }));
      return directResult;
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

  const systemPrompt = `Today is ${todayIso}.${memorySection}${prefSection} ${VOICE_SYSTEM_PROMPT}`;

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
            try {
              return await AI.run(targetModel, {
                ...input,
                max_tokens: resolvedMaxTokens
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

  const deviceActions = executedToolOutputs
    .filter((entry) => entry.name === "executeDeviceAction" && entry.output?.ok && entry.output?.deviceAction)
    .map((entry) => entry.output.deviceAction);

  return {
    reply: stripMarkdownForVoice(rawReply),
    rawReply,
    routeInfo,
    providerInfo: typeof AI?.getProviderInfo === "function" ? AI.getProviderInfo() : null,
    executedTools: executedToolOutputs.map((entry) => ({
      name: entry.name,
      ok: entry.output?.ok !== false,
      incomplete: entry.output?.liveSearchStatus === "failed"
    })),
    ...(updatedFoodLocation ? { updatedFoodLocation } : {}),
    ...(deviceActions.length > 0 ? { deviceAction: deviceActions[0], deviceActions } : {})
  };
}
