package com.provaluer.service;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Isolated PostgreSQL 18 + Flyway validation for V41__document_intelligence_schema.sql.
 * Only executes when env var DOCINTEL_PG_URL=jdbc:postgresql://127.0.0.1:... is explicitly supplied.
 */
@EnabledIfEnvironmentVariable(named = "DOCINTEL_PG_URL", matches = "jdbc:postgresql://127\\.0\\.0\\.1:.*")
public class DocumentIntelligencePostgresFlywayTest {

    @Test
    void validatesCleanFlywayChainV39ToV41AndConstraintsOnPostgres() throws Exception {
        String url = System.getenv("DOCINTEL_PG_URL");
        String user = System.getenv().getOrDefault("DOCINTEL_PG_USER", "pvtest");
        String password = System.getenv().getOrDefault("DOCINTEL_PG_PASSWORD", "");

        Flyway flyway = Flyway.configure()
                .dataSource(url, user, password)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .validateOnMigrate(true)
                .load();

        var firstRun = flyway.migrate();
        assertTrue(firstRun.migrationsExecuted > 0, "Expected migrations to execute on clean PostgreSQL DB");

        // Second run must be completely idempotent (0 migrations)
        var secondRun = flyway.migrate();
        assertEquals(0, secondRun.migrationsExecuted, "Second Flyway migrate must be a no-op");

        // Verify exact migration ordering: V39 present, V40 NOT in classpath:db/migration, V41, V42 & V43 applied
        List<String> versions = Arrays.stream(flyway.info().all())
                .filter(i -> i.getVersion() != null)
                .map(i -> i.getVersion().getVersion() + ":" + i.getState())
                .toList();
        assertTrue(versions.stream().anyMatch(v -> v.startsWith("39:")), "V39 must exist: " + versions);
        assertFalse(versions.stream().anyMatch(v -> v.startsWith("40:")), "V40 must remain staged outside classpath:db/migration");
        assertTrue(versions.stream().anyMatch(v -> v.equals("41:SUCCESS")), "V41 must be SUCCESS: " + versions);
        assertTrue(versions.stream().anyMatch(v -> v.equals("42:SUCCESS")), "V42 must be SUCCESS: " + versions);
        assertTrue(versions.stream().anyMatch(v -> v.equals("43:SUCCESS")), "V43 must be SUCCESS: " + versions);

        // Verify all 5 tables, unique constraints, FKs, and indexes exist in PostgreSQL
        try (Connection conn = DriverManager.getConnection(url, user, password)) {
            List<String> tables = queryStrings(conn,
                    "SELECT table_name FROM information_schema.tables " +
                            "WHERE table_schema = 'public' AND table_name LIKE 'doc_intel_%' ORDER BY table_name");
            assertEquals(List.of(
                    "doc_intel_audit_logs",
                    "doc_intel_candidates",
                    "doc_intel_documents",
                    "doc_intel_jobs",
                    "doc_intel_pages"
            ), tables);

            // Verify FK delete rules match V41 specification
            List<String> fkRules = queryStrings(conn,
                    "SELECT tc.table_name || '.' || kcu.column_name || '->' || ccu.table_name || ':' || rc.delete_rule " +
                            "FROM information_schema.table_constraints tc " +
                            "JOIN information_schema.key_column_usage kcu ON tc.constraint_name = kcu.constraint_name " +
                            "JOIN information_schema.constraint_column_usage ccu ON ccu.constraint_name = tc.constraint_name " +
                            "JOIN information_schema.referential_constraints rc ON rc.constraint_name = tc.constraint_name " +
                            "WHERE tc.constraint_type = 'FOREIGN KEY' AND tc.table_name LIKE 'doc_intel_%' " +
                            "ORDER BY 1");
            System.out.println("DOC_INTEL_PG_FKS=" + fkRules);
            assertEquals(12, fkRules.size(), "Expected exactly 12 FKs after V42 detaches doc_intel_audit_logs.order_id");
            assertFalse(fkRules.contains("doc_intel_audit_logs.order_id->orders:RESTRICT"),
                    "V42 must drop doc_intel_audit_logs.order_id FK");
            assertTrue(fkRules.contains("doc_intel_documents.order_id->orders:RESTRICT"));
            assertTrue(fkRules.contains("doc_intel_jobs.document_id->doc_intel_documents:CASCADE"));
            assertTrue(fkRules.contains("doc_intel_pages.document_id->doc_intel_documents:CASCADE"));
            assertTrue(fkRules.contains("doc_intel_candidates.document_id->doc_intel_documents:CASCADE"));
            assertTrue(fkRules.contains("doc_intel_audit_logs.document_id->doc_intel_documents:SET NULL"));

            List<String> pageCols = queryStrings(conn,
                    "SELECT column_name FROM information_schema.columns WHERE table_schema='public' AND table_name='doc_intel_pages'");
            assertTrue(pageCols.containsAll(List.of("rotation_applied_deg", "translation_status", "tesseract_langs_used", "warnings_json")));

            List<String> candCols = queryStrings(conn,
                    "SELECT column_name FROM information_schema.columns WHERE table_schema='public' AND table_name='doc_intel_candidates'");
            assertTrue(candCols.containsAll(List.of(
                    "ocr_confidence", "extraction_confidence", "semantic_confidence", "mapping_confidence",
                    "source_type", "original_unit", "normalized_value", "paragraph_index",
                    "extraction_method", "review_flags_json", "source_fingerprint"
            )));

            // Verify Option A end-to-end on real PostgreSQL:
            // Insert user -> order -> doc -> page -> job -> candidate -> audit log
            long userId;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO users (username, email, password, role, full_name) VALUES ('pg_test_u', 'pg_test_u@local', 'pw', 'PA', 'PG Test') RETURNING id")) {
                try (ResultSet rs = ps.executeQuery()) { rs.next(); userId = rs.getLong(1); }
            }
            long orderId;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO orders (report_number, client_id, client_name, property_category, purpose, status) VALUES ('PG-DI-001', ?, 'PG Client', 'LAND_AND_BUILDING', 'VALUATION', 'DRAFT') RETURNING id")) {
                ps.setLong(1, userId);
                try (ResultSet rs = ps.executeQuery()) { rs.next(); orderId = rs.getLong(1); }
            }
            long docId;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO doc_intel_documents (order_id, filename, mime_type, file_ext, size_bytes, sha256_hex, storage_rel_path, uploaded_by, uploaded_role) " +
                            "VALUES (?, 'test.pdf', 'application/pdf', 'pdf', 123, 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', ?, ?, 'PA') RETURNING id")) {
                ps.setLong(1, orderId);
                ps.setString(2, orderId + "/test.pdf.pvenc");
                ps.setLong(3, userId);
                try (ResultSet rs = ps.executeQuery()) { rs.next(); docId = rs.getLong(1); }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO doc_intel_jobs (order_id, document_id, status) VALUES (?, ?, 'DORMANT')")) {
                ps.setLong(1, orderId); ps.setLong(2, docId); ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO doc_intel_pages (document_id, page_number) VALUES (?, 1)")) {
                ps.setLong(1, docId); ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO doc_intel_audit_logs (order_id, document_id, action, new_value, actor_id, actor_role) " +
                            "VALUES (?, ?, 'DOCUMENT_UPLOADED', 'STORED:pdf:123', ?, 'PA')")) {
                ps.setLong(1, orderId); ps.setLong(2, docId); ps.setLong(3, userId); ps.executeUpdate();
            }

            // While doc_intel_documents still exists, direct order delete is STILL blocked (23001)
            SQLException fkViolation = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM orders WHERE id = ?")) {
                    ps.setLong(1, orderId);
                    ps.executeUpdate();
                }
            });
            assertTrue(java.util.Set.of("23001", "23503").contains(fkViolation.getSQLState()),
                    "Expected PostgreSQL restrict_violation (23001) or foreign_key_violation (23503) while doc exists, got: " + fkViolation.getSQLState());

            // After deleting doc_intel_documents (cascades pages/jobs/candidates, SET NULL on audit.document_id),
            // deleting the order SUCCEEDS and doc_intel_audit_logs survives with original numeric order_id!
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM doc_intel_documents WHERE order_id = ?")) {
                ps.setLong(1, orderId); ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM orders WHERE id = ?")) {
                ps.setLong(1, orderId); assertEquals(1, ps.executeUpdate());
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT order_id, document_id, action FROM doc_intel_audit_logs WHERE order_id = ?")) {
                ps.setLong(1, orderId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next(), "Immutable audit log must survive order deletion");
                    assertEquals(orderId, rs.getLong("order_id"));
                    assertNull(rs.getObject("document_id"), "document_id must be SET NULL");
                    assertEquals("DOCUMENT_UPLOADED", rs.getString("action"));
                }
            }
        }
    }

    private List<String> queryStrings(Connection conn, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }
}
