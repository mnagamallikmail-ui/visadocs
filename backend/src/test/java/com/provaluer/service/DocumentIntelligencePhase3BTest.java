package com.provaluer.service;

import com.provaluer.dto.DocIntelDtos.*;
import com.provaluer.model.*;
import com.provaluer.repository.*;
import com.provaluer.security.UserDetailsImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public class DocumentIntelligencePhase3BTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private DocumentIntelligenceCandidateService candidateService;
    @Autowired private DocumentIntelligenceGateService gateService;
    @Autowired private FeatureFlagService featureFlagService;
    @Autowired private SystemSettingRepository systemSettingRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private OrderInputRepository orderInputRepository;
    @Autowired private DocIntelDocumentRepository documentRepository;
    @Autowired private DocIntelJobRepository jobRepository;
    @Autowired private DocIntelCandidateRepository candidateRepository;
    @Autowired private DocIntelAuditLogRepository auditLogRepository;

    private User paUser;
    private User otherPaUser;
    private User spaUser;
    private User adminUser;
    private User clientUser;
    private Order draftingOrder;
    private Order spaGateOrder;
    private Order closedOrder;
    private DocIntelDocument doc;

    @BeforeEach
    void setUp() {
        systemSettingRepository.deleteById(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        paUser = createUser("p3b_pa_" + sid(), UserRole.PA);
        otherPaUser = createUser("p3b_pa2_" + sid(), UserRole.PA);
        spaUser = createUser("p3b_spa_" + sid(), UserRole.SPA);
        adminUser = createUser("p3b_adm_" + sid(), UserRole.SUPER_ADMIN);
        clientUser = createUser("p3b_cli_" + sid(), UserRole.CLIENT);

        draftingOrder = createOrder("DRAFTING", paUser, 58L, false);
        spaGateOrder = createOrder("SPA_GATE", paUser, 58L, false);
        closedOrder = createOrder("CLOSED", paUser, 58L, true);
        doc = createDoc(draftingOrder, paUser);
    }

    @AfterEach
    void tearDown() {
        List<Long> ids = List.of(draftingOrder.getId(), spaGateOrder.getId(), closedOrder.getId());
        for (Long oid : ids) {
            auditLogRepository.findByOrderIdOrderByCreatedAtDesc(oid).forEach(auditLogRepository::delete);
            candidateRepository.findByOrderIdOrderByFieldKeyAscCreatedAtAsc(oid).forEach(candidateRepository::delete);
            jobRepository.findByOrderIdOrderByCreatedAtDesc(oid).forEach(jobRepository::delete);
            documentRepository.findByOrderIdOrderByCreatedAtDesc(oid).forEach(documentRepository::delete);
            orderInputRepository.findAllByOrderId(oid).forEach(orderInputRepository::delete);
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

    private Order createOrder(String status, User pa, Long templateId, boolean locked) {
        Order o = new Order();
        o.setReportNumber("P3B-" + sid());
        o.setClientId(clientUser.getId());
        o.setClientName("Test Client");
        o.setPropertyCategory("LAND_AND_BUILDING");
        o.setPurpose("VALUATION");
        o.setStatus(status);
        o.setPaId(pa.getId());
        o.setTemplateId(templateId);
        o.setWorkspaceRevision(1);
        o.setArchivalLocked(locked);
        return orderRepository.save(o);
    }

    private DocIntelDocument createDoc(Order order, User uploader) {
        DocIntelDocument d = new DocIntelDocument();
        d.setOrderId(order.getId());
        d.setFilename("deed.pdf");
        d.setMimeType("application/pdf");
        d.setFileExt("pdf");
        d.setSizeBytes(120L);
        d.setSha256Hex(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""));
        d.setStorageRelPath(order.getId() + "/" + UUID.randomUUID() + ".pdf.pvenc");
        d.setUploadedBy(uploader.getId());
        d.setUploadedRole(uploader.getRole().name());
        d.setStatus("STORED");
        return documentRepository.saveAndFlush(d);
    }

    private DocIntelCandidate seedCandidate(Order order, DocIntelDocument document, String fieldKey, String orig, String eng, String mode, String status) {
        DocIntelCandidate c = new DocIntelCandidate();
        c.setOrderId(order.getId());
        c.setDocumentId(document.getId());
        c.setPageNumber(1);
        c.setFieldKey(fieldKey);
        c.setOriginalText(orig);
        c.setOriginalLang("latin");
        c.setEnglishText(eng);
        c.setTranslationMode(mode);
        c.setStatus(status);
        c.setVersion(1);
        return candidateRepository.saveAndFlush(c);
    }

    private void enableFlag() {
        SystemSetting s = new SystemSetting();
        s.setSettingKey(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        s.setSettingValue(FeatureFlagService.MODE_ENABLED);
        systemSettingRepository.saveAndFlush(s);
    }

    @Test
    void flagDisabledBlocksApisAndMakesGateNoOp() {
        seedCandidate(draftingOrder, doc, "NAME_OF_THE_OWNER", "Owner: Test", "Test", "VERBATIM", "UNVERIFIED_DRAFT");
        DocIntelJob j = new DocIntelJob();
        j.setOrderId(draftingOrder.getId()); j.setDocumentId(doc.getId()); j.setStatus("PROCESSING");
        jobRepository.saveAndFlush(j);

        // Gate is a complete no-op while DISABLED
        assertDoesNotThrow(() -> gateService.assertCanFinalize(draftingOrder.getId()));

        // Candidate API fails closed (403)
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> candidateService.listCandidates(draftingOrder.getId(), UserDetailsImpl.build(adminUser)));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
    }

    @Test
    void confirmPromotesAllowlistedValueSupersedesSiblingLogsDigestAndIsIdempotent() {
        enableFlag();
        DocIntelCandidate c1 = seedCandidate(draftingOrder, doc, "NAME_OF_THE_OWNER", "Owner: Alpha Pvt Ltd", "Alpha Pvt Ltd", "VERBATIM", "CONFLICT_SUGGESTION");
        DocIntelCandidate c2 = seedCandidate(draftingOrder, doc, "NAME_OF_THE_OWNER", "Owner: Beta Pvt Ltd", "Beta Pvt Ltd", "VERBATIM", "CONFLICT_SUGGESTION");

        // Confirm c1
        CandidateActionResponse res = candidateService.confirmCandidate(
                draftingOrder.getId(), c1.getId(),
                new ConfirmCandidateRequest(1, 1, "Alpha Pvt Ltd"),
                UserDetailsImpl.build(paUser));
        assertFalse(res.idempotentReplay());
        assertEquals("VERIFIED", res.candidate().status());
        assertEquals("Alpha Pvt Ltd", orderInputRepository.findByOrderIdAndFieldKeyIgnoreCase(draftingOrder.getId(), "NAME_OF_THE_OWNER").orElseThrow().getFieldValue());
        assertEquals("SUPERSEDED", candidateRepository.findById(c2.getId()).orElseThrow().getStatus());

        // Audit log must contain redacted digest, NEVER raw PII
        List<DocIntelAuditLog> logs = auditLogRepository.findByOrderIdOrderByCreatedAtDesc(draftingOrder.getId());
        DocIntelAuditLog confirmLog = logs.stream().filter(l -> "CANDIDATE_CONFIRMED".equals(l.getAction())).findFirst().orElseThrow();
        assertNotNull(confirmLog.getNewValue());
        assertTrue(confirmLog.getNewValue().startsWith("sha256:"));
        assertFalse(confirmLog.getNewValue().contains("Alpha Pvt Ltd"));

        // Idempotent replay with same adopted value returns 200 idempotentReplay=true
        CandidateActionResponse replay = candidateService.confirmCandidate(
                draftingOrder.getId(), c1.getId(),
                new ConfirmCandidateRequest(1, 1, "Alpha Pvt Ltd"),
                UserDetailsImpl.build(paUser));
        assertTrue(replay.idempotentReplay());

        // Different value on already-VERIFIED fails with 409
        ResponseStatusException diffEx = assertThrows(ResponseStatusException.class,
                () -> candidateService.confirmCandidate(draftingOrder.getId(), c1.getId(),
                        new ConfirmCandidateRequest(2, res.workspaceRevision(), "Gamma Pvt Ltd"),
                        UserDetailsImpl.build(paUser)));
        assertEquals(HttpStatus.CONFLICT, diffEx.getStatusCode());
    }

    @Test
    void protectsHigherAuthorityValuesStaleVersionsExcludedKeysAndUntranslatedText() {
        enableFlag();
        // Existing SPA-owned value (rank 2) blocks PA (rank 1) confirmation BEFORE saveDocumentValues runs
        OrderInput spaOwned = new OrderInput(draftingOrder.getId(), "NAME_OF_THE_OWNER", "SPA Official Name");
        spaOwned.setAuthorityRank(2);
        spaOwned.setLastModifiedByRole("SPA");
        orderInputRepository.saveAndFlush(spaOwned);

        DocIntelCandidate ownerCand = seedCandidate(draftingOrder, doc, "NAME_OF_THE_OWNER", "Owner: PA Draft", "PA Draft", "VERBATIM", "CONFLICT_SUGGESTION");
        ResponseStatusException authEx = assertThrows(ResponseStatusException.class,
                () -> candidateService.confirmCandidate(draftingOrder.getId(), ownerCand.getId(),
                        new ConfirmCandidateRequest(1, 1, "PA Draft"), UserDetailsImpl.build(paUser)));
        assertEquals(HttpStatus.CONFLICT, authEx.getStatusCode());
        assertEquals("CONFLICT_SUGGESTION", candidateRepository.findById(ownerCand.getId()).orElseThrow().getStatus());
        assertEquals("SPA Official Name", orderInputRepository.findByOrderIdAndFieldKeyIgnoreCase(draftingOrder.getId(), "NAME_OF_THE_OWNER").orElseThrow().getFieldValue());

        // Excluded field (FAIR_VALUE / EAST_2) rejected with 422
        DocIntelCandidate excl = seedCandidate(draftingOrder, doc, "EAST_2", "East: Road", "Road", "VERBATIM", "UNVERIFIED_DRAFT");
        ResponseStatusException exclEx = assertThrows(ResponseStatusException.class,
                () -> candidateService.confirmCandidate(draftingOrder.getId(), excl.getId(),
                        new ConfirmCandidateRequest(1, 1, "Road"), UserDetailsImpl.build(paUser)));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, exclEx.getStatusCode());

        // Untranslated Indic text rejected until manual English entered
        DocIntelCandidate indic = seedCandidate(draftingOrder, doc, "PROPERTY_ADDRESS", "యజమాని", "", "UNTRANSLATED_FLAGGED", "UNVERIFIED_DRAFT");
        ResponseStatusException indicEx = assertThrows(ResponseStatusException.class,
                () -> candidateService.confirmCandidate(draftingOrder.getId(), indic.getId(),
                        new ConfirmCandidateRequest(1, 1, "యజమాని"), UserDetailsImpl.build(paUser)));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, indicEx.getStatusCode());

        // Stale revision rejected with 409
        DocIntelCandidate addr = seedCandidate(draftingOrder, doc, "PROPERTY_ADDRESS", "Plot 1", "Plot 1", "VERBATIM", "UNVERIFIED_DRAFT");
        ResponseStatusException staleEx = assertThrows(ResponseStatusException.class,
                () -> candidateService.confirmCandidate(draftingOrder.getId(), addr.getId(),
                        new ConfirmCandidateRequest(1, 99, "Plot 1"), UserDetailsImpl.build(paUser)));
        assertEquals(HttpStatus.CONFLICT, staleEx.getStatusCode());
    }

    @Test
    void rejectAndReopenRespectAuthorityAndPreserveOrderInputs() {
        enableFlag();
        DocIntelCandidate c = seedCandidate(draftingOrder, doc, "PROPERTY_ADDRESS", "Plot 7", "Plot 7", "VERBATIM", "UNVERIFIED_DRAFT");

        CandidateActionResponse rej = candidateService.rejectCandidate(
                draftingOrder.getId(), c.getId(), new RejectCandidateRequest(1, "NOT_APPLICABLE"), UserDetailsImpl.build(paUser));
        assertEquals("REJECTED", rej.candidate().status());
        assertTrue(orderInputRepository.findByOrderIdAndFieldKeyIgnoreCase(draftingOrder.getId(), "PROPERTY_ADDRESS").isEmpty());

        // Reopen by PA on REJECTED succeeds
        CandidateActionResponse reop = candidateService.reopenCandidate(
                draftingOrder.getId(), c.getId(), new ReopenCandidateRequest(rej.candidate().version(), "RECHECK"), UserDetailsImpl.build(paUser));
        assertEquals("UNVERIFIED_DRAFT", reop.candidate().status());

        // SPA confirms on SPA_GATE -> PA cannot reopen SPA-confirmed candidate (403)
        DocIntelDocument spaDoc = createDoc(spaGateOrder, spaUser);
        DocIntelCandidate sc = seedCandidate(spaGateOrder, spaDoc, "PROPERTY_ADDRESS", "Plot 9", "Plot 9", "VERBATIM", "UNVERIFIED_DRAFT");
        CandidateActionResponse spaConf = candidateService.confirmCandidate(
                spaGateOrder.getId(), sc.getId(), new ConfirmCandidateRequest(1, 1, "Plot 9"), UserDetailsImpl.build(spaUser));
        assertEquals("VERIFIED", spaConf.candidate().status());

        // PA is blocked on SPA_GATE (AccessDeniedException -> HTTP 403) before reaching reopen
        assertThrows(AccessDeniedException.class,
                () -> candidateService.reopenCandidate(spaGateOrder.getId(), sc.getId(),
                        new ReopenCandidateRequest(spaConf.candidate().version(), "PA_TRY"), UserDetailsImpl.build(paUser)));
        // Value preserved
        assertEquals("Plot 9", orderInputRepository.findByOrderIdAndFieldKeyIgnoreCase(spaGateOrder.getId(), "PROPERTY_ADDRESS").orElseThrow().getFieldValue());
    }

    @Test
    void enforcesRbacCrossOrderIsolationClosedLockAndClientDenialViaHttp() throws Exception {
        enableFlag();
        DocIntelDocument spaDoc = createDoc(spaGateOrder, spaUser);
        DocIntelCandidate spaCand = seedCandidate(spaGateOrder, spaDoc, "PROPERTY_ADDRESS", "Plot X", "Plot X", "VERBATIM", "UNVERIFIED_DRAFT");

        // CLIENT denied via HTTP (403)
        mockMvc.perform(get("/api/v1/orders/" + draftingOrder.getId() + "/intel-candidates")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(clientUser))))
                .andExpect(status().isForbidden());

        // Unassigned PA denied
        assertThrows(AccessDeniedException.class,
                () -> candidateService.listCandidates(draftingOrder.getId(), UserDetailsImpl.build(otherPaUser)));

        // Cross-order candidate confirm blocked
        assertThrows(NoSuchElementException.class,
                () -> candidateService.confirmCandidate(draftingOrder.getId(), spaCand.getId(),
                        new ConfirmCandidateRequest(1, 1, "Plot X"), UserDetailsImpl.build(adminUser)));

        // CLOSED / archivalLocked blocked (423)
        DocIntelDocument clsDoc = createDoc(closedOrder, adminUser);
        DocIntelCandidate clsCand = seedCandidate(closedOrder, clsDoc, "PROPERTY_ADDRESS", "Plot Z", "Plot Z", "VERBATIM", "UNVERIFIED_DRAFT");
        ResponseStatusException lockEx = assertThrows(ResponseStatusException.class,
                () -> candidateService.rejectCandidate(closedOrder.getId(), clsCand.getId(),
                        new RejectCandidateRequest(1, "LOCK_TEST"), UserDetailsImpl.build(adminUser)));
        assertEquals(HttpStatus.LOCKED, lockEx.getStatusCode());
    }

    @Test
    void finalizationGateTruthTable() {
        enableFlag();
        // 1. No OCR rows -> ALLOW
        assertDoesNotThrow(() -> gateService.assertCanFinalize(draftingOrder.getId()));

        // 2. DORMANT job -> ALLOW
        DocIntelJob job = new DocIntelJob();
        job.setOrderId(draftingOrder.getId()); job.setDocumentId(doc.getId()); job.setStatus("DORMANT");
        job = jobRepository.saveAndFlush(job);
        assertDoesNotThrow(() -> gateService.assertCanFinalize(draftingOrder.getId()));

        // 3. FAILED / CANCELLED job (no pending candidates) -> ALLOW
        job.setStatus("FAILED"); jobRepository.saveAndFlush(job);
        assertDoesNotThrow(() -> gateService.assertCanFinalize(draftingOrder.getId()));
        job.setStatus("CANCELLED"); jobRepository.saveAndFlush(job);
        assertDoesNotThrow(() -> gateService.assertCanFinalize(draftingOrder.getId()));

        // 4. QUEUED / PROCESSING job -> BLOCK (409)
        job.setStatus("QUEUED"); jobRepository.saveAndFlush(job);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> gateService.assertCanFinalize(draftingOrder.getId())).getStatusCode());
        job.setStatus("PROCESSING"); jobRepository.saveAndFlush(job);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> gateService.assertCanFinalize(draftingOrder.getId())).getStatusCode());

        // 5. Completed job + UNVERIFIED_DRAFT candidate -> BLOCK (422)
        job.setStatus("COMPLETED"); jobRepository.saveAndFlush(job);
        DocIntelCandidate cand = seedCandidate(draftingOrder, doc, "PROPERTY_ADDRESS", "Plot 1", "Plot 1", "VERBATIM", "UNVERIFIED_DRAFT");
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, assertThrows(ResponseStatusException.class,
                () -> gateService.assertCanFinalize(draftingOrder.getId())).getStatusCode());

        // 6. REJECTED / SUPERSEDED / VERIFIED -> ALLOW
        cand.setStatus("REJECTED"); candidateRepository.saveAndFlush(cand);
        assertDoesNotThrow(() -> gateService.assertCanFinalize(draftingOrder.getId()));
        cand.setStatus("SUPERSEDED"); candidateRepository.saveAndFlush(cand);
        assertDoesNotThrow(() -> gateService.assertCanFinalize(draftingOrder.getId()));
        cand.setStatus("VERIFIED"); candidateRepository.saveAndFlush(cand);
        assertDoesNotThrow(() -> gateService.assertCanFinalize(draftingOrder.getId()));
    }
}

