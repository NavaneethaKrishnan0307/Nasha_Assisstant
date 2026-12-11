# Nasha Assistant Cloudflare Worker Environment Variables & Secrets

All API keys and tokens MUST stay on the Cloudflare Worker backend (`wrangler secret put ...`) and MUST NEVER be embedded in Android APK source code, responses, KV logs, or frontend payloads.

## 1. Apify Configuration (Required for the 8 Primary Actors)

| Variable | Type | Default | Description |
|---|---|---|---|
| `APIFY_API_TOKEN` | Secret | — | Apify personal API token (`npx wrangler secret put APIFY_API_TOKEN`) |
| `APIFY_MAX_BUDGET_USD` | Env Var | `2.0` | Hard daily/run budget ceiling in USD enforced before Actor execution |
| `APIFY_TIMEOUT_MS` | Env Var | `25000` | Maximum timeout per Apify Actor run/poll in milliseconds |
| `APIFY_MAX_RETRIES` | Env Var | `2` | Maximum automatic retries for transient 429/5xx network errors |
| `DISABLE_APIFY_WEBSEARCH` | Env Var | `false` | Set `"true"` to bypass `apify/google-search-scraper` in `webSearch` |
| `APIFY_CHENNAI_TRAIN_ACTOR_ID` | Env Var | — | Optional Apify Actor ID for Chennai Suburban & MRTS timetable verification |

## 2. AI & Web Search Fallbacks

| Variable | Type | Default | Description |
|---|---|---|---|
| `Nasha_Assistant` | Secret | — | Cloudflare REST token (if not using `env.AI` Workers AI binding) |
| `CF_ACCOUNT_ID` | Env Var | — | Cloudflare Account ID for REST AI fallback |
| `GOOGLE_AI_STUDIO_API_KEY` | Secret | — | Optional Google AI Studio Gemma fallback key |
| `TAVILY_API_KEY` | Secret | — | Optional Tavily Web Search fallback key |
| `BRAVE_SEARCH_API_KEY` | Secret | — | Optional Brave Search fallback key |

## 3. Authorized Official Commerce & Travel Partner APIs (Optional / Recommended for Live Inventory)

| Variable Group | Required Keys | Purpose |
|---|---|---|
| Amazon Creators API | `AMAZON_CREATORS_CLIENT_ID`, `AMAZON_CREATORS_CLIENT_SECRET`, `AMAZON_PARTNER_TAG` | Verified official Amazon India product offers & pricing |
| Flipkart Affiliate API | `FLIPKART_AFFILIATE_ID`, `FLIPKART_AFFILIATE_TOKEN` | Verified Flipkart product offers & stock (Flipkart is honestly disabled when unconfigured) |
| Quick Commerce APIs | `BLINKIT_API_URL`, `BLINKIT_API_KEY`, `ZEPTO_API_URL`, `ZEPTO_API_KEY`, `INSTAMART_API_URL`, `INSTAMART_API_KEY` | Live pincode grocery inventory & pricing |
| Cinema / Ticketing Partner | `MOVIE_PROVIDER_API_URL`, `MOVIE_PROVIDER_API_KEY` | Live cinema showtimes, seat maps, and booking handoffs |
| Bus Partner (SeatSeller) | `REDBUS_API_URL`, `REDBUS_API_KEY` (or `REDBUS_CONSUMER_KEY`) | Live bus schedules, fare breakdown, `/tripdetails` seat layout, and booking deep links |
| Intercity Rail Partner | `RAIL_API_BASE_URL`, `RAIL_API_KEY` | Live IRCTC PRS fares and seat availability |

## 4. Supabase Cloud Database & Storage (Permanent Cloud Persistence)

| Variable | Type | Default | Description |
|---|---|---|---|
| `SUPABASE_URL` | Secret | — | Existing Supabase project URL (`https://<project-ref>.supabase.co`) |
| `SUPABASE_PUBLISHABLE_KEY` | Secret | — | Supabase Publishable (`sb_publishable_...`) key for read-only/client-safe queries |
| `SUPABASE_SECRET_KEY` | Secret | — | Supabase backend Secret (`sb_secret_...`) key (`npx wrangler secret put SUPABASE_SECRET_KEY`; **NEVER** expose to Android/frontend) |
| `SUPABASE_DB_URL` | Local Only | — | Direct PostgreSQL connection string for running SQL migrations locally if not using Supabase Dashboard SQL Editor |
| `SUPABASE_ACCESS_TOKEN` | Local Only | — | Personal access token (`sbp_...`) for Supabase Management API / CLI migrations |
| `ADMIN_DASHBOARD_TOKEN` | Secret | — | Optional bearer/header token (`X-Admin-Token`) to protect `/api/supabase/*` management write endpoints |

## 5. Cloudflare Internet Audio Relay (Durable Objects)

| Variable | Type | Default | Description |
|---|---|---|---|
| `AUDIO_RELAY_TOKEN_SECRET` | Secret | — | 32+ char HMAC-SHA256 signing secret for short-lived WebSocket tickets (`npx wrangler secret put AUDIO_RELAY_TOKEN_SECRET`; never expose in Android or firmware source) |
| `ACCOUNT_TOKEN_ENCRYPTION_KEY` | Secret | — | Existing account encryption key (used as secondary fallback only if `AUDIO_RELAY_TOKEN_SECRET` is unset) |

## 6. Wrangler CLI Setup

```powershell
cd C:\Users\navan\AndroidStudioProjects\LoveBotConnect\cloudflare-worker
npx wrangler secret put APIFY_API_TOKEN
npx wrangler secret put AUDIO_RELAY_TOKEN_SECRET
npx wrangler secret put SUPABASE_URL
npx wrangler secret put SUPABASE_PUBLISHABLE_KEY
npx wrangler secret put SUPABASE_SECRET_KEY
npx wrangler deploy --dry-run
```
