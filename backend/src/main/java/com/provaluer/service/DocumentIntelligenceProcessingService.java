package com.provaluer.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.provaluer.model.*;
import com.provaluer.repository.*;
import com.provaluer.security.UserDetailsImpl;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;

/**
 * Phase 3D-3 explicit Document Intelligence OCR processing orchestrator.
 * - NO auto-dispatch on upload, workspace open, or startup.
 * - NO DB transaction or row lock held during the worker HTTP call.
 * - Atomic DORMANT -> QUEUED -> PROCESSING -> COMPLETED/FAILED/CANCELLED lifecycle (maxAttempts=2).
 * - Never writes unverified OCR values to order_inputs, orders.input_values, autosave, valuation, or reports.
 */
@Service
public class DocumentIntelligenceProcessingService {

    private static final Logger log = LoggerFactory.getLogger(DocumentIntelligenceProcessingService.class);

    public record JobStatusView(
            Long jobId,
            Long orderId,
            Long documentId,
            String status,
            int attempts,
            int maxAttempts,
            String errorCode,
            String errorMessage,
            int pagesPersisted,
            int candidatesCreated,
            boolean idempotentReplay,
            LocalDateTime startedAt,
            LocalDateTime completedAt,
            String stage,
            Integer currentPage,
            Integer totalPages,
            Integer completedPages,
            Integer progressPercent,
            Long updatedAtMs
    ) {}

    private record PreparedJob(
            Long orderId,
            Long templateId,
            Long documentId,
            Long jobId,
            int expectedAttempts,
            LocalDateTime expectedStartedAt,
            String filename,
            byte[] decryptedBytes,
            Long actorId,
            String actorRole
    ) {}

    private boolean matchesClaimedAttempt(DocIntelJob job, PreparedJob prepared) {
        LocalDateTime actualStart = job.getStartedAt() != null ? job.getStartedAt().truncatedTo(ChronoUnit.MILLIS) : null;
        LocalDateTime expectedStart = prepared.expectedStartedAt() != null ? prepared.expectedStartedAt().truncatedTo(ChronoUnit.MILLIS) : null;
        return Objects.equals(job.getId(), prepared.jobId())
                && Objects.equals(job.getDocumentId(), prepared.documentId())
                && Objects.equals(job.getOrderId(), prepared.orderId())
                && "PROCESSING".equals(job.getStatus())
                && job.getAttempts() == prepared.expectedAttempts()
                && Objects.equals(actualStart, expectedStart);
    }

    private final FeatureFlagService featureFlagService;
    private final DocumentWorkspaceService documentWorkspaceService;
    private final DocumentIntelligenceService documentIntelligenceService;
    private final EncryptedFileStorageService encryptedFileStorageService;
    private final DocumentIntelligenceWorkerClient workerClient;
    private final DocumentIntelligenceFieldAllowlist allowlist;
    private final DocumentIntelligenceExtractor extractor;
    private final OrderRepository orderRepository;
    private final OrderInputRepository orderInputRepository;
    private final DocIntelDocumentRepository documentRepository;
    private final DocIntelJobRepository jobRepository;
    private final DocIntelPageRepository pageRepository;
    private final DocIntelCandidateRepository candidateRepository;
    private final DocIntelAuditLogRepository auditLogRepository;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate txTemplate;
    // Bounded single-worker executor matching OCR worker concurrency_limit = 1 (queue capacity = 1)
    private ExecutorService asyncOcrExecutor = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1),
            r -> {
                Thread t = new Thread(r, "doc-intel-ocr-exec");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy()
    );

    void setAsyncOcrExecutorForTest(ExecutorService executor) {
        this.asyncOcrExecutor = executor;
    }

    @PreDestroy
    public void shutdownExecutor() {
        if (asyncOcrExecutor != null) {
            asyncOcrExecutor.shutdownNow();
        }
    }

    public DocumentIntelligenceProcessingService(
            FeatureFlagService featureFlagService,
            DocumentWorkspaceService documentWorkspaceService,
            DocumentIntelligenceService documentIntelligenceService,
            EncryptedFileStorageService encryptedFileStorageService,
            DocumentIntelligenceWorkerClient workerClient,
            DocumentIntelligenceFieldAllowlist allowlist,
            DocumentIntelligenceExtractor extractor,
            OrderRepository orderRepository,
            OrderInputRepository orderInputRepository,
            DocIntelDocumentRepository documentRepository,
            DocIntelJobRepository jobRepository,
            DocIntelPageRepository pageRepository,
            DocIntelCandidateRepository candidateRepository,
            DocIntelAuditLogRepository auditLogRepository,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager) {
        this.featureFlagService = featureFlagService;
        this.documentWorkspaceService = documentWorkspaceService;
        this.documentIntelligenceService = documentIntelligenceService;
        this.encryptedFileStorageService = encryptedFileStorageService;
        this.workerClient = workerClient;
        this.allowlist = allowlist;
        this.extractor = extractor;
        this.orderRepository = orderRepository;
        this.orderInputRepository = orderInputRepository;
        this.documentRepository = documentRepository;
        this.jobRepository = jobRepository;
        this.pageRepository = pageRepository;
        this.candidateRepository = candidateRepository;
        this.auditLogRepository = auditLogRepository;
        this.objectMapper = objectMapper;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * Explicit user-initiated retry for a FAILED or CANCELLED job.
     * Preserves maxAttempts = 2 and original failure audit rows, appends
     * DOC_INTEL_JOB_RETRY_REQUESTED, resets attempts to 0 under order row lock,
     * and delegates to the existing triggerProcessing pipeline.
     */
    public JobStatusView retryJob(Long orderId, Long docId, String langHint, UserDetailsImpl principal) {
        if (principal == null || !featureFlagService.isDocIntelEnabled(principal)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Document Intelligence feature is not enabled");
        }
        if (!workerClient.isConfigured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "OCR worker is not configured");
        }

        txTemplate.executeWithoutResult(status -> {
            Order order = orderRepository.findByIdForUpdate(orderId)
                    .orElseThrow(() -> new NoSuchElementException("Order not found"));
            documentWorkspaceService.validateOrderAccess(order, principal, "SAVE");
            if (order.isArchivalLocked() || "CLOSED".equalsIgnoreCase(order.getStatus())) {
                throw new ResponseStatusException(HttpStatus.LOCKED,
                        "Order #" + orderId + " is CLOSED/archival-locked; OCR retry is disabled.");
            }
            DocIntelDocument doc = documentRepository.findByIdAndOrderId(docId, orderId)
                    .orElseThrow(() -> new NoSuchElementException("Document not found for order"));
            DocIntelJob job = jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc.getId())
                    .orElseThrow(() -> new NoSuchElementException("No OCR job found for document"));

            String currentStatus = job.getStatus();
            if ("QUEUED".equals(currentStatus) || "PROCESSING".equals(currentStatus)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Job is already " + currentStatus + "; retry blocked while active.");
            }
            if ("COMPLETED".equals(currentStatus)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Job is already COMPLETED; retry is only allowed for FAILED or CANCELLED jobs.");
            }
            if (!"FAILED".equals(currentStatus) && !"CANCELLED".equals(currentStatus)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Retry is only allowed for FAILED or CANCELLED jobs (current status: " + currentStatus + ").");
            }

            String prevCode = job.getErrorCode() != null && !job.getErrorCode().isBlank() ? job.getErrorCode() : "NONE";
            String prevSnapshot = currentStatus + ":" + prevCode + ":ATTEMPTS_" + job.getAttempts();
            job.setStatus("DORMANT");
            job.setAttempts(0);
            job.setErrorCode(null);
            job.setErrorMessage(null);
            job.setCompletedAt(null);
            jobRepository.saveAndFlush(job);

            auditLogRepository.save(new DocIntelAuditLog(
                    orderId, docId, null, null,
                    "DOC_INTEL_JOB_RETRY_REQUESTED", prevSnapshot, "DORMANT:RESET_BY_USER",
                    principal.getId(), extractRole(principal)
            ));
        });

        return triggerProcessing(orderId, docId, langHint, principal);
    }

    /**
     * Async retry entry point for HTTP 202 Accepted dispatch.
     * Performs reset + claim synchronously in short DB transactions, submits OCR work to
     * bounded executor, and returns immediately without holding a browser/Tomcat thread.
     */
    public JobStatusView dispatchRetryAsync(Long orderId, Long docId, String langHint, UserDetailsImpl principal) {
        resetForRetry(orderId, docId, principal);
        return dispatchProcessingAsync(orderId, docId, langHint, principal);
    }

    /**
     * Async processing entry point for HTTP 202 Accepted dispatch.
     * Preserves identical RBAC, feature-flag, lock, 409 conflict, and audit guarantees as sync.
     */
    public JobStatusView dispatchProcessingAsync(Long orderId, Long docId, String langHint, UserDetailsImpl principal) {
        if (principal == null || !featureFlagService.isDocIntelEnabled(principal)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Document Intelligence feature is not enabled");
        }
        if (!workerClient.isConfigured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "OCR worker is not configured");
        }

        // Phase A: short DB transaction — authorize, validate, atomically claim job, decrypt bytes in memory
        Object claimResult = txTemplate.execute(status -> claimJobInTransaction(orderId, docId, principal));
        if (claimResult instanceof JobStatusView replay) {
            return replay;
        }
        PreparedJob prepared = (PreparedJob) claimResult;

        JobStatusView claimedView = txTemplate.execute(status ->
                jobRepository.findById(prepared.jobId())
                        .map(j -> toView(j, 0, 0, false))
                        .orElseThrow(() -> new NoSuchElementException("Claimed job missing")));

        try {
            asyncOcrExecutor.execute(() -> runPreparedJobSafely(prepared, langHint));
        } catch (RejectedExecutionException rex) {
            // Never leave a job stuck in PROCESSING when the bounded queue is full or shutting down
            txTemplate.execute(status -> recordFailure(
                    prepared, "WORKER_BUSY",
                    "OCR worker queue is full; please retry after the active job completes.", true));
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "OCR worker queue is full; please retry after the active job completes.");
        }

        return claimedView;
    }

    private void resetForRetry(Long orderId, Long docId, UserDetailsImpl principal) {
        if (principal == null || !featureFlagService.isDocIntelEnabled(principal)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Document Intelligence feature is not enabled");
        }
        if (!workerClient.isConfigured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "OCR worker is not configured");
        }

        txTemplate.executeWithoutResult(status -> {
            Order order = orderRepository.findByIdForUpdate(orderId)
                    .orElseThrow(() -> new NoSuchElementException("Order not found"));
            documentWorkspaceService.validateOrderAccess(order, principal, "SAVE");
            if (order.isArchivalLocked() || "CLOSED".equalsIgnoreCase(order.getStatus())) {
                throw new ResponseStatusException(HttpStatus.LOCKED,
                        "Order #" + orderId + " is CLOSED/archival-locked; OCR retry is disabled.");
            }
            DocIntelDocument doc = documentRepository.findByIdAndOrderId(docId, orderId)
                    .orElseThrow(() -> new NoSuchElementException("Document not found for order"));
            DocIntelJob job = jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc.getId())
                    .orElseThrow(() -> new NoSuchElementException("No OCR job found for document"));

            String currentStatus = job.getStatus();
            if ("QUEUED".equals(currentStatus) || "PROCESSING".equals(currentStatus)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Job is already " + currentStatus + "; retry blocked while active.");
            }
            if ("COMPLETED".equals(currentStatus)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Job is already COMPLETED; retry is only allowed for FAILED or CANCELLED jobs.");
            }
            if (!"FAILED".equals(currentStatus) && !"CANCELLED".equals(currentStatus)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Retry is only allowed for FAILED or CANCELLED jobs (current status: " + currentStatus + ").");
            }

            String prevCode = job.getErrorCode() != null && !job.getErrorCode().isBlank() ? job.getErrorCode() : "NONE";
            String prevSnapshot = currentStatus + ":" + prevCode + ":ATTEMPTS_" + job.getAttempts();
            job.setStatus("DORMANT");
            job.setAttempts(0);
            job.setErrorCode(null);
            job.setErrorMessage(null);
            job.setCompletedAt(null);
            jobRepository.saveAndFlush(job);

            auditLogRepository.save(new DocIntelAuditLog(
                    orderId, docId, null, null,
                    "DOC_INTEL_JOB_RETRY_REQUESTED", prevSnapshot, "DORMANT:RESET_BY_USER",
                    principal.getId(), extractRole(principal)
            ));
        });
    }

    private void runPreparedJobSafely(PreparedJob prepared, String langHint) {
        try {
            // If cancelled or deleted while waiting in the bounded queue, never call the worker
            Boolean stillActive = txTemplate.execute(status -> {
                if (orderRepository.findByIdForUpdate(prepared.orderId()).isEmpty()) {
                    return false;
                }
                if (documentRepository.findByIdAndOrderId(prepared.documentId(), prepared.orderId()).isEmpty()) {
                    return false;
                }
                return jobRepository.findById(prepared.jobId())
                        .map(j -> matchesClaimedAttempt(j, prepared))
                        .orElse(false);
            });
            if (!Boolean.TRUE.equals(stillActive)) {
                log.info("DocIntel skipping stale queued job attempt: orderId={} docId={} jobId={} expectedAttempt={}",
                        prepared.orderId(), prepared.documentId(), prepared.jobId(), prepared.expectedAttempts());
                return;
            }
            executePreparedJob(prepared, langHint);
        } catch (Exception e) {
            log.error("DocIntel async execution terminated unexpectedly: orderId={} docId={} jobId={} err={}",
                    prepared.orderId(), prepared.documentId(), prepared.jobId(), e.getClass().getSimpleName());
            try {
                txTemplate.execute(status -> recordFailure(prepared, "WORKER_INTERNAL_ERROR",
                        "Unexpected background OCR failure", true));
            } catch (Exception ignored) {}
        }
    }

    private JobStatusView executePreparedJob(PreparedJob prepared, String langHint) {
        DocumentIntelligenceWorkerClient.WorkerResponse workerResp;
        try {
            workerResp = workerClient.processDocument(
                    prepared.decryptedBytes(),
                    prepared.filename(),
                    prepared.documentId(),
                    prepared.jobId(),
                    langHint
            );
        } catch (DocumentIntelligenceWorkerClient.WorkerClientException e) {
            return txTemplate.execute(status -> recordFailure(prepared, e.getErrorCode(), e.getMessage(), e.isRetryable()));
        } catch (RuntimeException e) {
            log.error("DocIntel unexpected worker dispatch error: orderId={} docId={} jobId={} err={}",
                    prepared.orderId(), prepared.documentId(), prepared.jobId(), e.getClass().getSimpleName());
            return txTemplate.execute(status -> recordFailure(prepared, "WORKER_INTERNAL_ERROR",
                    "Unexpected worker dispatch failure", true));
        }

        // Phase C: short DB transaction — re-verify order/doc/job still valid, atomically persist pages & candidates
        return txTemplate.execute(status -> persistCompletion(prepared, workerResp));
    }

    public JobStatusView triggerProcessing(Long orderId, Long docId, String langHint, UserDetailsImpl principal) {
        // Pre-flight fail-closed checks outside transaction
        if (principal == null || !featureFlagService.isDocIntelEnabled(principal)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Document Intelligence feature is not enabled");
        }
        if (!workerClient.isConfigured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "OCR worker is not configured");
        }

        // Phase A: short DB transaction — authorize, validate, atomically claim job, decrypt bytes in memory
        Object claimResult = txTemplate.execute(status -> claimJobInTransaction(orderId, docId, principal));
        if (claimResult instanceof JobStatusView replay) {
            return replay;
        }
        PreparedJob prepared = (PreparedJob) claimResult;

        // Phase B: HTTP call to isolated worker — NO DB transaction or row lock held!
        DocumentIntelligenceWorkerClient.WorkerResponse workerResp;
        try {
            workerResp = workerClient.processDocument(
                    prepared.decryptedBytes(),
                    prepared.filename(),
                    prepared.documentId(),
                    prepared.jobId(),
                    langHint
            );
        } catch (DocumentIntelligenceWorkerClient.WorkerClientException e) {
            return txTemplate.execute(status -> recordFailure(prepared, e.getErrorCode(), e.getMessage(), e.isRetryable()));
        } catch (RuntimeException e) {
            log.error("DocIntel unexpected worker dispatch error: orderId={} docId={} jobId={} err={}",
                    prepared.orderId(), prepared.documentId(), prepared.jobId(), e.getClass().getSimpleName());
            return txTemplate.execute(status -> recordFailure(prepared, "WORKER_INTERNAL_ERROR",
                    "Unexpected worker dispatch failure", true));
        }

        // Phase C: short DB transaction — re-verify order/doc/job still valid, atomically persist pages & candidates
        return txTemplate.execute(status -> persistCompletion(prepared, workerResp));
    }

    public JobStatusView cancelJob(Long orderId, Long docId, UserDetailsImpl principal) {
        if (principal == null || !featureFlagService.isDocIntelEnabled(principal)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Document Intelligence feature is not enabled");
        }
        JobStatusView view = txTemplate.execute(status -> {
            Order order = orderRepository.findByIdForUpdate(orderId)
                    .orElseThrow(() -> new NoSuchElementException("Order not found with ID: " + orderId));
            documentWorkspaceService.validateOrderAccess(order, principal, "SAVE");
            if (order.isArchivalLocked() || "CLOSED".equalsIgnoreCase(order.getStatus())) {
                throw new ResponseStatusException(HttpStatus.LOCKED, "Order is CLOSED/archival-locked");
            }
            DocIntelDocument doc = documentRepository.findByIdAndOrderId(docId, orderId)
                    .orElseThrow(() -> new NoSuchElementException("Document not found for order"));
            DocIntelJob job = jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc.getId())
                    .orElseThrow(() -> new NoSuchElementException("Job not found for document"));

            if ("COMPLETED".equals(job.getStatus())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Completed job cannot be cancelled");
            }
            if (!"CANCELLED".equals(job.getStatus())) {
                String prev = job.getStatus();
                job.setStatus("CANCELLED");
                job.setErrorCode("CANCELLED_BY_USER");
                job.setErrorMessage("Processing cancelled by authorized user");
                job.setCompletedAt(LocalDateTime.now());
                job = jobRepository.saveAndFlush(job);
                auditLogRepository.save(new DocIntelAuditLog(
                        orderId, docId, null, null,
                        "DOC_INTEL_JOB_CANCELLED", prev, "CANCELLED",
                        principal.getId(), extractRole(principal)
                ));
            }
            return toView(job, 0, 0, false);
        });
        // Best-effort worker subprocess termination outside DB transaction
        if (view != null) {
            workerClient.cancelActiveJob(view.jobId());
        }
        return view;
    }

    public JobStatusView getJobStatus(Long orderId, Long docId, UserDetailsImpl principal) {
        if (principal == null || !featureFlagService.isDocIntelEnabled(principal)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Document Intelligence feature is not enabled");
        }
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new NoSuchElementException("Order not found with ID: " + orderId));
        documentWorkspaceService.validateOrderAccess(order, principal, "VIEW");
        DocIntelDocument doc = documentRepository.findByIdAndOrderId(docId, orderId)
                .orElseThrow(() -> new NoSuchElementException("Document not found for order"));
        DocIntelJob job = jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc.getId())
                .orElseThrow(() -> new NoSuchElementException("Job not found for document"));
        int pages = pageRepository.findByDocumentIdOrderByPageNumberAsc(doc.getId()).size();
        int candidates = Math.toIntExact(candidateRepository.countByDocumentIdAndJobId(doc.getId(), job.getId()));
        JobStatusView base = toView(job, pages, candidates, false);
        // Query ephemeral worker progress OUTSIDE any DB lock/transaction; never fail /job status.
        if ("PROCESSING".equals(base.status())) {
            DocumentIntelligenceWorkerClient.WorkerProgress p = workerClient.fetchActiveProgress(base.jobId());
            if (p != null) {
                return new JobStatusView(
                        base.jobId(), base.orderId(), base.documentId(),
                        base.status(), base.attempts(), base.maxAttempts(),
                        base.errorCode(), base.errorMessage(),
                        base.pagesPersisted(), base.candidatesCreated(), base.idempotentReplay(),
                        base.startedAt(), base.completedAt(),
                        p.stage(), p.currentPage(), p.totalPages(),
                        p.completedPages(), p.progressPercent(), p.updatedAtMs()
                );
            }
        }
        return base;
    }

    /**
     * Marks stale PROCESSING jobs older than maxAgeMinutes as FAILED (recoverable if attempts < maxAttempts).
     */
    public int recoverStaleProcessingJobs(int maxAgeMinutes) {
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(Math.max(1, maxAgeMinutes));
        Integer count = txTemplate.execute(status -> {
            List<DocIntelJob> stale = jobRepository.findByStatusAndStartedAtBefore("PROCESSING", cutoff);
            int recovered = 0;
            for (DocIntelJob candidate : stale) {
                // Acquire order row lock before re-checking status to avoid racing with a completing worker
                if (orderRepository.findByIdForUpdate(candidate.getOrderId()).isEmpty()) {
                    continue;
                }
                Optional<DocIntelJob> lockedOpt = jobRepository.findById(candidate.getId());
                if (lockedOpt.isEmpty() || !"PROCESSING".equals(lockedOpt.get().getStatus())) {
                    continue;
                }
                DocIntelJob job = lockedOpt.get();
                job.setStatus("FAILED");
                job.setErrorCode("WORKER_STALE_TIMEOUT");
                job.setErrorMessage("Job timed out during processing; marked failed for crash recovery");
                job.setCompletedAt(LocalDateTime.now());
                jobRepository.save(job);
                auditLogRepository.save(new DocIntelAuditLog(
                        job.getOrderId(), job.getDocumentId(), null, null,
                        "DOC_INTEL_JOB_STALE_RECOVERED", "PROCESSING", "FAILED",
                        null, "SYSTEM"
                ));
                recovered++;
            }
            return recovered;
        });
        return count != null ? count : 0;
    }

    private Object claimJobInTransaction(Long orderId, Long docId, UserDetailsImpl principal) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new NoSuchElementException("Order not found with ID: " + orderId));
        documentWorkspaceService.validateOrderAccess(order, principal, "SAVE");

        if (order.isArchivalLocked() || "CLOSED".equalsIgnoreCase(order.getStatus())) {
            throw new ResponseStatusException(HttpStatus.LOCKED,
                    "Order #" + orderId + " is CLOSED/archival-locked; OCR processing is disabled.");
        }
        if (order.getTemplateId() == null || !allowlist.getVerifiedTemplateIds().contains(order.getTemplateId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Document Intelligence does not support template ID: " + order.getTemplateId());
        }

        DocIntelDocument doc = documentRepository.findByIdAndOrderId(docId, orderId)
                .orElseThrow(() -> new NoSuchElementException("Document not found for order"));

        DocIntelJob job = jobRepository.findFirstByDocumentIdOrderByCreatedAtDesc(doc.getId())
                .orElseGet(() -> {
                    DocIntelJob created = new DocIntelJob();
                    created.setOrderId(orderId);
                    created.setDocumentId(docId);
                    created.setStatus("DORMANT");
                    created.setAttempts(0);
                    created.setMaxAttempts(2);
                    return jobRepository.saveAndFlush(created);
                });

        String currentStatus = job.getStatus();
        if ("COMPLETED".equals(currentStatus)) {
            int pages = pageRepository.findByDocumentIdOrderByPageNumberAsc(docId).size();
            int candidates = Math.toIntExact(candidateRepository.countByDocumentIdAndJobId(docId, job.getId()));
            return toView(job, pages, candidates, true);
        }
        if ("QUEUED".equals(currentStatus) || "PROCESSING".equals(currentStatus)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Job is already " + currentStatus + "; duplicate dispatch blocked.");
        }
        if ("FAILED".equals(currentStatus) && job.getAttempts() >= job.getMaxAttempts()) {
            String detail = buildFailureDetailMessage(job);
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    detail + " Use Retry Processing to re-run.");
        }
        if ("CANCELLED".equals(currentStatus) && job.getAttempts() >= job.getMaxAttempts()) {
            String detail = buildFailureDetailMessage(job);
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Cancelled job cannot auto-retry (" + detail + "). Use Retry Processing to re-run.");
        }

        // Decrypt source document bytes in memory (no plaintext temp files)
        Path sourcePath = documentIntelligenceService.resolveSafeOrderPath(orderId, doc.getStorageRelPath());
        byte[] decryptedBytes;
        try {
            if (doc.isEncrypted() && !encryptedFileStorageService.isEncryptedFile(sourcePath)) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Source document missing encryption envelope");
            }
            decryptedBytes = encryptedFileStorageService.readDecryptedBytes(sourcePath);
        } catch (ResponseStatusException rse) {
            throw rse;
        } catch (IOException | RuntimeException e) {
            log.error("DocIntel source decrypt failure before dispatch: orderId={} docId={} err={}",
                    orderId, docId, e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to read source document");
        }

        // Atomic transition: DORMANT/FAILED/CANCELLED -> QUEUED -> PROCESSING
        String prevStatus = job.getStatus();
        job.setStatus("QUEUED");
        job = jobRepository.saveAndFlush(job);
        job.setStatus("PROCESSING");
        job.setAttempts(job.getAttempts() + 1);
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS);
        if (job.getStartedAt() != null && !now.isAfter(job.getStartedAt())) {
            now = job.getStartedAt().plusNanos(1_000_000L);
        }
        job.setStartedAt(now);
        job.setCompletedAt(null);
        job.setErrorCode(null);
        job.setErrorMessage(null);
        job = jobRepository.saveAndFlush(job);

        auditLogRepository.save(new DocIntelAuditLog(
                orderId, docId, null, null,
                "DOC_INTEL_JOB_STARTED", prevStatus, "PROCESSING:ATTEMPT_" + job.getAttempts(),
                principal.getId(), extractRole(principal)
        ));

        return new PreparedJob(
                orderId, order.getTemplateId(), docId, job.getId(),
                job.getAttempts(), job.getStartedAt(),
                doc.getFilename(), decryptedBytes,
                principal.getId(), extractRole(principal)
        );
    }

    private JobStatusView persistCompletion(PreparedJob prepared, DocumentIntelligenceWorkerClient.WorkerResponse resp) {
        // Re-verify order & document were NOT purged while worker ran
        Optional<Order> orderOpt = orderRepository.findByIdForUpdate(prepared.orderId());
        Optional<DocIntelDocument> docOpt = documentRepository.findByIdAndOrderId(prepared.documentId(), prepared.orderId());
        Optional<DocIntelJob> jobOpt = jobRepository.findById(prepared.jobId());
        if (orderOpt.isEmpty() || docOpt.isEmpty() || jobOpt.isEmpty()) {
            log.warn("DocIntel discarding stale worker completion after purge: orderId={} docId={} jobId={}",
                    prepared.orderId(), prepared.documentId(), prepared.jobId());
            throw new NoSuchElementException("Order or document was removed while processing");
        }

        DocIntelJob job = jobOpt.get();
        if (!matchesClaimedAttempt(job, prepared)) {
            log.info("DocIntel discarding stale worker completion: jobId={} status={} attempt={} expectedAttempt={}",
                    job.getId(), job.getStatus(), job.getAttempts(), prepared.expectedAttempts());
            return toView(job, 0, 0, false);
        }

        DocIntelDocument doc = docOpt.get();
        Order order = orderOpt.get();

        // Validate response identity strictly
        if (!Objects.equals(prepared.documentId(), resp.documentId())
                || !Objects.equals(prepared.jobId(), resp.jobId())) {
            return recordFailureLocked(job, prepared, "WORKER_IDENTITY_MISMATCH",
                    "Worker response document_id/job_id mismatch", false);
        }

        // Persist DocIntelPage rows (upsert by document_id + page_number)
        List<DocumentIntelligenceExtractor.PagePayload> extractorPages = new ArrayList<>(resp.pages().size());
        for (DocumentIntelligenceWorkerClient.WorkerPageOutput wp : resp.pages()) {
            DocIntelPage pg = pageRepository.findByDocumentIdAndPageNumber(doc.getId(), wp.pageNumber())
                    .orElseGet(() -> {
                        DocIntelPage created = new DocIntelPage();
                        created.setDocumentId(doc.getId());
                        created.setPageNumber(wp.pageNumber());
                        return created;
                    });
            pg.setWidthPx(wp.widthPx());
            pg.setHeightPx(wp.heightPx());
            pg.setRotationAppliedDeg(wp.rotationAppliedDeg());
            pg.setExtractionMethod(wp.extractionMethod());
            pg.setDetectedScripts(wp.detectedScripts().isEmpty() ? null : String.join(",", wp.detectedScripts()));
            pg.setTesseractLangsUsed(wp.tesseractLangsUsed());
            pg.setRawText(wp.originalText());
            pg.setTranslatedText(wp.englishDictText());
            pg.setTranslationStatus(wp.translationStatus());
            pg.setAvgConfidence(wp.avgConfidence() != null
                    ? BigDecimal.valueOf(wp.avgConfidence()).setScale(2, RoundingMode.HALF_UP) : null);
            pg.setHandwritingSuspected(wp.handwritingSuspected());
            pg.setWarningsJson(toJsonSafe(wp.warnings()));
            pageRepository.save(pg);

            extractorPages.add(new DocumentIntelligenceExtractor.PagePayload(
                    wp.pageNumber(),
                    wp.extractionMethod(),
                    wp.detectedScripts(),
                    wp.originalText(),
                    wp.englishDictText(),
                    wp.translationStatus(),
                    wp.avgConfidence(),
                    wp.handwritingSuspected(),
                    wp.blocks(),
                    wp.warnings()
            ));
        }
        pageRepository.flush();

        // Extract candidate suggestions ONLY (never writes to order_inputs / orders.input_values / autosave / valuation)
        Set<String> existingFieldKeys = collectExistingFieldKeysReadOnly(order);
        List<DocIntelCandidate> existingCandidates = candidateRepository.findByOrderIdOrderByFieldKeyAscCreatedAtAsc(order.getId());
        DocumentIntelligenceExtractor.DocumentOcrPayload ocrPayload =
                new DocumentIntelligenceExtractor.DocumentOcrPayload(
                        resp.schemaVersion(), doc.getId(), job.getId(), extractorPages);

        List<DocIntelCandidate> extracted = extractor.extractCandidates(
                order.getId(), prepared.templateId(), ocrPayload, existingFieldKeys, existingCandidates);
        if (!extracted.isEmpty()) {
            candidateRepository.saveAll(extracted);
            candidateRepository.flush();
        }

        // Update document & job status atomically
        doc.setPageCount(resp.pages().size());
        doc.setStatus("PROCESSED");
        documentRepository.save(doc);

        job.setStatus("COMPLETED");
        job.setCompletedAt(LocalDateTime.now());
        job.setErrorCode(null);
        job.setErrorMessage(null);
        job = jobRepository.saveAndFlush(job);

        auditLogRepository.save(new DocIntelAuditLog(
                order.getId(), doc.getId(), null, null,
                "DOC_INTEL_JOB_COMPLETED", "PROCESSING",
                "PAGES:" + resp.pages().size() + ",CANDIDATES:" + extracted.size(),
                prepared.actorId(), prepared.actorRole()
        ));

        return toView(job, resp.pages().size(), extracted.size(), false);
    }

    private JobStatusView recordFailure(PreparedJob prepared, String errorCode, String errorMessage, boolean retryable) {
        if (orderRepository.findByIdForUpdate(prepared.orderId()).isEmpty()) {
            throw new NoSuchElementException("Order no longer exists");
        }
        Optional<DocIntelJob> jobOpt = jobRepository.findById(prepared.jobId());
        if (jobOpt.isEmpty()) {
            throw new NoSuchElementException("Job no longer exists");
        }
        DocIntelJob job = jobOpt.get();
        if (!matchesClaimedAttempt(job, prepared)) {
            log.info("DocIntel ignoring stale failure write: jobId={} status={} attempt={} expectedAttempt={}",
                    job.getId(), job.getStatus(), job.getAttempts(), prepared.expectedAttempts());
            return toView(job, 0, 0, false);
        }
        return recordFailureLocked(job, prepared, errorCode, errorMessage, retryable);
    }

    private JobStatusView recordFailureLocked(
            DocIntelJob job, PreparedJob prepared, String errorCode, String errorMessage, boolean retryable) {
        String safeCode = (errorCode != null && !errorCode.isBlank()) ? errorCode : "WORKER_FAILED";
        String safeMsg = (errorMessage != null && !errorMessage.isBlank()) ? errorMessage : "Worker processing failed";
        if (!retryable && job.getAttempts() < job.getMaxAttempts()) {
            // Permanent failure: exhaust attempts so retries are not falsely encouraged
            job.setAttempts(job.getMaxAttempts());
        }
        job.setStatus("FAILED");
        job.setErrorCode(safeCode.length() > 64 ? safeCode.substring(0, 64) : safeCode);
        job.setErrorMessage(safeMsg);
        job.setCompletedAt(LocalDateTime.now());
        job = jobRepository.saveAndFlush(job);

        auditLogRepository.save(new DocIntelAuditLog(
                prepared.orderId(), prepared.documentId(), null, null,
                "DOC_INTEL_JOB_FAILED", "PROCESSING",
                job.getErrorCode() + (retryable ? ":RETRYABLE" : ":PERMANENT"),
                prepared.actorId(), prepared.actorRole()
        ));
        return toView(job, 0, 0, false);
    }

    private String buildFailureDetailMessage(DocIntelJob job) {
        String code = job.getErrorCode();
        String msg = job.getErrorMessage();
        if (code != null && !code.isBlank() && msg != null && !msg.isBlank()) {
            return "Previous failure (" + code + "): " + msg + ".";
        }
        if (msg != null && !msg.isBlank()) {
            return "Previous failure: " + msg + ".";
        }
        if (code != null && !code.isBlank()) {
            return "Previous failure (" + code + ").";
        }
        return "Job exceeded maximum attempts (" + job.getMaxAttempts() + ").";
    }

    private Set<String> collectExistingFieldKeysReadOnly(Order order) {
        Set<String> keys = new HashSet<>();
        for (OrderInput oi : orderInputRepository.findAllByOrderId(order.getId())) {
            if (oi.getFieldKey() != null && oi.getFieldValue() != null && !oi.getFieldValue().isBlank()) {
                keys.add(DocumentIntelligenceFieldAllowlist.canonicalKey(oi.getFieldKey()));
            }
        }
        String rawJson = order.getInputValues();
        if (rawJson != null && !rawJson.isBlank()) {
            try {
                Map<String, Object> map = objectMapper.readValue(rawJson, new TypeReference<>() {});
                for (Map.Entry<String, Object> e : map.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null && !String.valueOf(e.getValue()).isBlank()) {
                        keys.add(DocumentIntelligenceFieldAllowlist.canonicalKey(e.getKey()));
                    }
                }
            } catch (Exception ignored) {}
        }
        return keys;
    }

    private String toJsonSafe(List<String> list) {
        if (list == null || list.isEmpty()) return null;
        try {
            return objectMapper.writeValueAsString(list);
        } catch (Exception e) {
            return null;
        }
    }

    private String extractRole(UserDetailsImpl principal) {
        if (principal == null || principal.getAuthorities() == null) return "UNKNOWN";
        return principal.getAuthorities().stream()
                .map(a -> a.getAuthority().replace("ROLE_", ""))
                .findFirst()
                .orElse("UNKNOWN");
    }

    private JobStatusView toView(DocIntelJob job, int pages, int candidates, boolean idempotentReplay) {
        Integer pct = "COMPLETED".equals(job.getStatus()) ? 100 : null;
        return new JobStatusView(
                job.getId(), job.getOrderId(), job.getDocumentId(),
                job.getStatus(), job.getAttempts(), job.getMaxAttempts(),
                job.getErrorCode(), job.getErrorMessage(),
                pages, candidates, idempotentReplay,
                job.getStartedAt(), job.getCompletedAt(),
                "COMPLETED".equals(job.getStatus()) ? "COMPLETED" : null,
                null, pages > 0 ? pages : null, pages > 0 ? pages : null,
                pct, null
        );
    }
}
