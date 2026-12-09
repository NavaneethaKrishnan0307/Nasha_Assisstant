-- =============================================================================
-- Nasha Assistant Unified Search, Apify Execution & Travel Booking Schema
-- Compatible with Cloudflare D1 / SQLite & PostgreSQL migrations.
-- Maps 1:1 to the 14 KV storage areas in src/services/searchStorageStore.js.
-- =============================================================================

-- 1. raw_actor_results
CREATE TABLE IF NOT EXISTS raw_actor_results (
  id TEXT PRIMARY KEY,
  raw_reference_id TEXT NOT NULL,
  actor_id TEXT NOT NULL,
  run_id TEXT,
  dataset_id TEXT,
  query TEXT NOT NULL,
  intent TEXT,
  item_count INTEGER NOT NULL DEFAULT 0,
  payload_json TEXT NOT NULL,
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_raw_actor_results_actor_time
  ON raw_actor_results (actor_id, collected_at DESC);

-- 2. normalized_search_results
CREATE TABLE IF NOT EXISTS normalized_search_results (
  id TEXT PRIMARY KEY,
  raw_reference_id TEXT NOT NULL,
  query TEXT NOT NULL,
  intent TEXT NOT NULL,
  actor_id TEXT NOT NULL,
  title TEXT NOT NULL,
  description TEXT,
  source_url TEXT,
  verification_status TEXT NOT NULL,
  structured_fields_json TEXT,
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_norm_search_query_intent
  ON normalized_search_results (intent, query, collected_at DESC);

-- 3. product_catalogue
CREATE TABLE IF NOT EXISTS product_catalogue (
  id TEXT PRIMARY KEY,
  platform TEXT NOT NULL,
  product_id TEXT,
  product_name TEXT NOT NULL,
  brand TEXT,
  model TEXT,
  variant TEXT,
  quantity TEXT,
  mrp REAL,
  selling_price REAL,
  discount TEXT,
  currency TEXT NOT NULL DEFAULT 'INR',
  availability TEXT NOT NULL DEFAULT 'unknown',
  rating REAL,
  review_count INTEGER,
  product_url TEXT,
  image_url TEXT,
  price_verified INTEGER NOT NULL DEFAULT 0,
  price_type TEXT NOT NULL DEFAULT 'UNAVAILABLE',
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_product_catalogue_platform_brand
  ON product_catalogue (platform, brand, model, collected_at DESC);

-- 4. product_price_history
CREATE TABLE IF NOT EXISTS product_price_history (
  id TEXT PRIMARY KEY,
  normalized_key TEXT NOT NULL,
  domain TEXT NOT NULL DEFAULT 'shopping',
  query TEXT NOT NULL,
  platform TEXT NOT NULL,
  price REAL NOT NULL,
  currency TEXT NOT NULL DEFAULT 'INR',
  price_type TEXT NOT NULL DEFAULT 'VERIFIED_LIVE',
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_price_history_key_time
  ON product_price_history (normalized_key, collected_at DESC);

-- 5. business_catalogue
CREATE TABLE IF NOT EXISTS business_catalogue (
  id TEXT PRIMARY KEY,
  place_id TEXT,
  name TEXT NOT NULL,
  category TEXT,
  address TEXT,
  city TEXT,
  phone TEXT,
  website TEXT,
  rating REAL,
  review_count INTEGER,
  opening_hours_json TEXT,
  maps_url TEXT,
  latitude REAL,
  longitude REAL,
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_business_catalogue_city_cat
  ON business_catalogue (city, category, rating DESC);

-- 6. news_articles
CREATE TABLE IF NOT EXISTS news_articles (
  id TEXT PRIMARY KEY,
  query TEXT,
  topic TEXT,
  headline TEXT NOT NULL,
  description TEXT,
  publisher TEXT,
  published_at TEXT,
  article_url TEXT NOT NULL,
  image_url TEXT,
  source_metadata_json TEXT,
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_news_articles_published
  ON news_articles (published_at DESC, collected_at DESC);

-- 7. youtube_videos
CREATE TABLE IF NOT EXISTS youtube_videos (
  id TEXT PRIMARY KEY,
  video_id TEXT NOT NULL,
  query TEXT,
  title TEXT NOT NULL,
  channel_name TEXT,
  channel_url TEXT,
  video_url TEXT NOT NULL,
  description TEXT,
  published_at TEXT,
  duration TEXT,
  view_count INTEGER,
  thumbnail_url TEXT,
  has_transcript INTEGER NOT NULL DEFAULT 0,
  transcript_text TEXT,
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_youtube_videos_query
  ON youtube_videos (query, collected_at DESC);

-- 8. research_answers
CREATE TABLE IF NOT EXISTS research_answers (
  id TEXT PRIMARY KEY,
  query TEXT NOT NULL,
  engine TEXT NOT NULL,
  answer_markdown TEXT NOT NULL,
  sources_json TEXT,
  check_url TEXT,
  verification_status TEXT NOT NULL,
  is_authoritative INTEGER NOT NULL DEFAULT 0,
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_research_answers_query
  ON research_answers (query, engine, collected_at DESC);

-- 9. cinema_results
CREATE TABLE IF NOT EXISTS cinema_results (
  id TEXT PRIMARY KEY,
  city TEXT NOT NULL,
  movie_title TEXT,
  theatre_name TEXT NOT NULL,
  show_id TEXT,
  show_date TEXT,
  show_time TEXT,
  format TEXT,
  ticket_price REAL,
  seat_availability TEXT,
  exact_booking_url TEXT,
  maps_url TEXT,
  live_inventory_supported INTEGER NOT NULL DEFAULT 0,
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_cinema_results_city_date
  ON cinema_results (city, show_date, collected_at DESC);

-- 10. bus_results
CREATE TABLE IF NOT EXISTS bus_results (
  id TEXT PRIMARY KEY,
  origin TEXT NOT NULL,
  destination TEXT NOT NULL,
  travel_date TEXT NOT NULL,
  operator TEXT NOT NULL,
  trip_id TEXT,
  bus_type TEXT,
  departure_time TEXT,
  arrival_time TEXT,
  duration TEXT,
  boarding_point TEXT,
  dropping_point TEXT,
  base_fare REAL,
  taxes REAL,
  fees REAL,
  discounts REAL,
  final_payable_fare REAL,
  seat_availability TEXT,
  cancellation_policy TEXT,
  exact_booking_url TEXT,
  live_inventory_supported INTEGER NOT NULL DEFAULT 0,
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_bus_results_route_date
  ON bus_results (origin, destination, travel_date, final_payable_fare ASC);

-- 11. train_schedules
CREATE TABLE IF NOT EXISTS train_schedules (
  id TEXT PRIMARY KEY,
  network_type TEXT NOT NULL, -- chennai_suburban | mrts | indian_railways_static | indian_railways_live
  train_number TEXT NOT NULL,
  train_name TEXT,
  origin_station TEXT NOT NULL,
  destination_station TEXT NOT NULL,
  ordered_stops_json TEXT NOT NULL,
  scheduled_departure TEXT NOT NULL,
  scheduled_arrival TEXT NOT NULL,
  operating_days TEXT NOT NULL,
  journey_duration TEXT,
  timetable_source TEXT NOT NULL,
  effective_date TEXT,
  last_verified_date TEXT,
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_train_schedules_route
  ON train_schedules (network_type, origin_station, destination_station);

-- 12. booking_references
CREATE TABLE IF NOT EXISTS booking_references (
  id TEXT PRIMARY KEY,
  domain TEXT NOT NULL, -- bus | cinema | train | shopping | food_delivery
  provider TEXT NOT NULL,
  entity_id TEXT, -- trip_id, show_id, asin, etc.
  route_or_title TEXT,
  travel_or_show_date TEXT,
  booking_reference TEXT,
  exact_booking_url TEXT,
  url_specificity TEXT NOT NULL, -- EXACT_TRIP_DEEP_LINK | PROVIDER_FALLBACK_ONLY | UNAVAILABLE
  booking_status TEXT NOT NULL DEFAULT 'NOT_BOOKED_EXTERNAL_HANDOFF',
  fare_rechecked_at TEXT,
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_booking_references_provider
  ON booking_references (domain, provider, collected_at DESC);

-- 13. actor_run_logs
CREATE TABLE IF NOT EXISTS actor_run_logs (
  id TEXT PRIMARY KEY,
  actor_id TEXT NOT NULL,
  run_id TEXT,
  dataset_id TEXT,
  query TEXT,
  status TEXT NOT NULL,
  item_count INTEGER NOT NULL DEFAULT 0,
  estimated_cost_usd REAL NOT NULL DEFAULT 0,
  latency_ms INTEGER NOT NULL DEFAULT 0,
  cache_hit INTEGER NOT NULL DEFAULT 0,
  error_code TEXT,
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_actor_run_logs_actor_time
  ON actor_run_logs (actor_id, collected_at DESC);

-- 14. search_history
CREATE TABLE IF NOT EXISTS search_history (
  id TEXT PRIMARY KEY,
  query TEXT NOT NULL,
  intent TEXT NOT NULL,
  actors_used_json TEXT NOT NULL,
  result_count INTEGER NOT NULL DEFAULT 0,
  raw_reference_id TEXT,
  missing_providers_json TEXT,
  source TEXT NOT NULL,
  collected_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_search_history_time
  ON search_history (collected_at DESC);
