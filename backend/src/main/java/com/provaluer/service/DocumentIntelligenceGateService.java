package com.provaluer.service;

import com.provaluer.repository.DocIntelCandidateRepository;
import com.provaluer.repository.DocIntelJobRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * Centralized Phase 3B finalization gate for Document Intelligence.
 *
 * Truth table:
 * - Feature flag DISABLED -> ALLOW (identical to pre-existing behavior)
 * - No OCR jobs/candidates -> ALLOW
 * - DORMANT / FAILED / CANCELLED jobs (with no unresolved candidates) -> ALLOW
 * - QUEUED / PROCESSING jobs -> BLOCK (409 Conflict)
 * - Any UNVERIFIED_DRAFT / CONFLICT_SUGGESTION candidate -> BLOCK (422 Unprocessable Entity)
 * - VERIFIED / REJECTED / SUPERSEDED candidates -> ALLOW
 *
 * Never invoked for draft live previews or historical immutable delivery downloads.
 */
@Service
public class DocumentIntelligenceGateService {

    private static final List<String> ACTIVE_JOB_STATUSES = List.of("QUEUED", "PROCESSING");
    private static final List<String> ACTIONABLE_CANDIDATE_STATUSES = List.of("UNVERIFIED_DRAFT", "CONFLICT_SUGGESTION");

    private final FeatureFlagService featureFlagService;
    private final DocIntelJobRepository jobRepository;
    private final DocIntelCandidateRepository candidateRepository;

    public DocumentIntelligenceGateService(
            FeatureFlagService featureFlagService,
            DocIntelJobRepository jobRepository,
            DocIntelCandidateRepository candidateRepository) {
        this.featureFlagService = featureFlagService;
        this.jobRepository = jobRepository;
        this.candidateRepository = candidateRepository;
    }

    public void assertCanFinalize(Long orderId) {
        if (orderId == null) {
            return;
        }
        // Fail-safe no-op whenever Document Intelligence flag is DISABLED
        if (FeatureFlagService.MODE_DISABLED.equals(featureFlagService.getDocIntelFlagValue())) {
            return;
        }
        if (jobRepository.existsByOrderIdAndStatusIn(orderId, ACTIVE_JOB_STATUSES)) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Document Intelligence OCR job is still in progress for order #" + orderId + ". Wait for completion before finalizing."
            );
        }
        if (candidateRepository.existsByOrderIdAndStatusIn(orderId, ACTIONABLE_CANDIDATE_STATUSES)) {
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "Unresolved Document Intelligence draft or conflict candidates remain for order #" + orderId + ". Confirm or reject them before finalizing."
            );
        }
    }
}

