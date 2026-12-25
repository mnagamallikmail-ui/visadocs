-- ============================================================================
-- V42__doc_intel_audit_fk_detach.sql
-- Option A (technical design): Detach doc_intel_audit_logs.order_id foreign key
-- from orders(id) so approved order hard-deletions succeed while retaining
-- append-only doc_intel_audit_logs with order_id as an immutable numeric snapshot.
-- Preserves all columns, indexes, other foreign keys, and existing rows.
-- Does NOT modify V41 or staged V40 SEO cleanup script.
-- ============================================================================

DO $$
DECLARE
    fk_name TEXT;
BEGIN
    SELECT tc.constraint_name INTO fk_name
    FROM information_schema.table_constraints tc
    JOIN information_schema.key_column_usage kcu
      ON tc.constraint_name = kcu.constraint_name
     AND tc.table_schema = kcu.table_schema
    WHERE tc.table_schema = 'public'
      AND tc.table_name = 'doc_intel_audit_logs'
      AND tc.constraint_type = 'FOREIGN KEY'
      AND kcu.column_name = 'order_id'
    LIMIT 1;

    IF fk_name IS NOT NULL THEN
        EXECUTE format('ALTER TABLE doc_intel_audit_logs DROP CONSTRAINT %I', fk_name);
    END IF;
END $$;

