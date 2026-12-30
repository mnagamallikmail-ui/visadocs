package com.provaluer.service;

import com.provaluer.model.*;
import com.provaluer.repository.*;
import com.provaluer.security.UserDetailsImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/**
 * Phase 6P: verifies strict attempt identity isolation on async OCR dispatch:
 * - Immediate PROCESSING view with queued lambda captured.
 * - Cancel-and-retry while queued never executes the stale queued lambda.
 * - RejectedExecutionException marks claimed job FAILED (WORKER_BUSY) and throws 429.
 */
@SpringBootTest
@ActiveProfiles("test")
public class DocumentIntelligenceAsyncAttemptIsolationTest {

    @Autowired private DocumentIntelligenceProcessingService processingService;
    @Autowired private DocumentIntelligenceService documentIntelligenceService;
    @Autowired private DocumentIntelligenceFieldAllowlist allowlist;
    @Autowired private UserRepository userRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private DocIntelDocumentRepository documentRepository;
    @Autowired private DocIntelJobRepository jobRepository;
    @Autowired private DocIntelPageRepository pageRepository;
    @Autowired private DocIntelCandidateRepository candidateRepository;
    @Autowired private DocIntelAuditLogRepository docIntelAuditLogRepository;
    @Autowired private EncryptedFileStorageService encryptedFileStorageService;
    @Autowired private SystemSettingRepository systemSettingRepository;

    @MockBean private DocumentIntelligenceWorkerClient workerClient;

    @TempDir Path tempDir;

    private UserDetailsImpl superAdmin;
    private Order order;
    private DocIntelDocument doc;
    private DocIntelJob job;

    @BeforeEach
    void setUp() throws Exception {
        documentIntelligenceService.setStorageRootConfig(tempDir.toString());

        SystemSetting flag = systemSettingRepository.findById(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE)
                .orElseGet(() -> {
                    SystemSetting s = new SystemSetting();
                    s.setSettingKey(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
                    return s;
                });
        flag.setSettingValue(FeatureFlagService.MODE_SUPER_ADMIN_ONLY);
        systemSettingRepository.saveAndFlush(flag);

        String suffix = UUID.randomUUID().toString().substring(0, 6);
        User user = new User();
        user.setUsername("sa6p_" + suffix);
        user.setEmail("sa6p_" + suffix + "@test.local");
        user.setPassword("encoded");
        user.setRole(UserRole.SUPER_ADMIN);
        user.setFullName("Super Admin 6P");
        user.setDpdpConsentGiven(true);
        user.setAcceptedTcVersion("v1.0");
        user = userRepository.saveAndFlush(user);
        superAdmin = UserDetailsImpl.build(user);

        Long templateId = allowlist.getVerifiedTemplateIds().iterator().next();
        order = new Order();
        order.setReportNumber("ORD-6P-" + suffix);
        order.setClientId(user.getId());
        order.setClientName(user.getFullName());
        order.setPropertyCategory("LAND_AND_BUILDING");
        order.setPurpose("VALUATION");
        order.setStatus("PENDING");
        order.setTemplateId(templateId);
        order = orderRepository.saveAndFlush(order);

        String relPath = order.getId() + "/" + UUID.randomUUID() + ".pdf.pvenc";
        Path target = documentIntelligenceService.resolveSafeOrderPath(order.getId(), relPath);
        byte[] content = ("%PDF-1.4\nsynthetic-" + order.getId()).getBytes(StandardCharsets.UTF_8);
        encryptedFileStorageService.storeEncrypted(new ByteArrayInputStream(content), target);

        doc = new DocIntelDocument();
        doc.setOrderId(order.getId());
        doc.setFilename("synth_6p.pdf");
        doc.setMimeType("application/pdf");
        doc.setFileExt("pdf");
        doc.setSizeBytes((long) content.length);
        doc.setSha256Hex(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""));
        doc.setStorageRelPath(relPath);
        doc.setEncrypted(true);
        doc.setEncryptionVersion("v1-aes256-gcm");
        doc.setUploadedBy(user.getId());
        doc.setUploadedRole(user.getRole().name());
        doc.setStatus("STORED");
        doc = documentRepository.saveAndFlush(doc);

        job = new DocIntelJob();
        job.setOrderId(order.getId());
        job.setDocumentId(doc.getId());
        job.setStatus("DORMANT");
        job.setAttempts(0);
        job.setMaxAttempts(2);
        job = jobRepository.saveAndFlush(job);

        when(workerClient.isConfigured()).thenReturn(true);
        when(workerClient.cancelActiveJob(anyLong())).thenReturn(false);
    }

    @AfterEach
    void tearDown() {
        candidateRepository.deleteAll();
        pageRepository.deleteAll();
        docIntelAuditLogRepository.deleteAll();
        jobRepository.deleteAll();
        documentRepository.deleteAll();
        orderRepository.deleteAll();
        systemSettingRepository.deleteById(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        processingService.setAsyncOcrExecutorForTest(new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1),
                r -> {
                    Thread t = new Thread(r, "doc-intel-ocr-exec");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy()
        ));
    }

    @Test
    void cancelAndRetryWhileQueuedSkipsStaleLambdaAndExecutesOnlyLatestAttempt() {
        List<Runnable> queue = new ArrayList<>();
        processingService.setAsyncOcrExecutorForTest(new AbstractExecutorService() {
            @Override public void execute(Runnable command) { queue.add(command); }
            @Override public void shutdown() {}
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        });

        AtomicInteger workerCalls = new AtomicInteger(0);
        when(workerClient.processDocument(any(), anyString(), eq(doc.getId()), eq(job.getId()), any()))
                .thenAnswer(inv -> {
                    workerCalls.incrementAndGet();
                    return new DocumentIntelligenceWorkerClient.WorkerResponse(
                            "1.0", doc.getId(), job.getId(), "COMPLETED", 1, 1, false, null, null,
                            List.of(new DocumentIntelligenceWorkerClient.WorkerPageOutput(
                                    1, 612, 792, 0, "NATIVE_PDF_TEXT", List.of("latin"), "eng",
                                    "Synthetic deed text", null, "ENGLISH_ORIGINAL", 99.0, false,
                                    List.of(), List.of()))
                    );
                });

        // 1. Dispatch attempt 1 -> immediate PROCESSING view, queued lambda #1 captured
        var v1 = processingService.dispatchProcessingAsync(order.getId(), doc.getId(), "eng", superAdmin);
        assertEquals("PROCESSING", v1.status());
        assertEquals(1, queue.size());

        // 2. Cancel attempt 1 while still queued
        var cancelled = processingService.cancelJob(order.getId(), doc.getId(), superAdmin);
        assertEquals("CANCELLED", cancelled.status());

        // 3. Retry -> creates NEW attempt (different startedAt), queued lambda #2 captured
        var v2 = processingService.dispatchRetryAsync(order.getId(), doc.getId(), "eng", superAdmin);
        assertEquals("PROCESSING", v2.status());
        assertEquals(2, queue.size());

        // 4. Execute STALE queued lambda #1 -> MUST be silently skipped!
        queue.get(0).run();
        assertEquals(0, workerCalls.get(), "Stale queued lambda must NEVER invoke worker");
        assertEquals("PROCESSING", jobRepository.findById(job.getId()).orElseThrow().getStatus());

        // 5. Execute CURRENT queued lambda #2 -> runs worker once and completes!
        queue.get(1).run();
        assertEquals(1, workerCalls.get(), "Current attempt must invoke worker exactly once");
        assertEquals("COMPLETED", jobRepository.findById(job.getId()).orElseThrow().getStatus());
    }

    @Test
    void executorRejectionMarksJobFailedWorkerBusyAndThrows429() {
        processingService.setAsyncOcrExecutorForTest(new AbstractExecutorService() {
            @Override public void execute(Runnable command) { throw new RejectedExecutionException("full"); }
            @Override public void shutdown() {}
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        });

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> processingService.dispatchProcessingAsync(order.getId(), doc.getId(), "eng", superAdmin));
        assertEquals(429, ex.getStatusCode().value());

        DocIntelJob after = jobRepository.findById(job.getId()).orElseThrow();
        assertEquals("FAILED", after.getStatus());
        assertEquals("WORKER_BUSY", after.getErrorCode());
    }
}
