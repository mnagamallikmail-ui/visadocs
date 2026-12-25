-- ============================================================================
-- V43__doc_intel_phase3_mapping_metadata.sql
-- Additive Phase 3A metadata for Document Intelligence field mapping,
-- multi-dimensional confidence scores, provenance, and unit normalization.
-- Preserves V41, V42, staged V40, all existing tables, constraints, and rows.
-- ============================================================================

ALTER TABLE doc_intel_pages
    ADD COLUMN IF NOT EXISTS rotation_applied_deg INT,
    ADD COLUMN IF NOT EXISTS translation_status VARCHAR(64),
    ADD COLUMN IF NOT EXISTS tesseract_langs_used VARCHAR(64),
    ADD COLUMN IF NOT EXISTS warnings_json TEXT;

ALTER TABLE doc_intel_candidates
    ADD COLUMN IF NOT EXISTS ocr_confidence NUMERIC(5,2),
    ADD COLUMN IF NOT EXISTS extraction_confidence NUMERIC(5,2),
    ADD COLUMN IF NOT EXISTS semantic_confidence NUMERIC(5,2),
    ADD COLUMN IF NOT EXISTS mapping_confidence NUMERIC(5,2),
    ADD COLUMN IF NOT EXISTS source_type VARCHAR(32),
    ADD COLUMN IF NOT EXISTS original_unit VARCHAR(32),
    ADD COLUMN IF NOT EXISTS normalized_value VARCHAR(255),
    ADD COLUMN IF NOT EXISTS paragraph_index INT,
    ADD COLUMN IF NOT EXISTS extraction_method VARCHAR(32),
    ADD COLUMN IF NOT EXISTS review_flags_json TEXT,
    ADD COLUMN IF NOT EXISTS source_fingerprint VARCHAR(64);

CREATE INDEX IF NOT EXISTS idx_doc_intel_candidates_fingerprint
    ON doc_intel_candidates(order_id, field_key, source_fingerprint);

