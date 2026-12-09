-- =============================================================================
-- Nasha Assistant — Complete Idempotent Supabase Cloud Migration
-- Combines migrations 0001 through 0004 for single-click execution in
-- Supabase Dashboard SQL Editor or psql ($SUPABASE_DB_URL).
-- =============================================================================

-- -----------------------------------------------------------------------------
-- PART 1: Extensions & Core Triggers (0001)
-- -----------------------------------------------------------------------------

CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- Enable pgvector ONLY for semantic variant/product matching (not raw datasets)
CREATE EXTENSION IF NOT EXISTS vector;

CREATE OR REPLACE FUNCTION public.set_updated_at()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
  NEW.updated_at = NOW();
  RETURN NEW;
END;
$$;

-- -----------------------------------------------------------------------------
-- PART 2: Product, Cinema, Bus, and Train Tables (0002)
-- -----------------------------------------------------------------------------

-- 1. PRODUCT DATABASE
CREATE TABLE IF NOT EXISTS public.product_platforms (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  platform_key TEXT NOT NULL UNIQUE,
  display_name TEXT NOT NULL,
  base_url TEXT NOT NULL,
  platform_type TEXT NOT NULL CHECK (platform_type IN ('ecommerce', 'quick_commerce', 'food_delivery')),
  is_active BOOLEAN NOT NULL DEFAULT TRUE,
  requires_partner_api BOOLEAN NOT NULL DEFAULT FALSE,
  notes TEXT,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

INSERT INTO public.product_platforms (platform_key, display_name, base_url, platform_type, is_active, requires_partner_api, notes)
VALUES
  ('blinkit', 'Blinkit', 'https://blinkit.com/', 'quick_commerce', TRUE, TRUE, 'Requires BLINKIT_API_URL or dedicated Blinkit Actor'),
  ('zepto', 'Zepto', 'https://www.zeptonow.com/', 'quick_commerce', TRUE, TRUE, 'Requires ZEPTO_API_URL or dedicated Zepto Actor'),
  ('swiggy_instamart', 'Swiggy Instamart', 'https://www.swiggy.com/instamart', 'quick_commerce', TRUE, TRUE, 'Requires INSTAMART_API_URL or dedicated Instamart Actor'),
  ('flipkart', 'Flipkart', 'https://www.flipkart.com/', 'ecommerce', TRUE, TRUE, 'Requires FLIPKART_AFFILIATE_ID / TOKEN or verified Flipkart Actor'),
  ('amazon_india', 'Amazon India', 'https://www.amazon.in/', 'ecommerce', TRUE, FALSE, 'Supported via Creators API and junglee/free-amazon-product-scraper')
ON CONFLICT (platform_key) DO NOTHING;

CREATE TABLE IF NOT EXISTS public.products (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  platform_id UUID REFERENCES public.product_platforms(id) ON DELETE SET NULL,
  platform TEXT NOT NULL,
  external_product_id TEXT NOT NULL,
  asin TEXT,
  product_name TEXT NOT NULL,
  brand TEXT,
  category TEXT,
  variant TEXT,
  quantity TEXT,
  product_url TEXT,
  image_url TEXT,
  source TEXT NOT NULL,
  is_stale BOOLEAN NOT NULL DEFAULT FALSE,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  search_tsv TSVECTOR GENERATED ALWAYS AS (
    to_tsvector(
      'english',
      coalesce(product_name, '') || ' ' ||
      coalesce(brand, '') || ' ' ||
      coalesce(category, '') || ' ' ||
      coalesce(variant, '') || ' ' ||
      coalesce(quantity, '')
    )
  ) STORED,
  CONSTRAINT uq_products_platform_ext_id UNIQUE (platform, external_product_id)
);

CREATE INDEX IF NOT EXISTS idx_products_platform_brand ON public.products (platform, brand, collected_at DESC);
CREATE INDEX IF NOT EXISTS idx_products_ext_id ON public.products (external_product_id);
CREATE INDEX IF NOT EXISTS idx_products_asin ON public.products (asin) WHERE asin IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_products_stale ON public.products (is_stale, collected_at DESC);
CREATE INDEX IF NOT EXISTS idx_products_search_tsv ON public.products USING GIN (search_tsv);

DROP TRIGGER IF EXISTS trg_products_updated_at ON public.products;
CREATE TRIGGER trg_products_updated_at
  BEFORE UPDATE ON public.products
  FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

CREATE TABLE IF NOT EXISTS public.product_variants (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  product_id UUID NOT NULL REFERENCES public.products(id) ON DELETE CASCADE,
  canonical_key TEXT NOT NULL,
  brand TEXT,
  model TEXT,
  variant_label TEXT,
  quantity_value NUMERIC(12, 3),
  quantity_unit TEXT,
  pack_count INTEGER NOT NULL DEFAULT 1,
  attributes_json JSONB NOT NULL DEFAULT '{}'::jsonb,
  name_embedding vector(384),
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_product_variants_product_canon UNIQUE (product_id, canonical_key)
);

CREATE INDEX IF NOT EXISTS idx_product_variants_canon ON public.product_variants (canonical_key, brand, model);

CREATE TABLE IF NOT EXISTS public.product_prices (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  product_id UUID NOT NULL REFERENCES public.products(id) ON DELETE CASCADE,
  variant_id UUID REFERENCES public.product_variants(id) ON DELETE SET NULL,
  platform TEXT NOT NULL,
  pincode TEXT NOT NULL DEFAULT '',
  mrp NUMERIC(12, 2),
  selling_price NUMERIC(12, 2),
  discount_amount NUMERIC(12, 2),
  discount_percent NUMERIC(6, 2),
  delivery_fee NUMERIC(12, 2),
  taxes NUMERIC(12, 2),
  final_payable_price NUMERIC(12, 2),
  currency TEXT NOT NULL DEFAULT 'INR',
  stock_status TEXT NOT NULL DEFAULT 'unknown',
  in_stock BOOLEAN NOT NULL DEFAULT FALSE,
  delivery_info TEXT,
  price_type TEXT NOT NULL DEFAULT 'UNAVAILABLE',
  price_verified BOOLEAN NOT NULL DEFAULT FALSE,
  is_stale BOOLEAN NOT NULL DEFAULT FALSE,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_product_prices_prod_plat_pin UNIQUE (product_id, platform, pincode)
);

CREATE INDEX IF NOT EXISTS idx_product_prices_lookup ON public.product_prices (platform, pincode, in_stock, is_stale, final_payable_price ASC);
CREATE INDEX IF NOT EXISTS idx_product_prices_collected ON public.product_prices (collected_at DESC);

CREATE TABLE IF NOT EXISTS public.product_locations (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  product_id UUID NOT NULL REFERENCES public.products(id) ON DELETE CASCADE,
  platform TEXT NOT NULL,
  pincode TEXT NOT NULL,
  city TEXT,
  locality TEXT,
  delivery_eta TEXT,
  delivery_charge NUMERIC(12, 2),
  in_stock BOOLEAN NOT NULL DEFAULT FALSE,
  price_override NUMERIC(12, 2),
  is_stale BOOLEAN NOT NULL DEFAULT FALSE,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_product_locations_prod_plat_pin UNIQUE (product_id, platform, pincode)
);

CREATE INDEX IF NOT EXISTS idx_product_locations_pincode ON public.product_locations (pincode, platform, in_stock);

CREATE TABLE IF NOT EXISTS public.product_price_history (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  product_id UUID REFERENCES public.products(id) ON DELETE SET NULL,
  normalized_key TEXT NOT NULL,
  domain TEXT NOT NULL DEFAULT 'shopping',
  query TEXT NOT NULL,
  platform TEXT NOT NULL,
  pincode TEXT NOT NULL DEFAULT '',
  mrp NUMERIC(12, 2),
  selling_price NUMERIC(12, 2) NOT NULL,
  final_payable_price NUMERIC(12, 2),
  currency TEXT NOT NULL DEFAULT 'INR',
  price_type TEXT NOT NULL DEFAULT 'VERIFIED_LIVE',
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_product_price_history_key_time ON public.product_price_history (normalized_key, collected_at DESC);
CREATE INDEX IF NOT EXISTS idx_product_price_history_plat_pin ON public.product_price_history (platform, pincode, collected_at DESC);

-- 2. CINEMA DATABASE
CREATE TABLE IF NOT EXISTS public.cinema_movies (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  title TEXT NOT NULL,
  slug TEXT NOT NULL,
  city TEXT NOT NULL,
  language TEXT,
  formats_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  provider_movie_id TEXT,
  bookmyshow_url TEXT,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  search_tsv TSVECTOR GENERATED ALWAYS AS (
    to_tsvector('english', coalesce(title, '') || ' ' || coalesce(city, '') || ' ' || coalesce(language, ''))
  ) STORED,
  CONSTRAINT uq_cinema_movies_slug_city UNIQUE (slug, city)
);

CREATE INDEX IF NOT EXISTS idx_cinema_movies_city ON public.cinema_movies (city, collected_at DESC);
CREATE INDEX IF NOT EXISTS idx_cinema_movies_tsv ON public.cinema_movies USING GIN (search_tsv);

CREATE TABLE IF NOT EXISTS public.cinema_theatres (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  theatre_name TEXT NOT NULL,
  city TEXT NOT NULL,
  locality TEXT,
  address TEXT,
  place_id TEXT,
  maps_url TEXT,
  phone TEXT,
  website TEXT,
  rating NUMERIC(3, 2),
  review_count INTEGER,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_cinema_theatres_name_city UNIQUE (theatre_name, city)
);

CREATE INDEX IF NOT EXISTS idx_cinema_theatres_city ON public.cinema_theatres (city, rating DESC);
CREATE INDEX IF NOT EXISTS idx_cinema_theatres_place_id ON public.cinema_theatres (place_id) WHERE place_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS public.cinema_showtimes (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  movie_id UUID REFERENCES public.cinema_movies(id) ON DELETE CASCADE,
  theatre_id UUID REFERENCES public.cinema_theatres(id) ON DELETE CASCADE,
  movie_title TEXT NOT NULL,
  city TEXT NOT NULL,
  theatre_name TEXT NOT NULL,
  language TEXT,
  format TEXT DEFAULT '2D',
  show_date DATE NOT NULL,
  show_time TEXT NOT NULL,
  provider_show_id TEXT NOT NULL,
  availability_status TEXT NOT NULL DEFAULT 'UNAVAILABLE',
  live_inventory_supported BOOLEAN NOT NULL DEFAULT FALSE,
  is_stale BOOLEAN NOT NULL DEFAULT FALSE,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_cinema_showtimes_provider_show UNIQUE (city, provider_show_id, show_date)
);

CREATE INDEX IF NOT EXISTS idx_cinema_showtimes_lookup ON public.cinema_showtimes (city, show_date, movie_title);
CREATE INDEX IF NOT EXISTS idx_cinema_showtimes_theatre ON public.cinema_showtimes (theatre_id, show_date);

CREATE TABLE IF NOT EXISTS public.cinema_prices (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  showtime_id UUID NOT NULL REFERENCES public.cinema_showtimes(id) ON DELETE CASCADE,
  seat_category TEXT NOT NULL DEFAULT 'Standard',
  base_price NUMERIC(10, 2),
  convenience_fee NUMERIC(10, 2) DEFAULT 0,
  final_price NUMERIC(10, 2),
  currency TEXT NOT NULL DEFAULT 'INR',
  availability_status TEXT NOT NULL DEFAULT 'UNAVAILABLE',
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_cinema_prices_show_cat UNIQUE (showtime_id, seat_category)
);

CREATE INDEX IF NOT EXISTS idx_cinema_prices_final ON public.cinema_prices (final_price ASC);

CREATE TABLE IF NOT EXISTS public.cinema_booking_links (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  showtime_id UUID NOT NULL REFERENCES public.cinema_showtimes(id) ON DELETE CASCADE,
  provider TEXT NOT NULL DEFAULT 'BookMyShow',
  provider_show_id TEXT NOT NULL,
  booking_url TEXT,
  url_specificity TEXT NOT NULL DEFAULT 'PROVIDER_PAGE_ONLY',
  limitation_note TEXT,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_cinema_booking_links_show UNIQUE (showtime_id, provider)
);

-- 3. BUS DATABASE
CREATE TABLE IF NOT EXISTS public.bus_operators (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  operator_name TEXT NOT NULL,
  provider TEXT NOT NULL DEFAULT 'redBus',
  provider_operator_id TEXT NOT NULL DEFAULT '',
  rating NUMERIC(3, 2),
  cancellation_policy TEXT,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_bus_operators_name_prov UNIQUE (provider, operator_name)
);

CREATE TABLE IF NOT EXISTS public.bus_routes (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  origin TEXT NOT NULL,
  destination TEXT NOT NULL,
  origin_normalized TEXT NOT NULL,
  destination_normalized TEXT NOT NULL,
  distance_km NUMERIC(8, 2),
  typical_duration TEXT,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_bus_routes_orig_dest UNIQUE (origin_normalized, destination_normalized)
);

CREATE TABLE IF NOT EXISTS public.bus_trips (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  route_id UUID REFERENCES public.bus_routes(id) ON DELETE SET NULL,
  operator_id UUID REFERENCES public.bus_operators(id) ON DELETE SET NULL,
  provider TEXT NOT NULL DEFAULT 'redBus',
  provider_trip_id TEXT NOT NULL,
  origin TEXT NOT NULL,
  destination TEXT NOT NULL,
  journey_date DATE NOT NULL,
  operator_name TEXT NOT NULL,
  bus_type TEXT,
  departure_time TEXT,
  arrival_time TEXT,
  journey_duration TEXT,
  boarding_points_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  dropping_points_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  seat_availability_count INTEGER,
  cancellation_policy TEXT,
  live_inventory_supported BOOLEAN NOT NULL DEFAULT FALSE,
  is_stale BOOLEAN NOT NULL DEFAULT FALSE,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_bus_trips_prov_trip_date UNIQUE (provider, provider_trip_id, journey_date)
);

CREATE INDEX IF NOT EXISTS idx_bus_trips_route_date ON public.bus_trips (origin, destination, journey_date, is_stale);
CREATE INDEX IF NOT EXISTS idx_bus_trips_provider_trip ON public.bus_trips (provider_trip_id);

CREATE TABLE IF NOT EXISTS public.bus_seats (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  trip_id UUID NOT NULL REFERENCES public.bus_trips(id) ON DELETE CASCADE,
  seat_number TEXT NOT NULL,
  deck TEXT NOT NULL DEFAULT 'LOWER',
  row_num INTEGER,
  col_num INTEGER,
  is_sleeper BOOLEAN NOT NULL DEFAULT FALSE,
  status TEXT NOT NULL DEFAULT 'AVAILABLE',
  ladies_seat BOOLEAN NOT NULL DEFAULT FALSE,
  fare NUMERIC(10, 2),
  base_fare NUMERIC(10, 2),
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_bus_seats_trip_seat UNIQUE (trip_id, seat_number)
);

CREATE TABLE IF NOT EXISTS public.bus_fares (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  trip_id UUID NOT NULL REFERENCES public.bus_trips(id) ON DELETE CASCADE,
  base_fare NUMERIC(10, 2),
  taxes NUMERIC(10, 2) NOT NULL DEFAULT 0,
  additional_fees NUMERIC(10, 2) NOT NULL DEFAULT 0,
  discounts NUMERIC(10, 2) NOT NULL DEFAULT 0,
  final_payable_fare NUMERIC(10, 2),
  currency TEXT NOT NULL DEFAULT 'INR',
  fare_verified BOOLEAN NOT NULL DEFAULT FALSE,
  is_stale BOOLEAN NOT NULL DEFAULT FALSE,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_bus_fares_trip UNIQUE (trip_id)
);

CREATE INDEX IF NOT EXISTS idx_bus_fares_lowest ON public.bus_fares (fare_verified, is_stale, final_payable_fare ASC);

CREATE TABLE IF NOT EXISTS public.bus_booking_links (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  trip_id UUID NOT NULL REFERENCES public.bus_trips(id) ON DELETE CASCADE,
  provider TEXT NOT NULL DEFAULT 'redBus',
  provider_trip_id TEXT NOT NULL,
  booking_url TEXT,
  has_trip_specific_deep_link BOOLEAN NOT NULL DEFAULT FALSE,
  deep_link_limitation TEXT,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_bus_booking_links_trip UNIQUE (trip_id, provider)
);

-- 4. TRAIN DATABASE (Static schedules strictly separated from live availability)
CREATE TABLE IF NOT EXISTS public.train_stations (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  station_code TEXT NOT NULL UNIQUE,
  station_name TEXT NOT NULL,
  network_type TEXT NOT NULL DEFAULT 'chennai_suburban',
  corridor TEXT,
  city TEXT DEFAULT 'Chennai',
  latitude NUMERIC(9, 6),
  longitude NUMERIC(9, 6),
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  search_tsv TSVECTOR GENERATED ALWAYS AS (
    to_tsvector('english', coalesce(station_code, '') || ' ' || coalesce(station_name, '') || ' ' || coalesce(corridor, ''))
  ) STORED
);

CREATE INDEX IF NOT EXISTS idx_train_stations_tsv ON public.train_stations USING GIN (search_tsv);

CREATE TABLE IF NOT EXISTS public.train_station_aliases (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  station_id UUID REFERENCES public.train_stations(id) ON DELETE CASCADE,
  station_code TEXT NOT NULL,
  alias_name TEXT NOT NULL UNIQUE,
  source TEXT NOT NULL DEFAULT 'official_timetable'
);

CREATE INDEX IF NOT EXISTS idx_train_station_aliases_code ON public.train_station_aliases (station_code);

CREATE TABLE IF NOT EXISTS public.train_routes (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  route_code TEXT NOT NULL UNIQUE,
  network_type TEXT NOT NULL,
  corridor_name TEXT NOT NULL,
  origin_code TEXT NOT NULL,
  destination_code TEXT NOT NULL,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.train_schedules (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  route_id UUID REFERENCES public.train_routes(id) ON DELETE SET NULL,
  train_number TEXT NOT NULL,
  train_name TEXT,
  network_type TEXT NOT NULL,
  origin_station_code TEXT NOT NULL,
  destination_station_code TEXT NOT NULL,
  scheduled_departure TEXT NOT NULL,
  scheduled_arrival TEXT NOT NULL,
  operating_days TEXT NOT NULL DEFAULT 'DAILY',
  journey_duration TEXT,
  timetable_source TEXT NOT NULL,
  effective_date DATE,
  last_verified_date DATE,
  is_stale BOOLEAN NOT NULL DEFAULT FALSE,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_train_schedules_key UNIQUE (network_type, train_number, origin_station_code, destination_station_code, operating_days)
);

CREATE INDEX IF NOT EXISTS idx_train_schedules_stations ON public.train_schedules (network_type, origin_station_code, destination_station_code);
CREATE INDEX IF NOT EXISTS idx_train_schedules_number ON public.train_schedules (train_number);

CREATE TABLE IF NOT EXISTS public.train_stops (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  schedule_id UUID NOT NULL REFERENCES public.train_schedules(id) ON DELETE CASCADE,
  stop_sequence INTEGER NOT NULL,
  station_code TEXT NOT NULL,
  station_name TEXT NOT NULL,
  arrival_time TEXT,
  departure_time TEXT,
  platform TEXT,
  distance_km NUMERIC(8, 2),
  CONSTRAINT uq_train_stops_sched_seq UNIQUE (schedule_id, stop_sequence)
);

CREATE INDEX IF NOT EXISTS idx_train_stops_code ON public.train_stops (station_code);

CREATE TABLE IF NOT EXISTS public.train_fares (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  schedule_id UUID REFERENCES public.train_schedules(id) ON DELETE CASCADE,
  train_number TEXT NOT NULL,
  travel_class TEXT NOT NULL,
  quota TEXT NOT NULL DEFAULT 'GN',
  base_fare NUMERIC(10, 2),
  taxes NUMERIC(10, 2) DEFAULT 0,
  final_fare NUMERIC(10, 2),
  currency TEXT NOT NULL DEFAULT 'INR',
  fare_verified BOOLEAN NOT NULL DEFAULT FALSE,
  is_stale BOOLEAN NOT NULL DEFAULT FALSE,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_train_fares_num_cls_quota UNIQUE (train_number, travel_class, quota)
);

CREATE TABLE IF NOT EXISTS public.train_availability (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  schedule_id UUID REFERENCES public.train_schedules(id) ON DELETE CASCADE,
  train_number TEXT NOT NULL,
  journey_date DATE NOT NULL,
  travel_class TEXT NOT NULL,
  quota TEXT NOT NULL DEFAULT 'GN',
  availability_status TEXT NOT NULL DEFAULT 'UNAVAILABLE',
  available_seats INTEGER,
  live_inventory_supported BOOLEAN NOT NULL DEFAULT FALSE,
  is_stale BOOLEAN NOT NULL DEFAULT FALSE,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_train_avail_num_date_cls UNIQUE (train_number, journey_date, travel_class, quota)
);

CREATE INDEX IF NOT EXISTS idx_train_avail_lookup ON public.train_availability (train_number, journey_date, travel_class);

-- -----------------------------------------------------------------------------
-- PART 3: Training Datasets, Search/Booking History, Logs, Storage & RLS (0003)
-- -----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS public.dataset_import_jobs (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  dataset_name TEXT NOT NULL,
  dataset_type TEXT NOT NULL,
  format TEXT NOT NULL CHECK (format IN ('json', 'jsonl', 'csv', 'parquet')),
  storage_bucket TEXT,
  storage_path TEXT,
  file_sha256 TEXT UNIQUE,
  total_records INTEGER NOT NULL DEFAULT 0,
  imported_records INTEGER NOT NULL DEFAULT 0,
  failed_records INTEGER NOT NULL DEFAULT 0,
  status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'SKIPPED_DUPLICATE')),
  error_summary TEXT,
  failed_records_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  started_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  completed_at TIMESTAMPTZ,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_dataset_import_jobs_status ON public.dataset_import_jobs (status, created_at DESC);

CREATE TABLE IF NOT EXISTS public.training_examples (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  category TEXT NOT NULL,
  input_text TEXT NOT NULL,
  output_text TEXT NOT NULL,
  metadata_json JSONB NOT NULL DEFAULT '{}'::jsonb,
  quality_score NUMERIC(4, 3),
  source TEXT NOT NULL,
  import_job_id UUID REFERENCES public.dataset_import_jobs(id) ON DELETE SET NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_training_examples_cat ON public.training_examples (category, created_at DESC);

CREATE TABLE IF NOT EXISTS public.product_matching_examples (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  query_text TEXT NOT NULL,
  candidate_title TEXT NOT NULL,
  is_match BOOLEAN NOT NULL,
  mismatch_reason TEXT,
  variant_attributes_json JSONB NOT NULL DEFAULT '{}'::jsonb,
  query_embedding vector(384),
  source TEXT NOT NULL,
  import_job_id UUID REFERENCES public.dataset_import_jobs(id) ON DELETE SET NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_product_matching_examples_match ON public.product_matching_examples (is_match, created_at DESC);

CREATE TABLE IF NOT EXISTS public.intent_classification_examples (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  prompt_text TEXT NOT NULL,
  expected_intent TEXT NOT NULL,
  expected_tools_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  expected_actors_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  entities_json JSONB NOT NULL DEFAULT '{}'::jsonb,
  source TEXT NOT NULL,
  import_job_id UUID REFERENCES public.dataset_import_jobs(id) ON DELETE SET NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_intent_examples_intent ON public.intent_classification_examples (expected_intent);

CREATE TABLE IF NOT EXISTS public.price_comparison_examples (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  query_text TEXT NOT NULL,
  offers_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  lowest_verified_offer_json JSONB,
  excluded_mismatches_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  source TEXT NOT NULL,
  import_job_id UUID REFERENCES public.dataset_import_jobs(id) ON DELETE SET NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.booking_link_examples (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  domain TEXT NOT NULL,
  provider TEXT NOT NULL,
  entity_id TEXT,
  booking_url TEXT,
  has_deep_link BOOLEAN NOT NULL DEFAULT FALSE,
  limitation_note TEXT,
  source TEXT NOT NULL,
  import_job_id UUID REFERENCES public.dataset_import_jobs(id) ON DELETE SET NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.conversation_examples (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  session_id TEXT,
  messages_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  final_reply TEXT NOT NULL,
  rich_payload_json JSONB,
  source TEXT NOT NULL,
  import_job_id UUID REFERENCES public.dataset_import_jobs(id) ON DELETE SET NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.search_history (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_profile_id TEXT NOT NULL DEFAULT 'default',
  query TEXT NOT NULL,
  intent TEXT NOT NULL,
  location TEXT,
  pincode TEXT,
  actors_used_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  result_count INTEGER NOT NULL DEFAULT 0,
  raw_reference_id TEXT,
  missing_providers_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  search_tsv TSVECTOR GENERATED ALWAYS AS (
    to_tsvector('english', coalesce(query, '') || ' ' || coalesce(intent, '') || ' ' || coalesce(location, ''))
  ) STORED
);
CREATE INDEX IF NOT EXISTS idx_search_history_user_time ON public.search_history (user_profile_id, collected_at DESC);
CREATE INDEX IF NOT EXISTS idx_search_history_tsv ON public.search_history USING GIN (search_tsv);

CREATE TABLE IF NOT EXISTS public.price_comparison_history (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_profile_id TEXT NOT NULL DEFAULT 'default',
  normalized_key TEXT NOT NULL,
  domain TEXT NOT NULL DEFAULT 'shopping',
  query TEXT NOT NULL,
  pincode TEXT NOT NULL DEFAULT '',
  lowest_platform TEXT,
  lowest_price NUMERIC(12, 2),
  currency TEXT NOT NULL DEFAULT 'INR',
  offers_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  unavailable_platforms_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_price_cmp_history_key ON public.price_comparison_history (normalized_key, collected_at DESC);
CREATE INDEX IF NOT EXISTS idx_price_cmp_history_user ON public.price_comparison_history (user_profile_id, collected_at DESC);

CREATE TABLE IF NOT EXISTS public.booking_selection_history (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_profile_id TEXT NOT NULL DEFAULT 'default',
  domain TEXT NOT NULL,
  provider TEXT NOT NULL,
  entity_id TEXT,
  route_or_title TEXT,
  travel_or_show_date DATE,
  selected_url TEXT,
  has_specific_deep_link BOOLEAN NOT NULL DEFAULT FALSE,
  deep_link_limitation TEXT,
  fare_rechecked BOOLEAN NOT NULL DEFAULT FALSE,
  rechecked_fare NUMERIC(10, 2),
  booking_confirmed BOOLEAN NOT NULL DEFAULT FALSE,
  booking_state TEXT NOT NULL DEFAULT 'AWAITING_USER_CONFIRMATION',
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_booking_selection_user ON public.booking_selection_history (user_profile_id, collected_at DESC);

CREATE TABLE IF NOT EXISTS public.data_collection_logs (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  job_type TEXT NOT NULL,
  actor_id TEXT,
  provider TEXT,
  query TEXT,
  status TEXT NOT NULL CHECK (status IN ('STARTED', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'SKIPPED')),
  records_collected INTEGER NOT NULL DEFAULT 0,
  records_saved INTEGER NOT NULL DEFAULT 0,
  records_failed INTEGER NOT NULL DEFAULT 0,
  estimated_cost_usd NUMERIC(10, 6) NOT NULL DEFAULT 0,
  latency_ms INTEGER NOT NULL DEFAULT 0,
  error_message TEXT,
  failed_payload_json JSONB NOT NULL DEFAULT '[]'::jsonb,
  source TEXT NOT NULL,
  collected_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_data_collection_logs_time ON public.data_collection_logs (status, collected_at DESC);

CREATE TABLE IF NOT EXISTS public.storage_dataset_files (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  bucket_name TEXT NOT NULL CHECK (bucket_name IN ('raw-datasets', 'processed-datasets', 'training-datasets', 'import-archives')),
  object_path TEXT NOT NULL,
  file_sha256 TEXT NOT NULL,
  format TEXT NOT NULL,
  byte_size BIGINT NOT NULL DEFAULT 0,
  record_count INTEGER NOT NULL DEFAULT 0,
  status TEXT NOT NULL DEFAULT 'STORED',
  metadata_json JSONB NOT NULL DEFAULT '{}'::jsonb,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  CONSTRAINT uq_storage_files_bucket_path UNIQUE (bucket_name, object_path),
  CONSTRAINT uq_storage_files_bucket_sha UNIQUE (bucket_name, file_sha256)
);

CREATE TABLE IF NOT EXISTS public.refresh_job_state (
  job_key TEXT PRIMARY KEY,
  domain TEXT NOT NULL,
  interval_minutes INTEGER NOT NULL,
  last_run_at TIMESTAMPTZ,
  last_status TEXT,
  last_refreshed_count INTEGER NOT NULL DEFAULT 0,
  last_error TEXT,
  updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

INSERT INTO public.refresh_job_state (job_key, domain, interval_minutes, last_status)
VALUES
  ('quick_commerce_refresh', 'quick_commerce', 120, 'PENDING'),
  ('ecommerce_refresh', 'ecommerce', 360, 'PENDING'),
  ('cinema_showtimes_refresh', 'cinema', 180, 'PENDING'),
  ('bus_fares_stale_check', 'bus', 60, 'PENDING'),
  ('train_schedule_revision_check', 'train_static', 1440, 'PENDING')
ON CONFLICT (job_key) DO NOTHING;

-- RLS
ALTER TABLE public.product_platforms ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.products ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.product_variants ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.product_prices ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.product_locations ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.product_price_history ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.cinema_movies ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.cinema_theatres ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.cinema_showtimes ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.cinema_prices ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.cinema_booking_links ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.bus_operators ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.bus_routes ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.bus_trips ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.bus_seats ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.bus_fares ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.bus_booking_links ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.train_stations ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.train_station_aliases ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.train_routes ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.train_schedules ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.train_stops ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.train_fares ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.train_availability ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.dataset_import_jobs ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.training_examples ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.product_matching_examples ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.intent_classification_examples ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.price_comparison_examples ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.booking_link_examples ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.conversation_examples ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.search_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.price_comparison_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.booking_selection_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.data_collection_logs ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.storage_dataset_files ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.refresh_job_state ENABLE ROW LEVEL SECURITY;

DO $$
DECLARE
  tbl TEXT;
  public_read_tables TEXT[] := ARRAY[
    'product_platforms', 'products', 'product_variants', 'product_prices', 'product_locations', 'product_price_history',
    'cinema_movies', 'cinema_theatres', 'cinema_showtimes', 'cinema_prices', 'cinema_booking_links',
    'bus_operators', 'bus_routes', 'bus_trips', 'bus_seats', 'bus_fares', 'bus_booking_links',
    'train_stations', 'train_station_aliases', 'train_routes', 'train_schedules', 'train_stops', 'train_fares', 'train_availability'
  ];
BEGIN
  FOREACH tbl IN ARRAY public_read_tables LOOP
    EXECUTE format('DROP POLICY IF EXISTS "public_read_%I" ON public.%I;', tbl, tbl);
    EXECUTE format('CREATE POLICY "public_read_%I" ON public.%I FOR SELECT TO anon, authenticated USING (true);', tbl, tbl);
  END LOOP;
END $$;

DROP POLICY IF EXISTS "user_own_search_history" ON public.search_history;
CREATE POLICY "user_own_search_history" ON public.search_history
  FOR SELECT TO authenticated
  USING (auth.uid()::text = user_profile_id);

DROP POLICY IF EXISTS "user_own_price_comparison_history" ON public.price_comparison_history;
CREATE POLICY "user_own_price_comparison_history" ON public.price_comparison_history
  FOR SELECT TO authenticated
  USING (auth.uid()::text = user_profile_id);

DROP POLICY IF EXISTS "user_own_booking_selection_history" ON public.booking_selection_history;
CREATE POLICY "user_own_booking_selection_history" ON public.booking_selection_history
  FOR SELECT TO authenticated
  USING (auth.uid()::text = user_profile_id);

-- -----------------------------------------------------------------------------
-- PART 4: Storage Buckets (0004)
-- -----------------------------------------------------------------------------

INSERT INTO storage.buckets (id, name, public, file_size_limit)
VALUES
  ('raw-datasets', 'raw-datasets', FALSE, 52428800),
  ('processed-datasets', 'processed-datasets', FALSE, 52428800),
  ('training-datasets', 'training-datasets', FALSE, 52428800),
  ('import-archives', 'import-archives', FALSE, 52428800)
ON CONFLICT (id) DO NOTHING;
