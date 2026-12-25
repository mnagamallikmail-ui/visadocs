package com.provaluer.service;

import com.provaluer.dto.DocIntelDtos;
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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
public class DocumentIntelligencePhase1Test {

    @Autowired private DocumentIntelligenceService service;
    @Autowired private FeatureFlagService featureFlagService;
    @Autowired private SystemSettingRepository systemSettingRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private DocIntelDocumentRepository documentRepository;
    @Autowired private DocIntelJobRepository jobRepository;
    @Autowired private DocIntelAuditLogRepository auditLogRepository;
    @Autowired private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @TempDir
    Path tempDir;

    private User paUser;
    private User otherPaUser;
    private User spaUser;
    private User adminUser;
    private Order draftingOrder;
    private Order spaGateOrder;
    private Order closedOrder;

    @BeforeEach
    void setUp() {
        service.setStorageRootConfig(tempDir.toString());
        systemSettingRepository.deleteById(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        systemSettingRepository.deleteById(FeatureFlagService.DOC_INTEL_PILOT_USERS_KEY);

        paUser = saveUser("di_pa1", "di_pa1@test.local", UserRole.PA);
        otherPaUser = saveUser("di_pa2", "di_pa2@test.local", UserRole.PA);
        spaUser = saveUser("di_spa1", "di_spa1@test.local", UserRole.SPA);
        adminUser = saveUser("di_admin1", "di_admin1@test.local", UserRole.SUPER_ADMIN);

        draftingOrder = saveOrder("DI-DRF-001", "DRAFTING", paUser.getId(), false);
        spaGateOrder = saveOrder("DI-SPA-001", "SPA_GATE", paUser.getId(), false);
        closedOrder = saveOrder("DI-CLS-001", "CLOSED", paUser.getId(), true);
    }

    @AfterEach
    void tearDown() {
        auditLogRepository.deleteAll();
        jobRepository.deleteAll();
        documentRepository.deleteAll();
        orderRepository.deleteAll();
        systemSettingRepository.deleteById(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        systemSettingRepository.deleteById(FeatureFlagService.DOC_INTEL_PILOT_USERS_KEY);
    }

    private User saveUser(String username, String email, UserRole role) {
        return userRepository.findByUsernameIgnoreCase(username).orElseGet(() -> {
            User u = new User();
            u.setUsername(username);
            u.setEmail(email);
            u.setPassword("encoded");
            u.setRole(role);
            u.setFullName(username);
            return userRepository.save(u);
        });
    }

    private Order saveOrder(String reportNo, String status, Long paId, boolean archivalLocked) {
        Order o = new Order();
        o.setReportNumber(reportNo);
        o.setClientId(adminUser.getId());
        o.setClientName("Test Client");
        o.setPropertyCategory("LAND_AND_BUILDING");
        o.setPurpose("VALUATION");
        o.setStatus(status);
        o.setPaId(paId);
        o.setArchivalLocked(archivalLocked);
        return orderRepository.save(o);
    }

    private UserDetailsImpl principal(User u) {
        return new UserDetailsImpl(
                u.getId(), u.getUsername(), u.getEmail(), "pw",
                Collections.singletonList(new SimpleGrantedAuthority("ROLE_" + u.getRole().name())),
                false, false
        );
    }

    private void enableFlag(String mode) {
        SystemSetting s = new SystemSetting();
        s.setSettingKey(FeatureFlagService.FLAG_DOCUMENT_INTELLIGENCE);
        s.setSettingValue(mode);
        systemSettingRepository.saveAndFlush(s);
    }

    private byte[] createPdf(int pages) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            for (int i = 0; i < pages; i++) {
                doc.addPage(new PDPage());
            }
            doc.save(baos);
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

    @Test
    void featureFlagDefaultsToDisabledAndFailsClosedOnInvalidValue() {
        assertEquals(FeatureFlagService.MODE_DISABLED, featureFlagService.getDocIntelFlagValue());
        assertFalse(featureFlagService.isDocIntelEnabled(principal(adminUser)));
        assertFalse(featureFlagService.isDocIntelEnabled(principal(paUser)));

        enableFlag("UNKNOWN_GARBAGE_MODE");
        assertEquals(FeatureFlagService.MODE_DISABLED, featureFlagService.getDocIntelFlagValue());
        assertFalse(featureFlagService.isDocIntelEnabled(principal(adminUser)));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.listDocuments(draftingOrder.getId(), principal(adminUser)));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
    }

    @Test
    void uploadEncryptsOnDiskCreatesDormantJobAndRoundTripsCleanly() throws Exception {
        enableFlag(FeatureFlagService.MODE_ENABLED);
        byte[] pdfBytes = createPdf(2);
        MultipartFile file = new MockMultipartFile("files", "sale_deed.pdf", "application/pdf", pdfBytes);

        List<DocIntelDtos.UploadResponse> res = service.uploadDocuments(
                draftingOrder.getId(), new MultipartFile[]{file}, principal(paUser));
        assertEquals(1, res.size());
        assertFalse(res.get(0).duplicate());
        DocIntelDtos.DocumentSummary summary = res.get(0).document();
        assertEquals(2, summary.pageCount());
        assertFalse(summary.pageCountDeferred());
        assertEquals("DORMANT", summary.jobStatus());
        assertTrue(summary.encrypted());

        DocIntelDocument entity = documentRepository.findById(summary.id()).orElseThrow();
        Path stored = service.resolveSafeOrderPath(draftingOrder.getId(), entity.getStorageRelPath());
        assertTrue(Files.exists(stored));
        byte[] rawOnDisk = Files.readAllBytes(stored);
        assertTrue(EncryptedFileStorageService.isEncryptedDataStatic(rawOnDisk));

        DocIntelDtos.DecryptedSourceFile downloaded = service.retrieveDecryptedDocument(
                draftingOrder.getId(), summary.id(), principal(paUser));
        assertArrayEquals(pdfBytes, downloaded.content());
        assertFalse(auditLogRepository.findByOrderIdOrderByCreatedAtDesc(draftingOrder.getId()).isEmpty());
    }

    private byte[] createMinimalDocx(boolean includeContentTypes, String extraEntryName) throws Exception {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             ZipOutputStream zos = new ZipOutputStream(baos)) {
            if (includeContentTypes) {
                zos.putNextEntry(new ZipEntry("[Content_Types].xml"));
                zos.write("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"></Types>"
                        .getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            if (extraEntryName != null) {
                zos.putNextEntry(new ZipEntry(extraEntryName));
                zos.write("payload".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            zos.finish();
            return baos.toByteArray();
        }
    }

    @Test
    void supportsBmpPngJpgTiffAndDefersDocxPageCount() throws Exception {
        enableFlag(FeatureFlagService.MODE_ENABLED);
        byte[] png = createImage("png", 100, 100);
        byte[] jpg = createImage("jpg", 100, 100);
        byte[] bmp = createImage("bmp", 100, 100);
        byte[] tiff = createImage("tiff", 100, 100);
        byte[] docx = createMinimalDocx(true, "word/document.xml");

        MultipartFile[] files = new MultipartFile[]{
                new MockMultipartFile("files", "a.png", "image/png", png),
                new MockMultipartFile("files", "b.jpg", "image/jpeg", jpg),
                new MockMultipartFile("files", "c.bmp", "image/bmp", bmp),
                new MockMultipartFile("files", "d.tif", "image/tiff", tiff),
                new MockMultipartFile("files", "e.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", docx)
        };

        List<DocIntelDtos.UploadResponse> res = service.uploadDocuments(draftingOrder.getId(), files, principal(paUser));
        assertEquals(5, res.size());
        assertTrue(res.get(4).document().pageCountDeferred());
        assertNull(res.get(4).document().pageCount());
    }

    @Test
    void rejectsFakeDocxWithoutContentTypesAndUnsafeZipEntry() throws Exception {
        enableFlag(FeatureFlagService.MODE_ENABLED);
        byte[] fakeDocx = createMinimalDocx(false, "hello.txt");
        ResponseStatusException ex1 = assertThrows(ResponseStatusException.class, () -> service.uploadDocuments(
                draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "fake.docx",
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document", fakeDocx)},
                principal(paUser)));
        assertEquals(HttpStatus.BAD_REQUEST, ex1.getStatusCode());

        byte[] traversalDocx = createMinimalDocx(true, "../evil.xml");
        ResponseStatusException ex2 = assertThrows(ResponseStatusException.class, () -> service.uploadDocuments(
                draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "trav.docx",
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document", traversalDocx)},
                principal(paUser)));
        assertEquals(HttpStatus.BAD_REQUEST, ex2.getStatusCode());
    }

    @Test
    void rejectsTamperedEnvelopeAndMissingEncryptionOnDownload() throws Exception {
        enableFlag(FeatureFlagService.MODE_ENABLED);
        byte[] pdfBytes = createPdf(1);
        var uploaded = service.uploadDocuments(
                draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "tamper.pdf", "application/pdf", pdfBytes)},
                principal(paUser));
        DocIntelDocument entity = documentRepository.findById(uploaded.get(0).document().id()).orElseThrow();
        Path stored = service.resolveSafeOrderPath(draftingOrder.getId(), entity.getStorageRelPath());

        // Replace encrypted content with tampered plaintext -> must NOT return plaintext
        Files.write(stored, "%PDF-1.4\nplaintext-tamper".getBytes(StandardCharsets.UTF_8));
        ResponseStatusException plainEx = assertThrows(ResponseStatusException.class,
                () -> service.retrieveDecryptedDocument(draftingOrder.getId(), entity.getId(), principal(paUser)));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, plainEx.getStatusCode());

        // Write corrupted PVENC1 ciphertext -> GCM tag check fails -> must return 500
        byte[] fakeEnvelope = new byte[40];
        System.arraycopy(EncryptedFileStorageService.MAGIC_HEADER, 0, fakeEnvelope, 0, EncryptedFileStorageService.MAGIC_HEADER.length);
        fakeEnvelope[7] = 0x01;
        Files.write(stored, fakeEnvelope);
        ResponseStatusException gcmEx = assertThrows(ResponseStatusException.class,
                () -> service.retrieveDecryptedDocument(draftingOrder.getId(), entity.getId(), principal(paUser)));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, gcmEx.getStatusCode());
    }

    @Test
    void enforces30MbRequestLimitAndBlocksClientRoleAndNullPrincipal() throws Exception {
        enableFlag(FeatureFlagService.MODE_ENABLED);
        byte[] sixteenMb = new byte[16 * 1024 * 1024];
        sixteenMb[0] = '%'; sixteenMb[1] = 'P'; sixteenMb[2] = 'D'; sixteenMb[3] = 'F';
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () -> service.uploadDocuments(
                draftingOrder.getId(),
                new MultipartFile[]{
                        new MockMultipartFile("files", "p1.pdf", "application/pdf", sixteenMb),
                        new MockMultipartFile("files", "p2.pdf", "application/pdf", sixteenMb)
                },
                principal(paUser)));
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, ex.getStatusCode());

        // Null principal fails closed
        assertThrows(ResponseStatusException.class,
                () -> service.listDocuments(draftingOrder.getId(), null));

        // Client role blocked even if flag is enabled
        User clientUser = saveUser("di_client1", "di_client1@test.local", UserRole.CLIENT);
        assertThrows(AccessDeniedException.class,
                () -> service.listDocuments(draftingOrder.getId(), principal(clientUser)));
    }

    @Test
    void rejectsDisguisedExecutableMagicMismatchMalformedAndOverPagePdf() throws Exception {
        enableFlag(FeatureFlagService.MODE_ENABLED);

        byte[] pe = new byte[]{'M', 'Z', 0x50, 0x00, 0x01, 0x02};
        assertThrows(ResponseStatusException.class, () -> service.uploadDocuments(
                draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "bad.pdf", "application/pdf", pe)},
                principal(paUser)));

        byte[] badPdf = "%PDF-1.4\nnot-a-valid-pdf".getBytes(StandardCharsets.UTF_8);
        assertThrows(ResponseStatusException.class, () -> service.uploadDocuments(
                draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "corrupt.pdf", "application/pdf", badPdf)},
                principal(paUser)));

        byte[] tooManyPages = createPdf(41);
        ResponseStatusException pageEx = assertThrows(ResponseStatusException.class, () -> service.uploadDocuments(
                draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "big.pdf", "application/pdf", tooManyPages)},
                principal(paUser)));
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, pageEx.getStatusCode());

        assertThrows(ResponseStatusException.class, () -> service.uploadDocuments(
                draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "archive.zip", "application/zip", new byte[]{0x50, 0x4B, 0x03, 0x04})},
                principal(paUser)));
    }

    @Test
    void rejectsOversizedFileAndDeduplicatesIdenticalUpload() throws Exception {
        enableFlag(FeatureFlagService.MODE_ENABLED);
        byte[] huge = new byte[(int) DocumentIntelligenceService.MAX_FILE_BYTES + 1];
        huge[0] = '%'; huge[1] = 'P'; huge[2] = 'D'; huge[3] = 'F';
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () -> service.uploadDocuments(
                draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "huge.pdf", "application/pdf", huge)},
                principal(paUser)));
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, ex.getStatusCode());

        byte[] pdf = createPdf(1);
        MultipartFile f = new MockMultipartFile("files", "dup.pdf", "application/pdf", pdf);
        var first = service.uploadDocuments(draftingOrder.getId(), new MultipartFile[]{f}, principal(paUser));
        var second = service.uploadDocuments(draftingOrder.getId(), new MultipartFile[]{f}, principal(paUser));
        assertFalse(first.get(0).duplicate());
        assertTrue(second.get(0).duplicate());
        assertEquals(first.get(0).document().id(), second.get(0).document().id());
        assertEquals(1, documentRepository.countByOrderId(draftingOrder.getId()));
    }

    @Test
    void enforcesRbacOrderStateIsolationClosedLockAndPathTraversal() throws Exception {
        enableFlag(FeatureFlagService.MODE_ENABLED);
        byte[] pdf = createPdf(1);
        MultipartFile f = new MockMultipartFile("files", "src.pdf", "application/pdf", pdf);

        // Unassigned PA blocked
        assertThrows(AccessDeniedException.class,
                () -> service.uploadDocuments(draftingOrder.getId(), new MultipartFile[]{f}, principal(otherPaUser)));
        // SPA cannot upload during PA DRAFTING
        assertThrows(AccessDeniedException.class,
                () -> service.uploadDocuments(draftingOrder.getId(), new MultipartFile[]{f}, principal(spaUser)));
        // PA cannot upload during SPA_GATE
        assertThrows(AccessDeniedException.class,
                () -> service.uploadDocuments(spaGateOrder.getId(), new MultipartFile[]{f}, principal(paUser)));
        // SPA CAN upload during SPA_GATE
        var spaUpload = service.uploadDocuments(spaGateOrder.getId(), new MultipartFile[]{f}, principal(spaUser));
        Long spaDocId = spaUpload.get(0).document().id();

        // Cross-order retrieval blocked
        assertThrows(NoSuchElementException.class,
                () -> service.getDocumentMetadata(draftingOrder.getId(), spaDocId, principal(adminUser)));
        assertThrows(NoSuchElementException.class,
                () -> service.retrieveDecryptedDocument(draftingOrder.getId(), spaDocId, principal(adminUser)));

        // CLOSED/archivalLocked blocked with 423
        ResponseStatusException lockEx = assertThrows(ResponseStatusException.class,
                () -> service.uploadDocuments(closedOrder.getId(), new MultipartFile[]{f}, principal(adminUser)));
        assertEquals(HttpStatus.LOCKED, lockEx.getStatusCode());

        // Path traversal blocked
        assertThrows(ResponseStatusException.class, () -> service.resolveSafeOrderPath(draftingOrder.getId(), "../other/file.pdf"));
        assertThrows(ResponseStatusException.class, () -> service.resolveSafeOrderPath(draftingOrder.getId(), "99999/file.pdf"));
        assertThrows(ResponseStatusException.class, () -> service.resolveSafeOrderPath(draftingOrder.getId(), draftingOrder.getId() + "/..\\secret.pdf"));
    }

    @Test
    void cleansUpPartialEncryptedFileOnMidWriteIoExceptionAndRollback() throws Exception {
        // Build isolated service with Mockito-mocked storage throwing IOException after creating a partial file
        FeatureFlagService ff = mock(FeatureFlagService.class);
        DocumentWorkspaceService dws = mock(DocumentWorkspaceService.class);
        EncryptedFileStorageService storage = mock(EncryptedFileStorageService.class);
        OrderRepository oRepo = mock(OrderRepository.class);
        DocIntelDocumentRepository dRepo = mock(DocIntelDocumentRepository.class);
        DocIntelJobRepository jRepo = mock(DocIntelJobRepository.class);
        DocIntelAuditLogRepository aRepo = mock(DocIntelAuditLogRepository.class);
        DocIntelPageRepository pRepo = mock(DocIntelPageRepository.class);
        org.springframework.transaction.PlatformTransactionManager txMgr =
                new org.springframework.transaction.support.AbstractPlatformTransactionManager() {
                    @Override protected Object doGetTransaction() { return new Object(); }
                    @Override protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) {}
                    @Override protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {}
                    @Override protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status) {}
                };

        DocumentIntelligenceService isolated = new DocumentIntelligenceService(ff, dws, storage, oRepo, dRepo, jRepo, aRepo, pRepo, txMgr);
        isolated.setStorageRootConfig(tempDir.toString());

        Order o = new Order();
        o.setId(777L);
        o.setStatus("DRAFTING");
        UserDetailsImpl user = principal(paUser);
        when(ff.isDocIntelEnabled(user)).thenReturn(true);
        when(oRepo.findById(777L)).thenReturn(Optional.of(o));
        when(oRepo.findByIdForUpdate(777L)).thenReturn(Optional.of(o));
        when(dRepo.findByOrderIdAndSha256Hex(eq(777L), anyString())).thenReturn(Optional.empty());
        when(dRepo.countByOrderId(777L)).thenReturn(0L);
        when(dRepo.sumSizeBytesByOrderId(777L)).thenReturn(0L);

        // Simulate partial write + mid-write IOException
        doAnswer(inv -> {
            Path target = inv.getArgument(1, Path.class);
            Files.createDirectories(target.getParent());
            Files.write(target, new byte[]{1, 2, 3, 4});
            throw new IOException("simulated disk full mid-write");
        }).when(storage).storeEncrypted(any(InputStream.class), any(Path.class));

        byte[] pdf = createPdf(1);
        MultipartFile f = new MockMultipartFile("files", "midwrite.pdf", "application/pdf", pdf);
        ResponseStatusException ioEx = assertThrows(ResponseStatusException.class,
                () -> isolated.uploadDocuments(777L, new MultipartFile[]{f}, user));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, ioEx.getStatusCode());

        // Verify partial file was deleted cleanly
        Path orderDir = tempDir.resolve("777");
        if (Files.exists(orderDir)) {
            try (Stream<Path> files = Files.list(orderDir)) {
                assertEquals(0, files.count(), "Expected zero orphan/partial files after mid-write IOException");
            }
        }
        verify(dRepo, never()).saveAndFlush(any());
        verify(jRepo, never()).save(any());

        // Now simulate DB write failure AFTER successful encrypted file write
        reset(storage);
        when(dRepo.saveAndFlush(any())).thenThrow(new RuntimeException("simulated DB failure"));
        doAnswer(inv -> {
            Path target = inv.getArgument(1, Path.class);
            Files.createDirectories(target.getParent());
            Files.write(target, new byte[]{9, 9, 9, 9});
            return target;
        }).when(storage).storeEncrypted(any(InputStream.class), any(Path.class));

        ResponseStatusException dbEx = assertThrows(ResponseStatusException.class,
                () -> isolated.uploadDocuments(777L, new MultipartFile[]{f}, user));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, dbEx.getStatusCode());

        if (Files.exists(orderDir)) {
            try (Stream<Path> files = Files.list(orderDir)) {
                assertEquals(0, files.count(), "Expected zero orphan files after DB rollback/failure");
            }
        }
    }

    @Test
    void blocksOrderDirectorySymlinkEscapeAndPreservesCommittedRecordsOnFailedBatch() throws Exception {
        enableFlag(FeatureFlagService.MODE_ENABLED);
        byte[] pdf = createPdf(1);
        MultipartFile good = new MockMultipartFile("files", "good.pdf", "application/pdf", pdf);

        // Commit one valid document first
        var initial = service.uploadDocuments(draftingOrder.getId(), new MultipartFile[]{good}, principal(paUser));
        Long docId = initial.get(0).document().id();
        DocIntelDocument entity = documentRepository.findById(docId).orElseThrow();
        Path storedFile = service.resolveSafeOrderPath(draftingOrder.getId(), entity.getStorageRelPath());
        assertTrue(Files.exists(storedFile));

        // Attempt a batch containing one valid file and one invalid file -> entire batch rejected, existing record & file preserved
        MultipartFile bad = new MockMultipartFile("files", "bad.pdf", "application/pdf", "not-a-pdf".getBytes(StandardCharsets.UTF_8));
        assertThrows(ResponseStatusException.class,
                () -> service.uploadDocuments(draftingOrder.getId(), new MultipartFile[]{good, bad}, principal(paUser)));
        assertTrue(documentRepository.findById(docId).isPresent());
        assertTrue(Files.exists(storedFile));

        // Symlink confinement check on orderDir (skipped gracefully only if OS denies symlink creation)
        Path outsideDir = Files.createTempDirectory("pv_symlink_outside");
        Path symlinkOrderDir = tempDir.resolve("888888");
        boolean symlinkCreated = false;
        try {
            Files.createSymbolicLink(symlinkOrderDir, outsideDir);
            symlinkCreated = true;
        } catch (UnsupportedOperationException | SecurityException | IOException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "OS denied symlink creation: " + e.getMessage());
        }
        try {
            if (symlinkCreated) {
                assertThrows(ResponseStatusException.class,
                        () -> service.resolveSafeOrderPath(888888L, "888888/new-upload.pdf.pvenc"));
            }
        } finally {
            Files.deleteIfExists(symlinkOrderDir);
            Files.deleteIfExists(outsideDir);
        }

        // Symlinked target file escape inside real orderDir
        Path outsideFile = Files.createTempFile("pv_symlink_target", ".pvenc");
        Path realOrderDir = tempDir.resolve(String.valueOf(draftingOrder.getId()));
        Files.createDirectories(realOrderDir);
        Path symlinkTarget = realOrderDir.resolve("evil-link.pdf.pvenc");
        try {
            Files.createSymbolicLink(symlinkTarget, outsideFile);
            assertThrows(ResponseStatusException.class,
                    () -> service.resolveSafeOrderPath(draftingOrder.getId(), draftingOrder.getId() + "/evil-link.pdf.pvenc"));
        } finally {
            Files.deleteIfExists(symlinkTarget);
            Files.deleteIfExists(outsideFile);
        }
    }

    @Test
    void purgeOrderArtifactsPreservesAuditOnCommitAndPreservesFilesOnRollback() throws Exception {
        enableFlag(FeatureFlagService.MODE_ENABLED);
        byte[] pdf = createPdf(1);
        var uploaded = service.uploadDocuments(draftingOrder.getId(),
                new MultipartFile[]{new MockMultipartFile("files", "purge_me.pdf", "application/pdf", pdf)},
                principal(paUser));
        Long docId = uploaded.get(0).document().id();
        DocIntelDocument entity = documentRepository.findById(docId).orElseThrow();
        Path storedFile = service.resolveSafeOrderPath(draftingOrder.getId(), entity.getStorageRelPath());
        assertTrue(Files.exists(storedFile));

        // 1. Forced rollback MUST keep both DB row and encrypted .pvenc file intact
        var txTemplate = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        assertThrows(IllegalStateException.class, () -> txTemplate.execute(status -> {
            service.purgeOrderArtifacts(draftingOrder.getId(), adminUser.getId(), "SUPER_ADMIN");
            assertTrue(Files.exists(storedFile), "File must NOT be deleted before commit");
            throw new IllegalStateException("forced rollback");
        }));
        assertTrue(documentRepository.findById(docId).isPresent(), "DB row must survive rollback");
        assertTrue(Files.exists(storedFile), "Encrypted file must survive rollback");

        // 2. Successful commit removes doc row + deletes .pvenc file AFTER commit + keeps immutable audit logs
        Integer purged = txTemplate.execute(status -> {
            int count = service.purgeOrderArtifacts(draftingOrder.getId(), adminUser.getId(), "SUPER_ADMIN");
            assertTrue(Files.exists(storedFile), "File must NOT be deleted until afterCommit");
            return count;
        });
        assertEquals(1, purged);
        assertTrue(documentRepository.findById(docId).isEmpty());
        assertFalse(Files.exists(storedFile), "Encrypted file must be deleted after commit");
        var logs = auditLogRepository.findByOrderIdOrderByCreatedAtDesc(draftingOrder.getId());
        assertTrue(logs.stream().anyMatch(l -> "DOCUMENT_UPLOADED".equals(l.getAction())));
        assertTrue(logs.stream().anyMatch(l -> "ORDER_DOC_INTEL_PURGED".equals(l.getAction())));
    }

    @Test
    void concurrentPurgeDuringUploadDeletesOrphanFileAndReturnsNotFound() throws Exception {
        FeatureFlagService ff = mock(FeatureFlagService.class);
        DocumentWorkspaceService dws = mock(DocumentWorkspaceService.class);
        EncryptedFileStorageService storage = mock(EncryptedFileStorageService.class);
        OrderRepository oRepo = mock(OrderRepository.class);
        DocIntelDocumentRepository dRepo = mock(DocIntelDocumentRepository.class);
        DocIntelJobRepository jRepo = mock(DocIntelJobRepository.class);
        DocIntelAuditLogRepository aRepo = mock(DocIntelAuditLogRepository.class);
        DocIntelPageRepository pRepo = mock(DocIntelPageRepository.class);
        org.springframework.transaction.PlatformTransactionManager txMgr =
                new org.springframework.transaction.support.AbstractPlatformTransactionManager() {
                    @Override protected Object doGetTransaction() { return new Object(); }
                    @Override protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) {}
                    @Override protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {}
                    @Override protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status) {}
                };

        DocumentIntelligenceService isolated = new DocumentIntelligenceService(ff, dws, storage, oRepo, dRepo, jRepo, aRepo, pRepo, txMgr);
        isolated.setStorageRootConfig(tempDir.toString());

        Order o = new Order();
        o.setId(999L);
        o.setStatus("DRAFTING");
        UserDetailsImpl user = principal(paUser);
        when(ff.isDocIntelEnabled(user)).thenReturn(true);
        when(oRepo.findById(999L)).thenReturn(Optional.of(o));
        // Simulate concurrent purge removing order before upload enters REQUIRES_NEW lock
        when(oRepo.findByIdForUpdate(999L)).thenReturn(Optional.empty());
        when(dRepo.findByOrderIdAndSha256Hex(eq(999L), anyString())).thenReturn(Optional.empty());
        doAnswer(inv -> {
            Path target = inv.getArgument(1, Path.class);
            Files.createDirectories(target.getParent());
            Files.write(target, new byte[]{1, 2, 3, 4});
            return target;
        }).when(storage).storeEncrypted(any(InputStream.class), any(Path.class));

        MultipartFile f = new MockMultipartFile("files", "race.pdf", "application/pdf", createPdf(1));
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> isolated.uploadDocuments(999L, new MultipartFile[]{f}, user));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());

        Path orderDir = tempDir.resolve("999");
        if (Files.exists(orderDir)) {
            try (Stream<Path> files = Files.list(orderDir)) {
                assertEquals(0, files.count(), "Upload must clean up its own file when order was concurrently purged");
            }
        }
    }
}

