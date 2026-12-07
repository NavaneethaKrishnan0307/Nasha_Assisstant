import { coerceOptionalString, DEFAULT_HTTP_TIMEOUT_MS, fetchWithTimeout } from "../utils.js";

const BROWSER_USER_AGENT =
  "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

const STT_CORRECTIONS = new Map([
  ["hddfc", "hdfc"],
  ["hdff", "hdfc"],
  ["hdcf", "hdfc"],
  ["hfcc", "hdfc"],
  ["icic", "icici"],
  ["icicci", "icici"],
  ["relaince", "reliance"],
  ["relience", "reliance"],
  ["infosis", "infosys"],
  ["infy", "infosys"],
  ["tcs", "tcs"],
  ["wippro", "wipro"],
  ["zomato", "eternal"],
  ["nifty50", "nifty 50"],
  ["banknifty", "nifty bank"],
  ["sensex30", "sensex"],
  ["silverbees", "silverbees.ns"],
  ["goldbees", "goldbees.ns"],
  ["niftybees", "niftybees.ns"]
]);

const KNOWN_INDEX_SHORTCUTS = new Map([
  ["nifty", "^NSEI"],
  ["nifty 50", "^NSEI"],
  ["nse nifty", "^NSEI"],
  ["sensex", "^BSESN"],
  ["bse sensex", "^BSESN"],
  ["bank nifty", "^NSEBANK"],
  ["nifty bank", "^NSEBANK"],
  ["s&p 500", "^GSPC"],
  ["sp500", "^GSPC"],
  ["nasdaq", "^IXIC"],
  ["dow jones", "^DJI"]
]);

const NOISE_WORDS = new Set([
  "stock",
  "stocks",
  "share",
  "shares",
  "price",
  "prices",
  "rate",
  "rates",
  "quote",
  "today",
  "now",
  "current",
  "live",
  "latest",
  "details",
  "analysis",
  "analyze",
  "analyse",
  "performance",
  "market",
  "value",
  "the",
  "of",
  "for",
  "in",
  "india",
  "nse",
  "bse"
]);

export function normalizeStockQuery(rawQuery) {
  const cleaned = coerceOptionalString(rawQuery)
    .replace(/[?!.,]+/g, " ")
    .replace(/\s+/g, " ")
    .trim();
  if (!cleaned) return "";

  const lowered = cleaned.toLowerCase();
  if (KNOWN_INDEX_SHORTCUTS.has(lowered)) {
    return KNOWN_INDEX_SHORTCUTS.get(lowered);
  }

  const tokens = cleaned.split(" ").map((token) => {
    const key = token.toLowerCase();
    return STT_CORRECTIONS.get(key) || token;
  });

  return tokens.join(" ").trim();
}

function levenshtein(a, b) {
  const s1 = a.toLowerCase();
  const s2 = b.toLowerCase();
  const m = s1.length;
  const n = s2.length;
  if (m === 0) return n;
  if (n === 0) return m;

  const dp = Array.from({ length: m + 1 }, () => new Array(n + 1).fill(0));
  for (let i = 0; i <= m; i++) dp[i][0] = i;
  for (let j = 0; j <= n; j++) dp[0][j] = j;

  for (let i = 1; i <= m; i++) {
    for (let j = 1; j <= n; j++) {
      const cost = s1[i - 1] === s2[j - 1] ? 0 : 1;
      dp[i][j] = Math.min(dp[i - 1][j] + 1, dp[i][j - 1] + 1, dp[i - 1][j - 1] + cost);
    }
  }
  return dp[m][n];
}

function scoreQuoteCandidate(quote, queryTokens, rawQuery) {
  if (!quote?.symbol) return -1000;
  const symbol = String(quote.symbol).toUpperCase();
  const text = [quote.shortname, quote.longname, quote.symbol]
    .filter(Boolean)
    .join(" ")
    .toLowerCase();

  let score = 0;

  if (symbol === rawQuery.toUpperCase()) score += 120;
  if (symbol === `${rawQuery.toUpperCase()}.NS`) score += 100;

  // Favor equities, ETFs, and indices over obscure derivative/mutual fund numeric codes
  if (quote.quoteType === "ETF") score += 25;
  else if (quote.quoteType === "EQUITY") score += 20;
  else if (quote.quoteType === "INDEX") score += 15;
  else if (quote.quoteType === "MUTUALFUND") score -= 10;

  if (symbol.endsWith(".NS")) score += 12;
  else if (symbol.endsWith(".BO")) score += 8;

  if (/^0P0/i.test(symbol)) score -= 35;

  const candidateWords = text.split(/[^a-z0-9]+/).filter(Boolean);
  for (const token of queryTokens) {
    const t = token.toLowerCase();
    if (text.includes(t)) {
      score += 30;
    } else {
      // Fuzzy credit for STT typos (e.g., hddfc ~ hdfc)
      const bestDist = candidateWords.reduce(
        (min, w) => Math.min(min, levenshtein(t, w)),
        Infinity
      );
      if (bestDist <= 2) {
        score += 18 - bestDist * 4;
      }
    }
  }

  // Strongly penalize commodity mismatches (e.g. returning Gold ETF when Silver was requested)
  const lowerTokens = queryTokens.map((t) => t.toLowerCase());
  if (lowerTokens.includes("silver") && !text.includes("silver") && text.includes("gold")) {
    score -= 100;
  }
  if (lowerTokens.includes("gold") && !text.includes("gold") && text.includes("silver")) {
    score -= 100;
  }

  return score;
}

async function fetchYahooJson(urls, timeoutMs, fetchImpl) {
  let lastError = null;
  for (const url of urls) {
    try {
      const response = await fetchWithTimeout(
        url,
        {
          headers: {
            "User-Agent": BROWSER_USER_AGENT,
            Accept: "application/json"
          }
        },
        timeoutMs,
        fetchImpl
      );
      if (!response.ok) {
        lastError = new Error(`HTTP ${response.status} from ${url}`);
        continue;
      }
      return await response.json();
    } catch (error) {
      lastError = error;
    }
  }
  throw lastError || new Error("Yahoo Finance request failed");
}

async function searchYahooQuotes(query, timeoutMs, fetchImpl) {
  const path = `/v1/finance/search?q=${encodeURIComponent(query)}&quotesCount=8&newsCount=4`;
  const data = await fetchYahooJson(
    [`https://query1.finance.yahoo.com${path}`, `https://query2.finance.yahoo.com${path}`],
    timeoutMs,
    fetchImpl
  );
  return {
    quotes: Array.isArray(data?.quotes) ? data.quotes : [],
    news: Array.isArray(data?.news) ? data.news : []
  };
}

function roundNum(val, decimals = 2) {
  if (typeof val !== "number" || !Number.isFinite(val)) return null;
  return Number(val.toFixed(decimals));
}

function computePctChange(current, baseline) {
  if (
    typeof current !== "number" ||
    typeof baseline !== "number" ||
    !Number.isFinite(current) ||
    !Number.isFinite(baseline) ||
    baseline === 0
  ) {
    return null;
  }
  return roundNum(((current - baseline) / baseline) * 100, 2);
}

function computeSma(values, period) {
  if (!Array.isArray(values) || values.length < period) return null;
  const slice = values.slice(-period);
  const sum = slice.reduce((acc, v) => acc + v, 0);
  return roundNum(sum / period, 2);
}

export async function fetchLiveStockDetails({
  query,
  symbol,
  includeAnalysis = false,
  fetchImpl = fetch,
  timeoutMs = DEFAULT_HTTP_TIMEOUT_MS
}) {
  const rawInput = coerceOptionalString(symbol) || coerceOptionalString(query);
  if (!rawInput) {
    return {
      ok: false,
      error: "MISSING_STOCK_QUERY",
      message: "Please specify a company name, ETF name, index, or stock ticker symbol."
    };
  }

  const normalizedQuery = normalizeStockQuery(rawInput);

  try {
    let resolvedSymbol = null;
    let searchNews = [];
    let matchedQuote = null;

    if (normalizedQuery.startsWith("^") || /^[A-Z0-9-]{1,15}\.(NS|BO|L|TO|AX|SI)$/i.test(normalizedQuery)) {
      resolvedSymbol = normalizedQuery.toUpperCase();
    } else {
      let searchResult = await searchYahooQuotes(normalizedQuery, timeoutMs, fetchImpl);
      let quotes = searchResult.quotes;
      searchNews = searchResult.news;

      // Fallback search if a voice STT typo or word reversal caused 0 results
      const tokens = normalizedQuery.split(/\s+/).filter(Boolean);
      if (quotes.length === 0 && tokens.length >= 2) {
        const strippedTokens = tokens.filter((t) => !NOISE_WORDS.has(t.toLowerCase()));
        const candidateSubQueries = [];
        if (strippedTokens.length >= 3) {
          // Try reversed/reordered combinations first (e.g. "silver sbi etf" -> "sbi silver etf")
          candidateSubQueries.push([strippedTokens[1], strippedTokens[0], ...strippedTokens.slice(2)].join(" "));
          candidateSubQueries.push([...strippedTokens.slice(1), strippedTokens[0]].join(" "));
        } else if (strippedTokens.length === 2) {
          candidateSubQueries.push(`${strippedTokens[1]} ${strippedTokens[0]}`);
        }
        if (strippedTokens.length >= 2) {
          candidateSubQueries.push(strippedTokens.slice(0, -1).join(" "));
          candidateSubQueries.push(strippedTokens.slice(1).join(" "));
        }
        if (tokens.length >= 2) {
          candidateSubQueries.push(tokens.slice(1).join(" "));
        }

        for (const subQuery of candidateSubQueries) {
          if (!subQuery || subQuery.length < 3) continue;
          const retry = await searchYahooQuotes(subQuery, timeoutMs, fetchImpl);
          if (retry.quotes.length > 0) {
            quotes = retry.quotes;
            if (searchNews.length === 0) searchNews = retry.news;
            break;
          }
        }
      }

      if (quotes.length === 0) {
        return {
          ok: false,
          error: "STOCK_NOT_FOUND",
          query: rawInput,
          message: `I could not find any stock, ETF, or index matching "${rawInput}".`
        };
      }

      const scoringTokens = normalizedQuery
        .split(/\s+/)
        .filter((t) => t.length > 1 && !NOISE_WORDS.has(t.toLowerCase()));
      const effectiveTokens = scoringTokens.length > 0 ? scoringTokens : normalizedQuery.split(/\s+/);

      const ranked = [...quotes].sort(
        (a, b) =>
          scoreQuoteCandidate(b, effectiveTokens, normalizedQuery) -
          scoreQuoteCandidate(a, effectiveTokens, normalizedQuery)
      );
      matchedQuote = ranked[0];
      resolvedSymbol = matchedQuote.symbol;
    }

    const chartPath = `/v8/finance/chart/${encodeURIComponent(
      resolvedSymbol
    )}?range=3mo&interval=1d`;
    const chartData = await fetchYahooJson(
      [
        `https://query1.finance.yahoo.com${chartPath}`,
        `https://query2.finance.yahoo.com${chartPath}`
      ],
      timeoutMs,
      fetchImpl
    );

    const chartResult = chartData?.chart?.result?.[0];
    const meta = chartResult?.meta;

    if (!meta || typeof meta.regularMarketPrice !== "number") {
      return {
        ok: false,
        error: "STOCK_QUOTE_UNAVAILABLE",
        symbol: resolvedSymbol,
        message: `Live price data was unavailable for ${resolvedSymbol}.`
      };
    }

    const quoteSeries = chartResult?.indicators?.quote?.[0] || {};
    const timestamps = Array.isArray(chartResult?.timestamp) ? chartResult.timestamp : [];
    const closes = [];
    const opens = [];
    const highs = [];
    const lows = [];
    const volumes = [];

    for (let i = 0; i < (quoteSeries.close || []).length; i++) {
      const c = quoteSeries.close[i];
      if (typeof c === "number" && Number.isFinite(c)) {
        closes.push(c);
        opens.push(quoteSeries.open?.[i] ?? null);
        highs.push(quoteSeries.high?.[i] ?? null);
        lows.push(quoteSeries.low?.[i] ?? null);
        volumes.push(quoteSeries.volume?.[i] ?? null);
      }
    }

    const price = roundNum(meta.regularMarketPrice);
    const dayChange =
      typeof meta.fulldayChange === "number"
        ? roundNum(meta.fulldayChange)
        : closes.length >= 2
          ? roundNum(price - closes[closes.length - 2])
          : null;
    const dayChangePercent =
      typeof meta.regularMarketChangePercent === "number"
        ? roundNum(meta.regularMarketChangePercent)
        : typeof meta.fulldayChangePercent === "number"
          ? roundNum(meta.fulldayChangePercent)
          : dayChange !== null && closes.length >= 2
            ? computePctChange(price, closes[closes.length - 2])
            : null;

    const previousClose =
      dayChange !== null
        ? roundNum(price - dayChange)
        : closes.length >= 2
          ? roundNum(closes[closes.length - 2])
          : roundNum(meta.chartPreviousClose);

    const high52 = roundNum(meta.fiftyTwoWeekHigh);
    const low52 = roundNum(meta.fiftyTwoWeekLow);

    const oneWeekIdx = Math.max(0, closes.length - 6);
    const oneMonthIdx = Math.max(0, closes.length - 22);
    const threeMonthIdx = 0;

    const sma20 = computeSma(closes, 20);
    const sma50 = computeSma(closes, 50);

    let trendSignal = "neutral";
    if (sma20 !== null && sma50 !== null) {
      if (price > sma20 && price > sma50) {
        trendSignal = "bullish (trading above both 20-day and 50-day moving averages)";
      } else if (price < sma20 && price < sma50) {
        trendSignal = "bearish (trading below both 20-day and 50-day moving averages)";
      } else {
        trendSignal = "mixed (between 20-day and 50-day moving averages)";
      }
    } else if (sma20 !== null) {
      trendSignal =
        price >= sma20
          ? "trading above its 20-day moving average"
          : "trading below its 20-day moving average";
    }

    const latestTradingDate =
      typeof meta.regularMarketTime === "number"
        ? new Date(meta.regularMarketTime * 1000).toISOString()
        : timestamps.length > 0
          ? new Date(timestamps[timestamps.length - 1] * 1000).toISOString()
          : null;

    const payload = {
      ok: true,
      source: "Yahoo Finance",
      symbol: meta.symbol || resolvedSymbol,
      name: meta.longName || meta.shortName || matchedQuote?.longname || matchedQuote?.shortname || resolvedSymbol,
      exchange: meta.fullExchangeName || meta.exchangeName || matchedQuote?.exchange || null,
      instrumentType: matchedQuote?.quoteType || meta.instrumentType || null,
      currency: meta.currency || null,
      currentPrice: price,
      previousClose,
      dayChange,
      dayChangePercent,
      dayOpen: opens.length > 0 ? roundNum(opens[opens.length - 1]) : null,
      dayHigh: roundNum(meta.regularMarketDayHigh) ?? (highs.length > 0 ? roundNum(highs[highs.length - 1]) : null),
      dayLow: roundNum(meta.regularMarketDayLow) ?? (lows.length > 0 ? roundNum(lows[lows.length - 1]) : null),
      volume:
        typeof meta.regularMarketVolume === "number"
          ? meta.regularMarketVolume
          : volumes.length > 0
            ? volumes[volumes.length - 1]
            : null,
      fiftyTwoWeekHigh: high52,
      fiftyTwoWeekLow: low52,
      percentFrom52WeekHigh: computePctChange(price, high52),
      percentFrom52WeekLow: computePctChange(price, low52),
      performance: {
        oneWeekChangePercent: closes.length >= 6 ? computePctChange(price, closes[oneWeekIdx]) : null,
        oneMonthChangePercent: closes.length >= 22 ? computePctChange(price, closes[oneMonthIdx]) : null,
        threeMonthChangePercent: closes.length >= 2 ? computePctChange(price, closes[threeMonthIdx]) : null
      },
      movingAverages: {
        sma20,
        sma50,
        trendSignal
      },
      lastMarketTimeUtc: latestTradingDate
    };

    if (searchNews.length > 0) {
      payload.recentNews = searchNews.slice(0, 3).map((item) => ({
        title: item.title,
        publisher: item.publisher || null
      }));
    }

    return payload;
  } catch (error) {
    return {
      ok: false,
      error: "STOCK_API_ERROR",
      query: rawInput,
      message: `Unable to fetch live stock details for "${rawInput}": ${error.message}`
    };
  }
}
