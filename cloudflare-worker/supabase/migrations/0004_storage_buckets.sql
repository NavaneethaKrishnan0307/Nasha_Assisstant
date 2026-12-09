-- =============================================================================
-- Migration 0004: Supabase Storage Buckets
-- =============================================================================

INSERT INTO storage.buckets (id, name, public, file_size_limit)
VALUES
  ('raw-datasets', 'raw-datasets', FALSE, 52428800),
  ('processed-datasets', 'processed-datasets', FALSE, 52428800),
  ('training-datasets', 'training-datasets', FALSE, 52428800),
  ('import-archives', 'import-archives', FALSE, 52428800)
ON CONFLICT (id) DO NOTHING;
