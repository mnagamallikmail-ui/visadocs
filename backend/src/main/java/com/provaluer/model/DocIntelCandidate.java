package com.provaluer.model;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@Entity
@Table(name = "doc_intel_candidates")
public class DocIntelCandidate {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_id", nullable = false)
    private Long orderId;

    @Column(name = "document_id", nullable = false)
    private Long documentId;

    @Column(name = "job_id")
    private Long jobId;

    @Column(name = "page_number")
    private Integer pageNumber;

    @Column(name = "field_key", nullable = false, length = 128)
    private String fieldKey;

    @Column(name = "bbox_json", columnDefinition = "TEXT")
    private String bboxJson;

    @Column(name = "original_text", columnDefinition = "TEXT")
    private String originalText;

    @Column(name = "original_lang", length = 32)
    private String originalLang;

    @Column(name = "english_text", columnDefinition = "TEXT")
    private String englishText;

    @Column(name = "translation_mode", nullable = false, length = 32)
    private String translationMode = "VERBATIM";

    @Column(name = "confidence", precision = 5, scale = 2)
    private BigDecimal confidence;

    @Column(name = "ocr_confidence", precision = 5, scale = 2)
    private BigDecimal ocrConfidence;

    @Column(name = "extraction_confidence", precision = 5, scale = 2)
    private BigDecimal extractionConfidence;

    @Column(name = "semantic_confidence", precision = 5, scale = 2)
    private BigDecimal semanticConfidence;

    @Column(name = "mapping_confidence", precision = 5, scale = 2)
    private BigDecimal mappingConfidence;

    @Column(name = "source_type", length = 32)
    private String sourceType;

    @Column(name = "original_unit", length = 32)
    private String originalUnit;

    @Column(name = "normalized_value", length = 255)
    private String normalizedValue;

    @Column(name = "paragraph_index")
    private Integer paragraphIndex;

    @Column(name = "extraction_method", length = 32)
    private String extractionMethod;

    @Column(name = "review_flags_json", columnDefinition = "TEXT")
    private String reviewFlagsJson;

    @Column(name = "source_fingerprint", length = 64)
    private String sourceFingerprint;

    @Column(name = "status", nullable = false, length = 32)
    private String status = "UNVERIFIED_DRAFT";

    @Column(name = "version", nullable = false)
    private int version = 1;

    @Column(name = "confirmed_by")
    private Long confirmedBy;

    @Column(name = "confirmed_role", length = 32)
    private String confirmedRole;

    @Column(name = "confirmed_at")
    private LocalDateTime confirmedAt;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getOrderId() { return orderId; }
    public void setOrderId(Long orderId) { this.orderId = orderId; }

    public Long getDocumentId() { return documentId; }
    public void setDocumentId(Long documentId) { this.documentId = documentId; }

    public Long getJobId() { return jobId; }
    public void setJobId(Long jobId) { this.jobId = jobId; }

    public Integer getPageNumber() { return pageNumber; }
    public void setPageNumber(Integer pageNumber) { this.pageNumber = pageNumber; }

    public String getFieldKey() { return fieldKey; }
    public void setFieldKey(String fieldKey) { this.fieldKey = fieldKey; }

    public String getBboxJson() { return bboxJson; }
    public void setBboxJson(String bboxJson) { this.bboxJson = bboxJson; }

    public String getOriginalText() { return originalText; }
    public void setOriginalText(String originalText) { this.originalText = originalText; }

    public String getOriginalLang() { return originalLang; }
    public void setOriginalLang(String originalLang) { this.originalLang = originalLang; }

    public String getEnglishText() { return englishText; }
    public void setEnglishText(String englishText) { this.englishText = englishText; }

    public String getTranslationMode() { return translationMode; }
    public void setTranslationMode(String translationMode) { this.translationMode = translationMode; }

    public BigDecimal getConfidence() { return confidence; }
    public void setConfidence(BigDecimal confidence) { this.confidence = confidence; }

    public BigDecimal getOcrConfidence() { return ocrConfidence; }
    public void setOcrConfidence(BigDecimal ocrConfidence) { this.ocrConfidence = ocrConfidence; }

    public BigDecimal getExtractionConfidence() { return extractionConfidence; }
    public void setExtractionConfidence(BigDecimal extractionConfidence) { this.extractionConfidence = extractionConfidence; }

    public BigDecimal getSemanticConfidence() { return semanticConfidence; }
    public void setSemanticConfidence(BigDecimal semanticConfidence) { this.semanticConfidence = semanticConfidence; }

    public BigDecimal getMappingConfidence() { return mappingConfidence; }
    public void setMappingConfidence(BigDecimal mappingConfidence) { this.mappingConfidence = mappingConfidence; }

    public String getSourceType() { return sourceType; }
    public void setSourceType(String sourceType) { this.sourceType = sourceType; }

    public String getOriginalUnit() { return originalUnit; }
    public void setOriginalUnit(String originalUnit) { this.originalUnit = originalUnit; }

    public String getNormalizedValue() { return normalizedValue; }
    public void setNormalizedValue(String normalizedValue) { this.normalizedValue = normalizedValue; }

    public Integer getParagraphIndex() { return paragraphIndex; }
    public void setParagraphIndex(Integer paragraphIndex) { this.paragraphIndex = paragraphIndex; }

    public String getExtractionMethod() { return extractionMethod; }
    public void setExtractionMethod(String extractionMethod) { this.extractionMethod = extractionMethod; }

    public String getReviewFlagsJson() { return reviewFlagsJson; }
    public void setReviewFlagsJson(String reviewFlagsJson) { this.reviewFlagsJson = reviewFlagsJson; }

    public String getSourceFingerprint() { return sourceFingerprint; }
    public void setSourceFingerprint(String sourceFingerprint) { this.sourceFingerprint = sourceFingerprint; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public int getVersion() { return version; }
    public void setVersion(int version) { this.version = version; }

    public Long getConfirmedBy() { return confirmedBy; }
    public void setConfirmedBy(Long confirmedBy) { this.confirmedBy = confirmedBy; }

    public String getConfirmedRole() { return confirmedRole; }
    public void setConfirmedRole(String confirmedRole) { this.confirmedRole = confirmedRole; }

    public LocalDateTime getConfirmedAt() { return confirmedAt; }
    public void setConfirmedAt(LocalDateTime confirmedAt) { this.confirmedAt = confirmedAt; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}

