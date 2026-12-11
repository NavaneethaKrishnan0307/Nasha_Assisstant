import { coerceOptionalString } from "../utils.js";

export const CONNECTION_STATUS = Object.freeze({
  NOT_CONNECTED: "NOT_CONNECTED",
  LOGIN_IN_PROGRESS: "LOGIN_IN_PROGRESS",
  LOGIN_COMPLETED: "LOGIN_COMPLETED",
  SESSION_EXPIRED: "SESSION_EXPIRED",
  CONNECTION_ERROR: "CONNECTION_ERROR"
});

export const AUTHORIZATION_STATUS = Object.freeze({
  AUTHORIZATION_SUPPORTED: "AUTHORIZATION_SUPPORTED",
  AUTHORIZATION_NOT_SUPPORTED: "AUTHORIZATION_NOT_SUPPORTED"
});

export const DATA_ACCESS_STATUS = Object.freeze({
  API_ACCESS_AVAILABLE: "API_ACCESS_AVAILABLE",
  API_ACCESS_NOT_AVAILABLE: "API_ACCESS_NOT_AVAILABLE"
});

export const LOGIN_METHOD = Object.freeze({
  OAUTH2_PKCE: "OAUTH2_PKCE",
  CUSTOM_TAB: "CUSTOM_TAB",
  EMBEDDED_WEBVIEW: "EMBEDDED_WEBVIEW",
  EXTERNAL_APP: "EXTERNAL_APP"
});

export const PROVIDER_CATEGORIES = Object.freeze({
  SHOPPING: "SHOPPING",
  QUICK_COMMERCE: "QUICK_COMMERCE",
  MOVIE_TICKETS: "MOVIE_TICKETS",
  TRAIN: "TRAIN",
  BUS: "BUS"
});

const PROVIDER_CATALOG = [
  {
    id: "amazon",
    name: "Amazon India",
    category: PROVIDER_CATEGORIES.SHOPPING,
    categoryLabel: "Shopping",
    officialUrl: "https://www.amazon.in/",
    officialLoginUrl: "https://www.amazon.in/ap/signin",
    allowedDomains: ["amazon.in", "www.amazon.in"],
    loginSupported: true,
    oauthSupported: false,
    embeddedWebViewPermitted: false,
    loginMethod: LOGIN_METHOD.CUSTOM_TAB,
    partnerApprovalRequired: true,
    hasOfficialApiEnv: (env) =>
      Boolean(
        coerceOptionalString(env?.AMAZON_CREDENTIAL_ID) &&
          coerceOptionalString(env?.AMAZON_CREDENTIAL_SECRET) &&
          coerceOptionalString(env?.AMAZON_PARTNER_TAG)
      ),
    hasSeatMapSupport: () => false,
    honestyNote:
      "Amazon India does not provide consumer OAuth login for third-party shopping assistants. Login uses your browser via Chrome Custom Tabs; backend API pricing requires Amazon Creators API partner credentials."
  },
  {
    id: "flipkart",
    name: "Flipkart",
    category: PROVIDER_CATEGORIES.SHOPPING,
    categoryLabel: "Shopping",
    officialUrl: "https://www.flipkart.com/",
    officialLoginUrl: "https://www.flipkart.com/account/login",
    allowedDomains: ["flipkart.com", "www.flipkart.com"],
    loginSupported: true,
    oauthSupported: false,
    embeddedWebViewPermitted: false,
    loginMethod: LOGIN_METHOD.CUSTOM_TAB,
    partnerApprovalRequired: true,
    hasOfficialApiEnv: (env) =>
      Boolean(
        coerceOptionalString(env?.FLIPKART_AFFILIATE_ID) &&
          coerceOptionalString(env?.FLIPKART_AFFILIATE_TOKEN)
      ),
    hasSeatMapSupport: () => false,
    honestyNote:
      "Flipkart does not expose consumer OAuth login APIs. Login opens Flipkart in Chrome Custom Tabs; backend API lookup requires Flipkart Affiliate API credentials."
  },
  {
    id: "blinkit",
    name: "Blinkit",
    category: PROVIDER_CATEGORIES.QUICK_COMMERCE,
    categoryLabel: "Quick Commerce",
    officialUrl: "https://blinkit.com/",
    officialLoginUrl: "https://blinkit.com/",
    allowedDomains: ["blinkit.com", "www.blinkit.com"],
    loginSupported: true,
    oauthSupported: false,
    embeddedWebViewPermitted: false,
    loginMethod: LOGIN_METHOD.CUSTOM_TAB,
    partnerApprovalRequired: true,
    hasOfficialApiEnv: (env) =>
      Boolean(
        coerceOptionalString(env?.BLINKIT_API_URL) && coerceOptionalString(env?.BLINKIT_API_KEY)
      ),
    hasSeatMapSupport: () => false,
    honestyNote:
      "Blinkit does not offer public consumer OAuth or open stock APIs. Connecting opens Blinkit in Chrome Custom Tabs for manual browsing; backend API access requires an enterprise partner feed."
  },
  {
    id: "zepto",
    name: "Zepto",
    category: PROVIDER_CATEGORIES.QUICK_COMMERCE,
    categoryLabel: "Quick Commerce",
    officialUrl: "https://zepto.com/",
    officialLoginUrl: "https://zepto.com/",
    allowedDomains: ["zepto.com", "www.zepto.com", "zeptonow.com", "www.zeptonow.com"],
    loginSupported: true,
    oauthSupported: false,
    embeddedWebViewPermitted: false,
    loginMethod: LOGIN_METHOD.CUSTOM_TAB,
    partnerApprovalRequired: true,
    hasOfficialApiEnv: (env) =>
      Boolean(
        coerceOptionalString(env?.ZEPTO_API_URL) && coerceOptionalString(env?.ZEPTO_API_KEY)
      ),
    hasSeatMapSupport: () => false,
    honestyNote:
      "Zepto does not offer public consumer OAuth or open inventory APIs. Connecting opens Zepto in Chrome Custom Tabs; live pincode stock APIs require a partner integration."
  },
  {
    id: "swiggy_instamart",
    name: "Swiggy Instamart",
    category: PROVIDER_CATEGORIES.QUICK_COMMERCE,
    categoryLabel: "Quick Commerce",
    officialUrl: "https://instamart.in/",
    officialLoginUrl: "https://instamart.in/",
    allowedDomains: ["instamart.in", "www.instamart.in", "swiggy.com", "www.swiggy.com"],
    loginSupported: true,
    oauthSupported: false,
    embeddedWebViewPermitted: false,
    loginMethod: LOGIN_METHOD.CUSTOM_TAB,
    partnerApprovalRequired: true,
    hasOfficialApiEnv: (env) =>
      Boolean(
        coerceOptionalString(env?.INSTAMART_API_URL) &&
          coerceOptionalString(env?.INSTAMART_API_KEY)
      ),
    hasSeatMapSupport: () => false,
    honestyNote:
      "Swiggy Instamart does not provide public consumer OAuth login APIs. Login uses Chrome Custom Tabs; backend API pricing requires a Swiggy partner feed."
  },
  {
    id: "bookmyshow",
    name: "BookMyShow",
    category: PROVIDER_CATEGORIES.MOVIE_TICKETS,
    categoryLabel: "Movie Tickets",
    officialUrl: "https://in.bookmyshow.com/",
    officialLoginUrl: "https://in.bookmyshow.com/",
    allowedDomains: ["bookmyshow.com", "in.bookmyshow.com"],
    loginSupported: true,
    oauthSupported: false,
    embeddedWebViewPermitted: false,
    loginMethod: LOGIN_METHOD.CUSTOM_TAB,
    partnerApprovalRequired: true,
    hasOfficialApiEnv: (env) =>
      Boolean(
        coerceOptionalString(env?.MOVIE_PROVIDER_API_URL) &&
          coerceOptionalString(env?.MOVIE_PROVIDER_API_KEY)
      ),
    hasSeatMapSupport: (env) =>
      Boolean(
        coerceOptionalString(env?.MOVIE_PROVIDER_API_URL) &&
          coerceOptionalString(env?.MOVIE_PROVIDER_API_KEY)
      ),
    honestyNote:
      "BookMyShow blocks embedded WebViews and does not expose public consumer OAuth APIs. LoveBotConnect uses Chrome Custom Tabs for login and official checkout; live seat maps require an approved cinema partner feed."
  },
  {
    id: "irctc",
    name: "IRCTC",
    category: PROVIDER_CATEGORIES.TRAIN,
    categoryLabel: "Train",
    officialUrl: "https://www.irctc.co.in/nget/train-search",
    officialLoginUrl: "https://www.irctc.co.in/nget/train-search",
    allowedDomains: ["irctc.co.in", "www.irctc.co.in"],
    loginSupported: true,
    oauthSupported: false,
    embeddedWebViewPermitted: false,
    loginMethod: LOGIN_METHOD.CUSTOM_TAB,
    partnerApprovalRequired: true,
    hasOfficialApiEnv: (env) =>
      Boolean(
        coerceOptionalString(env?.RAIL_API_BASE_URL) && coerceOptionalString(env?.RAIL_API_KEY)
      ),
    hasSeatMapSupport: (env) =>
      Boolean(
        coerceOptionalString(env?.RAIL_API_BASE_URL) && coerceOptionalString(env?.RAIL_API_KEY)
      ),
    honestyNote:
      "IRCTC requires CAPTCHA/OTP inside its official app or website and restricts backend rail APIs to authorized IRCTC/PSP partners. LoveBotConnect never automates CAPTCHAs or stores IRCTC credentials."
  },
  {
    id: "redbus",
    name: "redBus",
    category: PROVIDER_CATEGORIES.BUS,
    categoryLabel: "Bus",
    officialUrl: "https://www.redbus.in/",
    officialLoginUrl: "https://www.redbus.in/",
    allowedDomains: ["redbus.in", "www.redbus.in"],
    loginSupported: true,
    oauthSupported: false,
    embeddedWebViewPermitted: false,
    loginMethod: LOGIN_METHOD.CUSTOM_TAB,
    partnerApprovalRequired: true,
    hasOfficialApiEnv: (env) =>
      Boolean(
        coerceOptionalString(env?.REDBUS_API_URL) && coerceOptionalString(env?.REDBUS_API_KEY)
      ),
    hasSeatMapSupport: (env) =>
      Boolean(
        coerceOptionalString(env?.REDBUS_API_URL) && coerceOptionalString(env?.REDBUS_API_KEY)
      ),
    honestyNote:
      "redBus does not provide consumer OAuth login; its SeatSeller API uses partner-approved credentials. LoveBotConnect uses Chrome Custom Tabs for official user sign-in and checkout."
  }
];

const PROVIDER_BY_ID = new Map(PROVIDER_CATALOG.map((p) => [p.id, p]));

export function normalizeProviderId(rawId) {
  const cleaned = coerceOptionalString(rawId).toLowerCase().replace(/[\s-]+/g, "_");
  if (!cleaned) return "";
  if (cleaned === "instamart" || cleaned === "swiggy") return "swiggy_instamart";
  if (cleaned === "amazon_india" || cleaned === "amazon.in") return "amazon";
  if (cleaned === "bms") return "bookmyshow";
  return PROVIDER_BY_ID.has(cleaned) ? cleaned : "";
}

export function buildProviderCapability(providerCfg, env = {}) {
  const officialApiSupported = Boolean(providerCfg.hasOfficialApiEnv(env));
  const oauthEnvClientId = coerceOptionalString(
    env?.[`OAUTH_${providerCfg.id.toUpperCase()}_CLIENT_ID`]
  );
  const oauthSupported = Boolean(providerCfg.oauthSupported && oauthEnvClientId);
  const seatMapSupported = Boolean(providerCfg.hasSeatMapSupport(env));

  const authorizationStatus = oauthSupported
    ? AUTHORIZATION_STATUS.AUTHORIZATION_SUPPORTED
    : AUTHORIZATION_STATUS.AUTHORIZATION_NOT_SUPPORTED;

  const dataAccessStatus = officialApiSupported
    ? DATA_ACCESS_STATUS.API_ACCESS_AVAILABLE
    : DATA_ACCESS_STATUS.API_ACCESS_NOT_AVAILABLE;

  return {
    provider: providerCfg.id,
    name: providerCfg.name,
    category: providerCfg.category,
    categoryLabel: providerCfg.categoryLabel,
    officialUrl: providerCfg.officialUrl,
    officialLoginUrl: providerCfg.officialLoginUrl,
    allowedDomains: providerCfg.allowedDomains,
    loginMethod: oauthSupported ? LOGIN_METHOD.OAUTH2_PKCE : providerCfg.loginMethod,
    authorizationStatus,
    dataAccessStatus,
    capabilities: {
      loginSupported: providerCfg.loginSupported,
      oauthSupported,
      embeddedWebViewPermitted: providerCfg.embeddedWebViewPermitted,
      officialApiSupported,
      livePriceSupported: officialApiSupported,
      stockCheckSupported: officialApiSupported,
      seatMapSupported,
      assistedBookingSupported: true,
      partnerApprovalRequired: providerCfg.partnerApprovalRequired
    },
    honestyNote: providerCfg.honestyNote
  };
}

export function getProviderDefinition(rawProviderId, env = {}) {
  const id = normalizeProviderId(rawProviderId);
  if (!id) return null;
  const cfg = PROVIDER_BY_ID.get(id);
  return cfg ? buildProviderCapability(cfg, env) : null;
}

export function getAllProviderDefinitions(env = {}) {
  return PROVIDER_CATALOG.map((cfg) => buildProviderCapability(cfg, env));
}

export function isOfficialProviderUrl(rawUrl, rawProviderId) {
  const id = normalizeProviderId(rawProviderId);
  const cfg = PROVIDER_BY_ID.get(id);
  if (!cfg) return false;
  try {
    const parsed = new URL(String(rawUrl || "").trim());
    if (parsed.protocol !== "https:") return false;
    const host = parsed.hostname.toLowerCase();
    return cfg.allowedDomains.some((d) => host === d || host.endsWith(`.${d}`));
  } catch {
    return false;
  }
}
