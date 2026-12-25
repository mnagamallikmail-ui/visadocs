package com.provaluer.service;

import com.provaluer.model.*;
import com.provaluer.repository.*;
import com.provaluer.security.UserDetailsImpl;
import com.sun.net.httpserver.HttpServer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Isolated PostgreSQL 16 concurrency & Flyway V39->V41->V42->V43 integration tests.
 * Executes ONLY when DOCINTEL_PG_URL=jdbc:postgresql://127.0.0.1:... is explicitly provided.
 * Never connects to production.
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "DOCINTEL_PG_URL", matches = "jdbc:postgresql://127\\.0\\.0\\.1:.*")
public class DocumentIntelligencePostgresConcurrencyTest {

    private static final String TEST_TOKEN = "pg16-concurrency-worker-token";

    @DynamicPropertySource
    static void registerPgProps(DynamicPropertyRegistry registry) {
        String url = System.getenv("DOCINTEL_PG_URL");
        String user = System.getenv().getOrDefault("DOCINTEL_PG_USER", "pvtest");
        String pass = System.getenv().getOrDefault("DOCINTEL_PG_PASSWORD", "");
        if (url != null && !url.isBlank()) {
            registry.add("spring.datasource.url", () -> url);
            registry.add("spring.datasource.username", () -> user);
            registry.add("spring.datasource.password", () -> pass);
            registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
            registry.add("spring.flyway.enabled", () -> "true");
            registry.add("spring.flyway.baseline-on-migrate", () -> "true");
            registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
            registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
            registry.add("app.jwtSecret", () -> "pg16-test-jwt-secret-key-at-least-32-bytes-long-012345");
            registry.add("app.dpdp.encryptionKey", () -> "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");
        }
    }

    @Autowired private DocumentIntelligenceService docService;
    @Autowired private DocumentIntelligenceProcessingService processingService;
    @Autowired private DocumentIntelligenceWorkerClient workerClient;
    @Autowired private SystemSettingRepository systemSettingRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private OrderInputRepository orderInputRepository;
    @Autowired private DocIntelDocumentRepository documentRepository;
    @Autowired private DocIntelJobRepository jobRepository;
    @Autowired private DocIntelPageRepository pageRepository;
    @Autowired private DocIntelCandidateRepository candidateRepository;
    @Autowired private DocIntelAuditLogRepository auditLogRepository;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager txManager;

    @TempDir
    Path tempDir;

    private HttpServer mockWorker;
    private final AtomicInteger workerCalls = new AtomicInteger(0);
    private final AtomicReference<CountDownLatch> enterLatch = new AtomicReference<>();
    private final AtomicReference<CountDownLatch> releaseLatch = new AtomicReference<>();

    private User pa;
    private User admin;
    private User client;
    private Order order;

    @BeforeEach
    void setUp() throws Exception {
        docService.setStorageRootConfig(tempDir.toString());
        workerCalls.set(0);
        enterLatch.set(null);
        releaseLatch.set(null);

        SystemSetting flag = new SystemSetting();
        flag.setSettingKey(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        flag.setSettingValue(FeatureFlagService.MODE_ENABLED);
        systemSettingRepository.saveAndFlush(flag);

        mockWorker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockWorker.createContext("/internal/v1/process", exchange -> {
            workerCalls.incrementAndGet();
            String bodyStr = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String docId = extractField(bodyStr, "document_id");
            String jobId = extractField(bodyStr, "job_id");
            CountDownLatch entered = enterLatch.get();
            if (entered != null) entered.countDown();
            CountDownLatch release = releaseLatch.get();
            if (release != null) {
                try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            }
            String resp = completedJson(docId, jobId);
            byte[] out = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
        });
        mockWorker.start();
        workerClient.configureForTest("http://127.0.0.1:" + mockWorker.getAddress().getPort(), TEST_TOKEN);

        pa = createUser("pgc_pa_" + sid(), UserRole.PA);
        admin = createUser("pgc_adm_" + sid(), UserRole.SUPER_ADMIN);
        client = createUser("pgc_cli_" + sid(), UserRole.CLIENT);

        // Seed template id=58 on clean PG 16 DB to satisfy orders_template_id_fkey
        jdbcTemplate.update(
                "INSERT INTO templates (id, name, template_content, field_mapping, is_active, status, version, created_at, updated_at) " +
                        "VALUES (58, 'PG16 Test L&B', E'\\\\x00'::bytea, '{}', 'Y', 'ACTIVE', 1, NOW(), NOW()) " +
                        "ON CONFLICT (id) DO NOTHING");

        order = new Order();
        order.setReportNumber("PGC-" + sid());
        order.setClientId(client.getId());
        order.setClientName("PG Client");
        order.setPropertyCategory("LAND_AND_BUILDING");
        order.setPurpose("VALUATION");
        order.setStatus("DRAFTING");
        order.setPaId(pa.getId());
        order.setTemplateId(58L);
        order.setArchivalLocked(false);
        order = orderRepository.saveAndFlush(order);
    }

    @AfterEach
    void tearDown() {
        if (mockWorker != null) mockWorker.stop(0);
        workerClient.configureForTest("", "");
        systemSettingRepository.deleteById(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
    }

    private String sid() { return UUID.randomUUID().toString().substring(0, 6); }

    private User createUser(String username, UserRole role) {
        User u = new User();
        u.setUsername(username);
        u.setEmail(username + "@pg.local");
        u.setPassword("pw");
        u.setRole(role);
        u.setFullName(username);
        u.setDpdpConsentGiven(true);
        u.setAcceptedTcVersion("v1.0");
        return userRepository.saveAndFlush(u);
    }

    private byte[] createPdf() throws Exception {
        try (PDDocument pdf = new PDDocument(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            pdf.addPage(new PDPage());
            pdf.save(baos);
            return baos.toByteArray();
        }
    }

    private String extractField(String multipart, String name) {
        String marker = "name=\"" + name + "\"\r\n\r\n";
        int idx = multipart.indexOf(marker);
        if (idx < 0) return "";
        int start = idx + marker.length();
        int end = multipart.indexOf("\r\n", start);
        return end < 0 ? "" : multipart.substring(start, end).trim();
    }

    private String completedJson(String docId, String jobId) {
        return """
                {
                  "schema_version": "1.0",
                  "document_id": "%s",
                  "job_id": "%s",
                  "status": "COMPLETED",
                  "file_ext": "pdf",
                  "total_pages": 1,
                  "pages_processed": 1,
                  "coordinate_origin": "top-left",
                  "coordinate_space": "normalized_0_1",
                  "processing_ms": 25,
                  "retryable": false,
                  "pages": [
                    {
                      "page_number": 1,
                      "width_px": 800,
                      "height_px": 1000,
                      "rotation_applied_deg": 0,
                      "extraction_method": "TESSERACT_OCR",
                      "detected_scripts": ["latin"],
                      "tesseract_langs_used": "eng",
                      "original_text": "Owner Name: PG Concurrency Corp\\nLand Area: 1500 sq ft",
                      "english_dict_text": "Owner Name: PG Concurrency Corp\\nLand Area: 1500 sq ft",
                      "translation_status": "ENGLISH_ORIGINAL",
                      "avg_confidence": 94.0,
                      "is_handwriting_suspected": false,
                      "blocks": [
                        {
                          "text": "Owner Name: PG Concurrency Corp",
                          "confidence": 94.0,
                          "bbox": {"x0": 0.1, "y0": 0.1, "x1": 0.6, "y1": 0.15},
                          "script": "latin"
                        }
                      ],
                      "warnings": []
                    }
                  ]
                }
                """.formatted(docId, jobId);
    }

    @Test
    void concurrentProcessRequestsSerializeViaPostgresForUpdateWithExactlyOncePersistence() throws Exception {
        var doc = docService.uploadDocuments(order.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "race.pdf", "application/pdf", createPdf())},
                UserDetailsImpl.build(pa)).get(0).document();

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        enterLatch.set(entered);
        releaseLatch.set(release);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> f1 = pool.submit(() -> {
                try {
                    var r = processingService.triggerProcessing(order.getId(), doc.id(), null, UserDetailsImpl.build(pa));
                    return r.status() + (r.idempotentReplay() ? ":REPLAY" : "");
                } catch (ResponseStatusException e) {
                    return "HTTP_" + e.getStatusCode().value();
                }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS), "First worker call must start");
            Future<String> f2 = pool.submit(() -> {
                try {
                    var r = processingService.triggerProcessing(order.getId(), doc.id(), null, UserDetailsImpl.build(pa));
                    return r.status() + (r.idempotentReplay() ? ":REPLAY" : "");
                } catch (ResponseStatusException e) {
                    return "HTTP_" + e.getStatusCode().value();
                }
            });
            String r2 = f2.get(5, TimeUnit.SECONDS);
            assertEquals("HTTP_409", r2, "Second simultaneous dispatch must be blocked by row lock");
            release.countDown();
            assertEquals("COMPLETED", f1.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, workerCalls.get(), "Worker must be called exactly once");
        assertEquals(1, pageRepository.findByDocumentIdOrderByPageNumberAsc(doc.id()).size());
        assertFalse(candidateRepository.findByOrderIdOrderByFieldKeyAscCreatedAtAsc(order.getId()).isEmpty());
        assertTrue(orderInputRepository.findAllByOrderId(order.getId()).isEmpty());
    }

    @Test
    void concurrentCancelDiscardsWorkerCompletionAndPurgeDiscardsStaleResultWithoutLeaks() throws Exception {
        // 1. Cancel while worker is running -> completion discarded
        var doc1 = docService.uploadDocuments(order.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "cancel.pdf", "application/pdf", createPdf())},
                UserDetailsImpl.build(pa)).get(0).document();

        CountDownLatch entered1 = new CountDownLatch(1);
        CountDownLatch release1 = new CountDownLatch(1);
        enterLatch.set(entered1);
        releaseLatch.set(release1);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<DocumentIntelligenceProcessingService.JobStatusView> f = pool.submit(() ->
                    processingService.triggerProcessing(order.getId(), doc1.id(), null, UserDetailsImpl.build(pa)));
            assertTrue(entered1.await(5, TimeUnit.SECONDS));
            var cancelled = processingService.cancelJob(order.getId(), doc1.id(), UserDetailsImpl.build(pa));
            assertEquals("CANCELLED", cancelled.status());
            release1.countDown();
            var finished = f.get(10, TimeUnit.SECONDS);
            assertEquals("CANCELLED", finished.status(), "Stale completion must not overwrite CANCELLED");
            assertTrue(pageRepository.findByDocumentIdOrderByPageNumberAsc(doc1.id()).isEmpty());
        } finally {
            pool.shutdownNow();
        }

        // 2. Purge while worker is running -> stale completion discarded, encrypted file removed, audit retained
        var doc2 = docService.uploadDocuments(order.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "purge.pdf", "application/pdf", createPdf())},
                UserDetailsImpl.build(pa)).get(0).document();
        DocIntelDocument doc2Entity = documentRepository.findById(doc2.id()).orElseThrow();
        Path doc2Path = docService.resolveSafeOrderPath(order.getId(), doc2Entity.getStorageRelPath());
        assertTrue(Files.exists(doc2Path));

        CountDownLatch entered2 = new CountDownLatch(1);
        CountDownLatch release2 = new CountDownLatch(1);
        enterLatch.set(entered2);
        releaseLatch.set(release2);

        ExecutorService pool2 = Executors.newSingleThreadExecutor();
        try {
            Future<Object> f2 = pool2.submit(() -> {
                try {
                    return processingService.triggerProcessing(order.getId(), doc2.id(), null, UserDetailsImpl.build(pa));
                } catch (Exception e) {
                    return e;
                }
            });
            assertTrue(entered2.await(5, TimeUnit.SECONDS));
            new TransactionTemplate(txManager).execute(s ->
                    docService.purgeOrderArtifacts(order.getId(), admin.getId(), "SUPER_ADMIN"));
            release2.countDown();
            Object res = f2.get(10, TimeUnit.SECONDS);
            assertTrue(res instanceof NoSuchElementException, "Purged order completion must be discarded safely");
            assertFalse(Files.exists(doc2Path), "Encrypted source file must be deleted after purge commit");
            assertTrue(auditLogRepository.findByOrderIdOrderByCreatedAtDesc(order.getId()).stream()
                    .anyMatch(a -> "ORDER_DOC_INTEL_PURGED".equals(a.getAction())));
        } finally {
            pool2.shutdownNow();
        }
    }

    @Test
    void staleJobRecoveryMarksFailedWithoutAutoRetryingOnPostgres() throws Exception {
        var doc = docService.uploadDocuments(order.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "stale.pdf", "application/pdf", createPdf())},
                UserDetailsImpl.build(pa)).get(0).document();
        DocIntelJob job = jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc.id()).orElseThrow();
        job.setStatus("PROCESSING");
        job.setAttempts(1);
        job.setStartedAt(LocalDateTime.now().minusMinutes(25));
        jobRepository.saveAndFlush(job);

        int recovered = processingService.recoverStaleProcessingJobs(10);
        assertEquals(1, recovered);
        DocIntelJob after = jobRepository.findById(job.getId()).orElseThrow();
        assertEquals("FAILED", after.getStatus());
        assertEquals(1, after.getAttempts(), "Must not auto-retry");
        assertEquals("WORKER_STALE_TIMEOUT", after.getErrorCode());
        assertNotNull(after.getCompletedAt());
    }
}

