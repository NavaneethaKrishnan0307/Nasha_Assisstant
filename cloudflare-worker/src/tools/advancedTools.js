import { CACHE_TTLS_MS, normalizeCacheText, withToolCache } from "../cache.js";
import { createPreferenceStore } from "../preferenceStore.js";
import { createEightActorsService } from "../services/eightActorsService.js";
import { createSearchStorageStore } from "../services/searchStorageStore.js";
import {
  coerceOptionalNumber,
  coerceOptionalString,
  decodeHtmlEntities,
  DEFAULT_HTTP_TIMEOUT_MS,
  fetchJsonWithTimeout,
  fetchWithTimeout
} from "../utils.js";
import { createLifestyleTools } from "./lifestyleTools.js";
import { createCommerceTravelTools } from "./commerceTravelTools.js";
import { fetchLiveStockDetails } from "./stockService.js";

const COUNTRY_NAME_TO_ISO = {
  india: "IN",
  in: "IN",
  "united states": "US",
  "united states of america": "US",
  usa: "US",
  us: "US",
  america: "US",
  "united kingdom": "GB",
  uk: "GB",
  britain: "GB",
  "great britain": "GB",
  england: "GB",
  gb: "GB",
  australia: "AU",
  au: "AU",
  canada: "CA",
  ca: "CA",
  singapore: "SG",
  sg: "SG",
  germany: "DE",
  de: "DE",
  france: "FR",
  fr: "FR",
  japan: "JP",
  jp: "JP",
  uae: "AE",
  "united arab emirates": "AE",
  dubai: "AE",
  ae: "AE",
  malaysia: "MY",
  my: "MY",
  "sri lanka": "LK",
  lk: "LK"
};

const GOOGLE_HOLIDAY_CALENDARS = {
  IN: "en.indian%23holiday%40group.v.calendar.google.com",
  US: "en.usa%23holiday%40group.v.calendar.google.com",
  GB: "en.uk%23holiday%40group.v.calendar.google.com",
  AU: "en.australian%23holiday%40group.v.calendar.google.com",
  CA: "en.canadian%23holiday%40group.v.calendar.google.com",
  SG: "en.singapore%23holiday%40group.v.calendar.google.com",
  DE: "en.german%23holiday%40group.v.calendar.google.com",
  FR: "en.french%23holiday%40group.v.calendar.google.com",
  JP: "en.japanese%23holiday%40group.v.calendar.google.com",
  AE: "en.ae%23holiday%40group.v.calendar.google.com",
  MY: "en.malaysia%23holiday%40group.v.calendar.google.com",
  LK: "en.lk%23holiday%40group.v.calendar.google.com"
};

const CURRENCY_ALIASES = {
  usd: "USD",
  dollar: "USD",
  dollars: "USD",
  "us dollar": "USD",
  "us dollars": "USD",
  "$": "USD",
  inr: "INR",
  rupee: "INR",
  rupees: "INR",
  "indian rupee": "INR",
  "indian rupees": "INR",
  rs: "INR",
  "₹": "INR",
  eur: "EUR",
  euro: "EUR",
  euros: "EUR",
  "€": "EUR",
  gbp: "GBP",
  pound: "GBP",
  pounds: "GBP",
  "british pound": "GBP",
  "£": "GBP",
  aed: "AED",
  dirham: "AED",
  dirhams: "AED",
  jpy: "JPY",
  yen: "JPY",
  sgd: "SGD",
  aud: "AUD",
  cad: "CAD",
  chf: "CHF",
  cny: "CNY",
  sar: "SAR",
  myr: "MYR"
};

export function normalizeCountryCode(rawCountry) {
  const cleaned = coerceOptionalString(rawCountry);
  if (!cleaned) return "IN";
  const lower = cleaned.toLowerCase();
  if (COUNTRY_NAME_TO_ISO[lower]) return COUNTRY_NAME_TO_ISO[lower];
  if (/^[a-z]{2}$/i.test(cleaned)) return cleaned.toUpperCase();
  return null;
}

export function normalizeCurrencyCode(rawCurrency) {
  const cleaned = coerceOptionalString(rawCurrency);
  if (!cleaned) return "";
  const lower = cleaned.toLowerCase();
  if (CURRENCY_ALIASES[lower]) return CURRENCY_ALIASES[lower];
  if (/^[a-z]{3}$/i.test(cleaned)) return cleaned.toUpperCase();
  return "";
}

export function parseGoogleCalendarHolidaysIcs(icsText, fromDateIso) {
  // RFC 5545 line unfolding
  const unfolded = String(icsText || "").replace(/\r?\n[ \t]/g, "");
  const blocks = unfolded.split("BEGIN:VEVENT").slice(1);
  const events = [];

  for (const block of blocks) {
    const dtMatch = block.match(/DTSTART(?:;[^:\r\n]*)?:(\d{8})/);
    const summaryMatch = block.match(/SUMMARY:([^\r\n]+)/);
    const descMatch = block.match(/DESCRIPTION:([^\r\n]+)/);

    if (!dtMatch || !summaryMatch) continue;
    const rawDate = dtMatch[1];
    const isoDate = `${rawDate.slice(0, 4)}-${rawDate.slice(4, 6)}-${rawDate.slice(6, 8)}`;
    if (isoDate < fromDateIso) continue;

    const name = summaryMatch[1].replace(/\\,/g, ",").replace(/\\n/g, " ").trim();
    const desc = (descMatch?.[1] || "").replace(/\\,/g, ",").replace(/\\n/g, " ").trim();
    const isPublicHoliday = /^public holiday/i.test(desc);

    events.push({
      date: isoDate,
      name,
      localName: name,
      isPublicHoliday,
      type: isPublicHoliday ? "Public holiday" : "Observance"
    });
  }

  events.sort((a, b) => a.date.localeCompare(b.date));

  // Deduplicate same date + name
  const seen = new Set();
  return events.filter((event) => {
    const key = `${event.date}|${event.name.toLowerCase()}`;
    if (seen.has(key)) return false;
    seen.add(key);
    return true;
  });
}

export function createAdvancedTools({
  fetchImpl = fetch,
  env = {},
  nowProvider = () => new Date(),
  timeoutMs = DEFAULT_HTTP_TIMEOUT_MS,
  cache = null,
  waitUntil = null,
  preferenceStore = null,
  profileId = "default",
  storageStore = null,
  eightActorsService = null,
  directArgsProvider = null
} = {}) {
  const activePreferenceStore =
    preferenceStore ||
    createPreferenceStore({
      kv: env?.USER_PREFERENCES_KV || null,
      nowProvider
    });
  const activeStorageStore =
    storageStore ||
    createSearchStorageStore({
      kv: env?.USER_PREFERENCES_KV || null,
      env,
      nowProvider
    });
  const activeEightActorsService =
    eightActorsService ||
    createEightActorsService({
      fetchImpl,
      env,
      nowProvider,
      timeoutMs: Math.max(timeoutMs, 15_000),
      storageStore: activeStorageStore,
      cache,
      waitUntil
    });
  const getWikiSummary = {
    name: "getWikiSummary",
    description: "Get a Wikipedia summary for a person, place, concept, or historical topic.",
    parameters: {
      type: "object",
      properties: {
        topic: {
          type: "string",
          description: "Topic or entity name to summarize"
        }
      }
    },
    function: async (args = {}) => {
      const topic = coerceOptionalString(args?.topic);
      if (!topic) {
        return {
          ok: false,
          error: "MISSING_TOPIC",
          message: "Please provide a topic to look up on Wikipedia."
        };
      }

      const fetchSummaryByTitle = async (title) => {
        const formatted = title.trim().replace(/\s+/g, "_");
        const url = `https://en.wikipedia.org/api/rest_v1/page/summary/${encodeURIComponent(
          formatted
        )}`;
        const response = await fetchWithTimeout(
          url,
          { headers: { Accept: "application/json" } },
          timeoutMs,
          fetchImpl
        );
        if (response.status === 404) return null;
        if (!response.ok) {
          throw new Error(`Wikipedia returned HTTP ${response.status}`);
        }
        return response.json();
      };

      try {
        let data = await fetchSummaryByTitle(topic);

        if (!data || data.type === "disambiguation" || !data.extract) {
          const searchUrl = `https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=${encodeURIComponent(
            topic
          )}&format=json&srlimit=3`;
          const searchData = await fetchJsonWithTimeout(searchUrl, {}, timeoutMs, fetchImpl);
          const firstHit = searchData?.query?.search?.[0]?.title;
          if (firstHit) {
            const fallbackSummary = await fetchSummaryByTitle(firstHit);
            if (fallbackSummary?.extract) {
              data = fallbackSummary;
            }
          }
        }

        if (!data || !data.extract) {
          return {
            ok: false,
            error: "WIKI_NOT_FOUND",
            topic,
            message: `No Wikipedia article summary was found for "${topic}".`
          };
        }

        return {
          ok: true,
          source: "Wikipedia",
          title: data.title,
          description: data.description || null,
          summary: data.extract,
          url: data.content_urls?.desktop?.page || null
        };
      } catch (error) {
        return {
          ok: false,
          error: "WIKI_API_ERROR",
          topic,
          message: `Unable to fetch Wikipedia summary for "${topic}": ${error.message}`
        };
      }
    }
  };

  const getPublicHolidays = {
    name: "getPublicHolidays",
    description: "Get upcoming or annual public holidays for a country (e.g. India, US, UK, SG).",
    parameters: {
      type: "object",
      properties: {
        country: {
          type: "string",
          description: "Country name or ISO code e.g. India, IN, US, UK (default India)"
        },
        mode: {
          type: "string",
          description: "'next' (upcoming) or 'year' (full year). Default next"
        },
        year: {
          type: "integer",
          description: "Optional year e.g. 2026"
        }
      }
    },
    function: async (args = {}) => {
      const countryInput = coerceOptionalString(args?.country) || "India";
      const countryCode = normalizeCountryCode(countryInput);
      const mode = coerceOptionalString(args?.mode).toLowerCase() === "year" ? "year" : "next";
      const now = nowProvider();
      const todayIso = now.toISOString().slice(0, 10);
      const requestedYear = coerceOptionalNumber(args?.year) || now.getUTCFullYear();

      if (!countryCode) {
        return {
          ok: false,
          error: "UNSUPPORTED_COUNTRY",
          country: countryInput,
          message: `Please specify a valid country name or 2-letter ISO country code instead of "${countryInput}".`
        };
      }

      // 1. Try Nager.Date first (fast, structured JSON for ~115 countries)
      try {
        const nagerUrl =
          mode === "year"
            ? `https://date.nager.at/api/v3/PublicHolidays/${requestedYear}/${countryCode}`
            : `https://date.nager.at/api/v3/NextPublicHolidays/${countryCode}`;

        const response = await fetchWithTimeout(nagerUrl, {}, timeoutMs, fetchImpl);
        if (response.status === 200) {
          const list = await response.json();
          if (Array.isArray(list) && list.length > 0) {
            const holidays = list
              .filter((item) => mode === "year" || !item.date || item.date >= todayIso)
              .slice(0, 8)
              .map((item) => ({
                date: item.date,
                name: item.name || item.localName,
                localName: item.localName || item.name,
                global: Boolean(item.global),
                types: item.types || ["Public"]
              }));

            if (holidays.length > 0) {
              return {
                ok: true,
                source: "Nager.Date",
                countryCode,
                today: todayIso,
                nextHoliday: holidays[0],
                holidays
              };
            }
          }
        }
        // 204 or 404 -> fall through to Calendarific / Google Calendar ICS
      } catch {
        // Fall through to secondary source
      }

      // 2. Optional Calendarific if API key secret is configured
      if (env?.CALENDARIFIC_API_KEY) {
        try {
          const calUrl = `https://calendarific.com/api/v2/holidays?api_key=${encodeURIComponent(
            env.CALENDARIFIC_API_KEY
          )}&country=${countryCode}&year=${requestedYear}&type=national`;
          const calData = await fetchJsonWithTimeout(calUrl, {}, timeoutMs, fetchImpl);
          const rawHolidays = calData?.response?.holidays || [];
          const filtered = rawHolidays
            .map((h) => ({
              date: h.date?.iso?.slice(0, 10),
              name: h.name,
              description: h.description,
              type: Array.isArray(h.type) ? h.type.join(", ") : "National holiday"
            }))
            .filter((h) => h.date && (mode === "year" || h.date >= todayIso))
            .sort((a, b) => a.date.localeCompare(b.date))
            .slice(0, 8);

          if (filtered.length > 0) {
            return {
              ok: true,
              source: "Calendarific",
              countryCode,
              today: todayIso,
              nextHoliday: filtered[0],
              holidays: filtered
            };
          }
        } catch {
          // Fall through to Google Calendar ICS
        }
      }

      // 3. Google Calendar official public holiday ICS feed (handles India IN and other non-Nager countries)
      const calendarId = GOOGLE_HOLIDAY_CALENDARS[countryCode];
      if (!calendarId) {
        return {
          ok: false,
          error: "COUNTRY_NOT_SUPPORTED",
          countryCode,
          message: `Public holiday data is not available for country code ${countryCode}.`
        };
      }

      try {
        const icsUrl = `https://calendar.google.com/calendar/ical/${calendarId}/public/basic.ics`;
        const icsResponse = await fetchWithTimeout(icsUrl, {}, timeoutMs, fetchImpl);
        if (!icsResponse.ok) {
          throw new Error(`HTTP ${icsResponse.status}`);
        }
        const icsText = await icsResponse.text();
        const startDate = mode === "year" ? `${requestedYear}-01-01` : todayIso;
        const allEvents = parseGoogleCalendarHolidaysIcs(icsText, startDate).filter((e) =>
          mode === "year" ? e.date.startsWith(`${requestedYear}-`) : true
        );

        const officialPublic = allEvents.filter((e) => e.isPublicHoliday);
        const chosen = (officialPublic.length > 0 ? officialPublic : allEvents).slice(0, 8);

        if (chosen.length === 0) {
          return {
            ok: false,
            error: "NO_HOLIDAYS_FOUND",
            countryCode,
            message: `No upcoming public holidays were found for ${countryCode}.`
          };
        }

        return {
          ok: true,
          source: "Google Calendar Public Holidays",
          countryCode,
          today: todayIso,
          nextHoliday: chosen[0],
          holidays: chosen
        };
      } catch (error) {
        return {
          ok: false,
          error: "HOLIDAY_API_ERROR",
          countryCode,
          message: `Unable to fetch public holidays for ${countryCode}: ${error.message}`
        };
      }
    }
  };

  const getWordDefinition = {
    name: "getWordDefinition",
    description: "Get English definition, phonetic, part of speech, example, and synonyms for a word.",
    parameters: {
      type: "object",
      properties: {
        word: {
          type: "string",
          description: "English word to define"
        }
      }
    },
    function: async (args = {}) => {
      const word = coerceOptionalString(args?.word);
      if (!word) {
        return {
          ok: false,
          error: "MISSING_WORD",
          message: "Please provide a word to define."
        };
      }

      try {
        const url = `https://api.dictionaryapi.dev/api/v2/entries/en/${encodeURIComponent(
          word.toLowerCase()
        )}`;
        const response = await fetchWithTimeout(url, {}, timeoutMs, fetchImpl);
        if (response.status === 404) {
          return {
            ok: false,
            error: "WORD_NOT_FOUND",
            word,
            message: `No dictionary entry was found for "${word}".`
          };
        }
        if (!response.ok) {
          throw new Error(`HTTP ${response.status}`);
        }

        const entries = await response.json();
        const entry = Array.isArray(entries) ? entries[0] : null;
        if (!entry) {
          return {
            ok: false,
            error: "WORD_NOT_FOUND",
            word,
            message: `No dictionary entry was found for "${word}".`
          };
        }

        const meanings = (entry.meanings || []).slice(0, 3).map((m) => ({
          partOfSpeech: m.partOfSpeech,
          definitions: (m.definitions || []).slice(0, 2).map((d) => ({
            definition: d.definition,
            example: d.example || null
          })),
          synonyms: (m.synonyms || []).slice(0, 4)
        }));

        return {
          ok: true,
          source: "Free Dictionary API",
          word: entry.word || word,
          phonetic: entry.phonetic || entry.phonetics?.find((p) => p.text)?.text || null,
          meanings
        };
      } catch (error) {
        return {
          ok: false,
          error: "DICTIONARY_API_ERROR",
          word,
          message: `Unable to look up definition for "${word}": ${error.message}`
        };
      }
    }
  };

  const webSearch = {
    name: "webSearch",
    description: "Search web and news for current products, prices, reviews, trends, recipes, or recent events.",
    parameters: {
      type: "object",
      properties: {
        query: {
          type: "string",
          description: "Focused search keywords"
        },
        maxResults: {
          type: "integer",
          description: "Max results (1-10, default 5)"
        }
      }
    },
    function: async (args = {}) => {
      const query = coerceOptionalString(args?.query);
      const rawLimit = coerceOptionalNumber(args?.maxResults);
      const maxResults =
        rawLimit !== null && Number.isFinite(rawLimit)
          ? Math.max(1, Math.min(10, Math.round(rawLimit)))
          : 5;
      if (!query) {
        return {
          ok: false,
          error: "MISSING_QUERY",
          message: "Please specify what you want me to search for."
        };
      }

      // -1. Primary Apify Google Search (`apify/google-search-scraper`) when APIFY_API_TOKEN is configured
      if (
        coerceOptionalString(env?.APIFY_API_TOKEN || env?.APIFY_TOKEN) &&
        env?.DISABLE_APIFY_WEBSEARCH !== "true"
      ) {
        try {
          const apifyRes = await activeEightActorsService.searchWebGoogle({
            query: query.slice(0, 500),
            maxResults
          });
          if (apifyRes?.ok && Array.isArray(apifyRes.results) && apifyRes.results.length > 0) {
            return {
              ok: true,
              source: apifyRes.source || "apify/google-search-scraper",
              actorId: apifyRes.actorId,
              collectedAt: apifyRes.collectedAt,
              query,
              results: apifyRes.results.slice(0, maxResults).map((r) => ({
                type: "web",
                title: r.title,
                snippet: r.description,
                url: r.source_url,
                priceType: r.price_type || null
              }))
            };
          }
        } catch {
          // Gracefully fall through to Cloudflare Web Search / Tavily / zero-key search
        }
      }

      const normalizeCfWebSearchResults = (raw) => {
        const list = Array.isArray(raw?.results)
          ? raw.results
          : Array.isArray(raw?.result?.results)
            ? raw.result.results
            : Array.isArray(raw?.data)
              ? raw.data
              : [];
        return list
          .map((r) => ({
            type: "web",
            title: coerceOptionalString(r?.title),
            url: coerceOptionalString(r?.url) || null,
            snippet: coerceOptionalString(r?.description || r?.snippet || r?.content)
          }))
          .filter((r) => r.title && (r.snippet || r.url))
          .slice(0, maxResults);
      };

      // 0. Cloudflare Web Search API via Workers AI binding (env.AI.websearch)
      if (env?.AI && typeof env.AI.websearch === "function" && env?.DISABLE_CF_WEBSEARCH !== "true") {
        try {
          const provider = coerceOptionalString(env?.CF_WEBSEARCH_PROVIDER) || "ceramic";
          const gatewayId = coerceOptionalString(env?.CF_AI_GATEWAY_ID) || "default";
          const byokAlias = coerceOptionalString(env?.CF_WEBSEARCH_BYOK_ALIAS);
          const cfRes = await env.AI.websearch({
            gatewayId,
            query: query.slice(0, 1024),
            provider,
            limit: maxResults,
            ...(byokAlias ? { byokAlias } : {})
          });
          if (cfRes && typeof cfRes.json === "function" && cfRes.ok !== false) {
            const cfData = await cfRes.json().catch(() => null);
            const normalized = normalizeCfWebSearchResults(cfData);
            if (normalized.length > 0) {
              return {
                ok: true,
                source: `Cloudflare Web Search (${provider})`,
                query,
                results: normalized
              };
            }
          }
        } catch {
          // Fall through gracefully to configured providers or zero-key live search
        }
      }

      // 0b. Optional Cloudflare Web Search REST API (/ai/websearch/)
      const cfRestToken = coerceOptionalString(env?.CF_WEBSEARCH_TOKEN || env?.Nasha_Assistant);
      const cfAccountId = coerceOptionalString(env?.CF_ACCOUNT_ID);
      if (env?.CF_WEBSEARCH_USE_REST === "true" && cfRestToken && cfAccountId) {
        try {
          const provider = coerceOptionalString(env?.CF_WEBSEARCH_PROVIDER) || "ceramic";
          const gatewayId = coerceOptionalString(env?.CF_AI_GATEWAY_ID) || "default";
          const restData = await fetchJsonWithTimeout(
            `https://api.cloudflare.com/client/v4/accounts/${encodeURIComponent(cfAccountId)}/ai/websearch/`,
            {
              method: "POST",
              headers: {
                Authorization: `Bearer ${cfRestToken}`,
                "Content-Type": "application/json"
              },
              body: JSON.stringify({
                query: query.slice(0, 1024),
                provider,
                limit: maxResults,
                options: { gateway: { id: gatewayId } }
              })
            },
            timeoutMs,
            fetchImpl
          );
          const normalized = normalizeCfWebSearchResults(restData);
          if (normalized.length > 0) {
            return {
              ok: true,
              source: `Cloudflare Web Search REST (${provider})`,
              query,
              results: normalized
            };
          }
        } catch {
          // Fall through gracefully
        }
      }

      // 1. Optional Tavily Search API
      if (env?.TAVILY_API_KEY) {
        try {
          const tavily = await fetchJsonWithTimeout(
            "https://api.tavily.com/search",
            {
              method: "POST",
              headers: { "Content-Type": "application/json" },
              body: JSON.stringify({
                api_key: env.TAVILY_API_KEY,
                query,
                max_results: maxResults,
                include_answer: true
              })
            },
            timeoutMs,
            fetchImpl
          );
          if (tavily?.results?.length > 0 || tavily?.answer) {
            return {
              ok: true,
              source: "Tavily",
              query,
              answer: tavily.answer || null,
              results: (tavily.results || []).slice(0, maxResults).map((r) => ({
                title: r.title,
                snippet: r.content,
                url: r.url
              }))
            };
          }
        } catch {
          // Fall through
        }
      }

      // 2. Optional Brave Search API
      if (env?.BRAVE_SEARCH_API_KEY) {
        try {
          const braveUrl = `https://api.search.brave.com/res/v1/web/search?q=${encodeURIComponent(
            query
          )}&count=4`;
          const brave = await fetchJsonWithTimeout(
            braveUrl,
            {
              headers: {
                Accept: "application/json",
                "X-Subscription-Token": env.BRAVE_SEARCH_API_KEY
              }
            },
            timeoutMs,
            fetchImpl
          );
          const webResults = brave?.web?.results || [];
          if (webResults.length > 0) {
            return {
              ok: true,
              source: "Brave Search",
              query,
              results: webResults.slice(0, 4).map((r) => ({
                title: r.title,
                snippet: r.description,
                url: r.url
              }))
            };
          }
        } catch {
          // Fall through
        }
      }

      // 3. Zero-key parallel live search: DuckDuckGo HTML + Bing Search RSS + Bing News RSS + DuckDuckGo Instant Answer + Google News RSS + Tech RSS/HN + Wikipedia Search
      const isNewsOrHeadlineQuery = /\b(?:news|headlines?|developments|updates|trending|results|scores)\b/i.test(
        query
      );
      const isBroadTechNews =
        isNewsOrHeadlineQuery &&
        /\b(?:tech|technology)\b/i.test(query) &&
        !/\b(?:motorola|moto|isro|apple|iphone|samsung|esp32|google|openai|ai|artificial\s+intelligence)\b/i.test(
          query
        );

      const SEARCH_STOP_WORDS = new Set([
        "the", "and", "for", "with", "from", "that", "this", "what", "which", "who", "how",
        "won", "win", "winning", "find", "open", "visit", "read", "check", "give", "tell",
        "show", "get", "search", "official", "product", "page", "website", "webpage", "site",
        "datasheet", "docs", "documentation", "spec", "specs", "specification", "specifications",
        "details", "price", "prices", "launch", "launched", "today", "todays", "top", "news",
        "headline", "headlines", "latest", "recent", "current", "updates", "developments",
        "compare", "comparison", "sources", "source", "reliable", "websites", "three", "five",
        "two", "at", "least", "identify", "explain", "difference", "differences", "processor",
        "display", "refresh", "rate", "battery", "capacity", "charging", "speed", "wireless",
        "technologies", "maximum", "cpu", "frequency", "available", "memory", "interfaces",
        "include", "publication", "dates", "links", "discount", "discounts",
        "verifiable", "table", "article", "author", "containing", "january", "february", "march",
        "april", "may", "june", "july", "august", "september", "october", "november", "december",
        "2025", "2026"
      ]);

      const SHORT_KEEP_TERMS = new Set([
        "ai", "ml", "os", "uk", "us", "io", "db", "tv", "ui", "ar", "vr", "xr"
      ]);

      const COMMERCE_DOMAIN_BRAND_MAP = {
        "amazon.in": "amazon",
        "flipkart.com": "flipkart",
        "zeptonow.com": "zepto",
        "zepto.com": "zepto",
        "blinkit.com": "blinkit",
        "swiggy.com": "swiggy",
        "bookmyshow.com": "bookmyshow",
        "in.bookmyshow.com": "bookmyshow",
        "pvrcinemas.com": "pvr",
        "redbus.in": "redbus",
        "irctc.co.in": "irctc",
        "confirmtkt.com": "confirmtkt",
        "railyatri.in": "railyatri",
        "zomato.com": "zomato"
      };

      const siteMatch = String(query || "").match(/\bsite:([a-z0-9.-]+)/i);
      const requestedSiteDomain = siteMatch ? siteMatch[1].toLowerCase() : null;
      const isCommerceOrTravelQuery =
        /\b(?:price|prices|₹|rs\.?|inr|amazon|flipkart|zepto|blinkit|instamart|bookmyshow|pvr|inox|irctc|train|trains|bus|buses|redbus|zomato|showtimes?|tickets?)\b/i.test(
          query
        ) || Boolean(requestedSiteDomain);

      const extractQueryTerms = (text) => {
        const rawTokens = String(text || "")
          .replace(/\bsite:([a-z0-9.-]+)/gi, (_, dom) => ` ${dom} `)
          .toLowerCase()
          .replace(/[^a-z0-9.\-+]+/g, " ")
          .split(/\s+/)
          .filter(Boolean);
        const terms = [];
        const seen = new Set();
        for (const tok of rawTokens) {
          let clean = tok.replace(/^[.\-+]+|[.\-+]+$/g, "");
          if (!clean) continue;
          if (COMMERCE_DOMAIN_BRAND_MAP[clean]) {
            clean = COMMERCE_DOMAIN_BRAND_MAP[clean];
          } else if (
            /^[a-z0-9-]+\.(?:com|in|org|net|dev|tech|io|co|uk)(?:\.[a-z]{2})?$/i.test(clean)
          ) {
            continue;
          }
          if (seen.has(clean)) continue;
          const hasDigit = /\d/.test(clean);
          if (
            (clean.length >= 3 || (clean.length >= 2 && (hasDigit || SHORT_KEEP_TERMS.has(clean)))) &&
            !SEARCH_STOP_WORDS.has(clean)
          ) {
            seen.add(clean);
            terms.push(clean);
          }
        }
        return terms;
      };

      const cleanQueryForSearchEngines = (rawQuery) => {
        const hadWhoWon = /\bwho\s+won\b/i.test(rawQuery);
        let cleaned = String(rawQuery || "")
          .replace(/[?!.]+$/g, "")
          .replace(/\b(?:who\s+(?:is|are|was|won)|what\s+(?:is|are)|find\s+(?:the\s+)?|tell\s+me\s+(?:about\s+)?|check\s+(?:the\s+)?)\b/gi, " ")
          .replace(/\b(?:current|present|incumbent|today'?s)\b/gi, " ")
          .replace(/^(?:the|a|an)\s+/i, "")
          .replace(/\s+/g, " ")
          .trim();
        if (hadWhoWon && cleaned && !/\bwinner\b/i.test(cleaned)) {
          cleaned = `${cleaned} winner`;
        }
        return cleaned || rawQuery;
      };

      const significantTerms = extractQueryTerms(query);
      const isAiNewsQuery =
        isNewsOrHeadlineQuery &&
        (significantTerms.includes("ai") || /\bartificial\s+intelligence\b/i.test(query));
      const compactTerms = significantTerms.map((t) =>
        t === "ai" && !significantTerms.includes("artificial") ? "artificial intelligence" : t
      );
      const compactCoreQuery =
        compactTerms.length >= 1
          ? compactTerms.slice(0, 5).join(" ")
          : query
              .replace(/\b(?:official\s+product\s+page|official\s+website|official\s+datasheet|reliable\s+news\s+websites|compare\s+at\s+least\s+three\s+sources)\b/gi, " ")
              .replace(/\s+/g, " ")
              .trim();

      const OFFICIAL_SOURCE_PATTERN =
        /\b(?:gov\.in|nic\.in|\.gov\b|presidentofindia|pmindia|keralacm|lokbhavan|fifa\.com|icc-cricket\.com|iplt20\.com|bcci\.tv|developer\.android\.com|android\.com|blog\.google|openai\.com|anthropic\.com)\b/i;

      const getOfficialSourceBonus = (url) =>
        OFFICIAL_SOURCE_PATTERN.test(String(url || "")) ? 2 : 0;

      const STALE_YEAR_IN_TITLE = /\b(?:2020|2021|2022|2023|2024)\b/;
      const queryRequestsOldYear = STALE_YEAR_IN_TITLE.test(query);

      const scoreWebRelevance = (item, { relaxThreshold = false } = {}) => {
        const haystack = `${item?.title || ""} ${item?.snippet || ""} ${item?.url || ""}`.toLowerCase();
        const urlLower = String(item?.url || "").toLowerCase();
        if (
          /\b(?:theporndude|hqporner|pornhub|xvideos|xnxx|lyricskid|taggedwiki\.zubiaga\.org|amazon\.in\/prime-videos|primevideo\.com)\b/i.test(
            haystack
          ) ||
          /\.(?:webp|png|jpg|jpeg|gif|svg)(?:$|\?)/i.test(urlLower)
        ) {
          return -1;
        }
        if (isBroadTechNews || significantTerms.length === 0) {
          return 1 + getOfficialSourceBonus(urlLower);
        }
        const nonGeoTerms = significantTerms.filter((t) => t !== "india" && t !== "indian");
        const checkTerms = nonGeoTerms.length > 0 ? nonGeoTerms : significantTerms;
        let matches = 0;
        for (const term of checkTerms) {
          if (haystack.includes(term)) matches += 1;
        }
        const siteDomainHit = requestedSiteDomain && urlLower.includes(requestedSiteDomain);
        const minRequired =
          relaxThreshold || siteDomainHit
            ? 1
            : checkTerms.length >= 2
              ? 2
              : 1;
        if (matches < minRequired) return 0;
        const geoBonus =
          significantTerms.includes("india") && haystack.includes("india") ? 1 : 0;
        const siteBonus = siteDomainHit ? 3 : 0;
        const priceBonus =
          isCommerceOrTravelQuery && /(?:₹|rs\.?|inr)\s*\d+/i.test(haystack) ? 2 : 0;
        const stalePenalty =
          !queryRequestsOldYear && STALE_YEAR_IN_TITLE.test(`${item?.title || ""} ${urlLower}`)
            ? -2
            : 0;
        const freshBonus =
          !queryRequestsOldYear && /\b2026\b/.test(`${item?.title || ""} ${item?.snippet || ""}`)
            ? 1
            : 0;
        return Math.max(
          1,
          matches + geoBonus + siteBonus + priceBonus + getOfficialSourceBonus(urlLower) + freshBonus + stalePenalty
        );
      };

      const engineQuery = cleanQueryForSearchEngines(query);
      const gnewsQuery = compactCoreQuery || engineQuery || query;
      const ddgHtmlUrl = `https://html.duckduckgo.com/html/?q=${encodeURIComponent(engineQuery)}`;
      const ddgLiteUrl = `https://lite.duckduckgo.com/lite/?q=${encodeURIComponent(engineQuery)}`;
      const bingUrl = `https://www.bing.com/search?q=${encodeURIComponent(engineQuery)}&format=rss&cc=IN&setlang=en`;
      const bingNewsUrl = isBroadTechNews
        ? "https://www.bing.com/news/search?q=Apple+OR+Google+OR+AI+OR+Microsoft&format=rss&cc=IN&setlang=en"
        : `https://www.bing.com/news/search?q=${encodeURIComponent(engineQuery)}&format=rss&cc=IN&setlang=en`;
      const ddgUrl = `https://api.duckduckgo.com/?q=${encodeURIComponent(
        engineQuery
      )}&format=json&no_html=1&skip_disambig=1`;
      const gnewsUrl = isBroadTechNews
        ? "https://news.google.com/rss/search?q=Apple+OR+Google+OR+AI+OR+Microsoft+when:2d&hl=en-IN&gl=IN&ceid=IN:en"
        : `https://news.google.com/rss/search?q=${encodeURIComponent(gnewsQuery)}&hl=en-IN&gl=IN&ceid=IN:en`;
      const wikiUrl = `https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=${encodeURIComponent(
        gnewsQuery
      )}&format=json&srlimit=3`;
      const arsUrl = "https://feeds.arstechnica.com/arstechnica/technology-lab";
      const tcUrl = "https://techcrunch.com/feed/";
      const hnUrl = isBroadTechNews
        ? "https://hn.algolia.com/api/v1/search?tags=front_page&hitsPerPage=6"
        : `https://hn.algolia.com/api/v1/search?query=${encodeURIComponent(gnewsQuery)}&hitsPerPage=5`;

      const browserHeaders = {
        "User-Agent":
          "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language": "en-IN,en;q=0.9"
      };

      const fetchTechFeeds = isBroadTechNews || isAiNewsQuery;
      const searchTimeoutMs = Math.min(timeoutMs, 4200);
      const [
        ddgHtmlRes,
        ddgLiteRes,
        bingRes,
        bingNewsRes,
        ddgRes,
        gnewsRes,
        wikiRes,
        hnRes,
        arsRes,
        tcRes
      ] = await Promise.allSettled([
        fetchWithTimeout(ddgHtmlUrl, { headers: browserHeaders }, searchTimeoutMs, fetchImpl).then(
          async (r) => {
            if (!r.ok || r.status === 202) throw new Error(`HTTP ${r.status}`);
            return r.text();
          }
        ),
        fetchWithTimeout(ddgLiteUrl, { headers: browserHeaders }, searchTimeoutMs, fetchImpl).then(
          async (r) => {
            if (!r.ok || r.status === 202) throw new Error(`HTTP ${r.status}`);
            return r.text();
          }
        ),
        fetchWithTimeout(bingUrl, { headers: browserHeaders }, searchTimeoutMs, fetchImpl).then(
          async (r) => {
            if (!r.ok) throw new Error(`HTTP ${r.status}`);
            return r.text();
          }
        ),
        fetchWithTimeout(bingNewsUrl, { headers: browserHeaders }, searchTimeoutMs, fetchImpl).then(
          async (r) => {
            if (!r.ok) throw new Error(`HTTP ${r.status}`);
            return r.text();
          }
        ),
        fetchJsonWithTimeout(ddgUrl, {}, searchTimeoutMs, fetchImpl),
        fetchWithTimeout(gnewsUrl, {}, searchTimeoutMs, fetchImpl).then(async (r) => {
          if (!r.ok) throw new Error(`HTTP ${r.status}`);
          return r.text();
        }),
        fetchJsonWithTimeout(wikiUrl, {}, searchTimeoutMs, fetchImpl),
        fetchJsonWithTimeout(hnUrl, {}, searchTimeoutMs, fetchImpl),
        fetchTechFeeds
          ? fetchWithTimeout(arsUrl, { headers: browserHeaders }, searchTimeoutMs, fetchImpl).then(
              async (r) => {
                if (!r.ok) throw new Error(`HTTP ${r.status}`);
                return r.text();
              }
            )
          : Promise.resolve(""),
        fetchTechFeeds
          ? fetchWithTimeout(tcUrl, { headers: browserHeaders }, searchTimeoutMs, fetchImpl).then(
              async (r) => {
                if (!r.ok) throw new Error(`HTTP ${r.status}`);
                return r.text();
              }
            )
          : Promise.resolve("")
      ]);

      const decodeDdgUrl = (rawHref) => {
        const decoded = decodeHtmlEntities(String(rawHref || "").trim());
        if (!decoded) return null;
        try {
          const full = decoded.startsWith("//") ? `https:${decoded}` : decoded;
          const parsed = new URL(full);
          const uddg = parsed.searchParams.get("uddg");
          return uddg || parsed.toString();
        } catch {
          return decoded.startsWith("http") ? decoded : null;
        }
      };

      const unwrapBingNewsUrl = (rawHref) => {
        const decoded = decodeHtmlEntities(String(rawHref || "").trim());
        if (!decoded) return null;
        try {
          const parsed = new URL(decoded);
          const target = parsed.searchParams.get("url");
          return target || decoded;
        } catch {
          return decoded;
        }
      };

      const instantItems = [];
      if (ddgRes.status === "fulfilled" && ddgRes.value) {
        const ddg = ddgRes.value;
        if (ddg.AbstractText) {
          instantItems.push({
            type: "instant_answer",
            title: ddg.Heading || query,
            snippet: ddg.AbstractText,
            url: ddg.AbstractURL || null,
            source: ddg.AbstractSource || "DuckDuckGo"
          });
        }
      }

      const rawWebCandidates = [];
      if (ddgHtmlRes.status === "fulfilled" && ddgHtmlRes.value) {
        const html = ddgHtmlRes.value;
        const blocks = html.split(/<div[^>]*class="[^"]*\bresult\b[^"]*"[^>]*>/i).slice(1);
        for (const block of blocks) {
          if (/result--ad|ad_domain|duckduckgo\.com\/y\.js/i.test(block)) continue;
          const titleMatch =
            block.match(/class="result__a"[^>]*href="([^"]*)"[^>]*>([\s\S]*?)<\/a>/i) ||
            block.match(/href="([^"]*)"[^>]*class="result__a"[^>]*>([\s\S]*?)<\/a>/i) ||
            block.match(/class="result__a"[^>]*>([\s\S]*?)<\/a>/i);
          if (!titleMatch) continue;
          const url = titleMatch.length >= 3 ? decodeDdgUrl(titleMatch[1]) : null;
          const rawTitle = titleMatch.length >= 3 ? titleMatch[2] : titleMatch[1];
          const title = decodeHtmlEntities(rawTitle.replace(/<[^>]+>/g, "").trim());
          const snippetMatch = block.match(/class="result__snippet"[^>]*>([\s\S]*?)<\/(?:a|div|span)>/i);
          const snippet = snippetMatch
            ? decodeHtmlEntities(snippetMatch[1].replace(/<[^>]+>/g, "").trim())
            : "";
          if (title && (snippet || url)) {
            rawWebCandidates.push({ type: "web", title, url, snippet });
          }
        }
      }

      if (ddgLiteRes.status === "fulfilled" && ddgLiteRes.value) {
        const liteHtml = ddgLiteRes.value;
        const linkRe = /<a\b([^>]*\bresult-link\b[^>]*)>([\s\S]*?)<\/a>/gi;
        const linkHits = [];
        let m;
        while ((m = linkRe.exec(liteHtml)) !== null) {
          const attrs = m[1] || "";
          const hrefMatch = attrs.match(/\bhref\s*=\s*["']([^"']+)["']/i);
          const url = hrefMatch ? decodeDdgUrl(hrefMatch[1]) : null;
          const title = decodeHtmlEntities(m[2].replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim());
          if (!title) continue;
          const afterSlice = liteHtml.slice(m.index, m.index + 1600);
          const snipMatch = afterSlice.match(/class\s*=\s*["'][^"']*result-snippet[^"']*["'][^>]*>([\s\S]*?)<\/td>/i);
          const snippet = snipMatch
            ? decodeHtmlEntities(snipMatch[1].replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim())
            : "";
          linkHits.push({ type: "web", title, url, snippet });
        }
        for (const item of linkHits) {
          if (item.title && (item.snippet || item.url)) {
            rawWebCandidates.push(item);
          }
        }
      }

      let ddgWebItems = rawWebCandidates
        .map((item) => ({ item, score: scoreWebRelevance(item) }))
        .filter((entry) => entry.item.title && (entry.item.snippet || entry.item.url) && entry.score > 0)
        .sort((a, b) => b.score - a.score || (b.item.snippet?.length || 0) - (a.item.snippet?.length || 0))
        .map((entry) => entry.item)
        .slice(0, Math.max(4, maxResults));

      let bingWebItems = [];
      let rawBingCandidates = [];
      if (bingRes.status === "fulfilled" && bingRes.value) {
        const bingXml = bingRes.value;
        const bingMatches = [
          ...bingXml.matchAll(
            /<item>[\s\S]*?<title>(?:<!\[CDATA\[)?([\s\S]*?)(?:\]\]>)?<\/title>[\s\S]*?<link>([\s\S]*?)<\/link>[\s\S]*?<description>(?:<!\[CDATA\[)?([\s\S]*?)(?:\]\]>)?<\/description>[\s\S]*?<\/item>/g
          )
        ];

        rawBingCandidates = bingMatches
          .map((match) => ({
            type: "web",
            title: decodeHtmlEntities(match[1].replace(/<[^>]+>/g, "").trim()),
            url: decodeHtmlEntities(match[2].trim()),
            snippet: decodeHtmlEntities(match[3].replace(/<[^>]+>/g, "").trim())
          }))
          .filter(
            (item) =>
              item.title &&
              item.snippet &&
              !/maximum size for results shown in Google searches/i.test(item.snippet)
          );

        bingWebItems = rawBingCandidates
          .map((item) => ({ item, score: scoreWebRelevance(item) }))
          .filter((entry) => entry.score > 0)
          .sort((a, b) => b.score - a.score || b.item.snippet.length - a.item.snippet.length)
          .map((entry) => entry.item)
          .slice(0, 4);
      }

      // If strict threshold matched 0 web items for a commerce/travel query, relax to 1 term match
      if (ddgWebItems.length === 0 && bingWebItems.length === 0 && isCommerceOrTravelQuery) {
        ddgWebItems = rawWebCandidates
          .map((item) => ({ item, score: scoreWebRelevance(item, { relaxThreshold: true }) }))
          .filter((entry) => entry.score > 0)
          .sort((a, b) => b.score - a.score)
          .map((entry) => entry.item)
          .slice(0, 4);
        bingWebItems = rawBingCandidates
          .map((item) => ({ item, score: scoreWebRelevance(item, { relaxThreshold: true }) }))
          .filter((entry) => entry.score > 0)
          .sort((a, b) => b.score - a.score)
          .map((entry) => entry.item)
          .slice(0, 4);
      }

      const newsItems = [];
      const parseRssFeed = (xml, defaultSource, limit = 5, includeDescription = false, unwrapUrl = null) => {
        if (!xml) return [];
        const out = [];
        for (const match of [...xml.matchAll(/<item>([\s\S]*?)<\/item>/g)].slice(0, limit)) {
          const block = match[1];
          const titleMatch = block.match(/<title>(?:<!\[CDATA\[)?([\s\S]*?)(?:\]\]>)?<\/title>/);
          const linkMatch = block.match(/<link>([\s\S]*?)<\/link>/);
          const pubMatch = block.match(/<pubDate>([\s\S]*?)<\/pubDate>/);
          const sourceMatch = block.match(/<source[^>]*>(?:<!\[CDATA\[)?([\s\S]*?)(?:\]\]>)?<\/source>/);
          const descMatch = includeDescription
            ? block.match(/<description>(?:<!\[CDATA\[)?([\s\S]*?)(?:\]\]>)?<\/description>/)
            : null;
          if (!titleMatch) continue;
          const rawUrl = linkMatch ? decodeHtmlEntities(linkMatch[1].trim()) : null;
          const unwrappedUrl = rawUrl && unwrapUrl ? unwrapUrl(rawUrl) : rawUrl;
          const finalUrl =
            unwrappedUrl &&
            /^https:\/\/news\.google\.com\/rss\/articles\//i.test(unwrappedUrl) &&
            unwrappedUrl.length > 140
              ? null
              : unwrappedUrl;
          const entry = {
            type: "news",
            title: decodeHtmlEntities(titleMatch[1].trim()),
            source: sourceMatch ? decodeHtmlEntities(sourceMatch[1].trim()) : defaultSource,
            url: finalUrl,
            publishedAt: pubMatch ? pubMatch[1].trim() : null
          };
          if (descMatch) {
            const snippet = decodeHtmlEntities(descMatch[1].replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim()).slice(0, 260);
            if (snippet) entry.snippet = snippet;
          }
          out.push(entry);
        }
        return out;
      };

      const aiFeedFilter = (item) =>
        isBroadTechNews ||
        /\b(?:ai|artificial\s+intelligence|openai|anthropic|google|gemini|mistral|llm|gpt|claude|model|nvidia|meta)\b/i.test(
          `${item.title} ${item.snippet || ""}`
        );

      if (fetchTechFeeds) {
        if (arsRes.status === "fulfilled" && arsRes.value) {
          newsItems.push(...parseRssFeed(arsRes.value, "Ars Technica", 6, true).filter(aiFeedFilter).slice(0, 4));
        }
        if (tcRes.status === "fulfilled" && tcRes.value) {
          newsItems.push(...parseRssFeed(tcRes.value, "TechCrunch", 6, true).filter(aiFeedFilter).slice(0, 4));
        }
      }
      if (bingNewsRes.status === "fulfilled" && bingNewsRes.value) {
        const bingNewsParsed = parseRssFeed(
          bingNewsRes.value,
          "Bing News",
          6,
          true,
          unwrapBingNewsUrl
        ).filter((item) => isBroadTechNews || scoreWebRelevance(item) > 0);
        newsItems.push(...bingNewsParsed);
      }
      if (gnewsRes.status === "fulfilled" && gnewsRes.value) {
        newsItems.push(...parseRssFeed(gnewsRes.value, "Google News", isBroadTechNews ? 4 : 8));
      }

      if (!isBroadTechNews && newsItems.length > 1 && significantTerms.length > 0) {
        newsItems.sort((a, b) => {
          const scoreItem = (it) => {
            const hay = `${it.title || ""} ${it.snippet || ""} ${it.source || ""} ${it.url || ""}`.toLowerCase();
            const termScore = significantTerms.reduce(
              (acc, t) => acc + (hay.includes(t) ? (/\d/.test(t) ? 3 : 1) : 0),
              0
            );
            const snippetBonus = it.snippet ? 2 : 0;
            const stalePenalty =
              !queryRequestsOldYear && STALE_YEAR_IN_TITLE.test(hay) ? -3 : 0;
            const freshBonus =
              !queryRequestsOldYear && /\b2026\b/.test(hay) ? 2 : 0;
            return (
              termScore +
              snippetBonus +
              freshBonus +
              stalePenalty +
              getOfficialSourceBonus(it.url)
            );
          };
          return scoreItem(b) - scoreItem(a);
        });
      }

      const hnItems = [];
      if (hnRes.status === "fulfilled" && Array.isArray(hnRes.value?.hits)) {
        for (const hit of hnRes.value.hits) {
          if (!hit?.title) continue;
          const url = hit.url || `https://news.ycombinator.com/item?id=${hit.objectID}`;
          const item = {
            type: isBroadTechNews ? "news" : "web",
            title: hit.title,
            source: "Hacker News",
            url,
            publishedAt: hit.created_at || null,
            snippet: hit.story_text
              ? decodeHtmlEntities(String(hit.story_text).replace(/<[^>]+>/g, " ").trim()).slice(0, 220)
              : `Hacker News discussion (${hit.points || 0} points)`
          };
          if (isBroadTechNews || scoreWebRelevance(item) > 0) {
            hnItems.push(item);
          }
        }
      }

      const wikiItems = [];
      if (wikiRes.status === "fulfilled" && wikiRes.value?.query?.search?.length) {
        for (const item of wikiRes.value.query.search.slice(0, 2)) {
          const cleanSnippet = decodeHtmlEntities(
            String(item.snippet || "").replace(/<[^>]+>/g, "")
          ).trim();
          wikiItems.push({
            type: "encyclopedia",
            title: item.title,
            url: `https://en.wikipedia.org/wiki/${encodeURIComponent(item.title.replace(/\s+/g, "_"))}`,
            snippet: cleanSnippet
          });
        }
      }

      const results = [];
      const seenTitles = new Set();
      const pushUnique = (item) => {
        const key = `${String(item?.title || "").toLowerCase().trim()}|${String(item?.url || "").toLowerCase().trim()}`;
        if (!item?.title || seenTitles.has(key)) return;
        seenTitles.add(key);
        results.push(item);
      };

      const webCount = instantItems.length + ddgWebItems.length + bingWebItems.length;
      if (isNewsOrHeadlineQuery) {
        for (const item of newsItems.slice(0, 5)) pushUnique(item);
        for (const item of ddgWebItems.slice(0, 3)) pushUnique(item);
        for (const item of bingWebItems.slice(0, 2)) pushUnique(item);
        for (const item of hnItems.slice(0, 2)) pushUnique(item);
        for (const item of instantItems) pushUnique(item);
      } else {
        for (const item of instantItems) pushUnique(item);
        for (const item of ddgWebItems) pushUnique(item);
        for (const item of bingWebItems) pushUnique(item);
        for (const item of newsItems.slice(0, webCount < 2 ? 8 : 4)) pushUnique(item);
        for (const item of hnItems.slice(0, 2)) pushUnique(item);
        for (const item of wikiItems) pushUnique(item);
      }

      if (results.length === 0) {
        const anyError = [ddgHtmlRes, ddgLiteRes, bingRes, bingNewsRes, ddgRes, gnewsRes, wikiRes].find(
          (r) => r.status === "rejected"
        );
        return {
          ok: false,
          error: anyError ? "SEARCH_API_ERROR" : "NO_SEARCH_RESULTS",
          query,
          message: anyError
            ? `Search request failed: ${anyError.reason?.message || "Upstream error"}`
            : `No live search results were found for "${query}".`
        };
      }

      return {
        ok: true,
        source: "Live Web Search (DuckDuckGo / Bing / Bing News / Google News / Tech Feeds / Wikipedia)",
        query,
        results: results.slice(0, 10)
      };
    }
  };

  const convertCurrency = {
    name: "convertCurrency",
    description: "Convert money between currencies using live exchange rates (e.g. USD to INR).",
    parameters: {
      type: "object",
      properties: {
        amount: {
          type: "number",
          description: "Amount to convert (default 1)"
        },
        from: {
          type: "string",
          description: "Source currency code/name e.g. USD, EUR, dollar"
        },
        to: {
          type: "string",
          description: "Target currency code/name e.g. INR, USD, rupee"
        }
      }
    },
    function: async (args = {}) => {
      const amountVal = coerceOptionalNumber(args?.amount);
      const amount = amountVal === null ? 1 : amountVal;
      const from = normalizeCurrencyCode(args?.from);
      const to = normalizeCurrencyCode(args?.to);

      if (!from || !to) {
        return {
          ok: false,
          error: "INVALID_CURRENCY",
          message: "Please specify valid source and target currencies (for example USD to INR)."
        };
      }
      if (!Number.isFinite(amount) || amount <= 0) {
        return {
          ok: false,
          error: "INVALID_AMOUNT",
          message: "Please provide a positive amount to convert."
        };
      }

      if (from === to) {
        return {
          ok: true,
          source: "identity",
          amount,
          from,
          to,
          rate: 1,
          convertedAmount: Number(amount.toFixed(2))
        };
      }

      try {
        const url = `https://open.er-api.com/v6/latest/${encodeURIComponent(from)}`;
        const data = await fetchJsonWithTimeout(url, {}, timeoutMs, fetchImpl);
        const rate = data?.rates?.[to];

        if (data?.result !== "success" || typeof rate !== "number" || !Number.isFinite(rate)) {
          return {
            ok: false,
            error: "CURRENCY_NOT_FOUND",
            from,
            to,
            message: `Live exchange rate from ${from} to ${to} was not available.`
          };
        }

        const convertedAmount = amount * rate;
        return {
          ok: true,
          source: "open.er-api.com",
          url,
          amount,
          from,
          to,
          rate: Number(rate.toFixed(6)),
          convertedAmount: Number(convertedAmount.toFixed(2)),
          updatedAtUtc: data.time_last_update_utc || null
        };
      } catch (error) {
        return {
          ok: false,
          error: "CURRENCY_API_ERROR",
          from,
          to,
          message: `Unable to fetch live exchange rate: ${error.message}`
        };
      }
    }
  };

  const analyzeStock = {
    name: "analyzeStock",
    description: "Analyze stock, ETF, or index with live price, 52W range, 1W/1M/3M return, 20/50 SMA, trend, and news.",
    parameters: {
      type: "object",
      properties: {
        query: {
          type: "string",
          description: "Company, ETF, or index name"
        },
        symbol: {
          type: "string",
          description: "Optional ticker e.g. HDFCSILVER.NS, NVDA"
        }
      }
    },
    function: async (args = {}) => {
      return fetchLiveStockDetails({
        query: args?.query,
        symbol: args?.symbol,
        includeAnalysis: true,
        fetchImpl,
        timeoutMs
      });
    }
  };

  const fetchWebpage = {
    name: "fetchWebpage",
    description: "Read a public http/https webpage, returning title, headings, tables, links, and text excerpt.",
    parameters: {
      type: "object",
      properties: {
        url: {
          type: "string",
          description: "Full http:// or https:// URL"
        },
        focus: {
          type: "string",
          description: "Optional keywords to prioritize"
        }
      }
    },
    function: async (args = {}) => {
      const rawUrl = coerceOptionalString(args?.url);
      const focus = coerceOptionalString(args?.focus);
      if (!rawUrl) {
        return {
          ok: false,
          error: "MISSING_URL",
          message: "Please provide an http or https webpage URL to open."
        };
      }

      let parsedUrl;
      try {
        parsedUrl = new URL(rawUrl.startsWith("http") ? rawUrl : `https://${rawUrl}`);
      } catch {
        return {
          ok: false,
          error: "INVALID_URL",
          url: rawUrl,
          message: `The URL "${rawUrl}" is not valid.`
        };
      }

      if (parsedUrl.protocol !== "http:" && parsedUrl.protocol !== "https:") {
        return {
          ok: false,
          error: "UNSUPPORTED_PROTOCOL",
          url: parsedUrl.toString(),
          message: "Only HTTP and HTTPS webpage URLs are supported."
        };
      }

      const host = parsedUrl.hostname.toLowerCase();
      if (
        host === "localhost" ||
        host.endsWith(".local") ||
        host === "[::1]" ||
        /^127\./.test(host) ||
        /^10\./.test(host) ||
        /^192\.168\./.test(host) ||
        /^169\.254\./.test(host) ||
        /^172\.(1[6-9]|2\d|3[0-1])\./.test(host)
      ) {
        return {
          ok: false,
          error: "BLOCKED_URL",
          url: parsedUrl.toString(),
          message: "Cannot open private or local network URLs."
        };
      }

      if (/\.pdf(?:$|\?)/i.test(parsedUrl.pathname)) {
        return {
          ok: false,
          error: "BINARY_PDF_UNSUPPORTED",
          url: parsedUrl.toString(),
          message:
            "This URL points to a binary PDF document. Use webSearch to find HTML specification pages or documentation summaries instead."
        };
      }

      try {
        const response = await fetchWithTimeout(
          parsedUrl.toString(),
          {
            headers: {
              "User-Agent":
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
              Accept: "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.8",
              "Accept-Language": "en-IN,en;q=0.9"
            },
            redirect: "follow"
          },
          Math.min(timeoutMs, 4500),
          fetchImpl
        );

        if (!response.ok) {
          return {
            ok: false,
            error: "WEBPAGE_HTTP_ERROR",
            url: parsedUrl.toString(),
            status: response.status,
            message: `Unable to open webpage (HTTP ${response.status}).`
          };
        }

        const contentType = String(response.headers?.get?.("content-type") || "").toLowerCase();
        if (contentType.includes("application/pdf")) {
          await response.body?.cancel?.().catch(() => {});
          return {
            ok: false,
            error: "BINARY_PDF_UNSUPPORTED",
            url: response.url || parsedUrl.toString(),
            message:
              "This webpage returned a binary PDF file. Use webSearch to find HTML specification summaries instead."
          };
        }

        const rawHtml = (await response.text()).slice(0, 300000);
        const finalUrl = response.url || parsedUrl.toString();

        const titleMatch = rawHtml.match(/<title[^>]*>([\s\S]*?)<\/title>/i);
        const title = titleMatch
          ? decodeHtmlEntities(titleMatch[1].replace(/<[^>]+>/g, "").trim())
          : finalUrl;

        const authorMatch =
          rawHtml.match(/<meta[^>]+name=["']author["'][^>]+content=["']([^"']+)["']/i) ||
          rawHtml.match(/<meta[^>]+content=["']([^"']+)["'][^>]+name=["']author["']/i) ||
          rawHtml.match(/<meta[^>]+property=["']article:author["'][^>]+content=["']([^"']+)["']/i) ||
          rawHtml.match(/rel=["']author["'][^>]*>([^<]{2,60})</i);
        const author = authorMatch ? decodeHtmlEntities(authorMatch[1].trim()) : null;

        const publishedMatch =
          rawHtml.match(/<meta[^>]+property=["']article:published_time["'][^>]+content=["']([^"']+)["']/i) ||
          rawHtml.match(/<meta[^>]+name=["'](?:date|pubdate|publishdate)["'][^>]+content=["']([^"']+)["']/i) ||
          rawHtml.match(/<time[^>]+datetime=["']([^"']+)["']/i);
        const publishedAt = publishedMatch ? decodeHtmlEntities(publishedMatch[1].trim()) : null;

        const cleanedHtml = rawHtml
          .replace(/<script[\s\S]*?<\/script>/gi, " ")
          .replace(/<style[\s\S]*?<\/style>/gi, " ")
          .replace(/<noscript[\s\S]*?<\/noscript>/gi, " ")
          .replace(/<svg[\s\S]*?<\/svg>/gi, " ");

        const headings = [];
        const seenHeadings = new Set();
        for (const hm of cleanedHtml.matchAll(/<h[1-3][^>]*>([\s\S]*?)<\/h[1-3]>/gi)) {
          const hText = decodeHtmlEntities(hm[1].replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim());
          if (hText && hText.length >= 2 && hText.length <= 160 && !seenHeadings.has(hText.toLowerCase())) {
            seenHeadings.add(hText.toLowerCase());
            headings.push(hText);
            if (headings.length >= 20) break;
          }
        }

        const bodyHtmlWithoutChrome = cleanedHtml
          .replace(/<nav[\s\S]*?<\/nav>/gi, " ")
          .replace(/<header[\s\S]*?<\/header>/gi, " ")
          .replace(/<footer[\s\S]*?<\/footer>/gi, " ");

        const links = [];
        const seenLinks = new Set();
        for (const lm of bodyHtmlWithoutChrome.matchAll(/<a[^>]*href="([^"#][^"]*)"[^>]*>([\s\S]*?)<\/a>/gi)) {
          const anchorText = decodeHtmlEntities(
            lm[2].replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim()
          );
          if (!anchorText || anchorText.length < 3 || anchorText.length > 100) continue;
          try {
            const absUrl = new URL(decodeHtmlEntities(lm[1].trim()), finalUrl).toString();
            if (!/^https?:\/\//i.test(absUrl) || seenLinks.has(absUrl)) continue;
            seenLinks.add(absUrl);
            links.push({ text: anchorText, url: absUrl });
            if (links.length >= 15) break;
          } catch {
            // Skip invalid relative links
          }
        }

        const tables = [];
        for (const tm of bodyHtmlWithoutChrome.matchAll(/<table([^>]*)>([\s\S]*?)<\/table>/gi)) {
          const attrs = tm[1] || "";
          if (/\b(?:ambox|navbox|sidebar|toc|metadata)\b/i.test(attrs)) continue;
          const rows = [];
          for (const rm of tm[2].matchAll(/<tr[^>]*>([\s\S]*?)<\/tr>/gi)) {
            const cells = [];
            for (const cm of rm[1].matchAll(/<(?:th|td)[^>]*>([\s\S]*?)<\/(?:th|td)>/gi)) {
              const cellText = decodeHtmlEntities(
                cm[1].replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim()
              );
              cells.push(cellText);
            }
            if (cells.length >= 2 && cells.some((c) => c.length > 0)) {
              rows.push(cells.slice(0, 8).join(" | "));
            }
            if (rows.length >= 15) break;
          }
          if (rows.length >= 3) {
            tables.push(rows);
            if (tables.length >= 2) break;
          }
        }

        const bodyHtml = bodyHtmlWithoutChrome
          .replace(/\s+data-mw='[^']*'/gi, "")
          .replace(/\s+data-mw="[^"]*"/gi, "")
          .replace(/<\/(?:td|th)>/gi, " | ")
          .replace(/<\/(?:p|div|li|tr|h[1-6]|section|article|br)>/gi, "\n");

        const plainText = decodeHtmlEntities(bodyHtml.replace(/<[^>]+>/g, " "))
          .replace(/[ \t]+/g, " ")
          .replace(/\n\s*\n+/g, "\n")
          .trim();

        let excerpt = plainText.slice(0, 5500);
        if (focus && plainText.length > 5500) {
          const focusTerms = focus
            .toLowerCase()
            .split(/\s+/)
            .filter((w) => w.length >= 3);
          const lines = plainText.split("\n").filter((l) => l.trim().length > 20);
          const scored = lines
            .map((line, idx) => {
              const lower = line.toLowerCase();
              const hits = focusTerms.reduce(
                (acc, term) => acc + (lower.includes(term) ? (/\d/.test(term) ? 3 : 1) : 0),
                0
              );
              return { line, idx, hits };
            })
            .filter((item) => item.hits > 0)
            .sort((a, b) => b.hits - a.hits || a.idx - b.idx)
            .slice(0, 18)
            .sort((a, b) => a.idx - b.idx);

          if (scored.length > 0) {
            const focusedText = scored.map((s) => s.line).join("\n").slice(0, 4200);
            if (focusedText.length >= 1200) {
              excerpt = `${plainText.slice(0, 1100)}\n...\n${focusedText}`;
            }
          }
        }

        if (!excerpt && headings.length === 0) {
          return {
            ok: false,
            error: "EMPTY_WEBPAGE_CONTENT",
            url: finalUrl,
            message: "The webpage loaded but did not contain readable text."
          };
        }

        return {
          ok: true,
          url: finalUrl,
          title,
          ...(author ? { author } : {}),
          ...(publishedAt ? { publishedAt } : {}),
          headings,
          ...(tables.length > 0 ? { tables } : {}),
          links,
          content: excerpt
        };
      } catch (error) {
        return {
          ok: false,
          error: "WEBPAGE_FETCH_ERROR",
          url: parsedUrl.toString(),
          message: `Unable to read webpage "${parsedUrl.toString()}": ${error.message}`
        };
      }
    }
  };

  const getDateKey = () => nowProvider().toISOString().slice(0, 10);

  const cachedGetWikiSummary = withToolCache(getWikiSummary, {
    cache,
    ttlMs: CACHE_TTLS_MS.HOLIDAYS_AND_CALENDAR,
    waitUntil,
    keyBuilder: (args) => normalizeCacheText(args?.topic) || null
  });

  const cachedGetPublicHolidays = withToolCache(getPublicHolidays, {
    cache,
    ttlMs: CACHE_TTLS_MS.HOLIDAYS_AND_CALENDAR,
    waitUntil,
    keyBuilder: (args) => {
      const country = normalizeCacheText(args?.country) || "india";
      const year = coerceOptionalNumber(args?.year) || "";
      return `${getDateKey()}\0${country}\0${year}`;
    }
  });

  const cachedGetWordDefinition = withToolCache(getWordDefinition, {
    cache,
    ttlMs: CACHE_TTLS_MS.STATIC_FAQ,
    waitUntil,
    keyBuilder: (args) => normalizeCacheText(args?.word) || null
  });

  const cachedWebSearch = withToolCache(webSearch, {
    cache,
    ttlMs: CACHE_TTLS_MS.SEARCH_AND_FX,
    waitUntil,
    keyBuilder: (args) => {
      const query = normalizeCacheText(args?.query);
      if (!query) return null;
      const maxResults = coerceOptionalNumber(args?.maxResults) || 5;
      return `${getDateKey()}\0${query}\0${maxResults}`;
    }
  });

  const cachedFetchWebpage = withToolCache(fetchWebpage, {
    cache,
    ttlMs: CACHE_TTLS_MS.SEARCH_AND_FX,
    waitUntil,
    keyBuilder: (args) => {
      const url = coerceOptionalString(args?.url);
      if (!url) return null;
      const focus = normalizeCacheText(args?.focus);
      return `${url}\0${focus}`;
    }
  });

  const cachedConvertCurrency = withToolCache(convertCurrency, {
    cache,
    ttlMs: CACHE_TTLS_MS.SEARCH_AND_FX,
    waitUntil,
    keyBuilder: (args) => {
      const amount = coerceOptionalNumber(args?.amount) ?? 1;
      const from = normalizeCurrencyCode(args?.from);
      const to = normalizeCurrencyCode(args?.to);
      if (!from || !to) return null;
      return `${amount}\0${from}\0${to}`;
    }
  });

  const cachedAnalyzeStock = withToolCache(analyzeStock, {
    cache,
    ttlMs: CACHE_TTLS_MS.STOCK_QUOTE,
    waitUntil,
    keyBuilder: (args) => normalizeCacheText(args?.query) || null
  });

  const lifestyleTools = createLifestyleTools({
    preferenceStore: activePreferenceStore,
    profileId,
    webSearchTool: cachedWebSearch,
    fetchWebpageTool: cachedFetchWebpage,
    nowProvider
  });

  const commerceTravelTools = createCommerceTravelTools({
    fetchImpl,
    env,
    nowProvider,
    timeoutMs: DEFAULT_HTTP_TIMEOUT_MS,
    webSearchTool: cachedWebSearch,
    preferenceStore: activePreferenceStore,
    profileId,
    cache,
    waitUntil,
    storageStore: activeStorageStore,
    eightActorsService: activeEightActorsService,
    directArgsProvider
  });

  return [
    cachedGetWikiSummary,
    cachedGetPublicHolidays,
    cachedGetWordDefinition,
    cachedWebSearch,
    cachedFetchWebpage,
    cachedConvertCurrency,
    cachedAnalyzeStock,
    ...lifestyleTools,
    ...commerceTravelTools
  ];
}
