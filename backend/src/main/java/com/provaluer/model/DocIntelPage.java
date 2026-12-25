package com.provaluer.model;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@Entity
@Table(name = "doc_intel_pages",
        uniqueConstraints = {
                @UniqueConstraint(name = "uq_doc_intel_pages_doc_page", columnNames = {"document_id", "page_number"})
        })
public class DocIntelPage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "document_id", nullable = false)
    private Long documentId;

    @Column(name = "page_number", nullable = false)
    private Integer pageNumber;

    @Column(name = "render_rel_path", length = 512)
    private String renderRelPath;

    @Column(name = "width_px")
    private Integer widthPx;

    @Column(name = "height_px")
    private Integer heightPx;

    @Column(name = "detected_scripts", length = 64)
    private String detectedScripts;

    @Column(name = "extraction_method", length = 32)
    private String extractionMethod;

    @Column(name = "raw_text", columnDefinition = "TEXT")
    private String rawText;

    @Column(name = "translated_text", columnDefinition = "TEXT")
    private String translatedText;

    @Column(name = "avg_confidence", precision = 5, scale = 2)
    private BigDecimal avgConfidence;

    @Column(name = "is_handwriting_suspected", nullable = false)
    private boolean handwritingSuspected = false;

    @Column(name = "rotation_applied_deg")
    private Integer rotationAppliedDeg;

    @Column(name = "translation_status", length = 64)
    private String translationStatus;

    @Column(name = "tesseract_langs_used", length = 64)
    private String tesseractLangsUsed;

    @Column(name = "warnings_json", columnDefinition = "TEXT")
    private String warningsJson;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getDocumentId() { return documentId; }
    public void setDocumentId(Long documentId) { this.documentId = documentId; }

    public Integer getPageNumber() { return pageNumber; }
    public void setPageNumber(Integer pageNumber) { this.pageNumber = pageNumber; }

    public String getRenderRelPath() { return renderRelPath; }
    public void setRenderRelPath(String renderRelPath) { this.renderRelPath = renderRelPath; }

    public Integer getWidthPx() { return widthPx; }
    public void setWidthPx(Integer widthPx) { this.widthPx = widthPx; }

    public Integer getHeightPx() { return heightPx; }
    public void setHeightPx(Integer heightPx) { this.heightPx = heightPx; }

    public String getDetectedScripts() { return detectedScripts; }
    public void setDetectedScripts(String detectedScripts) { this.detectedScripts = detectedScripts; }

    public String getExtractionMethod() { return extractionMethod; }
    public void setExtractionMethod(String extractionMethod) { this.extractionMethod = extractionMethod; }

    public String getRawText() { return rawText; }
    public void setRawText(String rawText) { this.rawText = rawText; }

    public String getTranslatedText() { return translatedText; }
    public void setTranslatedText(String translatedText) { this.translatedText = translatedText; }

    public BigDecimal getAvgConfidence() { return avgConfidence; }
    public void setAvgConfidence(BigDecimal avgConfidence) { this.avgConfidence = avgConfidence; }

    public boolean isHandwritingSuspected() { return handwritingSuspected; }
    public void setHandwritingSuspected(boolean handwritingSuspected) { this.handwritingSuspected = handwritingSuspected; }

    public Integer getRotationAppliedDeg() { return rotationAppliedDeg; }
    public void setRotationAppliedDeg(Integer rotationAppliedDeg) { this.rotationAppliedDeg = rotationAppliedDeg; }

    public String getTranslationStatus() { return translationStatus; }
    public void setTranslationStatus(String translationStatus) { this.translationStatus = translationStatus; }

    public String getTesseractLangsUsed() { return tesseractLangsUsed; }
    public void setTesseractLangsUsed(String tesseractLangsUsed) { this.tesseractLangsUsed = tesseractLangsUsed; }

    public String getWarningsJson() { return warningsJson; }
    public void setWarningsJson(String warningsJson) { this.warningsJson = warningsJson; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}

