-- ============================================================================
-- V41__document_intelligence_schema.sql
-- Additive Phase 1 backend foundation for Multilingual Document Intelligence.
-- Feature is DISABLED BY DEFAULT via system_settings.
-- Does NOT modify any existing table, column, migration, or row.
-- ============================================================================

CREATE TABLE IF NOT EXISTS doc_intel_documents (
    id BIGSERIAL PRIMARY KEY,
    order_id BIGINT NOT NULL REFERENCES orders(id) ON DELETE RESTRICT,
    filename VARCHAR(255) NOT NULL,
    mime_type VARCHAR(120) NOT NULL,
    file_ext VARCHAR(16) NOT NULL,
    size_bytes BIGINT NOT NULL CHECK (size_bytes > 0),
    sha256_hex VARCHAR(64) NOT NULL,
    page_count INT CHECK (page_count IS NULL OR page_count >= 0),
    storage_rel_path VARCHAR(512) NOT NULL,
    encrypted BOOLEAN NOT NULL DEFAULT TRUE,
    encryption_version VARCHAR(32) NOT NULL DEFAULT 'v1-aes256-gcm',
    uploaded_by BIGINT REFERENCES users(id) ON DELETE SET NULL,
    uploaded_role VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'STORED',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_doc_intel_documents_order_sha256 UNIQUE (order_id, sha256_hex),
    CONSTRAINT uq_doc_intel_documents_storage_path UNIQUE (storage_rel_path)
);

CREATE INDEX IF NOT EXISTS idx_doc_intel_documents_order_id ON doc_intel_documents(order_id);
CREATE INDEX IF NOT EXISTS idx_doc_intel_documents_status ON doc_intel_documents(status);

CREATE TABLE IF NOT EXISTS doc_intel_pages (
    id BIGSERIAL PRIMARY KEY,
    document_id BIGINT NOT NULL REFERENCES doc_intel_documents(id) ON DELETE CASCADE,
    page_number INT NOT NULL CHECK (page_number > 0),
    render_rel_path VARCHAR(512),
    width_px INT,
    height_px INT,
    detected_scripts VARCHAR(64),
    extraction_method VARCHAR(32),
    raw_text TEXT,
    translated_text TEXT,
    avg_confidence NUMERIC(5,2),
    is_handwriting_suspected BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_doc_intel_pages_doc_page UNIQUE (document_id, page_number)
);

CREATE INDEX IF NOT EXISTS idx_doc_intel_pages_document_id ON doc_intel_pages(document_id);

CREATE TABLE IF NOT EXISTS doc_intel_jobs (
    id BIGSERIAL PRIMARY KEY,
    order_id BIGINT NOT NULL REFERENCES orders(id) ON DELETE RESTRICT,
    document_id BIGINT NOT NULL REFERENCES doc_intel_documents(id) ON DELETE CASCADE,
    status VARCHAR(32) NOT NULL DEFAULT 'DORMANT',
    attempts INT NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    max_attempts INT NOT NULL DEFAULT 2 CHECK (max_attempts >= 0),
    error_code VARCHAR(64),
    error_message TEXT,
    started_at TIMESTAMP,
    completed_at TIMESTAMP,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_doc_intel_jobs_order_id ON doc_intel_jobs(order_id);
CREATE INDEX IF NOT EXISTS idx_doc_intel_jobs_document_id ON doc_intel_jobs(document_id);
CREATE INDEX IF NOT EXISTS idx_doc_intel_jobs_status ON doc_intel_jobs(status);

CREATE TABLE IF NOT EXISTS doc_intel_candidates (
    id BIGSERIAL PRIMARY KEY,
    order_id BIGINT NOT NULL REFERENCES orders(id) ON DELETE RESTRICT,
    document_id BIGINT NOT NULL REFERENCES doc_intel_documents(id) ON DELETE CASCADE,
    job_id BIGINT REFERENCES doc_intel_jobs(id) ON DELETE SET NULL,
    page_number INT,
    field_key VARCHAR(128) NOT NULL,
    bbox_json TEXT,
    original_text TEXT,
    original_lang VARCHAR(32),
    english_text TEXT,
    translation_mode VARCHAR(32) NOT NULL DEFAULT 'VERBATIM',
    confidence NUMERIC(5,2),
    status VARCHAR(32) NOT NULL DEFAULT 'UNVERIFIED_DRAFT',
    version INT NOT NULL DEFAULT 1,
    confirmed_by BIGINT REFERENCES users(id) ON DELETE SET NULL,
    confirmed_role VARCHAR(32),
    confirmed_at TIMESTAMP,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_doc_intel_candidates_order_field ON doc_intel_candidates(order_id, field_key);
CREATE INDEX IF NOT EXISTS idx_doc_intel_candidates_status ON doc_intel_candidates(status);

CREATE TABLE IF NOT EXISTS doc_intel_audit_logs (
    id BIGSERIAL PRIMARY KEY,
    order_id BIGINT NOT NULL REFERENCES orders(id) ON DELETE RESTRICT,
    document_id BIGINT REFERENCES doc_intel_documents(id) ON DELETE SET NULL,
    candidate_id BIGINT REFERENCES doc_intel_candidates(id) ON DELETE SET NULL,
    field_key VARCHAR(128),
    action VARCHAR(64) NOT NULL,
    previous_value TEXT,
    new_value TEXT,
    actor_id BIGINT REFERENCES users(id) ON DELETE SET NULL,
    actor_role VARCHAR(32) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_doc_intel_audit_order_id ON doc_intel_audit_logs(order_id);
CREATE INDEX IF NOT EXISTS idx_doc_intel_audit_created_at ON doc_intel_audit_logs(created_at DESC);

