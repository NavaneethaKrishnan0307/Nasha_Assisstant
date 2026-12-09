-- =============================================================================
-- Migration 0003: Training Datasets, Search/Booking History, Logs, Storage & RLS
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 5. TRAINING DATASET DATABASE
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

-- -----------------------------------------------------------------------------
-- 6. SEARCH HISTORY, COMPARISON HISTORY, BOOKING HISTORY, COLLECTION LOGS
-- -----------------------------------------------------------------------------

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

-- -----------------------------------------------------------------------------
-- 7. STORAGE METADATA & SCHEDULED REFRESH STATE
-- -----------------------------------------------------------------------------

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

-- -----------------------------------------------------------------------------
-- 8. ROW LEVEL SECURITY (RLS)
-- Writes restricted exclusively to authorized backend service_role / secret key.
-- -----------------------------------------------------------------------------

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

-- Public read-only policies for shared catalogue / reference tables ONLY (no client writes)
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

-- User-specific access policies for personal search & price history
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

-- Private admin/internal tables (data_collection_logs, dataset_import_jobs, training_*, storage_dataset_files, refresh_job_state)
-- have RLS enabled with NO anon/authenticated policies => accessible ONLY via backend SUPABASE_SECRET_KEY.
