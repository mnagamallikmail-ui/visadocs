package com.provaluer.service;

import com.provaluer.model.*;
import com.provaluer.repository.*;
import com.provaluer.security.UserDetailsImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public class DocumentIntelligencePhase3D1Test {

    @Autowired private MockMvc mockMvc;
    @Autowired private DocumentWorkspaceService documentWorkspaceService;
    @Autowired private SystemSettingRepository systemSettingRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private OrderDocumentRepository orderDocumentRepository;
    @Autowired private DocIntelDocumentRepository documentRepository;
    @Autowired private DocIntelJobRepository jobRepository;
    @Autowired private DocIntelCandidateRepository candidateRepository;

    private User pa;
    private User spa;
    private User admin;
    private User client;
    private Order spaGateOrder;
    private DocIntelDocument doc;

    @BeforeEach
    void setUp() {
        systemSettingRepository.deleteById(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        pa = createUser("p3d1_pa_" + sid(), UserRole.PA);
        spa = createUser("p3d1_spa_" + sid(), UserRole.SPA);
        admin = createUser("p3d1_adm_" + sid(), UserRole.SUPER_ADMIN);
        client = createUser("p3d1_cli_" + sid(), UserRole.CLIENT);

        spaGateOrder = new Order();
        spaGateOrder.setReportNumber("P3D1-" + sid());
        spaGateOrder.setClientId(client.getId());
        spaGateOrder.setClientName("Client");
        spaGateOrder.setPropertyCategory("LAND_AND_BUILDING");
        spaGateOrder.setPurpose("VALUATION");
        spaGateOrder.setStatus("SPA_GATE");
        spaGateOrder.setPaId(pa.getId());
        spaGateOrder.setTemplateId(58L);
        spaGateOrder = orderRepository.save(spaGateOrder);

        doc = new DocIntelDocument();
        doc.setOrderId(spaGateOrder.getId());
        doc.setFilename("deed.pdf");
        doc.setMimeType("application/pdf");
        doc.setFileExt("pdf");
        doc.setSizeBytes(100L);
        doc.setSha256Hex(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""));
        doc.setStorageRelPath(spaGateOrder.getId() + "/" + UUID.randomUUID() + ".pdf.pvenc");
        doc.setUploadedBy(pa.getId());
        doc.setUploadedRole("PA");
        doc.setStatus("STORED");
        doc = documentRepository.saveAndFlush(doc);
    }

    @AfterEach
    void tearDown() {
        Long oid = spaGateOrder.getId();
        candidateRepository.findByOrderIdOrderByFieldKeyAscCreatedAtAsc(oid).forEach(candidateRepository::delete);
        jobRepository.findByOrderIdOrderByCreatedAtDesc(oid).forEach(jobRepository::delete);
        documentRepository.findByOrderIdOrderByCreatedAtDesc(oid).forEach(documentRepository::delete);
        orderDocumentRepository.findAllByOrderId(oid).forEach(orderDocumentRepository::delete);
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

    private void enableFlag() {
        SystemSetting s = new SystemSetting();
        s.setSettingKey(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        s.setSettingValue(FeatureFlagService.MODE_ENABLED);
        systemSettingRepository.saveAndFlush(s);
    }

    @Test
    void computeDocIntelEnabledDefaultsFalseAndChecksRoleLockAndTemplate() {
        // Flag DISABLED -> false for everyone
        assertFalse(documentWorkspaceService.computeDocIntelEnabled(spaGateOrder, UserDetailsImpl.build(admin), false));
        assertFalse(documentWorkspaceService.computeDocIntelEnabled(spaGateOrder, UserDetailsImpl.build(pa), false));

        enableFlag();
        // Enabled + writable + supported template (58) + staff role -> true
        assertTrue(documentWorkspaceService.computeDocIntelEnabled(spaGateOrder, UserDetailsImpl.build(pa), false));
        assertTrue(documentWorkspaceService.computeDocIntelEnabled(spaGateOrder, UserDetailsImpl.build(spa), false));
        assertTrue(documentWorkspaceService.computeDocIntelEnabled(spaGateOrder, UserDetailsImpl.build(admin), false));

        // Read-only -> false
        assertFalse(documentWorkspaceService.computeDocIntelEnabled(spaGateOrder, UserDetailsImpl.build(pa), true));
        // CLIENT -> false
        assertFalse(documentWorkspaceService.computeDocIntelEnabled(spaGateOrder, UserDetailsImpl.build(client), false));

        // Unsupported template -> false
        spaGateOrder.setTemplateId(999L);
        assertFalse(documentWorkspaceService.computeDocIntelEnabled(spaGateOrder, UserDetailsImpl.build(admin), false));

        // CLOSED / archivalLocked -> false
        spaGateOrder.setTemplateId(58L);
        spaGateOrder.setStatus("CLOSED");
        assertFalse(documentWorkspaceService.computeDocIntelEnabled(spaGateOrder, UserDetailsImpl.build(admin), false));
    }

    @Test
    void downloadDocxBlocksFreshCompileWhenUnresolvedDraftExistsButAllowsStoredHistoricalDocx() throws Exception {
        enableFlag();

        // Seed unresolved UNVERIFIED_DRAFT candidate -> fresh on-demand DOCX MUST return 422
        DocIntelCandidate cand = new DocIntelCandidate();
        cand.setOrderId(spaGateOrder.getId());
        cand.setDocumentId(doc.getId());
        cand.setPageNumber(1);
        cand.setFieldKey("PROPERTY_ADDRESS");
        cand.setOriginalText("Plot 1");
        cand.setOriginalLang("latin");
        cand.setEnglishText("Plot 1");
        cand.setTranslationMode("VERBATIM");
        cand.setStatus("UNVERIFIED_DRAFT");
        cand.setVersion(1);
        candidateRepository.saveAndFlush(cand);

        mockMvc.perform(get("/api/v1/orders/" + spaGateOrder.getId() + "/download-docx")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(admin))))
                .andExpect(status().isUnprocessableEntity());

        // Active PROCESSING job -> fresh on-demand DOCX MUST return 409
        DocIntelJob job = new DocIntelJob();
        job.setOrderId(spaGateOrder.getId());
        job.setDocumentId(doc.getId());
        job.setStatus("PROCESSING");
        jobRepository.saveAndFlush(job);
        mockMvc.perform(get("/api/v1/orders/" + spaGateOrder.getId() + "/download-docx")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(admin))))
                .andExpect(status().isConflict());

        // Stored historical FINAL_DOCX MUST remain downloadable (200) even with active job/unresolved candidate
        OrderDocument historical = new OrderDocument();
        historical.setOrder(spaGateOrder);
        historical.setCategory("FINAL_DOCX");
        historical.setFilename("Report_historical.docx");
        historical.setFileContent(new byte[]{0x50, 0x4B, 0x03, 0x04});
        historical.setUploadedBy(admin);
        orderDocumentRepository.saveAndFlush(historical);

        mockMvc.perform(get("/api/v1/orders/" + spaGateOrder.getId() + "/download-docx")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(admin))))
                .andExpect(status().isOk());
    }
}

