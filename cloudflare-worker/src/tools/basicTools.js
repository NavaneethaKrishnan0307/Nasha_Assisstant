import { CACHE_TTLS_MS, normalizeCacheText, withToolCache } from "../cache.js";
import {
  coerceOptionalNumber,
  coerceOptionalString,
  DEFAULT_HTTP_TIMEOUT_MS,
  fetchJsonWithTimeout
} from "../utils.js";
import { fetchLiveStockDetails } from "./stockService.js";

const TROY_OUNCE_IN_GRAMS = 31.1034768;

const CITY_TIMEZONE_MAP = {
  india: "Asia/Kolkata",
  chennai: "Asia/Kolkata",
  mumbai: "Asia/Kolkata",
  delhi: "Asia/Kolkata",
  "new delhi": "Asia/Kolkata",
  bengaluru: "Asia/Kolkata",
  bangalore: "Asia/Kolkata",
  hyderabad: "Asia/Kolkata",
  kolkata: "Asia/Kolkata",
  pune: "Asia/Kolkata",
  kochi: "Asia/Kolkata",
  ahmedabad: "Asia/Kolkata",
  london: "Europe/London",
  uk: "Europe/London",
  paris: "Europe/Paris",
  berlin: "Europe/Berlin",
  dubai: "Asia/Dubai",
  abu_dhabi: "Asia/Dubai",
  "abu dhabi": "Asia/Dubai",
  singapore: "Asia/Singapore",
  tokyo: "Asia/Tokyo",
  sydney: "Australia/Sydney",
  melbourne: "Australia/Melbourne",
  "new york": "America/New_York",
  nyc: "America/New_York",
  "los angeles": "America/Los_Angeles",
  chicago: "America/Chicago",
  toronto: "America/Toronto",
  utc: "UTC",
  gmt: "UTC"
};

const CURRENCY_ALIASES = {
  india: "INR",
  indian: "INR",
  rupee: "INR",
  rupees: "INR",
  rs: "INR",
  inr: "INR",
  "₹": "INR",
  us: "USD",
  usa: "USD",
  dollar: "USD",
  dollars: "USD",
  usd: "USD",
  "$": "USD",
  uae: "AED",
  dubai: "AED",
  dirham: "AED",
  dirhams: "AED",
  aed: "AED",
  uk: "GBP",
  pound: "GBP",
  pounds: "GBP",
  gbp: "GBP",
  "£": "GBP",
  euro: "EUR",
  euros: "EUR",
  eur: "EUR",
  "€": "EUR",
  singapore: "SGD",
  sgd: "SGD",
  japan: "JPY",
  yen: "JPY",
  jpy: "JPY",
  australia: "AUD",
  aud: "AUD",
  canada: "CAD",
  cad: "CAD",
  saudi: "SAR",
  sar: "SAR"
};

const WMO_WEATHER_DESCRIPTIONS = {
  0: "clear sky",
  1: "mainly clear",
  2: "partly cloudy",
  3: "overcast",
  45: "foggy",
  48: "depositing rime fog",
  51: "light drizzle",
  53: "moderate drizzle",
  55: "dense drizzle",
  56: "light freezing drizzle",
  57: "dense freezing drizzle",
  61: "light rain",
  63: "moderate rain",
  65: "heavy rain",
  66: "light freezing rain",
  67: "heavy freezing rain",
  71: "light snow",
  73: "moderate snow",
  75: "heavy snow",
  77: "snow grains",
  80: "light rain showers",
  81: "moderate rain showers",
  82: "violent rain showers",
  85: "light snow showers",
  86: "heavy snow showers",
  95: "thunderstorm",
  96: "thunderstorm with light hail",
  99: "thunderstorm with heavy hail"
};

export function describeWeatherCode(code) {
  if (code === null || code === undefined) return "unknown conditions";
  return WMO_WEATHER_DESCRIPTIONS[Number(code)] || "variable cloudiness";
}

export function normalizeGoldCurrency(rawCurrency) {
  const cleaned = coerceOptionalString(rawCurrency);
  if (!cleaned) return "INR";
  const lower = cleaned.toLowerCase();
  if (CURRENCY_ALIASES[lower]) return CURRENCY_ALIASES[lower];
  if (/^[a-z]{3}$/i.test(cleaned)) return cleaned.toUpperCase();
  return "INR";
}

function isValidTimeZone(timeZone) {
  try {
    new Intl.DateTimeFormat("en-US", { timeZone }).format(new Date());
    return true;
  } catch {
    return false;
  }
}

async function resolveTimeZone({ timezone, city, fetchImpl, timeoutMs }) {
  const tzInput = coerceOptionalString(timezone);
  if (tzInput) {
    if (isValidTimeZone(tzInput)) {
      return { timeZone: tzInput, locationLabel: tzInput };
    }
    const mapped = CITY_TIMEZONE_MAP[tzInput.toLowerCase()];
    if (mapped && isValidTimeZone(mapped)) {
      return { timeZone: mapped, locationLabel: tzInput };
    }
    return { error: `Unknown timezone "${tzInput}".` };
  }

  const cityInput = coerceOptionalString(city);
  if (!cityInput) {
    return { timeZone: "Asia/Kolkata", locationLabel: "India (IST)" };
  }

  const mapped = CITY_TIMEZONE_MAP[cityInput.toLowerCase()];
  if (mapped && isValidTimeZone(mapped)) {
    return { timeZone: mapped, locationLabel: cityInput };
  }

  try {
    const geoUrl = `https://geocoding-api.open-meteo.com/v1/search?name=${encodeURIComponent(
      cityInput
    )}&count=1&language=en&format=json`;
    const geoData = await fetchJsonWithTimeout(geoUrl, {}, timeoutMs, fetchImpl);
    const match = geoData?.results?.[0];
    if (match?.timezone && isValidTimeZone(match.timezone)) {
      const label = [match.name, match.country].filter(Boolean).join(", ");
      return { timeZone: match.timezone, locationLabel: label || cityInput };
    }
  } catch {
    // Fall through to structured error
  }

  return { error: `Could not resolve a timezone for "${cityInput}".` };
}

function pickBestGeocodingResult(results, rawCity) {
  if (!Array.isArray(results) || results.length === 0) return null;
  const normalizedQuery = rawCity.trim().toLowerCase();
  const exact = results.find((item) => item.name?.toLowerCase() === normalizedQuery);
  return exact || results[0];
}

export function createBasicTools({
  fetchImpl = fetch,
  env = {},
  nowProvider = () => new Date(),
  timeoutMs = DEFAULT_HTTP_TIMEOUT_MS,
  cache = null,
  waitUntil = null
} = {}) {
  const getCurrentDateTime = {
    name: "getCurrentDateTime",
    description: "Get live date, weekday, and time for a city or IANA timezone (default Asia/Kolkata).",
    parameters: {
      type: "object",
      properties: {
        timezone: {
          type: "string",
          description: "IANA timezone e.g. Asia/Kolkata, Europe/London"
        },
        city: {
          type: "string",
          description: "City or country name for local time"
        }
      }
    },
    function: async (args = {}) => {
      const resolution = await resolveTimeZone({
        timezone: args?.timezone,
        city: args?.city,
        fetchImpl,
        timeoutMs
      });

      if (resolution.error) {
        return {
          ok: false,
          error: "INVALID_TIMEZONE",
          message: resolution.error
        };
      }

      const now = nowProvider();
      const { timeZone, locationLabel } = resolution;

      const dateFormatter = new Intl.DateTimeFormat("en-IN", {
        timeZone,
        year: "numeric",
        month: "long",
        day: "numeric"
      });
      const weekdayFormatter = new Intl.DateTimeFormat("en-US", {
        timeZone,
        weekday: "long"
      });
      const time12Formatter = new Intl.DateTimeFormat("en-US", {
        timeZone,
        hour: "numeric",
        minute: "2-digit",
        hour12: true
      });
      const time24Formatter = new Intl.DateTimeFormat("en-GB", {
        timeZone,
        hour: "2-digit",
        minute: "2-digit",
        hour12: false
      });

      return {
        ok: true,
        location: locationLabel,
        timezone: timeZone,
        dayOfWeek: weekdayFormatter.format(now),
        date: dateFormatter.format(now),
        time12h: time12Formatter.format(now),
        time24h: time24Formatter.format(now),
        isoTimestamp: now.toISOString()
      };
    }
  };

  const getGoldPrice = {
    name: "getGoldPrice",
    description: "Fetch live spot gold rate (24K, 22K, 18K per gram or ounce) in currency like INR or USD.",
    parameters: {
      type: "object",
      properties: {
        currency: {
          type: "string",
          description: "3-letter currency code e.g. INR, USD, AED (default INR)"
        },
        unit: {
          type: "string",
          description: "Weight unit: gram or ounce (default gram)"
        }
      }
    },
    function: async (args = {}) => {
      const currency = normalizeGoldCurrency(args?.currency);
      const preferredUnit = coerceOptionalString(args?.unit).toLowerCase() === "ounce" ? "ounce" : "gram";

      // 1. Optional authenticated GoldAPI.io if secret is configured
      if (env?.GOLD_API_KEY) {
        try {
          const goldApiUrl = `https://www.goldapi.io/api/XAU/${encodeURIComponent(currency)}`;
          const data = await fetchJsonWithTimeout(
            goldApiUrl,
            {
              headers: {
                "x-access-token": env.GOLD_API_KEY,
                Accept: "application/json"
              }
            },
            timeoutMs,
            fetchImpl
          );

          if (typeof data?.price === "number" && Number.isFinite(data.price)) {
            const perGram24K =
              typeof data.price_gram_24k === "number"
                ? data.price_gram_24k
                : data.price / TROY_OUNCE_IN_GRAMS;
            const perGram22K =
              typeof data.price_gram_22k === "number"
                ? data.price_gram_22k
                : perGram24K * (22 / 24);
            const perGram18K =
              typeof data.price_gram_18k === "number"
                ? data.price_gram_18k
                : perGram24K * (18 / 24);

            return {
              ok: true,
              source: "goldapi.io",
              basis: "live spot market",
              currency,
              preferredUnit,
              pricePerTroyOunce: Number(data.price.toFixed(2)),
              pricePerGram24K: Number(perGram24K.toFixed(2)),
              pricePerGram22K: Number(perGram22K.toFixed(2)),
              pricePerGram18K: Number(perGram18K.toFixed(2)),
              pricePer10Grams24K: Number((perGram24K * 10).toFixed(2)),
              pricePer10Grams22K: Number((perGram22K * 10).toFixed(2)),
              updatedAt: data.timestamp
                ? new Date(data.timestamp * 1000).toISOString()
                : new Date().toISOString()
            };
          }
        } catch {
          // Fall back to public spot + FX endpoints below
        }
      }

      // 2. Public live spot price (api.gold-api.com) + live FX conversion (open.er-api.com)
      try {
        const requests = [
          fetchJsonWithTimeout("https://api.gold-api.com/price/XAU", {}, timeoutMs, fetchImpl)
        ];
        if (currency !== "USD") {
          requests.push(
            fetchJsonWithTimeout("https://open.er-api.com/v6/latest/USD", {}, timeoutMs, fetchImpl)
          );
        }

        const [spotData, fxData] = await Promise.all(requests);
        const usdPerOunce = Number(spotData?.price);
        if (!Number.isFinite(usdPerOunce) || usdPerOunce <= 0) {
          return {
            ok: false,
            error: "GOLD_PRICE_UNAVAILABLE",
            message: "Live gold spot price data was unavailable from the upstream provider."
          };
        }

        let fxRate = 1;
        if (currency !== "USD") {
          const rate = fxData?.rates?.[currency];
          if (typeof rate !== "number" || !Number.isFinite(rate) || rate <= 0) {
            return {
              ok: false,
              error: "UNSUPPORTED_CURRENCY",
              message: `Could not obtain live exchange rate for currency ${currency}.`
            };
          }
          fxRate = rate;
        }

        const pricePerOunce = usdPerOunce * fxRate;
        const perGram24K = pricePerOunce / TROY_OUNCE_IN_GRAMS;
        const perGram22K = perGram24K * (22 / 24);
        const perGram18K = perGram24K * (18 / 24);

        return {
          ok: true,
          source: "api.gold-api.com + open.er-api.com",
          basis: "international live spot rate (excludes local jeweller making charges and taxes)",
          currency,
          preferredUnit,
          usdPerTroyOunce: Number(usdPerOunce.toFixed(2)),
          fxRateUsed: Number(fxRate.toFixed(4)),
          pricePerTroyOunce: Number(pricePerOunce.toFixed(2)),
          pricePerGram24K: Number(perGram24K.toFixed(2)),
          pricePerGram22K: Number(perGram22K.toFixed(2)),
          pricePerGram18K: Number(perGram18K.toFixed(2)),
          pricePer10Grams24K: Number((perGram24K * 10).toFixed(2)),
          pricePer10Grams22K: Number((perGram22K * 10).toFixed(2)),
          updatedAt: spotData.updatedAt || new Date().toISOString()
        };
      } catch (error) {
        return {
          ok: false,
          error: "GOLD_API_ERROR",
          message: `Unable to fetch live gold rates right now: ${error.message}`
        };
      }
    }
  };

  const getWeather = {
    name: "getWeather",
    description: "Fetch live weather and 3-day forecast (temp, humidity, wind, rain) for a city via Open-Meteo.",
    parameters: {
      type: "object",
      properties: {
        city: {
          type: "string",
          description: "City name e.g. Chennai, Mumbai, London"
        },
        day: {
          type: "string",
          description: "Timeframe: current, today, tomorrow, or forecast"
        }
      }
    },
    function: async (args = {}) => {
      const city = coerceOptionalString(args?.city);
      const requestedDayRaw = coerceOptionalString(args?.day).toLowerCase();
      const requestedDay = ["current", "today", "tomorrow", "forecast"].includes(requestedDayRaw)
        ? requestedDayRaw
        : "current";

      if (!city) {
        return {
          ok: false,
          error: "MISSING_CITY",
          message: "No city was provided. Please ask the user which city they want the weather for."
        };
      }

      try {
        const geoUrl = `https://geocoding-api.open-meteo.com/v1/search?name=${encodeURIComponent(
          city
        )}&count=5&language=en&format=json`;
        const geoData = await fetchJsonWithTimeout(geoUrl, {}, timeoutMs, fetchImpl);
        const location = pickBestGeocodingResult(geoData?.results, city);

        if (!location) {
          return {
            ok: false,
            error: "CITY_NOT_FOUND",
            city,
            message: `I could not find any city matching "${city}".`
          };
        }

        const forecastParams = new URLSearchParams({
          latitude: String(location.latitude),
          longitude: String(location.longitude),
          current: [
            "temperature_2m",
            "relative_humidity_2m",
            "apparent_temperature",
            "precipitation",
            "rain",
            "weather_code",
            "wind_speed_10m"
          ].join(","),
          daily: [
            "weather_code",
            "temperature_2m_max",
            "temperature_2m_min",
            "precipitation_probability_max",
            "precipitation_sum",
            "wind_speed_10m_max"
          ].join(","),
          timezone: "auto",
          forecast_days: "3"
        });

        const forecastUrl = `https://api.open-meteo.com/v1/forecast?${forecastParams.toString()}`;
        const forecastData = await fetchJsonWithTimeout(forecastUrl, {}, timeoutMs, fetchImpl);

        const current = forecastData?.current;
        const daily = forecastData?.daily;

        if (!current || !daily || !Array.isArray(daily.time) || daily.time.length === 0) {
          return {
            ok: false,
            error: "WEATHER_DATA_MISSING",
            message: `Live forecast data was incomplete for ${location.name}.`
          };
        }

        const buildDailyEntry = (index) => {
          if (index >= daily.time.length) return null;
          return {
            date: daily.time[index],
            condition: describeWeatherCode(daily.weather_code?.[index]),
            highC: daily.temperature_2m_max?.[index] ?? null,
            lowC: daily.temperature_2m_min?.[index] ?? null,
            rainProbabilityPercent: daily.precipitation_probability_max?.[index] ?? null,
            precipitationMm: daily.precipitation_sum?.[index] ?? null,
            windMaxKmh: daily.wind_speed_10m_max?.[index] ?? null
          };
        };

        return {
          ok: true,
          source: "Open-Meteo",
          requestedDay,
          location: {
            name: location.name,
            admin1: location.admin1 || null,
            country: location.country || null,
            latitude: location.latitude,
            longitude: location.longitude,
            timezone: forecastData.timezone || location.timezone || "auto"
          },
          current: {
            observedAt: current.time,
            condition: describeWeatherCode(current.weather_code),
            temperatureC: current.temperature_2m ?? null,
            feelsLikeC: current.apparent_temperature ?? null,
            humidityPercent: current.relative_humidity_2m ?? null,
            windSpeedKmh: current.wind_speed_10m ?? null,
            precipitationMm: current.precipitation ?? null
          },
          today: buildDailyEntry(0),
          tomorrow: buildDailyEntry(1),
          dayAfterTomorrow: buildDailyEntry(2)
        };
      } catch (error) {
        return {
          ok: false,
          error: "WEATHER_API_ERROR",
          city,
          message: `Unable to fetch live weather for "${city}": ${error.message}`
        };
      }
    }
  };

  const getStockQuote = {
    name: "getStockQuote",
    description: "Fetch live stock, ETF, fund, or index quote (price, change, range, MAs, 1W/1M/3M return) for NSE/BSE or global tickers.",
    parameters: {
      type: "object",
      properties: {
        query: {
          type: "string",
          description: "Company, ETF, or index name e.g. HDFC Silver ETF, Reliance, NIFTY 50"
        },
        symbol: {
          type: "string",
          description: "Optional ticker e.g. HDFCSILVER.NS, RELIANCE.NS, AAPL"
        }
      }
    },
    function: async (args = {}) => {
      return fetchLiveStockDetails({
        query: args?.query,
        symbol: args?.symbol,
        includeAnalysis: false,
        fetchImpl,
        timeoutMs
      });
    }
  };

  const DEVICE_ACTION_ALIASES = {
    set_alarm: "set_alarm",
    alarm: "set_alarm",
    set_timer: "set_timer",
    timer: "set_timer",
    make_call: "make_call",
    call: "make_call",
    dial: "make_call",
    send_sms: "send_sms",
    sms: "send_sms",
    text: "send_sms",
    send_whatsapp: "send_whatsapp",
    whatsapp: "send_whatsapp",
    create_calendar_event: "create_calendar_event",
    set_reminder: "create_reminder",
    create_reminder: "create_reminder",
    reminder: "create_reminder",
    calendar: "create_calendar_event",
    play_spotify: "play_spotify",
    play_music: "play_spotify",
    play_song: "play_spotify",
    spotify_play: "play_spotify",
    spotify: "play_spotify",
    media_control: "media_control",
    pause_music: "media_control",
    resume_music: "media_control",
    stop_music: "media_control",
    next_song: "media_control",
    previous_song: "media_control",
    open_app: "open_app",
    launch_app: "open_app",
    open: "open_app",
    toggle_flashlight: "toggle_flashlight",
    flashlight: "toggle_flashlight",
    torch: "toggle_flashlight",
    open_wifi_settings: "open_wifi_settings",
    wifi: "open_wifi_settings",
    open_bluetooth_settings: "open_bluetooth_settings",
    bluetooth: "open_bluetooth_settings"
  };

  const executeDeviceAction = {
    name: "executeDeviceAction",
    description:
      "Run an Android phone action: set_alarm, set_timer, make_call, send_sms, send_whatsapp, create_reminder, create_calendar_event, play_spotify, media_control, open_app, toggle_flashlight, open_wifi_settings, open_bluetooth_settings.",
    parameters: {
      type: "object",
      properties: {
        action: {
          type: "string",
          description:
            "set_alarm, set_timer, make_call, send_sms, send_whatsapp, create_reminder, create_calendar_event, play_spotify, media_control, open_app, toggle_flashlight, open_wifi_settings, open_bluetooth_settings"
        },
        hour: {
          type: "integer",
          description: "24h hour (0-23) for set_alarm"
        },
        minute: {
          type: "integer",
          description: "Minute (0-59) for set_alarm"
        },
        durationSeconds: {
          type: "integer",
          description: "Seconds for set_timer"
        },
        label: {
          type: "string",
          description: "Alarm, timer, or calendar label"
        },
        phoneNumber: {
          type: "string",
          description: "Phone number for call/SMS/WhatsApp"
        },
        contactName: {
          type: "string",
          description: "Contact name if no phone number"
        },
        messageText: {
          type: "string",
          description: "Message body for SMS/WhatsApp"
        },
        date: {
          type: "string",
          description: "YYYY-MM-DD date for calendar event"
        },
        time: {
          type: "string",
          description: "HH:mm 24h time for calendar event"
        },
        appName: {
          type: "string",
          description: "App name for open_app"
        },
        enabled: {
          type: "boolean",
          description: "Flashlight state: true=on, false=off, omit=toggle"
        },
        isGroup: {
          type: "boolean",
          description: "True when sending a WhatsApp message to a WhatsApp group"
        },
        query: {
          type: "string",
          description: "Song, artist, album, or playlist query for play_spotify"
        },
        artist: {
          type: "string",
          description: "Optional artist name for play_spotify"
        },
        title: {
          type: "string",
          description: "Optional song title for play_spotify"
        },
        mediaAction: {
          type: "string",
          description: "play, pause, resume, stop, next, or prev for media_control"
        }
      }
    },
    function: async (args = {}) => {
      const rawAction = coerceOptionalString(args?.action).toLowerCase().replace(/[\s-]+/g, "_");
      const action = DEVICE_ACTION_ALIASES[rawAction] || rawAction;

      if (!action) {
        return {
          ok: false,
          error: "MISSING_ACTION",
          message: "Please specify which phone action you want to perform."
        };
      }

      if (action === "set_alarm") {
        const hour = coerceOptionalNumber(args?.hour);
        const minuteRaw = coerceOptionalNumber(args?.minute);
        const minute = minuteRaw === null ? 0 : Math.trunc(minuteRaw);
        if (hour === null || !Number.isInteger(Math.trunc(hour)) || hour < 0 || hour > 23 || minute < 0 || minute > 59) {
          return {
            ok: false,
            error: "INVALID_ALARM_TIME",
            message: "Please specify a valid hour and minute for the alarm."
          };
        }
        return {
          ok: true,
          clientExecutionRequired: true,
          deviceAction: {
            type: "set_alarm",
            hour: Math.trunc(hour),
            minute,
            label: coerceOptionalString(args?.label) || "LoveBot Alarm"
          }
        };
      }

      if (action === "set_timer") {
        const durationSeconds = coerceOptionalNumber(args?.durationSeconds);
        if (durationSeconds === null || durationSeconds <= 0) {
          return {
            ok: false,
            error: "INVALID_TIMER_DURATION",
            message: "Please specify a positive duration for the timer."
          };
        }
        return {
          ok: true,
          clientExecutionRequired: true,
          deviceAction: {
            type: "set_timer",
            durationSeconds: Math.round(durationSeconds),
            label: coerceOptionalString(args?.label) || "LoveBot Timer"
          }
        };
      }

      if (action === "make_call") {
        const phoneNumber = coerceOptionalString(args?.phoneNumber);
        const contactName = coerceOptionalString(args?.contactName);
        if (!phoneNumber && !contactName) {
          return {
            ok: false,
            error: "MISSING_RECIPIENT",
            message: "Please specify who to call or provide a phone number."
          };
        }
        return {
          ok: true,
          clientExecutionRequired: true,
          deviceAction: {
            type: "make_call",
            ...(phoneNumber ? { phoneNumber } : {}),
            ...(contactName ? { contactName } : {})
          }
        };
      }

      if (action === "send_sms" || action === "send_whatsapp") {
        const phoneNumber = coerceOptionalString(args?.phoneNumber);
        const contactName = coerceOptionalString(args?.contactName);
        const messageText = coerceOptionalString(args?.messageText);
        const isGroup = typeof args?.isGroup === "boolean" ? args.isGroup : null;
        if (!phoneNumber && !contactName && !messageText) {
          return {
            ok: false,
            error: "MISSING_MESSAGE_DETAILS",
            message: "Please specify who to message or what text to send."
          };
        }
        return {
          ok: true,
          clientExecutionRequired: true,
          deviceAction: {
            type: action,
            ...(phoneNumber ? { phoneNumber } : {}),
            ...(contactName ? { contactName } : {}),
            ...(messageText ? { messageText } : {}),
            ...(isGroup !== null ? { isGroup } : {})
          }
        };
      }

      if (action === "create_reminder" || action === "create_calendar_event") {
        const label = coerceOptionalString(args?.label) || "Reminder";
        const date = coerceOptionalString(args?.date);
        const time = coerceOptionalString(args?.time);
        return {
          ok: true,
          clientExecutionRequired: true,
          deviceAction: {
            type: action,
            label,
            ...(date ? { date } : {}),
            ...(time ? { time } : {})
          }
        };
      }

      if (action === "play_spotify") {
        const query = coerceOptionalString(args?.query) || coerceOptionalString(args?.title) || coerceOptionalString(args?.label);
        const artist = coerceOptionalString(args?.artist);
        const title = coerceOptionalString(args?.title);
        if (!query && !title && !artist) {
          return {
            ok: false,
            error: "MISSING_SONG_QUERY",
            message: "Please tell me which song or artist to play on Spotify."
          };
        }
        return {
          ok: true,
          clientExecutionRequired: true,
          deviceAction: {
            type: "play_spotify",
            query: query || [title, artist].filter(Boolean).join(" "),
            ...(artist ? { artist } : {}),
            ...(title ? { title } : {}),
            mediaAction: "play"
          }
        };
      }

      if (action === "media_control") {
        const rawMedia = coerceOptionalString(args?.mediaAction) || rawAction.replace(/_(music|song)$/, "");
        const mediaAction = ["play", "pause", "resume", "stop", "next", "prev", "previous"].includes(rawMedia)
          ? (rawMedia === "previous" ? "prev" : rawMedia)
          : "play";
        return {
          ok: true,
          clientExecutionRequired: true,
          deviceAction: {
            type: "media_control",
            mediaAction
          }
        };
      }

      if (action === "open_app") {
        const appName = coerceOptionalString(args?.appName);
        if (!appName) {
          return {
            ok: false,
            error: "MISSING_APP_NAME",
            message: "Please specify which app to open."
          };
        }
        return {
          ok: true,
          clientExecutionRequired: true,
          deviceAction: {
            type: "open_app",
            appName
          }
        };
      }

      if (action === "toggle_flashlight") {
        const enabled = typeof args?.enabled === "boolean" ? args.enabled : null;
        return {
          ok: true,
          clientExecutionRequired: true,
          deviceAction: {
            type: "toggle_flashlight",
            ...(enabled !== null ? { enabled } : {})
          }
        };
      }

      if (action === "open_wifi_settings" || action === "open_bluetooth_settings") {
        return {
          ok: true,
          clientExecutionRequired: true,
          deviceAction: {
            type: action
          }
        };
      }

      return {
        ok: false,
        error: "UNSUPPORTED_DEVICE_ACTION",
        action,
        message: `Device action "${action}" is not supported.`
      };
    }
  };

  const cachedGetGoldPrice = withToolCache(getGoldPrice, {
    cache,
    ttlMs: CACHE_TTLS_MS.GOLD_PRICE,
    waitUntil,
    keyBuilder: (args) => normalizeGoldCurrency(args?.currency)
  });

  const cachedGetWeather = withToolCache(getWeather, {
    cache,
    ttlMs: CACHE_TTLS_MS.WEATHER,
    waitUntil,
    keyBuilder: (args) => {
      const city = normalizeCacheText(args?.city);
      if (!city) return null;
      const day = normalizeCacheText(args?.day) || "current";
      return `${city}\0${day}`;
    }
  });

  const cachedGetStockQuote = withToolCache(getStockQuote, {
    cache,
    ttlMs: CACHE_TTLS_MS.STOCK_QUOTE,
    waitUntil,
    keyBuilder: (args) => normalizeCacheText(args?.query) || null
  });

  return [
    getCurrentDateTime,
    cachedGetGoldPrice,
    cachedGetWeather,
    cachedGetStockQuote,
    executeDeviceAction
  ];
}
