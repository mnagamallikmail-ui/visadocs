package com.provaluer.service;

import com.provaluer.dto.DocIntelDtos;
import com.provaluer.dto.SaveDocumentValuesRequest;
import com.provaluer.model.DocIntelAuditLog;
import com.provaluer.model.DocIntelCandidate;
import com.provaluer.model.Order;
import com.provaluer.model.OrderInput;
import com.provaluer.repository.DocIntelAuditLogRepository;
import com.provaluer.repository.DocIntelCandidateRepository;
import com.provaluer.repository.OrderInputRepository;
import com.provaluer.repository.OrderRepository;
import com.provaluer.security.UserDetailsImpl;
import com.provaluer.util.AuthorityGovernance;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Phase 3B candidate verification lifecycle service.
 * Enforces feature flag, RBAC, order-state windows, allowlist, authority rank protection
 * (BEFORE calling saveDocumentValues so silent skips never mark VERIFIED), optimistic concurrency,
 * idempotent confirmation, and PII-minimized audit digests.
 */
@Service
public class DocumentIntelligenceCandidateService {

    private final FeatureFlagService featureFlagService;
    private final DocumentWorkspaceService documentWorkspaceService;
    private final DocumentIntelligenceFieldAllowlist allowlist;
    private final OrderRepository orderRepository;
    private final OrderInputRepository orderInputRepository;
    private final DocIntelCandidateRepository candidateRepository;
    private final DocIntelAuditLogRepository auditLogRepository;

    public DocumentIntelligenceCandidateService(
            FeatureFlagService featureFlagService,
            DocumentWorkspaceService documentWorkspaceService,
            DocumentIntelligenceFieldAllowlist allowlist,
            OrderRepository orderRepository,
            OrderInputRepository orderInputRepository,
            DocIntelCandidateRepository candidateRepository,
            DocIntelAuditLogRepository auditLogRepository) {
        this.featureFlagService = featureFlagService;
        this.documentWorkspaceService = documentWorkspaceService;
        this.allowlist = allowlist;
        this.orderRepository = orderRepository;
        this.orderInputRepository = orderInputRepository;
        this.candidateRepository = candidateRepository;
        this.auditLogRepository = auditLogRepository;
    }

    private void assertFeatureEnabled(UserDetailsImpl principal) {
        if (principal == null || !featureFlagService.isDocIntelEnabled(principal)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Document Intelligence feature is not enabled");
        }
    }

    private Order requireAuthorizedOrder(Long orderId, UserDetailsImpl principal, String action, boolean lockForUpdate) {
        assertFeatureEnabled(principal);
        Order order = (lockForUpdate ? orderRepository.findByIdForUpdate(orderId) : orderRepository.findById(orderId))
                .orElseThrow(() -> new NoSuchElementException("Order not found with ID: " + orderId));
        documentWorkspaceService.validateOrderAccess(order, principal, action);
        return order;
    }

    @Transactional(readOnly = true)
    public List<DocIntelDtos.CandidateView> listCandidates(Long orderId, UserDetailsImpl principal) {
        requireAuthorizedOrder(orderId, principal, "VIEW", false);
        return candidateRepository.findByOrderIdOrderByFieldKeyAscCreatedAtAsc(orderId).stream()
                .map(this::toView)
                .toList();
    }

    @Transactional
    public DocIntelDtos.CandidateActionResponse confirmCandidate(
            Long orderId, Long candidateId, DocIntelDtos.ConfirmCandidateRequest req, UserDetailsImpl principal) {
        Order order = requireAuthorizedOrder(orderId, principal, "SAVE", true);
        DocIntelCandidate candidate = candidateRepository.findByIdAndOrderId(candidateId, orderId)
                .orElseThrow(() -> new NoSuchElementException("Candidate not found for order"));

        if (req == null || req.adoptedEnglishValue() == null || req.adoptedEnglishValue().trim().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Verified English value is required before confirming candidate");
        }
        String adoptedValue = req.adoptedEnglishValue().trim();

        // Allowlist hard check (templates 57-61 only, default deny)
        if (!allowlist.isAllowed(order.getTemplateId(), candidate.getFieldKey())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Field is not allowlisted for template: " + candidate.getFieldKey());
        }

        // Untranslated Indic prose requires explicit manual English entry (never auto-confirm empty/untranslated Indic)
        if ("UNTRANSLATED_FLAGGED".equalsIgnoreCase(candidate.getTranslationMode())) {
            boolean stillHasNonLatin = adoptedValue.codePoints().anyMatch(cp -> cp > 0x024F);
            if (stillHasNonLatin) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "Untranslated regional text must be manually entered in verified English before confirmation");
            }
        }

        int currentRev = order.getWorkspaceRevision() != null ? order.getWorkspaceRevision() : 1;

        // Idempotent replay when already VERIFIED with the exact same adopted value
        if ("VERIFIED".equalsIgnoreCase(candidate.getStatus())) {
            if (adoptedValue.equals(candidate.getEnglishText())) {
                return new DocIntelDtos.CandidateActionResponse(toView(candidate), currentRev, true);
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Candidate is already VERIFIED with a different value. Reopen before changing.");
        }

        if (!"UNVERIFIED_DRAFT".equalsIgnoreCase(candidate.getStatus())
                && !"CONFLICT_SUGGESTION".equalsIgnoreCase(candidate.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Candidate in status " + candidate.getStatus() + " cannot be confirmed");
        }

        // Optimistic concurrency checks on BOTH candidate version AND workspace revision
        if (req.expectedCandidateVersion() == null || !req.expectedCandidateVersion().equals(candidate.getVersion())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Stale candidate version. Refresh candidates and retry.");
        }
        if (req.expectedWorkspaceRevision() == null || !req.expectedWorkspaceRevision().equals(currentRev)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Stale workspace revision. Refresh workspace and retry.");
        }

        // Explicit AuthorityGovernance check BEFORE calling saveDocumentValues so silent skips NEVER mark VERIFIED
        int actorRank = AuthorityGovernance.resolveRank(principal);
        String actorRole = AuthorityGovernance.resolveRoleLabel(actorRank);
        Optional<OrderInput> existingInputOpt = orderInputRepository.findByOrderIdAndFieldKeyIgnoreCase(orderId, candidate.getFieldKey());
        String previousDigest = null;
        if (existingInputOpt.isPresent()) {
            OrderInput existingInput = existingInputOpt.get();
            int existingRank = existingInput.getAuthorityRank() != null ? existingInput.getAuthorityRank() : 0;
            if (existingRank > actorRank) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Field is protected by a higher-authority value (" + AuthorityGovernance.resolveRoleLabel(existingRank) + ")");
            }
            previousDigest = redactedDigest(existingInput.getFieldValue());
        }

        // Promote through existing authoritative saveDocumentValues contract
        SaveDocumentValuesRequest saveReq = new SaveDocumentValuesRequest();
        saveReq.setWorkspaceRevision(currentRev);
        saveReq.setValues(Map.of(candidate.getFieldKey(), adoptedValue));
        documentWorkspaceService.saveDocumentValues(orderId, saveReq, principal);

        // Verify value was genuinely persisted before marking VERIFIED
        OrderInput persisted = orderInputRepository.findByOrderIdAndFieldKeyIgnoreCase(orderId, candidate.getFieldKey())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "Failed to verify persisted authoritative field value"));
        if (!adoptedValue.equals(persisted.getFieldValue())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Authoritative field value did not match requested confirmation value");
        }

        // Update candidate state & supersede competing candidates for the same field
        candidate.setEnglishText(adoptedValue);
        candidate.setStatus("VERIFIED");
        candidate.setVersion(candidate.getVersion() + 1);
        candidate.setConfirmedBy(principal.getId());
        candidate.setConfirmedRole(actorRole);
        candidate.setConfirmedAt(LocalDateTime.now());
        candidate.setUpdatedAt(LocalDateTime.now());
        candidateRepository.saveAndFlush(candidate);

        List<DocIntelCandidate> siblings = candidateRepository.findByOrderIdAndFieldKeyOrderByCreatedAtAsc(orderId, candidate.getFieldKey());
        for (DocIntelCandidate sibling : siblings) {
            if (!sibling.getId().equals(candidate.getId())
                    && ("UNVERIFIED_DRAFT".equalsIgnoreCase(sibling.getStatus())
                    || "CONFLICT_SUGGESTION".equalsIgnoreCase(sibling.getStatus()))) {
                sibling.setStatus("SUPERSEDED");
                sibling.setVersion(sibling.getVersion() + 1);
                sibling.setUpdatedAt(LocalDateTime.now());
                candidateRepository.save(sibling);
            }
        }

        // Append PII-minimized immutable audit log (never raw OCR/PII text)
        auditLogRepository.save(new DocIntelAuditLog(
                orderId, candidate.getDocumentId(), candidate.getId(), candidate.getFieldKey(),
                "CANDIDATE_CONFIRMED", previousDigest, redactedDigest(adoptedValue),
                principal.getId(), actorRole
        ));

        Order refreshed = orderRepository.findById(orderId).orElse(order);
        Integer newRev = refreshed.getWorkspaceRevision() != null ? refreshed.getWorkspaceRevision() : currentRev;
        return new DocIntelDtos.CandidateActionResponse(toView(candidate), newRev, false);
    }

    @Transactional
    public DocIntelDtos.CandidateActionResponse rejectCandidate(
            Long orderId, Long candidateId, DocIntelDtos.RejectCandidateRequest req, UserDetailsImpl principal) {
        Order order = requireAuthorizedOrder(orderId, principal, "SAVE", true);
        DocIntelCandidate candidate = candidateRepository.findByIdAndOrderId(candidateId, orderId)
                .orElseThrow(() -> new NoSuchElementException("Candidate not found for order"));

        int currentRev = order.getWorkspaceRevision() != null ? order.getWorkspaceRevision() : 1;
        if ("REJECTED".equalsIgnoreCase(candidate.getStatus())) {
            return new DocIntelDtos.CandidateActionResponse(toView(candidate), currentRev, true);
        }
        if ("VERIFIED".equalsIgnoreCase(candidate.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Verified candidate cannot be rejected directly. Reopen first.");
        }
        if (req == null || req.expectedCandidateVersion() == null || !req.expectedCandidateVersion().equals(candidate.getVersion())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Stale candidate version. Refresh and retry.");
        }

        int actorRank = AuthorityGovernance.resolveRank(principal);
        String actorRole = AuthorityGovernance.resolveRoleLabel(actorRank);
        String prevStatus = candidate.getStatus();

        candidate.setStatus("REJECTED");
        candidate.setVersion(candidate.getVersion() + 1);
        candidate.setUpdatedAt(LocalDateTime.now());
        candidateRepository.saveAndFlush(candidate);

        String safeReason = sanitizeReason(req.reasonCode());
        auditLogRepository.save(new DocIntelAuditLog(
                orderId, candidate.getDocumentId(), candidate.getId(), candidate.getFieldKey(),
                "CANDIDATE_REJECTED", prevStatus, "REJECTED" + (safeReason != null ? ":" + safeReason : ""),
                principal.getId(), actorRole
        ));

        return new DocIntelDtos.CandidateActionResponse(toView(candidate), currentRev, false);
    }

    @Transactional
    public DocIntelDtos.CandidateActionResponse reopenCandidate(
            Long orderId, Long candidateId, DocIntelDtos.ReopenCandidateRequest req, UserDetailsImpl principal) {
        Order order = requireAuthorizedOrder(orderId, principal, "SAVE", true);
        DocIntelCandidate candidate = candidateRepository.findByIdAndOrderId(candidateId, orderId)
                .orElseThrow(() -> new NoSuchElementException("Candidate not found for order"));

        if (!"VERIFIED".equalsIgnoreCase(candidate.getStatus()) && !"REJECTED".equalsIgnoreCase(candidate.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Only VERIFIED or REJECTED candidates can be reopened");
        }
        if (req == null || req.expectedCandidateVersion() == null || !req.expectedCandidateVersion().equals(candidate.getVersion())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Stale candidate version. Refresh and retry.");
        }

        int actorRank = AuthorityGovernance.resolveRank(principal);
        String actorRole = AuthorityGovernance.resolveRoleLabel(actorRank);
        if ("VERIFIED".equalsIgnoreCase(candidate.getStatus())) {
            int confirmedRank = roleLabelToRank(candidate.getConfirmedRole());
            if (actorRank < confirmedRank) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "Insufficient authority to reopen a candidate confirmed by " + candidate.getConfirmedRole());
            }
        }

        String prevStatus = candidate.getStatus();
        candidate.setStatus("UNVERIFIED_DRAFT");
        candidate.setVersion(candidate.getVersion() + 1);
        candidate.setUpdatedAt(LocalDateTime.now());
        candidateRepository.saveAndFlush(candidate);

        String safeReason = sanitizeReason(req.reasonCode());
        auditLogRepository.save(new DocIntelAuditLog(
                orderId, candidate.getDocumentId(), candidate.getId(), candidate.getFieldKey(),
                "CANDIDATE_REOPENED", prevStatus, "UNVERIFIED_DRAFT" + (safeReason != null ? ":" + safeReason : ""),
                principal.getId(), actorRole
        ));

        int currentRev = order.getWorkspaceRevision() != null ? order.getWorkspaceRevision() : 1;
        return new DocIntelDtos.CandidateActionResponse(toView(candidate), currentRev, false);
    }

    private int roleLabelToRank(String role) {
        if (role == null) return 0;
        return switch (role.trim().toUpperCase(Locale.ROOT)) {
            case "ADMIN", "SUPER_ADMIN" -> AuthorityGovernance.RANK_ADMIN;
            case "SPA" -> AuthorityGovernance.RANK_SPA;
            case "PA" -> AuthorityGovernance.RANK_PA;
            default -> AuthorityGovernance.RANK_SYSTEM;
        };
    }

    private String sanitizeReason(String reason) {
        if (reason == null || reason.isBlank()) return null;
        String cleaned = reason.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_]", "_");
        return cleaned.length() > 40 ? cleaned.substring(0, 40) : cleaned;
    }

    /**
     * PII-minimized audit digest: never writes raw names, addresses, PAN, Aadhaar, or OCR text.
     */
    public static String redactedDigest(String value) {
        if (value == null) return null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            return "sha256:" + sb + ":len=" + value.length();
        } catch (NoSuchAlgorithmException e) {
            return "redacted:len=" + value.length();
        }
    }

    private DocIntelDtos.CandidateView toView(DocIntelCandidate c) {
        return new DocIntelDtos.CandidateView(
                c.getId(), c.getOrderId(), c.getDocumentId(), c.getJobId(), c.getPageNumber(),
                c.getFieldKey(), c.getBboxJson(), c.getParagraphIndex(), c.getOriginalText(),
                c.getOriginalLang(), c.getEnglishText(), c.getTranslationMode(), c.getSourceType(),
                c.getExtractionMethod(), c.getOriginalUnit(), c.getNormalizedValue(),
                c.getOcrConfidence(), c.getExtractionConfidence(), c.getSemanticConfidence(),
                c.getMappingConfidence(), c.getConfidence(), c.getReviewFlagsJson(),
                c.getStatus(), c.getVersion(), c.getConfirmedRole(), c.getConfirmedAt(), c.getCreatedAt()
        );
    }
}

