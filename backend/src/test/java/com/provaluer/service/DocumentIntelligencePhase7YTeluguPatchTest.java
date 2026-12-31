package com.provaluer.service;

import com.provaluer.model.DocIntelCandidate;
import com.provaluer.service.DocumentIntelligenceExtractor.DocumentOcrPayload;
import com.provaluer.service.DocumentIntelligenceExtractor.PagePayload;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 7Y regression tests for semicolon colon-confusion tolerance in BOUNDARY_PATTERN.
 */
public class DocumentIntelligencePhase7YTeluguPatchTest {

    private final DocumentIntelligenceExtractor extractor =
            new DocumentIntelligenceExtractor(new DocumentIntelligenceFieldAllowlist());

    private DocumentOcrPayload ocr(String text, double conf, String transStatus, List<String> scripts) {
        return new DocumentOcrPayload("1.0", 79L, 79L, List.of(
                new PagePayload(1, "TESSERACT_OCR", scripts, text, null, transStatus, conf, conf < 60.0, List.of(), List.of())
        ));
    }

    @Test
    void recoversTeluguWestBoundaryWithSemicolonSeparatorFrom180DpiOcr() {
        String text = "SALE DEED Schedule of Property: "
                + "ఉత్తరం: 30 అడుగుల రోడ్డు "
                + "దక్షిణం: ప్లాట్ 7 "
                + "తూర్పు: ఖాళీ సలం "
                + "పడమర; పొరుగు ఇల్లు";
        List<DocIntelCandidate> out = extractor.extractCandidates(
                79L, 58L, ocr(text, 90.06, "UNTRANSLATED_MANUAL_REVIEW_REQUIRED", List.of("latin", "telugu")), Set.of(), List.of());

        DocIntelCandidate west = out.stream().filter(c -> "WEST_1".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertTrue(west.getOriginalText().contains("పడమర;"));
        assertTrue(west.getOriginalText().contains("పొరుగు ఇల్లు"));
        assertEquals("UNTRANSLATED_FLAGGED", west.getTranslationMode());
        assertEquals("", west.getEnglishText());
        assertTrue(west.getReviewFlagsJson().contains("MANUAL_ENGLISH_REVIEW_REQUIRED"));

        assertTrue(out.stream().anyMatch(c -> "NORTH_1".equals(c.getFieldKey())));
        assertTrue(out.stream().anyMatch(c -> "SOUTH_1".equals(c.getFieldKey())));
        assertTrue(out.stream().anyMatch(c -> "EAST_1".equals(c.getFieldKey())));
        assertTrue(out.stream().noneMatch(c -> c.getFieldKey().endsWith("_2")));
    }

    @Test
    void englishBoundariesRemainSeparateAndIgnoreArbitraryPunctuationInProse() {
        String text = "SALE DEED Schedule of Property: "
                + "North: 40 ft Wide Road South: Plot No 41 East: Open Plot West: Neighbor House";
        List<DocIntelCandidate> out = extractor.extractCandidates(
                79L, 58L, ocr(text, 96.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());
        assertEquals("40 ft Wide Road", out.stream().filter(c -> "NORTH_1".equals(c.getFieldKey())).findFirst().orElseThrow().getEnglishText());
        assertEquals("Plot No 41", out.stream().filter(c -> "SOUTH_1".equals(c.getFieldKey())).findFirst().orElseThrow().getEnglishText());
        assertEquals("Open Plot", out.stream().filter(c -> "EAST_1".equals(c.getFieldKey())).findFirst().orElseThrow().getEnglishText());
        assertEquals("Neighbor House", out.stream().filter(c -> "WEST_1".equals(c.getFieldKey())).findFirst().orElseThrow().getEnglishText());

        // Ordinary prose with period/question/slash/no separator must NOT create boundary candidates
        String prose = "Sale Deed Schedule of Property: Facing North. Access on South? Near East/West junction.";
        List<DocIntelCandidate> proseOut = extractor.extractCandidates(
                79L, 58L, ocr(prose, 94.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());
        assertTrue(proseOut.stream().noneMatch(c ->
                Set.of("NORTH_1", "SOUTH_1", "EAST_1", "WEST_1").contains(c.getFieldKey())));
    }
}

