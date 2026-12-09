# Missing Providers & Platform Capability Audit

Nasha Assistant integrates **8 exact primary Apify Actors**:

1. `compass/crawler-google-places` — Local places, restaurants, cinema venues, bus/railway terminals, stores, addresses, ratings, phones, websites, hours, Maps URLs
2. `scrape.badger/google-news-scraper` — News headlines, publishers, dates, descriptions, article links
3. `junglee/free-amazon-product-scraper` — Amazon India product search, prices, ASINs, variations, ratings, URLs
4. `e-commerce/food-delivery-scraper` — Restaurant delivery platforms confirmed in its schema (`www.swiggy.com`, `www.zomato.com`, Uber Eats, etc.)
5. `apify/google-search-scraper` — General web search, official website discovery, timetable document discovery, price snippet discovery
6. `streamers/youtube-scraper` — YouTube video search, channels, durations, views, URLs (transcripts only if requested)
7. `apify/gemini-search-scraper` — Deep AI-assisted web research & synthesis
8. `hyperbach/ai-search-answers` — Multi-engine AI search answers with cited sources

## Platforms Requiring Dedicated APIs or Approved Actors

The following domains are **NOT** supplied by the 8 primary Actors. Nasha Assistant honestly marks them unavailable/disabled rather than fabricating data or substituting unverified scrapers:

| Platform / Capability | Current Status | Gap Details | Recommended Next Integration |
|---|---|---|---|
| **Blinkit** | Disabled (`missingProvider: true`) | `e-commerce/food-delivery-scraper` does NOT support Blinkit grocery inventory | Configure `BLINKIT_API_URL` + `BLINKIT_API_KEY` or add an approved Blinkit Actor after user approval |
| **Zepto** | Disabled (`missingProvider: true`) | `e-commerce/food-delivery-scraper` does NOT support Zepto grocery inventory | Configure `ZEPTO_API_URL` + `ZEPTO_API_KEY` or add an approved Zepto Actor after user approval |
| **Swiggy Instamart** | Disabled (`missingProvider: true`) | Schema's `www.instacart.com` is North American grocery, NOT Indian Swiggy Instamart | Configure `INSTAMART_API_URL` + `INSTAMART_API_KEY` or add an approved Instamart Actor |
| **Flipkart** | Disabled (`DISABLED_REQUIRES_API_OR_VERIFIED_ACTOR`) | No Flipkart Apify Actor in the 8 primary Actors; Amazon data is NEVER substituted | Configure `FLIPKART_AFFILIATE_ID` + `FLIPKART_AFFILIATE_TOKEN` or request a dedicated Flipkart Actor |
| **BookMyShow / PVR Live Showtimes & Seat Maps** | Discovery only (`liveShowtimesSupported: false`) | `compass/crawler-google-places` returns cinema locations/hours/ratings only, never live showtimes or seat maps | Configure `MOVIE_PROVIDER_API_URL` + `MOVIE_PROVIDER_API_KEY` |
| **redBus / Bus Live Seat Inventory & Fares** | Discovery only (`liveInventorySupported: false`) | Google Places finds bus terminals & Google Search finds booking pages; neither proves live seats/fares; trip deep links are never fabricated | Configure `REDBUS_API_URL` + `REDBUS_API_KEY` (SeatSeller) |
| **IRCTC Intercity Train Live Availability & Fares** | Static discovery only (`liveInventorySupported: false`) | `apify/google-search-scraper` discovers public timetable pages only (Chennai Suburban & MRTS uses dedicated timetable data) | Configure `RAIL_API_BASE_URL` + `RAIL_API_KEY` |
