package com.provaluer.service;

import com.provaluer.model.DocIntelCandidate;
import com.provaluer.service.DocumentIntelligenceExtractor.DocumentOcrPayload;
import com.provaluer.service.DocumentIntelligenceExtractor.PagePayload;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 7T regression tests for controlled field-mapping expansion:
 * - Template 58: PLOT_NO_SURVEY_NO_1 and DOCUMENTS_PERUSED
 * - Template 57: NORTH_1, SOUTH_1, EAST_1, WEST_1
 * - UDS: bare "Undivided Share" recognition & missing numeric safety
 */
public class DocumentIntelligencePhase7TFieldMappingTest {

    private final DocumentIntelligenceFieldAllowlist allowlist = new DocumentIntelligenceFieldAllowlist();
    private final DocumentIntelligenceExtractor extractor = new DocumentIntelligenceExtractor(allowlist);

    private DocumentOcrPayload ocr(String text, double conf, String transStatus, List<String> scripts) {
        return new DocumentOcrPayload("1.0", 70L, 70L, List.of(
                new PagePayload(1, "TESSERACT_OCR", scripts, text, null, transStatus, conf, conf < 60.0, List.of(), List.of())
        ));
    }

    @Test
    void template58AllowsAndExtractsPlotSurveyAndDocumentsPerused() {
        assertTrue(allowlist.isAllowed(58L, "PLOT_NO_SURVEY_NO_1"));
        assertTrue(allowlist.isAllowed(58L, "DOCUMENTS_PERUSED"));
        assertFalse(allowlist.isAllowed(59L, "PLOT_NO_SURVEY_NO_1"));
        assertFalse(allowlist.isAllowed(60L, "DOCUMENTS_PERUSED"));
        assertFalse(allowlist.isAllowed(57L, "PLOT_NO_SURVEY_NO_1"));

        String text = """
                SALE DEED
                Doc.No. 4521/2025
                Purchaser: Ananya Sharma
                Survey No: 128/A
                Plot No: 42
                Land Area: 2400 sq ft
                Schedule of Property:
                North: 40 ft Wide Road
                South: Plot No 41
                East: Open Plot
                West: Neighbor House
                """;
        List<DocIntelCandidate> out = extractor.extractCandidates(
                70L, 58L, ocr(text, 95.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());

        List<DocIntelCandidate> docRefs = out.stream().filter(c -> "DOCUMENTS_PERUSED".equals(c.getFieldKey())).toList();
        assertEquals(1, docRefs.size());
        assertEquals("Doc.No. 4521/2025", docRefs.get(0).getEnglishText());

        List<DocIntelCandidate> surveys = out.stream().filter(c -> "PLOT_NO_SURVEY_NO_1".equals(c.getFieldKey())).toList();
        assertTrue(surveys.stream().anyMatch(c -> c.getEnglishText().contains("128/A")));
        assertTrue(surveys.stream().anyMatch(c -> c.getEnglishText().contains("42")));
        // Boundary "South: Plot No 41" must NOT pollute subject PLOT_NO_SURVEY_NO_1
        assertTrue(surveys.stream().noneMatch(c -> c.getEnglishText().contains("41")));
        assertTrue(out.stream().allMatch(c -> "UNVERIFIED_DRAFT".equals(c.getStatus()) || "CONFLICT_SUGGESTION".equals(c.getStatus())));
    }

    @Test
    void template58RejectsTitleOnlyDocRefAndNonNumericSurvey() {
        String text = """
                SALE DEED Doc executed today
                Survey No: N/A
                Plot No: TBD
                """;
        List<DocIntelCandidate> out = extractor.extractCandidates(
                70L, 58L, ocr(text, 92.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());
        assertTrue(out.stream().noneMatch(c -> "DOCUMENTS_PERUSED".equals(c.getFieldKey())));
        assertTrue(out.stream().noneMatch(c -> "PLOT_NO_SURVEY_NO_1".equals(c.getFieldKey())));
    }

    @Test
    void template58TeluguSurveyPreservesOriginalAndRequiresManualReview() {
        String te = "విక్రయ దస్తావేజు\nసర్వే నంబర్: 45/2\nవిస్తీర్ణం: 200 sq yd";
        List<DocIntelCandidate> out = extractor.extractCandidates(
                70L, 58L, ocr(te, 84.0, "UNTRANSLATED_MANUAL_REVIEW_REQUIRED", List.of("telugu")), Set.of(), List.of());
        DocIntelCandidate sy = out.stream().filter(c -> "PLOT_NO_SURVEY_NO_1".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("UNTRANSLATED_FLAGGED", sy.getTranslationMode());
        assertEquals("", sy.getEnglishText());
        assertTrue(sy.getOriginalText().contains("45/2"));
        assertTrue(sy.getReviewFlagsJson().contains("MANUAL_ENGLISH_REVIEW_REQUIRED"));
    }

    @Test
    void template57ExtractsFourDeedBoundariesAndNeverSiteActual() {
        String flat = """
                SALE DEED
                Schedule of Property:
                North: Corridor
                South: Flat 401
                East: Open Shaft
                West: Staircase
                """;
        List<DocIntelCandidate> out = extractor.extractCandidates(
                70L, 57L, ocr(flat, 94.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());
        assertTrue(out.stream().anyMatch(c -> "NORTH_1".equals(c.getFieldKey()) && "Corridor".equals(c.getEnglishText())));
        assertTrue(out.stream().anyMatch(c -> "SOUTH_1".equals(c.getFieldKey()) && "Flat 401".equals(c.getEnglishText())));
        assertTrue(out.stream().anyMatch(c -> "EAST_1".equals(c.getFieldKey()) && "Open Shaft".equals(c.getEnglishText())));
        assertTrue(out.stream().anyMatch(c -> "WEST_1".equals(c.getFieldKey()) && "Staircase".equals(c.getEnglishText())));
        assertTrue(out.stream().noneMatch(c -> c.getFieldKey().endsWith("_2")));
    }

    @Test
    void udsRecognizesBareUndividedShareAndIgnoresMissingNumber() {
        String okText = "Sale Deed\nUndivided Share: 48.5 Sq.Yd";
        List<DocIntelCandidate> ok = extractor.extractCandidates(
                70L, 57L, ocr(okText, 94.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());
        DocIntelCandidate uds = ok.stream().filter(c -> "UNDIVIDED_LAND_AREA".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("436.50 Sq.Ft (proposed from 48.5 Sq.Yd)", uds.getNormalizedValue());
        assertEquals("Sq.Yd", uds.getOriginalUnit());

        String missingNum = "Sale Deed\nUndivided Share: As per schedule";
        List<DocIntelCandidate> empty = extractor.extractCandidates(
                70L, 57L, ocr(missingNum, 94.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());
        assertTrue(empty.stream().noneMatch(c -> "UNDIVIDED_LAND_AREA".equals(c.getFieldKey())));
    }
}

