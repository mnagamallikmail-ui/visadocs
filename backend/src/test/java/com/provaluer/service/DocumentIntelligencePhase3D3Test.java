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
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public class DocumentIntelligencePhase3D3Test {

    private static final String TEST_TOKEN = "test-internal-worker-token-3d3";

    @Autowired private MockMvc mockMvc;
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

    @TempDir
    Path tempDir;

    private HttpServer mockWorker;
    private String mockWorkerUrl;
    private final AtomicReference<String> receivedToken = new AtomicReference<>();
    private final AtomicReference<String> responseMode = new AtomicReference<>("COMPLETED");
    private final AtomicInteger workerCallCount = new AtomicInteger(0);
    private final AtomicReference<CountDownLatch> workerEnteredLatch = new AtomicReference<>();
    private final AtomicReference<CountDownLatch> releaseWorkerLatch = new AtomicReference<>();

    private User pa;
    private User otherPa;
    private User admin;
    private User client;
    private Order draftingOrder;
    private Order closedOrder;
    private Order unsupportedTemplateOrder;
    private Order otherOrder;

    @BeforeEach
    void setUp() throws Exception {
        docService.setStorageRootConfig(tempDir.toString());
        systemSettingRepository.deleteById(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        receivedToken.set(null);
        responseMode.set("COMPLETED");
        workerCallCount.set(0);
        workerEnteredLatch.set(null);
        releaseWorkerLatch.set(null);

        mockWorker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockWorker.createContext("/internal/v1/process", exchange -> {
            workerCallCount.incrementAndGet();
            receivedToken.set(exchange.getRequestHeaders().getFirst("X-Worker-Token"));
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            String bodyStr = new String(reqBytes, StandardCharsets.UTF_8);
            String docId = extractFormField(bodyStr, "document_id");
            String jobId = extractFormField(bodyStr, "job_id");

            CountDownLatch entered = workerEnteredLatch.get();
            if (entered != null) {
                entered.countDown();
            }
            CountDownLatch release = releaseWorkerLatch.get();
            if (release != null) {
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }

            String mode = responseMode.get();
            int code = 200;
            String respBody;
            if ("BUSY_429".equals(mode)) {
                code = 429;
                respBody = "{\"detail\":\"Worker busy\"}";
            } else if ("AUTH_401".equals(mode)) {
                code = 401;
                respBody = "{\"detail\":\"Unauthorized\"}";
            } else if ("WRONG_ID".equals(mode)) {
                respBody = completedJson("999999", jobId);
            } else if ("MALFORMED".equals(mode)) {
                respBody = "{not-json";
            } else {
                respBody = completedJson(docId, jobId);
            }
            byte[] out = respBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        mockWorker.start();
        mockWorkerUrl = "http://127.0.0.1:" + mockWorker.getAddress().getPort();
        workerClient.configureForTest(mockWorkerUrl, TEST_TOKEN);

        pa = createUser("p3d3_pa_" + sid(), UserRole.PA);
        otherPa = createUser("p3d3_pa2_" + sid(), UserRole.PA);
        admin = createUser("p3d3_adm_" + sid(), UserRole.SUPER_ADMIN);
        client = createUser("p3d3_cli_" + sid(), UserRole.CLIENT);

        draftingOrder = createOrder("DRAFTING", pa, false, 58L);
        closedOrder = createOrder("CLOSED", pa, true, 58L);
        unsupportedTemplateOrder = createOrder("DRAFTING", pa, false, 999L);
        otherOrder = createOrder("DRAFTING", otherPa, false, 58L);
    }

    @AfterEach
    void tearDown() {
        CountDownLatch release = releaseWorkerLatch.getAndSet(null);
        if (release != null) {
            release.countDown();
        }
        if (mockWorker != null) {
            mockWorker.stop(0);
        }
        workerClient.configureForTest("", "");
        for (Order o : List.of(draftingOrder, closedOrder, unsupportedTemplateOrder, otherOrder)) {
            Long oid = o.getId();
            auditLogRepository.findByOrderIdOrderByCreatedAtDesc(oid).forEach(auditLogRepository::delete);
            candidateRepository.findByOrderIdOrderByFieldKeyAscCreatedAtAsc(oid).forEach(candidateRepository::delete);
            jobRepository.findByOrderIdOrderByCreatedAtDesc(oid).forEach(jobRepository::delete);
            for (DocIntelDocument d : documentRepository.findByOrderIdOrderByCreatedAtDesc(oid)) {
                pageRepository.findByDocumentIdOrderByPageNumberAsc(d.getId()).forEach(pageRepository::delete);
                documentRepository.delete(d);
            }
        }
        systemSettingRepository.deleteById(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
    }

    private String sid() { return UUID.randomUUID().toString().substring(0, 6); }

    private User createUser(String username, UserRole role) {
        User u = new User();
        u.setUsername(username);
        u.setEmail(username + "@test.local");
        u.setPassword("pw");
        u.setRole(role);
        u.setFullName(username);
        u.setDpdpConsentGiven(true);
        u.setAcceptedTcVersion("v1.0");
        return userRepository.save(u);
    }

    private Order createOrder(String status, User assignedPa, boolean locked, Long templateId) {
        Order o = new Order();
        o.setReportNumber("P3D3-" + sid());
        o.setClientId(client.getId());
        o.setClientName("Client");
        o.setPropertyCategory("LAND_AND_BUILDING");
        o.setPurpose("VALUATION");
        o.setStatus(status);
        o.setPaId(assignedPa.getId());
        o.setTemplateId(templateId);
        o.setArchivalLocked(locked);
        return orderRepository.save(o);
    }

    private void enableFlag() {
        SystemSetting s = new SystemSetting();
        s.setSettingKey(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        s.setSettingValue(FeatureFlagService.MODE_ENABLED);
        systemSettingRepository.saveAndFlush(s);
    }

    private byte[] createPdf() throws Exception {
        try (PDDocument pdf = new PDDocument(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            pdf.addPage(new PDPage());
            pdf.save(baos);
            return baos.toByteArray();
        }
    }

    private String extractFormField(String multipart, String fieldName) {
        String marker = "name=\"" + fieldName + "\"\r\n\r\n";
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
                  "processing_ms": 42,
                  "retryable": false,
                  "pages": [
                    {
                      "page_number": 1,
                      "width_px": 1000,
                      "height_px": 1400,
                      "rotation_applied_deg": 0,
                      "extraction_method": "TESSERACT_OCR",
                      "detected_scripts": ["latin", "telugu"],
                      "tesseract_langs_used": "eng+tel",
                      "original_text": "Owner Name: Synthetic Estate\\nProperty Address: Plot 42 Jubilee Hills Hyderabad\\nLand Area: 2400 sq ft",
                      "english_dict_text": "Owner Name: Synthetic Estate\\nProperty Address: Plot 42 Jubilee Hills Hyderabad\\nLand Area: 2400 sq ft",
                      "translation_status": "UNTRANSLATED_MANUAL_REVIEW_REQUIRED",
                      "avg_confidence": 88.5,
                      "is_handwriting_suspected": false,
                      "blocks": [
                        {
                          "text": "Owner Name: Synthetic Estate",
                          "confidence": 91.0,
                          "bbox": {"x0": 0.1, "y0": 0.1, "x1": 0.6, "y1": 0.15},
                          "script": "latin"
                        }
                      ],
                      "warnings": ["UNTRANSLATED_REGIONAL_TEXT_MANUAL_REVIEW_REQUIRED"]
                    }
                  ]
                }
                """.formatted(docId, jobId);
    }

    @Test
    void fullLifecyclePersistsPagesAndCandidatesWithoutTouchingOrderInputsAndIsIdempotent() throws Exception {
        enableFlag();
        var doc = docService.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "deed.pdf", "application/pdf", createPdf())},
                UserDetailsImpl.build(pa)).get(0).document();

        // Confirm upload alone leaves job DORMANT and never calls worker
        assertEquals("DORMANT", jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc.id()).orElseThrow().getStatus());
        assertEquals(0, workerCallCount.get());

        // Gate worker deterministically so we can observe PROCESSING before completion
        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        workerEnteredLatch.set(workerEntered);
        releaseWorkerLatch.set(releaseWorker);

        DocIntelJob dormantJob = jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc.id()).orElseThrow();

        // Explicit trigger via HTTP POST returns HTTP 202 Accepted (Phase 6N async dispatch)
        mockMvc.perform(post("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + doc.id() + "/process")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(pa))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.jobId").value(dormantJob.getId()))
                .andExpect(jsonPath("$.documentId").value(doc.id()))
                .andExpect(jsonPath("$.orderId").value(draftingOrder.getId()))
                .andExpect(jsonPath("$.attempts").value(1));

        // Wait deterministically for background OCR worker call to start
        assertTrue(workerEntered.await(5, TimeUnit.SECONDS), "Expected background OCR worker to start");
        assertEquals(TEST_TOKEN, receivedToken.get());
        assertEquals(1, workerCallCount.get());

        // GET job status reports PROCESSING while worker call is in flight
        mockMvc.perform(get("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + doc.id() + "/job")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(pa))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobId").value(dormantJob.getId()))
                .andExpect(jsonPath("$.status").value("PROCESSING"))
                .andExpect(jsonPath("$.attempts").value(1));

        // Allow worker to complete and poll boundedly for COMPLETED persistence
        releaseWorker.countDown();
        DocIntelJob job = null;
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadlineNanos) {
            job = jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc.id()).orElseThrow();
            if ("COMPLETED".equals(job.getStatus())) {
                break;
            }
            Thread.onSpinWait();
        }
        assertNotNull(job);
        assertEquals(dormantJob.getId(), job.getId());
        assertEquals("COMPLETED", job.getStatus());
        assertEquals(1, job.getAttempts());
        assertNotNull(job.getCompletedAt());

        // GET job status returns COMPLETED after persistence
        mockMvc.perform(get("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + doc.id() + "/job")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(pa))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobId").value(dormantJob.getId()))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.attempts").value(1));

        // Pages & candidates persisted with provenance + untranslated flag
        List<DocIntelPage> pages = pageRepository.findByDocumentIdOrderByPageNumberAsc(doc.id());
        assertEquals(1, pages.size());
        assertEquals("UNTRANSLATED_MANUAL_REVIEW_REQUIRED", pages.get(0).getTranslationStatus());

        List<DocIntelCandidate> candidates = candidateRepository.findByOrderIdOrderByFieldKeyAscCreatedAtAsc(draftingOrder.getId());
        assertFalse(candidates.isEmpty(), "Expected extracted factual candidates");
        assertTrue(candidates.stream().allMatch(c -> "UNVERIFIED_DRAFT".equals(c.getStatus()) || "CONFLICT_SUGGESTION".equals(c.getStatus())));

        // Strictly NO unverified OCR writes into order_inputs or orders.input_values
        assertTrue(orderInputRepository.findAllByOrderId(draftingOrder.getId()).isEmpty());
        Order refreshed = orderRepository.findById(draftingOrder.getId()).orElseThrow();
        assertTrue(refreshed.getInputValues() == null || refreshed.getInputValues().isBlank());

        // Audit history recorded for lifecycle
        assertFalse(auditLogRepository.findByOrderIdOrderByCreatedAtDesc(draftingOrder.getId()).isEmpty());

        // Second HTTP POST call is an idempotent replay (200 OK, does not call worker again)
        mockMvc.perform(post("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + doc.id() + "/process")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(pa))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobId").value(dormantJob.getId()))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.idempotentReplay").value(true));
        var replay = processingService.triggerProcessing(draftingOrder.getId(), doc.id(), null, UserDetailsImpl.build(pa));
        assertTrue(replay.idempotentReplay());
        assertEquals(1, workerCallCount.get());
    }

    @Test
    void enforcesFeatureDisabledUnconfiguredWorkerRbacLockedUnsupportedTemplateAndCrossOrder() throws Exception {
        enableFlag();
        var doc = docService.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "a.pdf", "application/pdf", createPdf())},
                UserDetailsImpl.build(pa)).get(0).document();

        // CLIENT denied (403)
        mockMvc.perform(post("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + doc.id() + "/process")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(client))))
                .andExpect(status().isForbidden());

        // Unassigned PA denied (403)
        mockMvc.perform(post("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + doc.id() + "/process")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(otherPa))))
                .andExpect(status().isForbidden());

        // Cross-order access (404)
        mockMvc.perform(post("/api/v1/orders/" + otherOrder.getId() + "/intel-documents/" + doc.id() + "/process")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(admin))))
                .andExpect(status().isNotFound());

        // Closed/locked order (423)
        mockMvc.perform(post("/api/v1/orders/" + closedOrder.getId() + "/intel-documents/" + doc.id() + "/process")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(admin))))
                .andExpect(status().isLocked());

        // Unsupported template (400)
        var uDoc = docService.uploadDocuments(unsupportedTemplateOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "u.pdf", "application/pdf", createPdf())},
                UserDetailsImpl.build(pa)).get(0).document();
        mockMvc.perform(post("/api/v1/orders/" + unsupportedTemplateOrder.getId() + "/intel-documents/" + uDoc.id() + "/process")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(pa))))
                .andExpect(status().isBadRequest());

        // Missing worker token fails closed (503)
        workerClient.configureForTest(mockWorkerUrl, "");
        mockMvc.perform(post("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + doc.id() + "/process")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(pa))))
                .andExpect(status().isServiceUnavailable());
        workerClient.configureForTest(mockWorkerUrl, TEST_TOKEN);

        // Disabled flag -> 403 no-op
        systemSettingRepository.deleteById(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        mockMvc.perform(post("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + doc.id() + "/process")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(admin))))
                .andExpect(status().isForbidden());

        assertEquals(0, workerCallCount.get());
    }

    @Test
    void handlesRecoverableRetryPermanentFailuresDuplicateBlockCancelAndStaleRecovery() throws Exception {
        enableFlag();
        var doc1 = docService.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "retry.pdf", "application/pdf", createPdf())},
                UserDetailsImpl.build(pa)).get(0).document();

        // Attempt 1: 429 recoverable failure
        responseMode.set("BUSY_429");
        var fail1 = processingService.triggerProcessing(draftingOrder.getId(), doc1.id(), null, UserDetailsImpl.build(pa));
        assertEquals("FAILED", fail1.status());
        assertEquals(1, fail1.attempts());
        assertEquals("WORKER_BUSY", fail1.errorCode());

        // Attempt 2: succeeds
        responseMode.set("COMPLETED");
        var ok2 = processingService.triggerProcessing(draftingOrder.getId(), doc1.id(), null, UserDetailsImpl.build(pa));
        assertEquals("COMPLETED", ok2.status());
        assertEquals(2, ok2.attempts());

        // Permanent failure (wrong document_id) exhausts retries immediately
        var doc2 = docService.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "bad.pdf", "application/pdf", createPdf())},
                UserDetailsImpl.build(pa)).get(0).document();
        responseMode.set("WRONG_ID");
        var bad = processingService.triggerProcessing(draftingOrder.getId(), doc2.id(), null, UserDetailsImpl.build(pa));
        assertEquals("FAILED", bad.status());
        assertEquals("WORKER_IDENTITY_MISMATCH", bad.errorCode());
        assertEquals(bad.maxAttempts(), bad.attempts());

        ResponseStatusException retryBlocked = assertThrows(ResponseStatusException.class,
                () -> processingService.triggerProcessing(draftingOrder.getId(), doc2.id(), null, UserDetailsImpl.build(pa)));
        assertEquals(HttpStatus.CONFLICT, retryBlocked.getStatusCode());

        // Duplicate dispatch blocked when PROCESSING + cancel + stale recovery
        var doc3 = docService.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "proc.pdf", "application/pdf", createPdf())},
                UserDetailsImpl.build(pa)).get(0).document();
        DocIntelJob job3 = jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc3.id()).orElseThrow();
        job3.setStatus("PROCESSING");
        job3.setAttempts(1);
        job3.setStartedAt(LocalDateTime.now().minusMinutes(30));
        jobRepository.saveAndFlush(job3);

        ResponseStatusException dupEx = assertThrows(ResponseStatusException.class,
                () -> processingService.triggerProcessing(draftingOrder.getId(), doc3.id(), null, UserDetailsImpl.build(pa)));
        assertEquals(HttpStatus.CONFLICT, dupEx.getStatusCode());

        int recovered = processingService.recoverStaleProcessingJobs(10);
        assertTrue(recovered >= 1);
        assertEquals("FAILED", jobRepository.findById(job3.getId()).orElseThrow().getStatus());
        assertEquals("WORKER_STALE_TIMEOUT", jobRepository.findById(job3.getId()).orElseThrow().getErrorCode());

        // Cancel a queued/failed job explicitly
        var cancelled = processingService.cancelJob(draftingOrder.getId(), doc3.id(), UserDetailsImpl.build(pa));
        assertEquals("CANCELLED", cancelled.status());
    }
}
