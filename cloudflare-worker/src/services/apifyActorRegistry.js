import { coerceOptionalNumber, coerceOptionalString } from "../utils.js";

/**
 * Exact 8 Primary Apify Actors specified by the user and inspected directly
 * against their live Apify Actor definitions & input/output schemas.
 * Never replace these Actors with unrelated Actors without user approval.
 */
export const FOOD_DELIVERY_SUPPORTED_MARKETPLACES = Object.freeze([
  "www.swiggy.com",
  "www.zomato.com",
  "wolt.com",
  "glovoapp.com",
  "just-eat.co.uk",
  "deliveroo.co.uk",
  "deliveroo.fr",
  "deliveroo.it",
  "deliveroo.es",
  "deliveroo.nl",
  "deliveroo.be",
  "deliveroo.ae",
  "deliveroo.com.au",
  "deliveroo.com.sg",
  "www.ubereats.com",
  "www.doordash.com",
  "www.grubhub.com",
  "www.postmates.com",
  "www.trycaviar.com",
  "www.seamless.com",
  "www.instacart.com" // North American grocery/Instacart ONLY; NOT Indian Swiggy Instamart/Blinkit/Zepto
]);

const FOOD_DELIVERY_ALLOWED_SET = new Set(FOOD_DELIVERY_SUPPORTED_MARKETPLACES);

export const PRIMARY_EIGHT_ACTORS = Object.freeze({
  GOOGLE_PLACES: {
    key: "GOOGLE_PLACES",
    actorId: "compass/crawler-google-places",
    actorApiId: "nwua9Gu5YrADL7ZDj",
    name: "Google Places Crawler",
    category: "local_search",
    pricingModel: "PAY_PER_EVENT",
    pricingSummary: "$0.004/place + $0.00005 start (Free tier); paid add-ons disabled",
    estimatedStartCostUsd: 0.00005,
    estimatedCostPerItemUsd: 0.004,
    defaultMaxResults: 6,
    hardMaxResults: 20,
    requiredFields: [],
    allowedEnums: {
      language: ["en", "ta", "hi"]
    },
    supportedCapabilities: [
      "restaurants",
      "cinemas_theatres",
      "bus_terminals_railway_stations",
      "shopping_stores",
      "local_services",
      "addresses_phones_websites_hours_maps"
    ],
    unsupportedCapabilities: [
      "live_cinema_showtimes",
      "ticket_inventory",
      "bus_ticket_availability"
    ],
    outputFields: [
      "title",
      "subTitle",
      "categoryName",
      "categories",
      "address",
      "street",
      "city",
      "state",
      "postalCode",
      "countryCode",
      "location",
      "phone",
      "phoneUnformatted",
      "website",
      "totalScore",
      "reviewsCount",
      "openingHours",
      "url",
      "placeId",
      "permanentlyClosed",
      "temporarilyClosed",
      "imageUrl"
    ],
    buildInput({
      query = "",
      searchStringsArray = null,
      location = "",
      city = "",
      state = "",
      postalCode = "",
      countryCode = "in",
      language = "en",
      maxResults = 6,
      startUrls = null,
      placeIds = null
    } = {}) {
      const cleanQuery = coerceOptionalString(query);
      const cleanLoc = coerceOptionalString(location || city);
      const queries = Array.isArray(searchStringsArray) && searchStringsArray.length > 0
        ? searchStringsArray.map((q) => coerceOptionalString(q)).filter(Boolean)
        : cleanQuery
          ? [cleanQuery]
          : [];
      const limit = Math.max(1, Math.min(20, Number(maxResults) || 6));

      const input = {
        ...(queries.length > 0 ? { searchStringsArray: queries } : {}),
        ...(cleanLoc ? { locationQuery: cleanLoc } : {}),
        ...(coerceOptionalString(city) ? { city: coerceOptionalString(city) } : {}),
        ...(coerceOptionalString(state) ? { state: coerceOptionalString(state) } : {}),
        ...(coerceOptionalString(postalCode) ? { postalCode: coerceOptionalString(postalCode) } : {}),
        ...(Array.isArray(startUrls) && startUrls.length > 0 ? { startUrls } : {}),
        ...(Array.isArray(placeIds) && placeIds.length > 0 ? { placeIds } : {}),
        maxCrawledPlacesPerSearch: limit,
        language: ["en", "ta", "hi"].includes(language) ? language : "en",
        countryCode: coerceOptionalString(countryCode) || "in",
        // Cost-control: keep expensive paid add-ons OFF by default
        scrapePlaceDetailPage: false,
        scrapeTableReservationProvider: false,
        scrapeOrderOnline: false,
        includeWebResults: false,
        scrapeDirectories: false,
        maxQuestions: 0,
        scrapeContacts: false,
        maximumLeadsEnrichmentRecords: 0,
        verifyLeadsEnrichmentEmails: false,
        maxReviews: 0,
        maxImages: 0,
        enableCompetitorAnalysis: false
      };
      return input;
    }
  },

  GOOGLE_NEWS: {
    key: "GOOGLE_NEWS",
    actorId: "scrape.badger/google-news-scraper",
    actorApiId: "UHdeBVIYHvgkJaall",
    name: "Google News Scraper",
    category: "news_search",
    pricingModel: "PAY_PER_EVENT",
    pricingSummary: "$0.002/news-page + $0.00001/item",
    estimatedStartCostUsd: 0.002,
    estimatedCostPerItemUsd: 0.00001,
    defaultMaxResults: 8,
    hardMaxResults: 25,
    requiredFields: ["mode"],
    allowedEnums: {
      mode: ["Search", "Topic Feed", "Trending"],
      topic: ["WORLD", "BUSINESS", "TECHNOLOGY", "ENTERTAINMENT", "SPORTS", "SCIENCE", "HEALTH"],
      gl: ["IN", "US", "GB", "AU", "CA", "SG"]
    },
    supportedCapabilities: [
      "latest_news",
      "breaking_news",
      "technology_news",
      "company_news",
      "product_launches",
      "sports_news",
      "entertainment_news",
      "government_announcements",
      "travel_updates"
    ],
    outputFields: ["title", "source", "published_at", "link", "snippet", "thumbnail", "topic"],
    buildInput({
      query = "",
      mode = "Search",
      topic = "",
      hl = "en",
      gl = "IN",
      maxResults = 8
    } = {}) {
      const cleanQuery = coerceOptionalString(query);
      const validTopic = ["WORLD", "BUSINESS", "TECHNOLOGY", "ENTERTAINMENT", "SPORTS", "SCIENCE", "HEALTH"].includes(
        String(topic || "").toUpperCase()
      )
        ? String(topic).toUpperCase()
        : "";
      const resolvedMode = ["Search", "Topic Feed", "Trending"].includes(mode)
        ? mode
        : cleanQuery
          ? "Search"
          : validTopic
            ? "Topic Feed"
            : "Trending";

      const input = {
        mode: resolvedMode,
        hl: coerceOptionalString(hl) || "en",
        gl: ["IN", "US", "GB", "AU", "CA", "SG"].includes(String(gl || "").toUpperCase())
          ? String(gl).toUpperCase()
          : "IN",
        max_results: Math.max(1, Math.min(25, Number(maxResults) || 8)),
        max_pages: 1
      };
      if (resolvedMode === "Search" && cleanQuery) {
        input.q = cleanQuery;
      }
      if (resolvedMode === "Topic Feed" && validTopic) {
        input.topic = validTopic;
      }
      return input;
    }
  },

  AMAZON_PRODUCTS: {
    key: "AMAZON_PRODUCTS",
    actorId: "junglee/free-amazon-product-scraper",
    actorApiId: "XVDTQc4a7MDTqSTMJ",
    name: "Amazon Product Scraper",
    category: "ecommerce",
    pricingModel: "PAY_PER_EVENT",
    pricingSummary: "$0.012/result (Free tier)",
    estimatedStartCostUsd: 0,
    estimatedCostPerItemUsd: 0.012,
    defaultMaxResults: 8,
    hardMaxResults: 20,
    requiredFields: ["categoryUrls"],
    allowedEnums: {},
    supportedCapabilities: [
      "amazon_india_product_search",
      "product_details",
      "product_prices",
      "product_variations",
      "ratings_reviews",
      "product_images_urls"
    ],
    outputFields: [
      "title",
      "url",
      "asin",
      "originalAsin",
      "brand",
      "price",
      "listPrice",
      "shippingPrice",
      "inStock",
      "inStockText",
      "delivery",
      "fastestDelivery",
      "stars",
      "reviewsCount",
      "breadCrumbs",
      "thumbnailImage",
      "highResolutionImages",
      "variantAsins",
      "variantDetails",
      "variantAttributes",
      "attributesMapped",
      "seller",
      "offers",
      "aiReviewsSummary",
      "priceRange",
      "loadedCountryCode"
    ],
    buildInput({
      query = "",
      categoryUrls = null,
      asin = "",
      maxResults = 8,
      scrapeProductDetails = true
    } = {}) {
      const cleanQuery = coerceOptionalString(query);
      const cleanAsin = coerceOptionalString(asin);
      let urls = Array.isArray(categoryUrls) && categoryUrls.length > 0 ? categoryUrls : [];
      if (urls.length === 0 && cleanAsin) {
        urls = [{ url: `https://www.amazon.in/dp/${encodeURIComponent(cleanAsin)}` }];
      } else if (urls.length === 0 && cleanQuery) {
        urls = [{ url: `https://www.amazon.in/s?k=${encodeURIComponent(cleanQuery)}` }];
      }
      return {
        categoryUrls: urls,
        maxItemsPerStartUrl: Math.max(1, Math.min(20, Number(maxResults) || 8)),
        maxSearchPagesPerStartUrl: 1,
        maxProductVariantsAsSeparateResults: 0,
        useCaptchaSolver: false,
        scrapeProductVariantPrices: false,
        scrapeProductDetails: Boolean(scrapeProductDetails)
      };
    }
  },

  FOOD_DELIVERY: {
    key: "FOOD_DELIVERY",
    actorId: "e-commerce/food-delivery-scraper",
    actorApiId: "Vm2zTVCvudLgMS7B6",
    name: "Food Delivery Scraper",
    category: "food_delivery",
    pricingModel: "PAY_PER_EVENT",
    pricingSummary:
      "$0.006/push-product, $0.003/push-seller, $0.0005/product-search, $0.003/proxy-per-product, $0.0006/browser-per-product",
    estimatedStartCostUsd: 0.0005,
    estimatedCostPerItemUsd: 0.0096,
    defaultMaxResults: 6,
    hardMaxResults: 15,
    requiredFields: [],
    allowedEnums: {
      scrapeModeDelivery: ["Menu items", "Restaurants (sellers)", "Reviews"]
    },
    supportedMarketplaces: FOOD_DELIVERY_SUPPORTED_MARKETPLACES,
    unsupportedQuickCommercePlatforms: ["blinkit", "zepto", "swiggy_instamart"],
    supportedCapabilities: [
      "restaurant_searches",
      "restaurant_menus",
      "food_item_searches",
      "food_item_prices",
      "restaurant_ratings",
      "delivery_info"
    ],
    outputFields: ["image", "url", "title", "offers", "description", "brand", "additionalDetails"],
    buildInput({
      query = "",
      keywordDelivery = "",
      location = "",
      addressDelivery = "",
      marketplacesDelivery = ["www.swiggy.com", "www.zomato.com"],
      scrapeModeDelivery = "Restaurants (sellers)",
      maxResults = 6,
      deliveryListingUrls = null,
      deliveryDetailsUrls = null
    } = {}) {
      const keyword = coerceOptionalString(keywordDelivery || query);
      const address = coerceOptionalString(addressDelivery || location);
      const filteredMarkets = (Array.isArray(marketplacesDelivery) ? marketplacesDelivery : [])
        .map((m) => String(m || "").trim().toLowerCase())
        .filter((m) => FOOD_DELIVERY_ALLOWED_SET.has(m));
      const mode = ["Menu items", "Restaurants (sellers)", "Reviews"].includes(scrapeModeDelivery)
        ? scrapeModeDelivery
        : "Restaurants (sellers)";

      const input = {
        ...(keyword ? { keywordDelivery: keyword } : {}),
        marketplacesDelivery:
          filteredMarkets.length > 0 ? filteredMarkets : ["www.swiggy.com", "www.zomato.com"],
        ...(address ? { addressDelivery: address } : {}),
        scrapeModeDelivery: mode,
        additionalPropertiesDelivery: false,
        maxDeliveryResults: Math.max(1, Math.min(15, Number(maxResults) || 6))
      };
      if (Array.isArray(deliveryListingUrls) && deliveryListingUrls.length > 0) {
        input.deliveryListingUrls = deliveryListingUrls;
      }
      if (Array.isArray(deliveryDetailsUrls) && deliveryDetailsUrls.length > 0) {
        input.deliveryDetailsUrls = deliveryDetailsUrls;
      }
      return input;
    }
  },

  GOOGLE_SEARCH: {
    key: "GOOGLE_SEARCH",
    actorId: "apify/google-search-scraper",
    actorApiId: "nFJndFXA5zjCTuudP",
    name: "Google Search Scraper",
    category: "web_search",
    pricingModel: "PAY_PER_EVENT",
    pricingSummary: "$0.0045/search-page-scraped (Free tier); AI modes & website scraper disabled",
    estimatedStartCostUsd: 0.0045,
    estimatedCostPerItemUsd: 0,
    defaultMaxResults: 10,
    hardMaxResults: 20,
    requiredFields: ["queries"],
    allowedEnums: {},
    supportedCapabilities: [
      "general_web_search",
      "product_research",
      "price_discovery_snippets",
      "official_website_discovery",
      "booking_provider_discovery",
      "timetable_document_discovery"
    ],
    outputFields: ["searchQuery", "organicResults", "paidResults", "peopleAlsoAsk", "relatedQueries"],
    buildInput({
      query = "",
      queries = null,
      maxResults = 10,
      countryCode = "in",
      languageCode = "en",
      site = "",
      quickDateRange = ""
    } = {}) {
      // CRITICAL: apify/google-search-scraper requires `queries` as a newline-separated string
      const queryString = Array.isArray(queries)
        ? queries.map((q) => coerceOptionalString(q)).filter(Boolean).join("\n")
        : coerceOptionalString(queries || query);
      const limit = Math.max(1, Math.min(20, Number(maxResults) || 10));
      const input = {
        queries: queryString,
        maxPagesPerQuery: 1,
        resultsPerPage: limit,
        countryCode: coerceOptionalString(countryCode) || "in",
        searchLanguage: coerceOptionalString(languageCode) || "en",
        languageCode: coerceOptionalString(languageCode) || "en",
        mobileResults: false,
        saveHtmlToKeyValueStore: false,
        focusOnPaidAds: false,
        maximumLeadsEnrichmentRecords: 0,
        // Keep expensive $0.20 AI modes & $0.008 website content scraper OFF
        aiOverview: { scrapeFullAiOverview: false },
        aiModeSearch: { enableAiMode: false },
        geminiSearch: { enableGemini: false },
        perplexitySearch: { enablePerplexity: false },
        chatGptSearch: { enableChatGpt: false },
        copilotSearch: { enableCopilot: false },
        websiteContentScraper: { enable: false }
      };
      if (coerceOptionalString(site)) input.site = coerceOptionalString(site);
      if (coerceOptionalString(quickDateRange)) input.quickDateRange = coerceOptionalString(quickDateRange);
      return input;
    }
  },

  YOUTUBE: {
    key: "YOUTUBE",
    actorId: "streamers/youtube-scraper",
    actorApiId: "h7sDV53CddomktSi5",
    name: "YouTube Scraper",
    category: "youtube_search",
    pricingModel: "PAY_PER_EVENT",
    pricingSummary: "$0.004/result (Free tier); subtitles off unless requested; never auto-transcribe",
    estimatedStartCostUsd: 0,
    estimatedCostPerItemUsd: 0.004,
    defaultMaxResults: 5,
    hardMaxResults: 15,
    requiredFields: [],
    allowedEnums: {
      transcriptionAndSubtitle: [
        "NONE",
        "ALWAYS_SUBTITLES",
        "TRANSCRIPTION_AS_FALLBACK",
        "ALWAYS_TRANSCRIBE"
      ],
      sortingOrder: ["relevance", "rating", "date", "views"]
    },
    supportedCapabilities: [
      "youtube_video_search",
      "tutorials",
      "product_reviews",
      "product_comparisons",
      "news_videos",
      "educational_videos",
      "channel_metadata",
      "subtitles_when_requested"
    ],
    outputFields: [
      "title",
      "id",
      "url",
      "viewCount",
      "date",
      "duration",
      "type",
      "thumbnailUrl",
      "channelName",
      "channelUrl",
      "channelUsername",
      "likes",
      "commentsCount",
      "text",
      "subtitles",
      "transcriptionUrl"
    ],
    buildInput({
      query = "",
      searchQueries = null,
      startUrls = null,
      maxResults = 5,
      includeSubtitles = false,
      subtitlesLanguage = "en",
      sortingOrder = "relevance",
      dateFilter = "",
      lengthFilter = ""
    } = {}) {
      const queries = Array.isArray(searchQueries) && searchQueries.length > 0
        ? searchQueries.map((q) => coerceOptionalString(q)).filter(Boolean)
        : coerceOptionalString(query)
          ? [coerceOptionalString(query)]
          : [];
      const input = {
        ...(queries.length > 0 ? { searchQueries: queries } : {}),
        ...(Array.isArray(startUrls) && startUrls.length > 0 ? { startUrls } : {}),
        maxResults: Math.max(1, Math.min(15, Number(maxResults) || 5)),
        maxResultsShorts: 0,
        maxResultStreams: 0,
        // Keep transcription costs ($0.048/min) OFF; only allow subtitle fetch if explicitly requested
        transcriptionAndSubtitle: includeSubtitles ? "ALWAYS_SUBTITLES" : "NONE",
        subtitlesLanguage: coerceOptionalString(subtitlesLanguage) || "en",
        sortingOrder: ["relevance", "rating", "date", "views"].includes(sortingOrder)
          ? sortingOrder
          : "relevance",
        aiVideoDescription: false,
        aiVideoSummary: false
      };
      if (coerceOptionalString(dateFilter)) input.dateFilter = coerceOptionalString(dateFilter);
      if (coerceOptionalString(lengthFilter)) input.lengthFilter = coerceOptionalString(lengthFilter);
      return input;
    }
  },

  GEMINI_SEARCH: {
    key: "GEMINI_SEARCH",
    actorId: "apify/gemini-search-scraper",
    actorApiId: "lDSPLbCvtMwFPuHDk",
    name: "Gemini Search Scraper",
    category: "ai_research",
    pricingModel: "PAY_PER_EVENT",
    pricingSummary: "$0.20/gemini-result-scraped (Free tier) — high-cost research path ONLY",
    estimatedStartCostUsd: 0.2,
    estimatedCostPerItemUsd: 0,
    highCostActor: true,
    defaultMaxResults: 1,
    hardMaxResults: 3,
    requiredFields: ["queries"],
    allowedEnums: {},
    supportedCapabilities: [
      "ai_assisted_web_research",
      "complex_synthesis",
      "multi_source_summarization",
      "cited_webpages_discovery"
    ],
    outputFields: ["query", "text", "sources"],
    buildInput({ query = "", queries = null, countryCode = "in" } = {}) {
      const queryString = Array.isArray(queries)
        ? queries.map((q) => coerceOptionalString(q)).filter(Boolean).slice(0, 2).join("\n")
        : coerceOptionalString(queries || query);
      return {
        queries: queryString,
        countryCode: coerceOptionalString(countryCode) || "in"
      };
    }
  },

  AI_SEARCH_ANSWERS: {
    key: "AI_SEARCH_ANSWERS",
    actorId: "hyperbach/ai-search-answers",
    actorApiId: "4iiMWasfuLYMIjhRi",
    name: "AI Search Answers Scraper",
    category: "ai_search_answers",
    pricingModel: "PAY_PER_EVENT",
    pricingSummary:
      "$0.01/web_answer_queued, $0.0167/web_answer_live, $0.0258/api_answer, $0.1302/api_answer_search",
    estimatedStartCostUsd: 0.0167,
    estimatedCostPerItemUsd: 0,
    defaultMaxResults: 3,
    hardMaxResults: 5,
    requiredFields: [],
    allowedEnums: {
      readMode: ["auto", "live", "queued"]
    },
    supportedEngines: [
      "chatgpt",
      "gemini",
      "google_ai_mode",
      "google_ai_overview",
      "perplexity",
      "chatgpt_api",
      "gemini_api",
      "claude_api"
    ],
    supportedCapabilities: ["ai_engine_answers", "cited_sources_comparison"],
    outputFields: [
      "status",
      "status_detail",
      "charged",
      "engine",
      "engine_label",
      "query",
      "answer_markdown",
      "sources",
      "check_url",
      "scraped_at",
      "answered_at"
    ],
    buildInput({
      query = "",
      queries = null,
      engines = ["perplexity"],
      country = "IN",
      language = "en",
      readMode = "auto",
      maxItems = 3
    } = {}) {
      const qList = Array.isArray(queries) && queries.length > 0
        ? queries.map((q) => coerceOptionalString(q)).filter(Boolean).slice(0, 2)
        : coerceOptionalString(query)
          ? [coerceOptionalString(query)]
          : [];
      const validEngines = new Set([
        "chatgpt",
        "gemini",
        "google_ai_mode",
        "google_ai_overview",
        "perplexity",
        "chatgpt_api",
        "gemini_api",
        "claude_api"
      ]);
      const chosenEngines = (Array.isArray(engines) ? engines : [engines])
        .map((e) => String(e || "").trim().toLowerCase())
        .filter((e) => validEngines.has(e))
        .slice(0, 2);

      return {
        ...(qList.length > 0 ? { queries: qList } : {}),
        engines: chosenEngines.length > 0 ? chosenEngines : ["perplexity"],
        country: coerceOptionalString(country).toUpperCase() || "IN",
        language: coerceOptionalString(language) || "en",
        readMode: ["auto", "live", "queued"].includes(readMode) ? readMode : "auto",
        repeats: 1,
        forceWebSearch: false,
        apiWebSearch: false,
        brandSentiment: false,
        maxItems: Math.max(1, Math.min(5, Number(maxItems) || 3))
      };
    }
  }
});

/**
 * Legacy/domain-keyed registry aligned strictly with the 8 approved Actors.
 * Unapproved 3rd-party scrapers for Flipkart, Blinkit, Zepto, Swiggy Instamart,
 * BookMyShow live showtimes, redBus live inventory, and IRCTC live booking are
 * disabled here until authorized partner APIs or user-approved Actors are configured.
 */
export const APIFY_PLATFORM_ACTORS = Object.freeze({
  amazon: {
    platformKey: "amazon",
    platformName: "Amazon India",
    category: "ecommerce",
    officialUrl: "https://www.amazon.in/",
    primary: PRIMARY_EIGHT_ACTORS.AMAZON_PRODUCTS,
    fallback: null
  },

  food_delivery: {
    platformKey: "food_delivery",
    platformName: "Food Delivery (Swiggy / Zomato / Supported Platforms)",
    category: "food_delivery",
    officialUrl: "https://www.swiggy.com/",
    primary: PRIMARY_EIGHT_ACTORS.FOOD_DELIVERY,
    fallback: null
  },

  google_places: {
    platformKey: "google_places",
    platformName: "Google Places",
    category: "local_search",
    officialUrl: "https://maps.google.com/",
    primary: PRIMARY_EIGHT_ACTORS.GOOGLE_PLACES,
    fallback: null
  },

  google_news: {
    platformKey: "google_news",
    platformName: "Google News",
    category: "news_search",
    officialUrl: "https://news.google.com/",
    primary: PRIMARY_EIGHT_ACTORS.GOOGLE_NEWS,
    fallback: null
  },

  google_search: {
    platformKey: "google_search",
    platformName: "Google Search",
    category: "web_search",
    officialUrl: "https://www.google.com/",
    primary: PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH,
    fallback: null
  },

  youtube: {
    platformKey: "youtube",
    platformName: "YouTube",
    category: "youtube_search",
    officialUrl: "https://www.youtube.com/",
    primary: PRIMARY_EIGHT_ACTORS.YOUTUBE,
    fallback: null
  },

  gemini_search: {
    platformKey: "gemini_search",
    platformName: "Gemini Search",
    category: "ai_research",
    officialUrl: "https://gemini.google.com/",
    primary: PRIMARY_EIGHT_ACTORS.GEMINI_SEARCH,
    fallback: null
  },

  ai_search_answers: {
    platformKey: "ai_search_answers",
    platformName: "AI Search Answers",
    category: "ai_search_answers",
    officialUrl: "https://apify.com/hyperbach/ai-search-answers",
    primary: PRIMARY_EIGHT_ACTORS.AI_SEARCH_ANSWERS,
    fallback: null
  },

  flipkart: {
    platformKey: "flipkart",
    platformName: "Flipkart",
    category: "ecommerce",
    officialUrl: "https://www.flipkart.com/",
    disabled: true,
    missingCapabilityReason:
      "Flipkart product scraping is disabled: none of the 8 approved Apify Actors support live Flipkart product search, and Flipkart Affiliate API credentials (FLIPKART_AFFILIATE_ID / FLIPKART_AFFILIATE_TOKEN) are required.",
    primary: null,
    fallback: null
  },

  quick_commerce_unified: {
    platformKey: "quick_commerce_unified",
    platformName: "Quick Commerce Unified",
    category: "quick_commerce",
    officialUrl: "https://blinkit.com/",
    disabled: true,
    missingCapabilityReason:
      "Blinkit, Zepto, and Swiggy Instamart grocery inventory is not supported by e-commerce/food-delivery-scraper or the other 7 primary Actors.",
    primary: null,
    fallback: null
  },

  blinkit: {
    platformKey: "blinkit",
    platformName: "Blinkit",
    category: "quick_commerce",
    officialUrl: "https://blinkit.com/",
    disabled: true,
    missingCapabilityReason:
      "Blinkit live grocery pricing requires a dedicated Blinkit partner API or user-approved quick-commerce Actor (not supported by e-commerce/food-delivery-scraper).",
    primary: null,
    fallback: null
  },

  zepto: {
    platformKey: "zepto",
    platformName: "Zepto",
    category: "quick_commerce",
    officialUrl: "https://www.zeptonow.com/",
    disabled: true,
    missingCapabilityReason:
      "Zepto live grocery pricing requires a dedicated Zepto partner API or user-approved quick-commerce Actor (not supported by e-commerce/food-delivery-scraper).",
    primary: null,
    fallback: null
  },

  swiggy_instamart: {
    platformKey: "swiggy_instamart",
    platformName: "Swiggy Instamart",
    category: "quick_commerce",
    officialUrl: "https://www.swiggy.com/instamart",
    disabled: true,
    missingCapabilityReason:
      "Swiggy Instamart live grocery inventory requires a dedicated Instamart partner API or user-approved quick-commerce Actor (e-commerce/food-delivery-scraper supports restaurant food delivery only).",
    primary: null,
    fallback: null
  },

  bookmyshow: {
    platformKey: "bookmyshow",
    platformName: "BookMyShow",
    category: "entertainment",
    officialUrl: "https://in.bookmyshow.com/",
    disabled: true,
    missingCapabilityReason:
      "Live BookMyShow showtimes, show IDs, and seat availability require an authorized BookMyShow / cinema partner API (Google Places finds cinema locations and Google Search finds public pages only).",
    primary: null,
    fallback: null,
    showtimesActor: null,
    showtimesFallbackActor: null
  },

  redbus: {
    platformKey: "redbus",
    platformName: "redBus",
    category: "bus",
    officialUrl: "https://www.redbus.in/",
    disabled: true,
    missingCapabilityReason:
      "Live bus fares, seat layouts, trip IDs, and ticket availability require an authorized bus booking API such as SeatSeller / redBus partner API (REDBUS_API_URL).",
    primary: null,
    fallback: null
  },

  irctc: {
    platformKey: "irctc",
    platformName: "IRCTC / Indian Railways",
    category: "train",
    officialUrl: "https://www.irctc.co.in/nget/train-search",
    disabled: true,
    missingCapabilityReason:
      "Live intercity train fares, class seat availability, and booking require an authorized Rail API partner (RAIL_API_BASE_URL).",
    primary: null,
    fallback: null
  },

  chennai_suburban: {
    platformKey: "chennai_suburban",
    platformName: "Southern Railway Chennai Suburban & MRTS",
    category: "suburban_train",
    officialUrl: "https://sr.indianrailways.gov.in/offerings/schemes-and-services/preview/757",
    primary: {
      actorId: null,
      envActorIdKey: "APIFY_CHENNAI_TRAIN_ACTOR_ID",
      requiredFields: [],
      allowedEnums: {
        dayType: ["AUTO", "WEEKDAY", "SATURDAY", "SUNDAY"],
        sortBy: ["departure", "arrival"]
      },
      buildInput({
        originStation = "",
        destinationStation = "",
        travelDate = "",
        dayType = "AUTO",
        departureAfter = "",
        departureBefore = "",
        includeIntermediateStops = true,
        includeAllServices = true,
        sortBy = "departure",
        maxResults = 100,
        trainNumber = "",
        refreshTimetable = false
      } = {}) {
        const cleanDayType = ["AUTO", "WEEKDAY", "SATURDAY", "SUNDAY"].includes(
          String(dayType || "AUTO").toUpperCase()
        )
          ? String(dayType || "AUTO").toUpperCase()
          : "AUTO";
        const cleanSort =
          String(sortBy || "departure").toLowerCase() === "arrival" ? "arrival" : "departure";
        const input = {
          originStation: coerceOptionalString(originStation),
          destinationStation: coerceOptionalString(destinationStation),
          travelDate: coerceOptionalString(travelDate),
          dayType: cleanDayType,
          departureAfter: coerceOptionalString(departureAfter),
          departureBefore: coerceOptionalString(departureBefore),
          includeIntermediateStops: includeIntermediateStops !== false,
          includeAllServices: includeAllServices !== false,
          sortBy: cleanSort,
          maxResults: Math.max(1, Math.min(500, Number(maxResults) || 100))
        };
        if (coerceOptionalString(trainNumber)) {
          input.trainNumber = coerceOptionalString(trainNumber);
        }
        if (refreshTimetable) {
          input.refreshTimetable = true;
        }
        return input;
      }
    }
  }
});

export function getActorSpec(actorKeyOrId) {
  const raw = String(actorKeyOrId || "").trim();
  if (!raw) return null;
  const upper = raw.toUpperCase();
  if (PRIMARY_EIGHT_ACTORS[upper]) return PRIMARY_EIGHT_ACTORS[upper];
  for (const spec of Object.values(PRIMARY_EIGHT_ACTORS)) {
    if (spec.actorId === raw || spec.actorApiId === raw) return spec;
  }
  return null;
}

export function inspectActorSchema(actorKeyOrId) {
  const spec = getActorSpec(actorKeyOrId);
  if (!spec) {
    return {
      ok: false,
      error: "UNKNOWN_ACTOR",
      message: `Actor "${actorKeyOrId}" is not in the approved 8-Actor registry.`
    };
  }
  return {
    ok: true,
    key: spec.key,
    actorId: spec.actorId,
    actorApiId: spec.actorApiId,
    name: spec.name,
    category: spec.category,
    pricingModel: spec.pricingModel,
    pricingSummary: spec.pricingSummary,
    defaultMaxResults: spec.defaultMaxResults,
    hardMaxResults: spec.hardMaxResults,
    requiredFields: spec.requiredFields,
    allowedEnums: spec.allowedEnums,
    supportedCapabilities: spec.supportedCapabilities || [],
    unsupportedCapabilities: spec.unsupportedCapabilities || [],
    ...(spec.supportedMarketplaces ? { supportedMarketplaces: spec.supportedMarketplaces } : {}),
    ...(spec.supportedEngines ? { supportedEngines: spec.supportedEngines } : {}),
    outputFields: spec.outputFields
  };
}

export function estimateActorRunCost(actorKeyOrId, itemCount = 0) {
  const spec = getActorSpec(actorKeyOrId);
  if (!spec) return 0;
  const start = Number(spec.estimatedStartCostUsd || 0);
  const perItem = Number(spec.estimatedCostPerItemUsd || 0);
  const count = Math.max(0, Number(itemCount) || 0);
  return Number((start + perItem * count).toFixed(6));
}

export function getApifyPlatformConfig(platformKey, env = {}) {
  const key = String(platformKey || "").trim().toLowerCase().replace(/[\s-]+/g, "_");
  if (key === "amazon_india" || key === "amazon.in") return APIFY_PLATFORM_ACTORS.amazon;
  if (key === "instamart") return APIFY_PLATFORM_ACTORS.swiggy_instamart;
  if (key === "swiggy" || key === "zomato") return APIFY_PLATFORM_ACTORS.food_delivery;
  if (key === "indian_railways" || key === "railways" || key === "train") return APIFY_PLATFORM_ACTORS.irctc;
  if (key === "chennai_suburban" || key === "chennai_local" || key === "mrts") {
    const base = APIFY_PLATFORM_ACTORS.chennai_suburban;
    const configuredActorId = coerceOptionalString(env?.APIFY_CHENNAI_TRAIN_ACTOR_ID);
    if (!configuredActorId) return base;
    return {
      ...base,
      primary: {
        ...base.primary,
        actorId: configuredActorId
      }
    };
  }
  return APIFY_PLATFORM_ACTORS[key] || null;
}

export function validateActorInput(actorSpec, input = {}) {
  if (!actorSpec || !actorSpec.actorId) {
    return {
      ok: false,
      error: "UNSUPPORTED_ACTOR",
      message: "Actor specification is missing or disabled."
    };
  }
  const reqFields = Array.isArray(actorSpec.requiredFields) ? actorSpec.requiredFields : [];
  for (const field of reqFields) {
    const val = input[field];
    const empty =
      val === undefined ||
      val === null ||
      val === "" ||
      (Array.isArray(val) && val.length === 0);
    if (empty) {
      return {
        ok: false,
        error: "INVALID_ACTOR_INPUT",
        message: `Missing required Actor input field "${field}" for ${actorSpec.actorId}.`
      };
    }
  }
  const allowedEnums = actorSpec.allowedEnums || {};
  for (const [field, allowed] of Object.entries(allowedEnums)) {
    if (input[field] !== undefined && input[field] !== null && !allowed.includes(input[field])) {
      return {
        ok: false,
        error: "INVALID_ACTOR_INPUT",
        message: `Unsupported value "${input[field]}" for "${field}" on ${actorSpec.actorId}.`
      };
    }
  }

  // Validate Food Delivery marketplace allowlist explicitly
  if (
    actorSpec.actorId === "e-commerce/food-delivery-scraper" &&
    Array.isArray(input.marketplacesDelivery)
  ) {
    for (const market of input.marketplacesDelivery) {
      if (!FOOD_DELIVERY_ALLOWED_SET.has(String(market || "").toLowerCase())) {
        return {
          ok: false,
          error: "UNSUPPORTED_FOOD_DELIVERY_MARKETPLACE",
          message: `Marketplace "${market}" is not supported by e-commerce/food-delivery-scraper.`
        };
      }
    }
  }

  return { ok: true };
}

export function getMissingProviderReport(env = {}) {
  const hasFlipkart = Boolean(
    coerceOptionalString(env?.FLIPKART_AFFILIATE_ID) &&
      coerceOptionalString(env?.FLIPKART_AFFILIATE_TOKEN)
  );
  const hasBlinkit = Boolean(coerceOptionalString(env?.BLINKIT_API_URL));
  const hasZepto = Boolean(coerceOptionalString(env?.ZEPTO_API_URL));
  const hasInstamart = Boolean(coerceOptionalString(env?.INSTAMART_API_URL));
  const hasBms = Boolean(coerceOptionalString(env?.MOVIE_PROVIDER_API_URL));
  const hasBus = Boolean(coerceOptionalString(env?.REDBUS_API_URL));
  const hasRail = Boolean(coerceOptionalString(env?.RAIL_API_BASE_URL));

  return {
    generatedAt: new Date().toISOString(),
    configuredPrimaryActors: Object.values(PRIMARY_EIGHT_ACTORS).map((a) => ({
      key: a.key,
      actorId: a.actorId,
      pricingSummary: a.pricingSummary
    })),
    providers: [
      {
        provider: "Blinkit",
        status: hasBlinkit ? "PARTNER_API_CONFIGURED" : "MISSING_PROVIDER",
        coveredByEightActors: false,
        note:
          "Not supported by e-commerce/food-delivery-scraper. Requires BLINKIT_API_URL or a dedicated Blinkit Actor approved by the user."
      },
      {
        provider: "Zepto",
        status: hasZepto ? "PARTNER_API_CONFIGURED" : "MISSING_PROVIDER",
        coveredByEightActors: false,
        note:
          "Not supported by e-commerce/food-delivery-scraper. Requires ZEPTO_API_URL or a dedicated Zepto Actor approved by the user."
      },
      {
        provider: "Swiggy Instamart",
        status: hasInstamart ? "PARTNER_API_CONFIGURED" : "MISSING_PROVIDER",
        coveredByEightActors: false,
        note:
          "Not supported by e-commerce/food-delivery-scraper (which covers restaurant food delivery and North American Instacart only). Requires INSTAMART_API_URL or a dedicated Actor."
      },
      {
        provider: "Flipkart",
        status: hasFlipkart ? "PARTNER_API_CONFIGURED" : "MISSING_PROVIDER",
        coveredByEightActors: false,
        note:
          "No Flipkart scraper is included in the 8 primary Actors. Disabled until FLIPKART_AFFILIATE_ID + FLIPKART_AFFILIATE_TOKEN or an approved Flipkart Actor is configured. Never substitutes Amazon data."
      },
      {
        provider: "BookMyShow / Live Cinema Showtimes & Seats",
        status: hasBms ? "PARTNER_API_CONFIGURED" : "DISCOVERY_ONLY_NO_LIVE_INVENTORY",
        coveredByEightActors: false,
        note:
          "Google Places finds cinema locations and Google Search finds public movie pages, but neither provides live BookMyShow showtimes, show IDs, ticket prices, or seat maps. Requires MOVIE_PROVIDER_API_URL."
      },
      {
        provider: "Bus Ticket Inventory & Trip Deep Links",
        status: hasBus ? "PARTNER_API_CONFIGURED" : "DISCOVERY_ONLY_NO_LIVE_INVENTORY",
        coveredByEightActors: false,
        note:
          "Google Places finds bus terminals and Google Search finds booking provider pages, but neither provides live bus fares, seat layouts, or trip-level inventory. Requires REDBUS_API_URL."
      },
      {
        provider: "Intercity Train Live Availability & Booking",
        status: hasRail ? "PARTNER_API_CONFIGURED" : "STATIC_LOCAL_TIMETABLE_ONLY",
        coveredByEightActors: false,
        note:
          "Chennai Suburban & MRTS static schedules are supported separately via APIFY_CHENNAI_TRAIN_ACTOR_ID + official Southern Railway timetable dataset. Live intercity IRCTC fares, seat availability, and booking require RAIL_API_BASE_URL."
      }
    ]
  };
}
