package com.provaluer.service;

import com.provaluer.dto.DocIntelDtos;
import com.provaluer.model.DocIntelAuditLog;
import com.provaluer.model.DocIntelDocument;
import com.provaluer.model.DocIntelJob;
import com.provaluer.model.Order;
import com.provaluer.repository.DocIntelAuditLogRepository;
import com.provaluer.repository.DocIntelDocumentRepository;
import com.provaluer.repository.DocIntelJobRepository;
import com.provaluer.repository.OrderRepository;
import com.provaluer.security.UserDetailsImpl;
import com.provaluer.util.AuthorityGovernance;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Phase 1 Backend Foundation for Multilingual Document Intelligence.
 * Handles feature-flag gating, strict magic-byte/size/page/dimension validation,
 * AES-256-GCM encrypted filesystem storage, deduplication, and RBAC-protected retrieval.
 *
 * Does NOT perform OCR, translation, field mapping, candidate confirmation, or finalization gating.
 */
@Service
public class DocumentIntelligenceService {

    private static final Logger log = LoggerFactory.getLogger(DocumentIntelligenceService.class);

    public static final long MAX_FILE_BYTES = 20L * 1024 * 1024; // 20 MB provisional
    public static final long MAX_REQUEST_BYTES = 30L * 1024 * 1024; // 30 MB provisional (matches Nginx)
    public static final int MAX_PAGES = 40; // 40 pages provisional
    public static final int MAX_IMAGE_DIMENSION_PX = 6000;
    public static final long MAX_DOCS_PER_ORDER = 50L;
    public static final long MAX_ORDER_STORAGE_BYTES = 100L * 1024 * 1024; // 100 MB per order
    public static final int MAX_DOCX_ZIP_ENTRIES = 500;
    public static final long MAX_DOCX_UNCOMPRESSED_BYTES = 100L * 1024 * 1024; // 100 MB anti-zip-bomb ceiling

    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            "pdf", "doc", "docx", "jpg", "jpeg", "png", "bmp", "tif", "tiff"
    );

    private static final Map<String, String> EXT_TO_MIME = Map.of(
            "pdf", "application/pdf",
            "doc", "application/msword",
            "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "jpg", "image/jpeg",
            "jpeg", "image/jpeg",
            "png", "image/png",
            "bmp", "image/bmp",
            "tif", "image/tiff",
            "tiff", "image/tiff"
    );

    private final FeatureFlagService featureFlagService;
    private final DocumentWorkspaceService documentWorkspaceService;
    private final EncryptedFileStorageService encryptedFileStorageService;
    private final OrderRepository orderRepository;
    private final DocIntelDocumentRepository documentRepository;
    private final DocIntelJobRepository jobRepository;
    private final DocIntelAuditLogRepository auditLogRepository;
    private final com.provaluer.repository.DocIntelPageRepository pageRepository;
    private final TransactionTemplate requiresNewTx;
    private final TransactionTemplate readOnlyRequiresNewTx;

    @Value("${app.doc-intel.storage-root:storage/intelligence}")
    private String storageRootConfig;

    public DocumentIntelligenceService(
            FeatureFlagService featureFlagService,
            DocumentWorkspaceService documentWorkspaceService,
            EncryptedFileStorageService encryptedFileStorageService,
            OrderRepository orderRepository,
            DocIntelDocumentRepository documentRepository,
            DocIntelJobRepository jobRepository,
            DocIntelAuditLogRepository auditLogRepository,
            com.provaluer.repository.DocIntelPageRepository pageRepository,
            PlatformTransactionManager transactionManager) {
        this.featureFlagService = featureFlagService;
        this.documentWorkspaceService = documentWorkspaceService;
        this.encryptedFileStorageService = encryptedFileStorageService;
        this.orderRepository = orderRepository;
        this.documentRepository = documentRepository;
        this.jobRepository = jobRepository;
        this.auditLogRepository = auditLogRepository;
        this.pageRepository = pageRepository;

        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        this.readOnlyRequiresNewTx = new TransactionTemplate(transactionManager);
        this.readOnlyRequiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readOnlyRequiresNewTx.setReadOnly(true);
    }

    public void setStorageRootConfig(String storageRootConfig) {
        this.storageRootConfig = storageRootConfig;
    }

    private void assertFeatureEnabled(UserDetailsImpl principal) {
        if (principal == null || !featureFlagService.isDocIntelEnabled(principal)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Document Intelligence feature is not enabled");
        }
    }

    private Order requireAuthorizedOrder(Long orderId, UserDetailsImpl principal, String action) {
        assertFeatureEnabled(principal);
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new NoSuchElementException("Order not found with ID: " + orderId));
        documentWorkspaceService.validateOrderAccess(order, principal, action);
        return order;
    }

    private record PreparedUpload(String safeFilename, String ext, byte[] bytes, Integer pageCount, String sha256) {}

    public List<DocIntelDtos.UploadResponse> uploadDocuments(Long orderId, MultipartFile[] files, UserDetailsImpl principal) {
        requireAuthorizedOrder(orderId, principal, "SAVE");

        if (files == null || files.length == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "At least one file is required");
        }

        long totalRequestBytes = 0L;
        for (MultipartFile file : files) {
            if (file == null || file.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Empty file upload rejected");
            }
            if (file.getSize() > MAX_FILE_BYTES) {
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "File exceeds 20 MB limit");
            }
            totalRequestBytes += file.getSize();
        }
        if (totalRequestBytes > MAX_REQUEST_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Total upload exceeds 30 MB request limit");
        }

        // Phase A: Validate every file completely before writing any file or DB row
        List<PreparedUpload> prepared = new ArrayList<>(files.length);
        long actualTotalBytes = 0L;
        for (MultipartFile file : files) {
            String safeFilename = sanitizeFilename(file.getOriginalFilename());
            String ext = extractExtension(safeFilename);
            if (!ALLOWED_EXTENSIONS.contains(ext)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported file extension: " + ext);
            }

            byte[] bytes;
            try {
                bytes = file.getBytes();
            } catch (IOException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Failed to read uploaded file");
            }

            if (bytes.length == 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Empty file upload rejected");
            }
            if (bytes.length > MAX_FILE_BYTES) {
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "File exceeds 20 MB limit");
            }
            actualTotalBytes += bytes.length;
            if (actualTotalBytes > MAX_REQUEST_BYTES) {
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Total upload exceeds 30 MB request limit");
            }

            validateMagicBytes(bytes, ext);
            Integer pageCount = inspectSafePageCountAndDimensions(bytes, ext);
            prepared.add(new PreparedUpload(safeFilename, ext, bytes, pageCount, sha256Hex(bytes)));
        }

        // Phase B: Persist each validated file in its own isolated transaction so a concurrent
        // duplicate DataIntegrityViolationException cannot poison the surrounding Hibernate session.
        List<DocIntelDtos.UploadResponse> responses = new ArrayList<>(prepared.size());
        for (PreparedUpload upload : prepared) {
            responses.add(storePreparedDocument(orderId, upload, principal));
        }
        return responses;
    }

    private DocIntelDtos.UploadResponse storePreparedDocument(Long orderId, PreparedUpload upload, UserDetailsImpl principal) {
        String safeFilename = upload.safeFilename();
        String ext = upload.ext();
        byte[] bytes = upload.bytes();
        Integer pageCount = upload.pageCount();
        String sha256 = upload.sha256();

        DocIntelDtos.DocumentSummary existingSummary = readOnlyRequiresNewTx.execute(status -> {
            Optional<DocIntelDocument> existingOpt = documentRepository.findByOrderIdAndSha256Hex(orderId, sha256);
            return existingOpt.map(this::toSummary).orElse(null);
        });
        if (existingSummary != null) {
            log.info("DocIntel duplicate upload ignored for orderId={} docId={} ext={} size={}",
                    orderId, existingSummary.id(), existingSummary.fileExt(), existingSummary.sizeBytes());
            return new DocIntelDtos.UploadResponse(existingSummary, true);
        }

        String relPath = orderId + "/" + UUID.randomUUID() + "." + ext + ".pvenc";
        Path targetPath = resolveSafeOrderPath(orderId, relPath);

        try {
            // Write encrypted file first; on ANY failure below (including mid-write IOException),
            // clean up targetPath unconditionally to avoid orphan or partial files.
            encryptedFileStorageService.storeEncrypted(new ByteArrayInputStream(bytes), targetPath);

            String roleLabel = AuthorityGovernance.resolveRoleLabel(AuthorityGovernance.resolveRank(principal));
            Long actorId = principal != null ? principal.getId() : null;

            DocIntelDtos.DocumentSummary savedSummary = requiresNewTx.execute(status -> {
                // Serialize against concurrent purgeOrderArtifacts on the same order
                if (orderRepository.findByIdForUpdate(orderId).isEmpty()) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order no longer exists");
                }
                long currentCount = documentRepository.countByOrderId(orderId);
                if (currentCount >= MAX_DOCS_PER_ORDER) {
                    throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Order document quota reached");
                }
                long currentBytes = documentRepository.sumSizeBytesByOrderId(orderId);
                if (currentBytes + bytes.length > MAX_ORDER_STORAGE_BYTES) {
                    throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Order storage quota exceeded");
                }

                DocIntelDocument doc = new DocIntelDocument();
                doc.setOrderId(orderId);
                doc.setFilename(safeFilename);
                doc.setMimeType(EXT_TO_MIME.getOrDefault(ext, "application/octet-stream"));
                doc.setFileExt(ext);
                doc.setSizeBytes((long) bytes.length);
                doc.setSha256Hex(sha256);
                doc.setPageCount(pageCount);
                doc.setStorageRelPath(relPath);
                doc.setEncrypted(true);
                doc.setEncryptionVersion("v1-aes256-gcm");
                doc.setUploadedBy(actorId);
                doc.setUploadedRole(roleLabel);
                doc.setStatus("STORED");

                DocIntelDocument saved = documentRepository.saveAndFlush(doc);

                // Dormant job record — NO OCR worker is triggered in Phase 1
                DocIntelJob job = new DocIntelJob();
                job.setOrderId(orderId);
                job.setDocumentId(saved.getId());
                job.setStatus("DORMANT");
                jobRepository.save(job);

                auditLogRepository.save(new DocIntelAuditLog(
                        orderId, saved.getId(), null, null,
                        "DOCUMENT_UPLOADED", null, "STORED:" + ext + ":" + bytes.length,
                        actorId, roleLabel
                ));

                registerRollbackCleanup(targetPath);
                return toSummary(saved);
            });

            log.info("DocIntel document stored for orderId={} docId={} ext={} size={} pages={}",
                    orderId, savedSummary.id(), ext, bytes.length, pageCount);

            return new DocIntelDtos.UploadResponse(savedSummary, false);
        } catch (DataIntegrityViolationException dive) {
            safeDelete(targetPath);
            // Lookup in a brand-new read-only transaction so PostgreSQL aborted-tx state (25P02) cannot break recovery.
            DocIntelDtos.DocumentSummary raceWinner = readOnlyRequiresNewTx.execute(status ->
                    documentRepository.findByOrderIdAndSha256Hex(orderId, sha256)
                            .map(this::toSummary)
                            .orElse(null)
            );
            if (raceWinner != null) {
                log.info("DocIntel concurrent duplicate upload resolved for orderId={} docId={}",
                        orderId, raceWinner.id());
                return new DocIntelDtos.UploadResponse(raceWinner, true);
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Duplicate or conflicting document upload");
        } catch (ResponseStatusException rse) {
            safeDelete(targetPath);
            throw rse;
        } catch (Exception e) {
            safeDelete(targetPath);
            log.error("DocIntel storage failure for orderId={} ext={} size={}: {}",
                    orderId, ext, bytes.length, e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to store uploaded document");
        }
    }

    @Transactional(readOnly = true)
    public List<DocIntelDtos.DocumentSummary> listDocuments(Long orderId, UserDetailsImpl principal) {
        requireAuthorizedOrder(orderId, principal, "VIEW");
        return documentRepository.findByOrderIdOrderByCreatedAtDesc(orderId).stream()
                .map(this::toSummary)
                .toList();
    }

    @Transactional(readOnly = true)
    public DocIntelDtos.DocumentSummary getDocumentMetadata(Long orderId, Long docId, UserDetailsImpl principal) {
        requireAuthorizedOrder(orderId, principal, "VIEW");
        DocIntelDocument doc = documentRepository.findByIdAndOrderId(docId, orderId)
                .orElseThrow(() -> new NoSuchElementException("Document not found for order"));
        return toSummary(doc);
    }

    @Transactional
    public DocIntelDtos.DecryptedSourceFile retrieveDecryptedDocument(Long orderId, Long docId, UserDetailsImpl principal) {
        requireAuthorizedOrder(orderId, principal, "VIEW");
        DocIntelDocument doc = documentRepository.findByIdAndOrderId(docId, orderId)
                .orElseThrow(() -> new NoSuchElementException("Document not found for order"));

        Path filePath = resolveSafeOrderPath(orderId, doc.getStorageRelPath());
        try {
            if (doc.isEncrypted() && !encryptedFileStorageService.isEncryptedFile(filePath)) {
                log.error("DocIntel integrity check failed (missing encryption envelope) for orderId={} docId={}", orderId, docId);
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to retrieve document");
            }
            byte[] decrypted = encryptedFileStorageService.readDecryptedBytes(filePath);
            String roleLabel = AuthorityGovernance.resolveRoleLabel(AuthorityGovernance.resolveRank(principal));
            Long actorId = principal != null ? principal.getId() : null;
            auditLogRepository.save(new DocIntelAuditLog(
                    orderId, doc.getId(), null, null,
                    "DOCUMENT_DOWNLOADED", null, null, actorId, roleLabel
            ));
            return new DocIntelDtos.DecryptedSourceFile(doc.getFilename(), doc.getMimeType(), decrypted);
        } catch (ResponseStatusException rse) {
            throw rse;
        } catch (IOException | RuntimeException e) {
            log.error("DocIntel read failure for orderId={} docId={}: {}", orderId, docId, e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to retrieve document");
        }
    }

    /**
     * Safely deletes a single uploaded Document Intelligence document.
     * - Enforces feature flag, role/order authorization, and locked-order checks.
     * - Blocks deletion while the latest job is QUEUED or PROCESSING (409).
     * - Cascades doc_intel_pages, doc_intel_jobs, and doc_intel_candidates.
     * - Preserves order_inputs (confirmed report values) and immutable doc_intel_audit_logs.
     * - Deletes encrypted source and page-cache files ONLY after DB commit.
     */
    @Transactional
    public void deleteDocument(Long orderId, Long docId, UserDetailsImpl principal) {
        if (principal == null || !featureFlagService.isDocIntelEnabled(principal)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Document Intelligence feature is not enabled");
        }
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new NoSuchElementException("Order not found"));
        // Enforce existing order access authorization
        documentWorkspaceService.validateOrderAccess(order, principal, "SAVE");
        if (order.isArchivalLocked() || "CLOSED".equalsIgnoreCase(order.getStatus())) {
            throw new ResponseStatusException(HttpStatus.LOCKED,
                    "Order #" + orderId + " is CLOSED/archival-locked; document deletion is disabled.");
        }

        DocIntelDocument doc = documentRepository.findByIdAndOrderId(docId, orderId)
                .orElseThrow(() -> new NoSuchElementException("Document not found for order"));

        Optional<com.provaluer.model.DocIntelJob> latestJob = jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc.getId());
        if (latestJob.isPresent()) {
            String jobStatus = latestJob.get().getStatus();
            if ("QUEUED".equals(jobStatus) || "PROCESSING".equals(jobStatus)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Cannot delete document while OCR job is " + jobStatus + ". Cancel the job first.");
            }
        }

        List<Path> pathsToDelete = new ArrayList<>();
        try {
            pathsToDelete.add(resolveSafeOrderPath(orderId, doc.getStorageRelPath()));
        } catch (ResponseStatusException e) {
            log.warn("DocIntel delete skipped unsafe storage path for orderId={} docId={}", orderId, doc.getId());
        }
        for (com.provaluer.model.DocIntelPage pg : pageRepository.findByDocumentIdOrderByPageNumberAsc(doc.getId())) {
            if (pg.getRenderRelPath() != null && !pg.getRenderRelPath().isBlank()) {
                try {
                    pathsToDelete.add(resolveSafeOrderPath(orderId, pg.getRenderRelPath()));
                } catch (ResponseStatusException e) {
                    log.warn("DocIntel delete skipped unsafe page cache path for orderId={} docId={}", orderId, doc.getId());
                }
            }
        }

        String ext = doc.getFileExt() != null ? doc.getFileExt() : "unknown";
        String role = principal.getAuthorities() != null
                ? principal.getAuthorities().stream()
                    .map(a -> a.getAuthority().replaceFirst("^ROLE_", ""))
                    .findFirst().orElse("USER")
                : "USER";
        auditLogRepository.save(new DocIntelAuditLog(
                orderId, doc.getId(), null, null,
                "DOCUMENT_DELETED", "STORED:" + ext + ":" + doc.getSizeBytes(), "DELETED_BY_USER",
                principal.getId(), role
        ));

        pageRepository.deleteAll(pageRepository.findByDocumentIdOrderByPageNumberAsc(doc.getId()));
        jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc.getId()).ifPresent(jobRepository::delete);
        documentRepository.delete(doc);
        documentRepository.flush();

        registerAfterCommitFileCleanup(orderId, pathsToDelete);
    }

    /**
     * Transaction-safe cleanup of Document Intelligence document artifacts for a single order.
     * Must be invoked inside the caller's existing @Transactional hard-delete method.
     * Preserves all doc_intel_audit_logs rows (immutable numeric order_id snapshot after V42)
     * and deletes encrypted .pvenc files ONLY after the DB transaction commits.
     */
    public int purgeOrderArtifacts(Long orderId, Long actorId, String actorRole) {
        if (orderId == null) {
            return 0;
        }
        // Acquire row-level lock to serialize with concurrent uploads on the same order
        orderRepository.findByIdForUpdate(orderId);

        List<DocIntelDocument> docs = documentRepository.findByOrderIdOrderByCreatedAtDesc(orderId);
        if (docs.isEmpty()) {
            return 0;
        }

        List<Path> pathsToDelete = new ArrayList<>(docs.size());
        for (DocIntelDocument doc : docs) {
            try {
                pathsToDelete.add(resolveSafeOrderPath(orderId, doc.getStorageRelPath()));
            } catch (ResponseStatusException e) {
                log.warn("DocIntel purge skipped unsafe storage path for orderId={} docId={}", orderId, doc.getId());
            }
            for (com.provaluer.model.DocIntelPage pg : pageRepository.findByDocumentIdOrderByPageNumberAsc(doc.getId())) {
                if (pg.getRenderRelPath() != null && !pg.getRenderRelPath().isBlank()) {
                    try {
                        pathsToDelete.add(resolveSafeOrderPath(orderId, pg.getRenderRelPath()));
                    } catch (ResponseStatusException e) {
                        log.warn("DocIntel purge skipped unsafe page cache path for orderId={} docId={}", orderId, doc.getId());
                    }
                }
            }
        }

        String safeRole = (actorRole != null && !actorRole.isBlank()) ? actorRole : "SYSTEM";
        auditLogRepository.save(new DocIntelAuditLog(
                orderId, null, null, null,
                "ORDER_DOC_INTEL_PURGED", null, "DOC_COUNT:" + docs.size(),
                actorId, safeRole
        ));

        // Delete documents (cascades to pages, jobs, candidates; audit_logs document_id/candidate_id SET NULL)
        documentRepository.deleteAll(docs);
        documentRepository.flush();

        registerAfterCommitFileCleanup(orderId, pathsToDelete);
        return docs.size();
    }

    /**
     * Transaction-safe cleanup of all Document Intelligence document artifacts across all orders.
     * Must be invoked inside SuperAdminController.purgeAllReports() @Transactional boundary.
     * Retains all doc_intel_audit_logs rows and deletes encrypted .pvenc files ONLY after DB commit.
     */
    public int purgeAllArtifacts(Long actorId, String actorRole) {
        List<DocIntelDocument> docs = documentRepository.findAll();
        if (docs.isEmpty()) {
            return 0;
        }

        Map<Long, List<Path>> pathsByOrder = new LinkedHashMap<>();
        Map<Long, Integer> countByOrder = new LinkedHashMap<>();
        for (DocIntelDocument doc : docs) {
            countByOrder.merge(doc.getOrderId(), 1, Integer::sum);
            try {
                Path p = resolveSafeOrderPath(doc.getOrderId(), doc.getStorageRelPath());
                pathsByOrder.computeIfAbsent(doc.getOrderId(), k -> new ArrayList<>()).add(p);
            } catch (ResponseStatusException e) {
                log.warn("DocIntel purge-all skipped unsafe storage path for orderId={} docId={}", doc.getOrderId(), doc.getId());
            }
            for (com.provaluer.model.DocIntelPage pg : pageRepository.findByDocumentIdOrderByPageNumberAsc(doc.getId())) {
                if (pg.getRenderRelPath() != null && !pg.getRenderRelPath().isBlank()) {
                    try {
                        Path cp = resolveSafeOrderPath(doc.getOrderId(), pg.getRenderRelPath());
                        pathsByOrder.computeIfAbsent(doc.getOrderId(), k -> new ArrayList<>()).add(cp);
                    } catch (ResponseStatusException e) {
                        log.warn("DocIntel purge-all skipped unsafe page cache path for orderId={} docId={}", doc.getOrderId(), doc.getId());
                    }
                }
            }
        }

        String safeRole = (actorRole != null && !actorRole.isBlank()) ? actorRole : "SUPER_ADMIN";
        for (Map.Entry<Long, Integer> entry : countByOrder.entrySet()) {
            auditLogRepository.save(new DocIntelAuditLog(
                    entry.getKey(), null, null, null,
                    "ALL_DOC_INTEL_PURGED", null, "DOC_COUNT:" + entry.getValue(),
                    actorId, safeRole
            ));
        }

        documentRepository.deleteAll(docs);
        documentRepository.flush();

        for (Map.Entry<Long, List<Path>> entry : pathsByOrder.entrySet()) {
            registerAfterCommitFileCleanup(entry.getKey(), entry.getValue());
        }
        return docs.size();
    }

    private void registerAfterCommitFileCleanup(Long orderId, List<Path> pathsToDelete) {
        if (pathsToDelete.isEmpty()) {
            return;
        }
        Runnable deleteTask = () -> {
            for (Path p : pathsToDelete) {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("DocIntel orphan file reported for future reconciliation: orderId={} reason={}",
                            orderId, e.getClass().getSimpleName());
                }
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    deleteTask.run();
                }
            });
        } else {
            deleteTask.run();
        }
    }

    public Path resolveSafeOrderPath(Long orderId, String relativePath) {
        if (relativePath == null || relativePath.isBlank()
                || relativePath.contains("..") || relativePath.contains("\\") || relativePath.indexOf('\0') >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid storage path");
        }
        Path root = Paths.get(storageRootConfig != null && !storageRootConfig.isBlank()
                ? storageRootConfig : "storage/intelligence").toAbsolutePath().normalize();
        Path orderDir = root.resolve(String.valueOf(orderId)).normalize();
        if (!orderDir.startsWith(root)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid order storage path");
        }
        Path resolved = root.resolve(relativePath).normalize();
        if (!resolved.startsWith(orderDir)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Path traversal attempt blocked");
        }
        // Defend against symlink escapes on both orderDir (for new files) and target file (for existing files)
        try {
            if (Files.exists(root)) {
                Path realRoot = root.toRealPath();
                Path expectedRealOrderDir = realRoot.resolve(String.valueOf(orderId));
                if (Files.isSymbolicLink(orderDir)) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Symlink escape attempt blocked");
                }
                if (Files.exists(orderDir)) {
                    Path realOrderDir = orderDir.toRealPath();
                    if (!realOrderDir.equals(expectedRealOrderDir)) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Symlink escape attempt blocked");
                    }
                }
                if (Files.exists(resolved)) {
                    Path realResolved = resolved.toRealPath();
                    if (!realResolved.startsWith(expectedRealOrderDir)) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Symlink escape attempt blocked");
                    }
                }
            }
        } catch (ResponseStatusException rse) {
            throw rse;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid storage path");
        }
        return resolved;
    }

    public void validateMagicBytes(byte[] bytes, String ext) {
        if (bytes == null || bytes.length < 4) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Corrupted or empty file header");
        }
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        int b2 = bytes[2] & 0xFF;
        int b3 = bytes[3] & 0xFF;

        // Block executables and scripts regardless of claimed extension
        if ((b0 == 0x4D && b1 == 0x5A) // PE/MZ
                || (b0 == 0x7F && b1 == 0x45 && b2 == 0x4C && b3 == 0x46) // ELF
                || (b0 == 0x23 && b1 == 0x21)) { // shebang script
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Executable or script file blocked");
        }

        boolean valid = switch (ext) {
            case "pdf" -> b0 == 0x25 && b1 == 0x50 && b2 == 0x44 && b3 == 0x46; // %PDF
            case "docx" -> b0 == 0x50 && b1 == 0x4B && b2 == 0x03 && b3 == 0x04; // ZIP/OOXML
            case "doc" -> b0 == 0xD0 && b1 == 0xCF && b2 == 0x11 && b3 == 0xE0; // CFBF/OLE2
            case "png" -> b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47;
            case "jpg", "jpeg" -> b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF;
            case "bmp" -> b0 == 0x42 && b1 == 0x4D; // BM
            case "tif", "tiff" -> (b0 == 0x49 && b1 == 0x49 && b2 == 0x2A && b3 == 0x00)
                    || (b0 == 0x4D && b1 == 0x4D && b2 == 0x00 && b3 == 0x2A); // Little/Big endian TIFF
            default -> false;
        };

        if (!valid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "File content signature does not match extension: " + ext);
        }
    }

    /**
     * Safely validates page count and dimensions without running OCR or parsing untrusted Office XML.
     * Returns null for DOC/DOCX (deferred to future isolated Phase 2 worker).
     */
    private Integer inspectSafePageCountAndDimensions(byte[] bytes, String ext) {
        if ("doc".equals(ext)) {
            return null;
        }
        if ("docx".equals(ext)) {
            validateDocxContainer(bytes);
            return null;
        }
        if ("pdf".equals(ext)) {
            try (PDDocument doc = Loader.loadPDF(bytes)) {
                if (doc.isEncrypted()) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password-protected PDF is not supported");
                }
                int pages = doc.getNumberOfPages();
                if (pages <= 0) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PDF contains no readable pages");
                }
                if (pages > MAX_PAGES) {
                    throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "PDF exceeds 40 page limit");
                }
                return pages;
            } catch (ResponseStatusException rse) {
                throw rse;
            } catch (Exception e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Malformed or password-protected PDF");
            }
        }
        // Images: jpg, jpeg, png, bmp, tif, tiff
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (iis == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unreadable image stream");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                // On minimal JVMs without TIFF ImageIO plugin, allow verified TIFF magic bytes with deferred page count
                if ("tif".equals(ext) || "tiff".equals(ext)) {
                    return null;
                }
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported or malformed image file");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, false, true);
                int numImages = reader.getNumImages(true);
                if (numImages <= 0) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Image contains no readable pages");
                }
                if (numImages > MAX_PAGES) {
                    throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Image exceeds 40 page limit");
                }
                for (int i = 0; i < numImages; i++) {
                    int w = reader.getWidth(i);
                    int h = reader.getHeight(i);
                    if (w <= 0 || h <= 0 || w > MAX_IMAGE_DIMENSION_PX || h > MAX_IMAGE_DIMENSION_PX) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                "Image dimensions exceed maximum allowed " + MAX_IMAGE_DIMENSION_PX + "x" + MAX_IMAGE_DIMENSION_PX);
                    }
                }
                return numImages;
            } finally {
                reader.dispose();
            }
        } catch (ResponseStatusException rse) {
            throw rse;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Malformed image file");
        }
    }

    /**
     * Safely validates DOCX ZIP container integrity and anti-zip-bomb limits
     * WITHOUT parsing any untrusted Office XML (zero XXE/macro execution risk).
     */
    private void validateDocxContainer(byte[] bytes) {
        int entries = 0;
        long totalUncompressed = 0L;
        boolean hasContentTypes = false;
        byte[] buffer = new byte[8192];

        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries++;
                if (entries > MAX_DOCX_ZIP_ENTRIES) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "DOCX exceeds maximum allowed archive entries");
                }
                String name = entry.getName();
                if (name != null && (name.contains("..") || name.startsWith("/") || name.startsWith("\\"))) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsafe path entry inside DOCX archive");
                }
                if ("[Content_Types].xml".equals(name)) {
                    hasContentTypes = true;
                }
                int read;
                while ((read = zis.read(buffer)) != -1) {
                    totalUncompressed += read;
                    if (totalUncompressed > MAX_DOCX_UNCOMPRESSED_BYTES) {
                        throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "DOCX uncompressed content exceeds safety limit");
                    }
                }
                zis.closeEntry();
            }
        } catch (ResponseStatusException rse) {
            throw rse;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Malformed DOCX archive");
        }

        if (!hasContentTypes) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid DOCX archive: missing [Content_Types].xml");
        }
    }

    private DocIntelDtos.DocumentSummary toSummary(DocIntelDocument doc) {
        String jobStatus = jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc.getId())
                .map(DocIntelJob::getStatus)
                .orElse("NONE");
        boolean deferred = doc.getPageCount() == null;
        return new DocIntelDtos.DocumentSummary(
                doc.getId(),
                doc.getOrderId(),
                doc.getFilename(),
                doc.getMimeType(),
                doc.getFileExt(),
                doc.getSizeBytes(),
                doc.getSha256Hex(),
                doc.getPageCount(),
                deferred,
                doc.isEncrypted(),
                doc.getEncryptionVersion(),
                doc.getUploadedRole(),
                doc.getStatus(),
                jobStatus,
                doc.getCreatedAt()
        );
    }

    private String sanitizeFilename(String raw) {
        if (raw == null || raw.isBlank()) {
            return "document";
        }
        // Strip any directory components and null bytes
        String base = raw.replace('\\', '/');
        int lastSlash = base.lastIndexOf('/');
        if (lastSlash >= 0) {
            base = base.substring(lastSlash + 1);
        }
        base = base.replace("\0", "").trim();
        String cleaned = base.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned)) {
            return "document";
        }
        return cleaned.length() <= 200 ? cleaned : cleaned.substring(cleaned.length() - 200);
    }

    private String extractExtension(String filename) {
        int idx = filename.lastIndexOf('.');
        if (idx < 0 || idx == filename.length() - 1) {
            return "";
        }
        return filename.substring(idx + 1).toLowerCase(Locale.ROOT);
    }

    private String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(data);
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private void registerRollbackCleanup(Path targetPath) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_COMMITTED) {
                        safeDelete(targetPath);
                    }
                }
            });
        }
    }

    private void safeDelete(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("DocIntel failed to clean up orphan file");
        }
    }
}

