-- =============================================================================
-- Migration 0002: Product, Cinema, Bus, and Train Tables
-- Includes Primary Keys, Foreign Keys, Unique Constraints, Indexes, and FTS.
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. PRODUCT DATABASE
-- -----------------------------------------------------------------------------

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
  -- Semantic embedding ONLY for equivalent product/variant matching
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

-- -----------------------------------------------------------------------------
-- 2. CINEMA DATABASE
-- -----------------------------------------------------------------------------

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

-- -----------------------------------------------------------------------------
-- 3. BUS DATABASE
-- -----------------------------------------------------------------------------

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

-- -----------------------------------------------------------------------------
-- 4. TRAIN DATABASE (Static schedules strictly separated from live availability)
-- -----------------------------------------------------------------------------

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
