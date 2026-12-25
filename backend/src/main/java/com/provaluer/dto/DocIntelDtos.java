package com.provaluer.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public final class DocIntelDtos {

    private DocIntelDtos() {}

    public record DocumentSummary(
            Long id,
            Long orderId,
            String filename,
            String mimeType,
            String fileExt,
            Long sizeBytes,
            String sha256Hex,
            Integer pageCount,
            boolean pageCountDeferred,
            boolean encrypted,
            String encryptionVersion,
            String uploadedRole,
            String status,
            String jobStatus,
            LocalDateTime createdAt
    ) {}

    public record UploadResponse(
            DocumentSummary document,
            boolean duplicate
    ) {}

    public record DecryptedSourceFile(
            String filename,
            String mimeType,
            byte[] content
    ) {}

    public record CandidateView(
            Long id,
            Long orderId,
            Long documentId,
            Long jobId,
            Integer pageNumber,
            String fieldKey,
            String bboxJson,
            Integer paragraphIndex,
            String originalText,
            String originalLang,
            String englishText,
            String translationMode,
            String sourceType,
            String extractionMethod,
            String originalUnit,
            String normalizedValue,
            BigDecimal ocrConfidence,
            BigDecimal extractionConfidence,
            BigDecimal semanticConfidence,
            BigDecimal mappingConfidence,
            BigDecimal confidence,
            String reviewFlagsJson,
            String status,
            int version,
            String confirmedRole,
            LocalDateTime confirmedAt,
            LocalDateTime createdAt
    ) {}

    public record ConfirmCandidateRequest(
            Integer expectedCandidateVersion,
            Integer expectedWorkspaceRevision,
            String adoptedEnglishValue
    ) {}

    public record RejectCandidateRequest(
            Integer expectedCandidateVersion,
            String reasonCode
    ) {}

    public record ReopenCandidateRequest(
            Integer expectedCandidateVersion,
            String reasonCode
    ) {}

    public record CandidateActionResponse(
            CandidateView candidate,
            Integer workspaceRevision,
            boolean idempotentReplay
    ) {}
}
