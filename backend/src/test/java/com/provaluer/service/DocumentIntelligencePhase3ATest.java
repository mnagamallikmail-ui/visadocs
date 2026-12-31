package com.provaluer.service;

import com.provaluer.model.DocIntelCandidate;
import com.provaluer.service.DocumentIntelligenceExtractor.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

public class DocumentIntelligencePhase3ATest {

    private final DocumentIntelligenceFieldAllowlist allowlist = new DocumentIntelligenceFieldAllowlist();
    private final DocumentIntelligenceExtractor extractor = new DocumentIntelligenceExtractor(allowlist);

    @Test
    void allowlistCoversFiveTemplatesAndDeniesUnknownAndExcludedKeys() {
        assertEquals(Set.of(57L, 58L, 59L, 60L, 61L), allowlist.getVerifiedTemplateIds());

        // Default deny for unknown template or null
        assertFalse(allowlist.isAllowed(999L, "NAME_OF_THE_OWNER"));
        assertFalse(allowlist.isAllowed(null, "NAME_OF_THE_OWNER"));
        assertFalse(allowlist.isAllowed(58L, "UNKNOWN_RANDOM_KEY"));

        // Eligible factual fields
        assertTrue(allowlist.isAllowed(57L, "CARPET_AREA"));
        assertTrue(allowlist.isAllowed(57L, "PLINTH_AREA"));
        assertTrue(allowlist.isAllowed(57L, "SALEABLE_AREA"));
        assertTrue(allowlist.isAllowed(57L, "UNDIVIDED_LAND_AREA"));
        assertTrue(allowlist.isAllowed(58L, "EAST_1"));
        assertTrue(allowlist.isAllowed(59L, "NORTH_1"));
        assertTrue(allowlist.isAllowed(60L, "LAND_AREA"));
        assertTrue(allowlist.isAllowed(61L, "LIST_OF_DOCUMENTS_1"));

        // Every hard-excluded category MUST return false across all templates
        List<String> excluded = List.of(
                "CALC:60-N5", "CALC:N1+N2+N3+N4", "N1", "N2", "N3", "N4", "N5",
                "IMG_FRONT", "IMG_MAP", "FAIR_VALUE", "REALIZABLE_VALUE", "DISTRESS_SALE_VALUE",
                "GOVERNMENT_VALUE", "GOVT_RATE", "MARKET_RATE_FLAT", "RATE_PER_UNIT_LAND",
                "LAND_TABLE", "BUILDING_TABLE", "COMPOSITE_PROPERTY_TABLE",
                "EAST_2", "WEST_2", "NORTH_2", "SOUTH_2",
                "GOOGLE_COORDINATES", "CAVEATS_1", "SPECIAL_REMARKS_1",
                "20%_MORE", "SARFAESI", "VIOLATIONS"
        );
        for (Long tplId : allowlist.getVerifiedTemplateIds()) {
            for (String key : excluded) {
                assertFalse(allowlist.isAllowed(tplId, key), "Must exclude " + key + " on template " + tplId);
            }
        }
    }

    @Test
    void deedBoundariesRequireDeedContextAndNeverAllowSiteActuals() {
        assertTrue(allowlist.isDeedBoundaryContextAllowed(58L, "EAST_1", true, false));
        assertFalse(allowlist.isDeedBoundaryContextAllowed(58L, "EAST_1", false, false));
        assertFalse(allowlist.isDeedBoundaryContextAllowed(58L, "EAST_1", true, true));
        assertFalse(allowlist.isDeedBoundaryContextAllowed(58L, "EAST_2", true, false));
        assertTrue(allowlist.isDeedBoundaryContextAllowed(57L, "EAST_1", true, false));
        assertFalse(allowlist.isDeedBoundaryContextAllowed(57L, "EAST_2", true, false));
    }

    @Test
    void extractsFactualFieldsWithSeparateConfidencesAreaUnitsAndNoSiteBoundaryLeak() {
        PagePayload page = new PagePayload(
                1,
                "TESSERACT_OCR",
                List.of("latin"),
                "Owner Name: Synthetic Holdings\n"
                        + "Property Address: Plot 12, Sample Road, Hyderabad\n"
                        + "Land Area: 250 sq.yd\n"
                        + "Doc.No. 1234/2023\n"
                        + "Boundaries as per Sale Deed:\n"
                        + "East: 40 Feet Road\n"
                        + "North: Plot No. 11\n",
                null,
                "ENGLISH_ORIGINAL",
                88.5,
                false,
                List.of(new TextBlockPayload("250", 88.5, new BBoxPayload(0.10, 0.20, 0.30, 0.25), "latin")),
                List.of()
        );
        DocumentOcrPayload payload = new DocumentOcrPayload("1.0", 10L, 20L, List.of(page));
        List<DocIntelCandidate> out = extractor.extractCandidates(100L, 58L, payload, Set.of(), List.of());

        DocIntelCandidate area = out.stream().filter(c -> "LAND_AREA".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("sq.yd", area.getOriginalUnit());
        assertNotNull(area.getNormalizedValue());
        assertTrue(area.getNormalizedValue().contains("Sq.Ft"));
        assertNotNull(area.getOcrConfidence());
        assertNotNull(area.getExtractionConfidence());
        assertNotNull(area.getSemanticConfidence());
        assertNotNull(area.getMappingConfidence());
        assertNotNull(area.getBboxJson());
        assertTrue(area.getBboxJson().contains("\"x0\":0.10000"));
        assertNull(area.getParagraphIndex());

        assertTrue(out.stream().anyMatch(c -> "EAST_1".equals(c.getFieldKey())));
        assertTrue(out.stream().anyMatch(c -> "NORTH_1".equals(c.getFieldKey())));
        assertTrue(out.stream().noneMatch(c -> c.getFieldKey().endsWith("_2")));
    }

    @Test
    void nativeTextUsesNullBboxAndTruthfulParagraphIndexAndDropsMalformedCoords() {
        PagePayload nativePage = new PagePayload(
                2, "NATIVE_PDF_TEXT", List.of("latin"),
                "Intro line\nCarpet Area: 1200 sq.ft\nPlinth Area: 1450 sq.ft",
                null, "ENGLISH_ORIGINAL", 99.0, false, List.of(), List.of()
        );
        List<DocIntelCandidate> nativeOut = extractor.extractCandidates(
                100L, 57L, new DocumentOcrPayload("1.0", 11L, 21L, List.of(nativePage)), Set.of(), List.of());
        DocIntelCandidate carpet = nativeOut.stream().filter(c -> "CARPET_AREA".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertNull(carpet.getBboxJson());
        assertEquals(1, carpet.getParagraphIndex());
        assertEquals("NATIVE_PDF_TEXT", carpet.getSourceType());

        // Malformed bbox (x0 > x1) must be dropped, never saved
        assertFalse(DocumentIntelligenceExtractor.isValidBbox(new BBoxPayload(0.8, 0.2, 0.3, 0.5)));
        assertFalse(DocumentIntelligenceExtractor.isValidBbox(new BBoxPayload(0.0, 0.0, 1.2, 0.5)));
        assertFalse(DocumentIntelligenceExtractor.isValidBbox(new BBoxPayload(Double.NaN, 0.0, 0.5, 0.5)));
        PagePayload badBboxPage = new PagePayload(
                1, "TESSERACT_OCR", List.of("latin"),
                "Land Area: 500 sq.ft", null, "ENGLISH_ORIGINAL", 91.0, false,
                List.of(new TextBlockPayload("500", 91.0, new BBoxPayload(0.9, 0.2, 0.2, 0.5), "latin")),
                List.of()
        );
        List<DocIntelCandidate> badOut = extractor.extractCandidates(
                100L, 58L, new DocumentOcrPayload("1.0", 12L, 22L, List.of(badBboxPage)), Set.of(), List.of());
        assertNull(badOut.get(0).getBboxJson());
        assertTrue(badOut.get(0).getReviewFlagsJson().contains("INVALID_BBOX_DROPPED"));
    }

    @Test
    void flagsConflictsExistingValuesMultiPropertyCharConfusionUntranslatedAndUnitAmbiguity() {
        PagePayload p1 = new PagePayload(
                1, "TESSERACT_OCR", List.of("latin", "telugu"),
                "Sy.No. 45/2A\nSy.No. 88/B\n"
                        + "Land Area: 500\n"
                        + "Owner Name: యజమాని టెస్ట్\n"
                        + "Doc.No. 1234/2023\n"
                        + "Doc.No. 5678/2023\n",
                null, "UNTRANSLATED_MANUAL_REVIEW_REQUIRED", 78.0, true, List.of(), List.of()
        );
        List<DocIntelCandidate> out = extractor.extractCandidates(
                200L, 58L, new DocumentOcrPayload("1.0", 15L, 25L, List.of(p1)),
                Set.of("NAME_OF_THE_OWNER"), List.of());

        DocIntelCandidate area = out.stream().filter(c -> "LAND_AREA".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertTrue(area.getReviewFlagsJson().contains("UNIT_AMBIGUITY_REVIEW_REQUIRED"));
        assertTrue(area.getReviewFlagsJson().contains("MULTI_PROPERTY_REVIEW_REQUIRED"));
        assertTrue(area.getReviewFlagsJson().contains("HANDWRITING_BEST_EFFORT_REVIEW"));
        assertNull(area.getNormalizedValue());

        DocIntelCandidate owner = out.stream().filter(c -> "NAME_OF_THE_OWNER".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("CONFLICT_SUGGESTION", owner.getStatus()); // existing value protected
        assertEquals("UNTRANSLATED_FLAGGED", owner.getTranslationMode());
        assertEquals("", owner.getEnglishText()); // never invent translation
        assertTrue(owner.getReviewFlagsJson().contains("MANUAL_ENGLISH_REVIEW_REQUIRED"));

        List<DocIntelCandidate> docs = out.stream().filter(c -> "LIST_OF_DOCUMENTS_1".equals(c.getFieldKey())).toList();
        assertEquals(2, docs.size());
        assertTrue(docs.stream().allMatch(d -> "CONFLICT_SUGGESTION".equals(d.getStatus())));
        assertTrue(docs.stream().anyMatch(d -> d.getReviewFlagsJson().contains("CHAR_CONFUSION_CHECK_REQUIRED")));

        // Duplicate candidates suppressed cleanly via source_fingerprint
        List<DocIntelCandidate> dupRun = extractor.extractCandidates(
                200L, 58L, new DocumentOcrPayload("1.0", 15L, 25L, List.of(p1)),
                Set.of("NAME_OF_THE_OWNER"), out);
        assertTrue(dupRun.isEmpty());
    }
}

