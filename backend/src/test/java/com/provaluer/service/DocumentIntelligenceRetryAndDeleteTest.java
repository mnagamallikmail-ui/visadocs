package com.provaluer.service;

import com.provaluer.model.*;
import com.provaluer.repository.*;
import com.provaluer.security.UserDetailsImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doReturn;

@SpringBootTest
@ActiveProfiles("test")
class DocumentIntelligenceRetryAndDeleteTest {

    @TempDir
    Path tempStorage;

    @Autowired private DocumentIntelligenceProcessingService processingService;
    @Autowired private DocumentIntelligenceService docIntelService;
    @Autowired private EncryptedFileStorageService encryptedFileStorageService;
    @Autowired private SystemSettingRepository systemSettingRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private OrderInputRepository orderInputRepository;
    @Autowired private DocIntelDocumentRepository documentRepository;
    @Autowired private DocIntelJobRepository jobRepository;
    @Autowired private DocIntelPageRepository pageRepository;
    @Autowired private DocIntelCandidateRepository candidateRepository;
    @Autowired private DocIntelAuditLogRepository auditLogRepository;

    @SpyBean
    private DocumentIntelligenceWorkerClient workerClient;

    private UserDetailsImpl adminPrincipal;
    private UserDetailsImpl otherPaPrincipal;
    private User adminUser;
    private Order openOrder;
    private Order lockedOrder;

    @BeforeEach
    void setUp() {
        docIntelService.setStorageRootConfig(tempStorage.toString());
        systemSettingRepository.save(new SystemSetting(
                FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE,
                FeatureFlagService.MODE_SUPER_ADMIN_ONLY
        ));

        String suffix = UUID.randomUUID().toString().substring(0, 6);
        adminUser = new User();
        adminUser.setUsername("sa5j_" + suffix);
        adminUser.setEmail("sa5j_" + suffix + "@example.local");
        adminUser.setPassword("pass");
        adminUser.setFullName("Super Admin 5J");
        adminUser.setMobileNumber("90000" + Math.abs(suffix.hashCode() % 100000));
        adminUser.setRole(UserRole.SUPER_ADMIN);
        adminUser = userRepository.save(adminUser);

        User otherPa = new User();
        otherPa.setUsername("pa5j_" + suffix);
        otherPa.setEmail("pa5j_" + suffix + "@example.local");
        otherPa.setPassword("pass");
        otherPa.setFullName("Other PA 5J");
        otherPa.setMobileNumber("91000" + Math.abs(suffix.hashCode() % 100000));
        otherPa.setRole(UserRole.PA);
        otherPa = userRepository.save(otherPa);

        adminPrincipal = UserDetailsImpl.build(adminUser);
        otherPaPrincipal = UserDetailsImpl.build(otherPa);

        openOrder = new Order();
        openOrder.setClientId(adminUser.getId());
        openOrder.setPaId(adminUser.getId());
        openOrder.setTemplateId(58L);
        openOrder.setPurpose("Valuation");
        openOrder.setPropertyCategory("Commercial");
        openOrder.setStatus("WORKSPACE_READY");
        openOrder.setReportNumber("PV-5J-" + suffix);
        openOrder.setArchivalLocked(false);
        openOrder = orderRepository.save(openOrder);

        lockedOrder = new Order();
        lockedOrder.setClientId(adminUser.getId());
        lockedOrder.setPaId(adminUser.getId());
        lockedOrder.setTemplateId(58L);
        lockedOrder.setPurpose("Valuation");
        lockedOrder.setPropertyCategory("Commercial");
        lockedOrder.setStatus("ARCHIVED");
        lockedOrder.setReportNumber("PV-5JL-" + suffix);
        lockedOrder.setArchivalLocked(true);
        lockedOrder = orderRepository.save(lockedOrder);
    }

    private DocIntelDocument seedEncryptedDoc(Order order, String jobStatus, int attempts, String errCode, String errMsg) throws Exception {
        String relPath = order.getId() + "/src_" + UUID.randomUUID() + ".pvenc";
        Path fullPath = tempStorage.resolve(relPath);
        Files.createDirectories(fullPath.getParent());
        encryptedFileStorageService.storeEncrypted(
                new ByteArrayInputStream("%PDF-1.4 synthetic 5j".getBytes(StandardCharsets.UTF_8)),
                fullPath
        );

        String uniqueSha = (UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "")).substring(0, 64);

        DocIntelDocument doc = new DocIntelDocument();
        doc.setOrderId(order.getId());
        doc.setFilename("synthetic_5j.pdf");
        doc.setMimeType("application/pdf");
        doc.setFileExt("pdf");
        doc.setSizeBytes(21L);
        doc.setSha256Hex(uniqueSha);
        doc.setStorageRelPath(relPath);
        doc.setEncryptionVersion("PVENC1");
        doc.setUploadedBy(adminUser.getId());
        doc.setUploadedRole("SUPER_ADMIN");
        doc.setStatus("DORMANT");
        doc = documentRepository.saveAndFlush(doc);

        DocIntelJob job = new DocIntelJob();
        job.setOrderId(order.getId());
        job.setDocumentId(doc.getId());
        job.setStatus(jobStatus);
        job.setAttempts(attempts);
        job.setMaxAttempts(2);
        job.setErrorCode(errCode);
        job.setErrorMessage(errMsg);
        jobRepository.saveAndFlush(job);

        auditLogRepository.saveAndFlush(new DocIntelAuditLog(
                order.getId(), doc.getId(), null, null,
                "DOC_INTEL_JOB_FAILED", "PROCESSING", "WORKER_HTTP_400:PERMANENT",
                adminUser.getId(), "SUPER_ADMIN"
        ));
        return doc;
    }

    @Test
    void retryAfterFailedJobResetsAttemptsPreservesAuditAndCompletes() throws Exception {
        DocIntelDocument doc = seedEncryptedDoc(
                openOrder, "FAILED", 2, "WORKER_HTTP_400", "OCR worker rejected document (HTTP 400)"
        );
        doReturn(true).when(workerClient).isConfigured();

        // Direct triggerProcessing shows meaningful failure message instead of generic max-attempts only
        ResponseStatusException blocked = assertThrows(ResponseStatusException.class,
                () -> processingService.triggerProcessing(openOrder.getId(), doc.getId(), null, adminPrincipal));
        assertEquals(HttpStatus.CONFLICT, blocked.getStatusCode());
        assertTrue(blocked.getReason().contains("WORKER_HTTP_400"));
        assertTrue(blocked.getReason().contains("Retry Processing"));

        // Mock successful worker response on explicit retry
        DocumentIntelligenceWorkerClient.WorkerPageOutput page = new DocumentIntelligenceWorkerClient.WorkerPageOutput(
                1, 1000, 1400, 0, "TESSERACT_OCR", List.of("LATIN"), "eng",
                "Owner Name: Horizon 5J Estates", "Owner Name: Horizon 5J Estates", "DIRECT",
                96.0, false, List.of(), List.of()
        );
        DocIntelJob seededJob = jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc.getId()).orElseThrow();
        DocumentIntelligenceWorkerClient.WorkerResponse okResp = new DocumentIntelligenceWorkerClient.WorkerResponse(
                "1.0", doc.getId(), seededJob.getId(), "COMPLETED", 1, 1, false, null, null, List.of(page)
        );
        doReturn(okResp).when(workerClient).processDocument(any(), anyString(), eq(doc.getId()), anyLong(), any());

        DocumentIntelligenceProcessingService.JobStatusView view =
                processingService.retryJob(openOrder.getId(), doc.getId(), null, adminPrincipal);

        assertEquals("COMPLETED", view.status());
        assertEquals(1, view.attempts());
        assertEquals(2, view.maxAttempts());

        List<DocIntelAuditLog> audits = auditLogRepository.findAll().stream()
                .filter(a -> openOrder.getId().equals(a.getOrderId()))
                .toList();
        assertTrue(audits.stream().anyMatch(a -> "DOC_INTEL_JOB_FAILED".equals(a.getAction())));
        assertTrue(audits.stream().anyMatch(a -> "DOC_INTEL_JOB_RETRY_REQUESTED".equals(a.getAction())));
        assertTrue(audits.stream().anyMatch(a -> "DOC_INTEL_JOB_COMPLETED".equals(a.getAction())));
    }

    @Test
    void retryBlocksActiveCompletedLockedAndUnauthorizedCalls() throws Exception {
        doReturn(true).when(workerClient).isConfigured();
        DocIntelDocument procDoc = seedEncryptedDoc(openOrder, "PROCESSING", 1, null, null);
        DocIntelDocument doneDoc = seedEncryptedDoc(openOrder, "COMPLETED", 1, null, null);
        DocIntelDocument lockedDoc = seedEncryptedDoc(lockedOrder, "FAILED", 2, "WORKER_HTTP_400", "bad");

        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> processingService.retryJob(openOrder.getId(), procDoc.getId(), null, adminPrincipal)).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> processingService.retryJob(openOrder.getId(), doneDoc.getId(), null, adminPrincipal)).getStatusCode());
        assertEquals(HttpStatus.LOCKED, assertThrows(ResponseStatusException.class,
                () -> processingService.retryJob(lockedOrder.getId(), lockedDoc.getId(), null, adminPrincipal)).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> processingService.retryJob(openOrder.getId(), doneDoc.getId(), null, otherPaPrincipal)).getStatusCode());
    }

    @Test
    void deleteBlocksActiveAndLockedAndPreservesConfirmedValuesAndAudits() throws Exception {
        DocIntelDocument activeDoc = seedEncryptedDoc(openOrder, "PROCESSING", 1, null, null);
        DocIntelDocument lockedDoc = seedEncryptedDoc(lockedOrder, "FAILED", 2, "WORKER_HTTP_400", "bad");

        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> docIntelService.deleteDocument(openOrder.getId(), activeDoc.getId(), adminPrincipal)).getStatusCode());
        assertEquals(HttpStatus.LOCKED, assertThrows(ResponseStatusException.class,
                () -> docIntelService.deleteDocument(lockedOrder.getId(), lockedDoc.getId(), adminPrincipal)).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> docIntelService.deleteDocument(openOrder.getId(), activeDoc.getId(), otherPaPrincipal)).getStatusCode());

        // Seed confirmed report value in order_inputs
        OrderInput confirmed = new OrderInput();
        confirmed.setOrderId(openOrder.getId());
        confirmed.setFieldKey("NAME_OF_THE_OWNER");
        confirmed.setFieldValue("Confirmed Owner 5J");
        confirmed.setAuthorityRank(3);
        orderInputRepository.saveAndFlush(confirmed);

        DocIntelDocument failedDoc = seedEncryptedDoc(openOrder, "FAILED", 2, "WORKER_HTTP_400", "bad");
        Path sourceFile = tempStorage.resolve(failedDoc.getStorageRelPath());
        assertTrue(Files.exists(sourceFile));

        docIntelService.deleteDocument(openOrder.getId(), failedDoc.getId(), adminPrincipal);

        assertTrue(documentRepository.findById(failedDoc.getId()).isEmpty());
        assertTrue(jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(failedDoc.getId()).isEmpty());
        assertFalse(Files.exists(sourceFile));

        // Confirmed report value preserved
        List<OrderInput> inputs = orderInputRepository.findAllByOrderId(openOrder.getId());
        assertTrue(inputs.stream().anyMatch(i -> "NAME_OF_THE_OWNER".equals(i.getFieldKey())
                && "Confirmed Owner 5J".equals(i.getFieldValue())));

        // Audit trail preserved including DOCUMENT_DELETED
        List<DocIntelAuditLog> audits = auditLogRepository.findAll().stream()
                .filter(a -> openOrder.getId().equals(a.getOrderId()))
                .toList();
        assertTrue(audits.stream().anyMatch(a -> "DOCUMENT_DELETED".equals(a.getAction())));
        assertTrue(audits.stream().anyMatch(a -> "DOC_INTEL_JOB_FAILED".equals(a.getAction())));
    }
}

