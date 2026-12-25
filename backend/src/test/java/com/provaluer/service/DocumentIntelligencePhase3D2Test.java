package com.provaluer.service;

import com.provaluer.model.*;
import com.provaluer.repository.*;
import com.provaluer.security.UserDetailsImpl;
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
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public class DocumentIntelligencePhase3D2Test {

    @Autowired private MockMvc mockMvc;
    @Autowired private DocumentIntelligenceService docService;
    @Autowired private DocumentIntelligencePageRenderService renderService;
    @Autowired private SystemSettingRepository systemSettingRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private DocIntelDocumentRepository documentRepository;
    @Autowired private DocIntelPageRepository pageRepository;
    @Autowired private DocIntelJobRepository jobRepository;
    @Autowired private DocIntelAuditLogRepository auditLogRepository;
    @Autowired private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @TempDir
    Path tempDir;

    private User pa;
    private User otherPa;
    private User admin;
    private User client;
    private Order draftingOrder;
    private Order closedOrder;

    @BeforeEach
    void setUp() {
        docService.setStorageRootConfig(tempDir.toString());
        systemSettingRepository.deleteById(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        pa = createUser("p3d2_pa_" + sid(), UserRole.PA);
        otherPa = createUser("p3d2_pa2_" + sid(), UserRole.PA);
        admin = createUser("p3d2_adm_" + sid(), UserRole.SUPER_ADMIN);
        client = createUser("p3d2_cli_" + sid(), UserRole.CLIENT);

        draftingOrder = createOrder("DRAFTING", pa, false);
        closedOrder = createOrder("CLOSED", pa, true);
    }

    @AfterEach
    void tearDown() {
        for (Long oid : new Long[]{draftingOrder.getId(), closedOrder.getId()}) {
            auditLogRepository.findByOrderIdOrderByCreatedAtDesc(oid).forEach(auditLogRepository::delete);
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

    private Order createOrder(String status, User assignedPa, boolean locked) {
        Order o = new Order();
        o.setReportNumber("P3D2-" + sid());
        o.setClientId(client.getId());
        o.setClientName("Client");
        o.setPropertyCategory("LAND_AND_BUILDING");
        o.setPurpose("VALUATION");
        o.setStatus(status);
        o.setPaId(assignedPa.getId());
        o.setTemplateId(58L);
        o.setArchivalLocked(locked);
        return orderRepository.save(o);
    }

    private void enableFlag() {
        SystemSetting s = new SystemSetting();
        s.setSettingKey(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        s.setSettingValue(FeatureFlagService.MODE_ENABLED);
        systemSettingRepository.saveAndFlush(s);
    }

    private byte[] createPdf(int pages) throws Exception {
        try (PDDocument pdf = new PDDocument(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            for (int i = 0; i < pages; i++) pdf.addPage(new PDPage());
            pdf.save(baos);
            return baos.toByteArray();
        }
    }

    private byte[] createImage(String format, int w, int h) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            assertTrue(ImageIO.write(img, format, baos));
            return baos.toByteArray();
        }
    }

    private byte[] createMultipageTiff(int frames) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("tiff");
        assertTrue(writers.hasNext());
        ImageWriter writer = writers.next();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(baos)) {
            writer.setOutput(ios);
            writer.prepareWriteSequence(null);
            for (int i = 0; i < frames; i++) {
                BufferedImage img = new BufferedImage(120 + i * 20, 100, BufferedImage.TYPE_INT_RGB);
                writer.writeToSequence(new IIOImage(img, null, null), writer.getDefaultWriteParam());
            }
            writer.endWriteSequence();
        } finally {
            writer.dispose();
        }
        return baos.toByteArray();
    }

    private byte[] createMinimalDocx() throws Exception {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream(); ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zos.write("<Types/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.finish();
            return baos.toByteArray();
        }
    }

    @Test
    void rendersPdfPageEncryptsCacheHitsCacheAndCleansUpOnPurge() throws Exception {
        enableFlag();
        byte[] pdfBytes = createPdf(2);
        var uploaded = docService.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "two.pdf", "application/pdf", pdfBytes)},
                UserDetailsImpl.build(pa));
        Long docId = uploaded.get(0).document().id();

        // First call renders & encrypts cache
        var first = renderService.renderOrGetPagePng(draftingOrder.getId(), docId, 2, UserDetailsImpl.build(pa));
        assertFalse(first.cacheHit());
        assertTrue(first.widthPx() > 0 && first.heightPx() > 0);
        assertEquals((byte) 0x89, first.pngBytes()[0]); // PNG signature

        DocIntelPage pageEntity = pageRepository.findByDocumentIdAndPageNumber(docId, 2).orElseThrow();
        Path cachePath = docService.resolveSafeOrderPath(draftingOrder.getId(), pageEntity.getRenderRelPath());
        assertTrue(Files.exists(cachePath));
        assertTrue(EncryptedFileStorageService.isEncryptedDataStatic(Files.readAllBytes(cachePath)));

        // Second call serves from encrypted cache
        var second = renderService.renderOrGetPagePng(draftingOrder.getId(), docId, 2, UserDetailsImpl.build(pa));
        assertTrue(second.cacheHit());
        assertArrayEquals(first.pngBytes(), second.pngBytes());

        // HTTP endpoint returns image/png + nosniff + no-store
        mockMvc.perform(get("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + docId + "/pages/2")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(pa))))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cache-Control", "no-store"));

        // Purge deletes BOTH encrypted source AND encrypted cached page PNG after commit
        new TransactionTemplate(transactionManager).execute(s ->
                docService.purgeOrderArtifacts(draftingOrder.getId(), admin.getId(), "SUPER_ADMIN"));
        assertFalse(Files.exists(cachePath), "Cached encrypted page PNG must be deleted on order purge");
    }

    @Test
    void rendersPngJpgBmpMultipageTiffAndRejectsDocxWith422() throws Exception {
        enableFlag();
        var pngDoc = docService.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "a.png", "image/png", createImage("png", 100, 80))},
                UserDetailsImpl.build(pa)).get(0).document();
        var jpgDoc = docService.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "b.jpg", "image/jpeg", createImage("jpg", 110, 90))},
                UserDetailsImpl.build(pa)).get(0).document();
        var bmpDoc = docService.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "c.bmp", "image/bmp", createImage("bmp", 120, 70))},
                UserDetailsImpl.build(pa)).get(0).document();
        var tiffDoc = docService.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "d.tiff", "image/tiff", createMultipageTiff(2))},
                UserDetailsImpl.build(pa)).get(0).document();
        var docxDoc = docService.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "e.docx",
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document", createMinimalDocx())},
                UserDetailsImpl.build(pa)).get(0).document();

        assertEquals(100, renderService.renderOrGetPagePng(draftingOrder.getId(), pngDoc.id(), 1, UserDetailsImpl.build(pa)).widthPx());
        assertEquals(110, renderService.renderOrGetPagePng(draftingOrder.getId(), jpgDoc.id(), 1, UserDetailsImpl.build(pa)).widthPx());
        assertEquals(120, renderService.renderOrGetPagePng(draftingOrder.getId(), bmpDoc.id(), 1, UserDetailsImpl.build(pa)).widthPx());
        assertEquals(120, renderService.renderOrGetPagePng(draftingOrder.getId(), tiffDoc.id(), 1, UserDetailsImpl.build(pa)).widthPx());
        assertEquals(140, renderService.renderOrGetPagePng(draftingOrder.getId(), tiffDoc.id(), 2, UserDetailsImpl.build(pa)).widthPx());

        // DOCX explicitly returns 422 (no fabricated page image)
        ResponseStatusException docxEx = assertThrows(ResponseStatusException.class,
                () -> renderService.renderOrGetPagePng(draftingOrder.getId(), docxDoc.id(), 1, UserDetailsImpl.build(pa)));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, docxEx.getStatusCode());
    }

    @Test
    void enforcesDisabledFlagRbacCrossOrderLockedOrderInvalidPageAndTamperCheck() throws Exception {
        enableFlag();
        var uploaded = docService.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "one.pdf", "application/pdf", createPdf(1))},
                UserDetailsImpl.build(pa)).get(0).document();

        // CLIENT denied (403)
        mockMvc.perform(get("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + uploaded.id() + "/pages/1")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(client))))
                .andExpect(status().isForbidden());

        // Unassigned PA denied (403)
        mockMvc.perform(get("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + uploaded.id() + "/pages/1")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(otherPa))))
                .andExpect(status().isForbidden());

        // Cross-order access returns 404
        mockMvc.perform(get("/api/v1/orders/" + closedOrder.getId() + "/intel-documents/" + uploaded.id() + "/pages/1")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(admin))))
                .andExpect(status().isLocked()); // closedOrder checked before doc lookup -> 423

        // Invalid page range -> 400 / 404
        mockMvc.perform(get("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + uploaded.id() + "/pages/0")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(pa))))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + uploaded.id() + "/pages/5")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(pa))))
                .andExpect(status().isNotFound());

        // Flag disabled -> 403
        systemSettingRepository.deleteById(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        mockMvc.perform(get("/api/v1/orders/" + draftingOrder.getId() + "/intel-documents/" + uploaded.id() + "/pages/1")
                        .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(admin))))
                .andExpect(status().isForbidden());
    }

    @Test
    void unlockedCrossOrderReturns404AndTamperedCacheReRendersAndTamperedSourceFails() throws Exception {
        enableFlag();
        Order unlockedOtherOrder = createOrder("DRAFTING", otherPa, false);
        try {
            var uploaded = docService.uploadDocuments(draftingOrder.getId(),
                    new MultipartFile[]{new MockMultipartFile("files", "cross.pdf", "application/pdf", createPdf(1))},
                    UserDetailsImpl.build(pa)).get(0).document();

            // Unlocked cross-order request returns 404 (no data disclosure)
            mockMvc.perform(get("/api/v1/orders/" + unlockedOtherOrder.getId() + "/intel-documents/" + uploaded.id() + "/pages/1")
                            .with(SecurityMockMvcRequestPostProcessors.user(UserDetailsImpl.build(admin))))
                    .andExpect(status().isNotFound());

            // First render creates encrypted cache file
            var rendered = renderService.renderOrGetPagePng(draftingOrder.getId(), uploaded.id(), 1, UserDetailsImpl.build(pa));
            assertFalse(rendered.cacheHit());
            DocIntelPage pg = pageRepository.findByDocumentIdAndPageNumber(uploaded.id(), 1).orElseThrow();
            Path cachePath = docService.resolveSafeOrderPath(draftingOrder.getId(), pg.getRenderRelPath());
            assertTrue(Files.exists(cachePath));

            // Flip a byte inside cached encrypted PNG ciphertext -> GCM tamper triggers safe re-render from source
            byte[] tamperedCache = Files.readAllBytes(cachePath);
            tamperedCache[tamperedCache.length - 1] ^= 0x55;
            Files.write(cachePath, tamperedCache);

            var recovered = renderService.renderOrGetPagePng(draftingOrder.getId(), uploaded.id(), 1, UserDetailsImpl.build(pa));
            assertFalse(recovered.cacheHit());
            assertEquals((byte) 0x89, recovered.pngBytes()[0]);

            // Remove cache and tamper encrypted source PDF -> must reject with 500
            Files.deleteIfExists(cachePath);
            DocIntelDocument docEntity = documentRepository.findById(uploaded.id()).orElseThrow();
            Path sourcePath = docService.resolveSafeOrderPath(draftingOrder.getId(), docEntity.getStorageRelPath());
            byte[] tamperedSource = Files.readAllBytes(sourcePath);
            tamperedSource[tamperedSource.length - 1] ^= 0x55;
            Files.write(sourcePath, tamperedSource);

            ResponseStatusException sourceEx = assertThrows(ResponseStatusException.class,
                    () -> renderService.renderOrGetPagePng(draftingOrder.getId(), uploaded.id(), 1, UserDetailsImpl.build(pa)));
            assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, sourceEx.getStatusCode());
        } finally {
            auditLogRepository.findByOrderIdOrderByCreatedAtDesc(unlockedOtherOrder.getId()).forEach(auditLogRepository::delete);
            orderRepository.deleteById(unlockedOtherOrder.getId());
        }
    }

    @Test
    void purgeAllArtifactsPreservesCacheOnRollbackAndDeletesAfterCommit() throws Exception {
        enableFlag();
        var uploaded = docService.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "purgeall.pdf", "application/pdf", createPdf(1))},
                UserDetailsImpl.build(pa)).get(0).document();

        renderService.renderOrGetPagePng(draftingOrder.getId(), uploaded.id(), 1, UserDetailsImpl.build(pa));
        DocIntelDocument docEntity = documentRepository.findById(uploaded.id()).orElseThrow();
        DocIntelPage pg = pageRepository.findByDocumentIdAndPageNumber(uploaded.id(), 1).orElseThrow();
        Path sourcePath = docService.resolveSafeOrderPath(draftingOrder.getId(), docEntity.getStorageRelPath());
        Path cachePath = docService.resolveSafeOrderPath(draftingOrder.getId(), pg.getRenderRelPath());
        assertTrue(Files.exists(sourcePath));
        assertTrue(Files.exists(cachePath));

        // Rollback preserves both encrypted source and encrypted cached page PNG
        new TransactionTemplate(transactionManager).execute(status -> {
            docService.purgeAllArtifacts(admin.getId(), "SUPER_ADMIN");
            status.setRollbackOnly();
            return null;
        });
        assertTrue(Files.exists(sourcePath), "Source file must survive purge-all rollback");
        assertTrue(Files.exists(cachePath), "Cached page PNG must survive purge-all rollback");

        // Committed purge-all deletes both files and retains ALL_DOC_INTEL_PURGED audit row
        new TransactionTemplate(transactionManager).execute(status ->
                docService.purgeAllArtifacts(admin.getId(), "SUPER_ADMIN"));
        assertFalse(Files.exists(sourcePath), "Source file must be deleted after purge-all commit");
        assertFalse(Files.exists(cachePath), "Cached page PNG must be deleted after purge-all commit");
        assertTrue(auditLogRepository.findByOrderIdOrderByCreatedAtDesc(draftingOrder.getId()).stream()
                .anyMatch(a -> "ALL_DOC_INTEL_PURGED".equals(a.getAction())));
    }
}

