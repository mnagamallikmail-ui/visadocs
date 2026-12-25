package com.provaluer.controller;

import com.provaluer.model.*;
import com.provaluer.repository.*;
import com.provaluer.security.UserDetailsImpl;
import com.provaluer.service.DocumentIntelligenceService;
import com.provaluer.service.EncryptedFileStorageService;
import com.provaluer.service.FeatureFlagService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end HTTP/controller verification of all four existing hard-delete routes
 * with attached doc_intel_documents, doc_intel_jobs, encrypted .pvenc files,
 * and immutable doc_intel_audit_logs.
 *
 * Uses disposable H2 test DB and @TempDir encrypted storage; never touches production.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public class DocumentIntelligenceHardDeleteE2ETest {

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private AuditLogRepository auditLogRepository;
    @Autowired private DocIntelDocumentRepository documentRepository;
    @Autowired private DocIntelJobRepository jobRepository;
    @Autowired private DocIntelAuditLogRepository docIntelAuditLogRepository;
    @Autowired private EncryptedFileStorageService encryptedFileStorageService;
    @Autowired private DocumentIntelligenceService documentIntelligenceService;
    @Autowired private SystemSettingRepository systemSettingRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    @TempDir
    Path tempDir;

    private User superAdmin;
    private User admin;
    private User clientOwner;
    private User otherClient;

    @BeforeEach
    void setUp() {
        documentIntelligenceService.setStorageRootConfig(tempDir.toString());
        // Keep feature flag DISABLED by default — purge must still work cleanly on any existing doc_intel rows
        systemSettingRepository.deleteById(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);

        superAdmin = createUser("e2e_sa_" + shortId(), UserRole.SUPER_ADMIN);
        admin = createUser("e2e_adm_" + shortId(), UserRole.ADMIN);
        clientOwner = createUser("e2e_c1_" + shortId(), UserRole.CLIENT);
        otherClient = createUser("e2e_c2_" + shortId(), UserRole.CLIENT);
    }

    @AfterEach
    void tearDown() {
        docIntelAuditLogRepository.deleteAll();
        jobRepository.deleteAll();
        documentRepository.deleteAll();
        orderRepository.deleteAll();
    }

    private String shortId() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    private User createUser(String username, UserRole role) {
        User u = new User();
        u.setUsername(username);
        u.setEmail(username + "@test.local");
        u.setPassword("encoded");
        u.setRole(role);
        u.setFullName(username);
        u.setDpdpConsentGiven(true);
        u.setAcceptedTcVersion("v1.0");
        return userRepository.save(u);
    }

    private Order createOrder(String status, User owner) {
        Order o = new Order();
        o.setReportNumber("E2E-" + shortId());
        o.setClientId(owner.getId());
        o.setClientName(owner.getFullName());
        o.setPropertyCategory("LAND_AND_BUILDING");
        o.setPurpose("VALUATION");
        o.setStatus(status);
        return orderRepository.save(o);
    }

    private record SeededArtifact(DocIntelDocument doc, Path filePath) {}

    private SeededArtifact seedDocIntelArtifact(Order order, User uploader) throws Exception {
        String relPath = order.getId() + "/" + UUID.randomUUID() + ".pdf.pvenc";
        Path target = documentIntelligenceService.resolveSafeOrderPath(order.getId(), relPath);
        byte[] content = ("%PDF-1.4\nE2E-" + order.getId()).getBytes(StandardCharsets.UTF_8);
        encryptedFileStorageService.storeEncrypted(new ByteArrayInputStream(content), target);
        assertTrue(Files.exists(target));

        DocIntelDocument doc = new DocIntelDocument();
        doc.setOrderId(order.getId());
        doc.setFilename("deed.pdf");
        doc.setMimeType("application/pdf");
        doc.setFileExt("pdf");
        doc.setSizeBytes((long) content.length);
        doc.setSha256Hex(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""));
        doc.setStorageRelPath(relPath);
        doc.setEncrypted(true);
        doc.setEncryptionVersion("v1-aes256-gcm");
        doc.setUploadedBy(uploader.getId());
        doc.setUploadedRole(uploader.getRole().name());
        doc.setStatus("STORED");
        doc = documentRepository.saveAndFlush(doc);

        DocIntelJob job = new DocIntelJob();
        job.setOrderId(order.getId());
        job.setDocumentId(doc.getId());
        job.setStatus("DORMANT");
        jobRepository.saveAndFlush(job);

        docIntelAuditLogRepository.saveAndFlush(new DocIntelAuditLog(
                order.getId(), doc.getId(), null, null,
                "DOCUMENT_UPLOADED", null, "STORED:pdf:" + content.length,
                uploader.getId(), uploader.getRole().name()
        ));

        return new SeededArtifact(doc, target);
    }

    @Test
    void deleteDraftEnforcesOwnershipDeletesDocsAndFilesAndPreservesAudit() throws Exception {
        Order draft = createOrder("DRAFT", clientOwner);
        SeededArtifact artifact = seedDocIntelArtifact(draft, clientOwner);

        // Unauthorized client MUST be denied (403) and keep DB + file intact
        mockMvc.perform(delete("/api/v1/orders/" + draft.getId() + "/draft")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(otherClient))))
                .andExpect(status().isForbidden());
        assertTrue(orderRepository.findById(draft.getId()).isPresent());
        assertTrue(documentRepository.findById(artifact.doc().getId()).isPresent());
        assertTrue(Files.exists(artifact.filePath()));

        // Authorized owner succeeds (200)
        mockMvc.perform(delete("/api/v1/orders/" + draft.getId() + "/draft")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(clientOwner))))
                .andExpect(status().isOk());

        assertTrue(orderRepository.findById(draft.getId()).isEmpty());
        assertTrue(documentRepository.findById(artifact.doc().getId()).isEmpty());
        assertFalse(Files.exists(artifact.filePath()), "Encrypted .pvenc file must be removed after commit");

        List<DocIntelAuditLog> logs = docIntelAuditLogRepository.findByOrderIdOrderByCreatedAtDesc(draft.getId());
        assertTrue(logs.stream().anyMatch(l -> "DOCUMENT_UPLOADED".equals(l.getAction()) && l.getOrderId().equals(draft.getId())));
        assertTrue(logs.stream().anyMatch(l -> "ORDER_DOC_INTEL_PURGED".equals(l.getAction()) && l.getOrderId().equals(draft.getId())));
    }

    @Test
    void hardDeleteUserDeniesAdminSucceedsForSuperAdminAndPreservesAudit() throws Exception {
        User targetUser = createUser("e2e_tgt_" + shortId(), UserRole.CLIENT);
        Order order = createOrder("DRAFTING", targetUser);
        SeededArtifact artifact = seedDocIntelArtifact(order, targetUser);

        // ADMIN denied (403)
        mockMvc.perform(delete("/api/v1/admin/users/" + targetUser.getId() + "/hard")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(admin))))
                .andExpect(status().isForbidden());
        assertTrue(userRepository.findById(targetUser.getId()).isPresent());
        assertTrue(Files.exists(artifact.filePath()));

        // SUPER_ADMIN succeeds (200)
        mockMvc.perform(delete("/api/v1/admin/users/" + targetUser.getId() + "/hard")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(superAdmin))))
                .andExpect(status().isOk());

        assertTrue(userRepository.findById(targetUser.getId()).isEmpty());
        assertTrue(orderRepository.findById(order.getId()).isEmpty());
        assertTrue(documentRepository.findById(artifact.doc().getId()).isEmpty());
        assertFalse(Files.exists(artifact.filePath()));

        List<DocIntelAuditLog> logs = docIntelAuditLogRepository.findByOrderIdOrderByCreatedAtDesc(order.getId());
        assertTrue(logs.stream().anyMatch(l -> "DOCUMENT_UPLOADED".equals(l.getAction())));
        assertTrue(logs.stream().anyMatch(l -> "ORDER_DOC_INTEL_PURGED".equals(l.getAction())));
    }

    @Test
    void purgeOrderDeniesAdminSucceedsForSuperAdminAndPreservesAudit() throws Exception {
        Order order = createOrder("DRAFTING", clientOwner);
        SeededArtifact artifact = seedDocIntelArtifact(order, clientOwner);

        // ADMIN denied (403)
        mockMvc.perform(delete("/api/v1/admin/orders/" + order.getId() + "/purge")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(admin))))
                .andExpect(status().isForbidden());
        assertTrue(orderRepository.findById(order.getId()).isPresent());
        assertTrue(Files.exists(artifact.filePath()));

        // SUPER_ADMIN succeeds (200)
        mockMvc.perform(delete("/api/v1/admin/orders/" + order.getId() + "/purge")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(superAdmin))))
                .andExpect(status().isOk());

        assertTrue(orderRepository.findById(order.getId()).isEmpty());
        assertTrue(documentRepository.findById(artifact.doc().getId()).isEmpty());
        assertFalse(Files.exists(artifact.filePath()));

        List<DocIntelAuditLog> logs = docIntelAuditLogRepository.findByOrderIdOrderByCreatedAtDesc(order.getId());
        assertTrue(logs.stream().anyMatch(l -> "DOCUMENT_UPLOADED".equals(l.getAction())));
        assertTrue(logs.stream().anyMatch(l -> "ORDER_DOC_INTEL_PURGED".equals(l.getAction())));
        assertTrue(auditLogRepository.findAll().stream()
                .anyMatch(a -> "ORDER_PURGED".equals(a.getActionType()) && String.valueOf(order.getId()).equals(a.getEntityId())));
    }

    @Test
    void purgeAllReportsDeniesAdminSucceedsForSuperAdminAndPreservesAudit() throws Exception {
        Order o1 = createOrder("DRAFTING", clientOwner);
        Order o2 = createOrder("SPA_GATE", otherClient);
        SeededArtifact a1 = seedDocIntelArtifact(o1, clientOwner);
        SeededArtifact a2 = seedDocIntelArtifact(o2, otherClient);

        // ADMIN denied (403)
        mockMvc.perform(delete("/api/v1/admin/reports/purge-all")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(admin))))
                .andExpect(status().isForbidden());
        assertEquals(2, orderRepository.count());
        assertTrue(Files.exists(a1.filePath()));
        assertTrue(Files.exists(a2.filePath()));

        // SUPER_ADMIN succeeds (200)
        mockMvc.perform(delete("/api/v1/admin/reports/purge-all")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(superAdmin))))
                .andExpect(status().isOk());

        assertEquals(0, orderRepository.count());
        assertEquals(0, documentRepository.count());
        assertFalse(Files.exists(a1.filePath()));
        assertFalse(Files.exists(a2.filePath()));

        assertTrue(docIntelAuditLogRepository.findByOrderIdOrderByCreatedAtDesc(o1.getId()).stream()
                .anyMatch(l -> "ALL_DOC_INTEL_PURGED".equals(l.getAction())));
        assertTrue(docIntelAuditLogRepository.findByOrderIdOrderByCreatedAtDesc(o2.getId()).stream()
                .anyMatch(l -> "ALL_DOC_INTEL_PURGED".equals(l.getAction())));
        assertTrue(auditLogRepository.findAll().stream()
                .anyMatch(a -> "PURGE_ALL_REPORTS".equals(a.getActionType())));
    }

    @Test
    void rollbackPreservesDatabaseRecordsAndEncryptedFiles() throws Exception {
        Order order = createOrder("DRAFTING", clientOwner);
        SeededArtifact artifact = seedDocIntelArtifact(order, clientOwner);

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        assertThrows(IllegalStateException.class, () -> tx.execute(status -> {
            documentIntelligenceService.purgeOrderArtifacts(order.getId(), superAdmin.getId(), "SUPER_ADMIN");
            assertTrue(Files.exists(artifact.filePath()), "Encrypted file must remain until DB commit");
            throw new IllegalStateException("simulated failure before commit");
        }));

        assertTrue(orderRepository.findById(order.getId()).isPresent());
        assertTrue(documentRepository.findById(artifact.doc().getId()).isPresent());
        assertTrue(Files.exists(artifact.filePath()), "Encrypted file must survive rollback");
    }
}

