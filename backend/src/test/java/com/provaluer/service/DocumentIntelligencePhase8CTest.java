package com.provaluer.service;

import com.provaluer.model.DocIntelCandidate;
import com.provaluer.service.DocumentIntelligenceExtractor.BBoxPayload;
import com.provaluer.service.DocumentIntelligenceExtractor.DocumentOcrPayload;
import com.provaluer.service.DocumentIntelligenceExtractor.PagePayload;
import com.provaluer.service.DocumentIntelligenceExtractor.TextBlockPayload;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 8C regression tests for full-phrase union bounding-box highlighting.
 */
public class DocumentIntelligencePhase8CTest {

    private final DocumentIntelligenceExtractor extractor =
            new DocumentIntelligenceExtractor(new DocumentIntelligenceFieldAllowlist());

    private TextBlockPayload blk(String text, double x0, double y0, double x1, double y1) {
        return new TextBlockPayload(text, 95.0, new BBoxPayload(x0, y0, x1, y1), "latin");
    }

    @Test
    void unionsMultiWordOwnerNameWithoutIncludingNeighboringWords() {
        List<TextBlockPayload> blocks = List.of(
                blk("Purchaser:", 0.10, 0.14, 0.16, 0.16),
                blk("Ananya", 0.165, 0.14, 0.235, 0.16),
                blk("Sharma", 0.240, 0.14, 0.315, 0.16),
                blk("Land", 0.10, 0.20, 0.14, 0.22)
        );
        DocumentOcrPayload payload = new DocumentOcrPayload("1.0", 88L, 88L, List.of(
                new PagePayload(1, "TESSERACT_OCR", List.of("latin"),
                        "SALE DEED\nPurchaser: Ananya Sharma\nLand Area: 2400 sq ft",
                        null, "ENGLISH_ORIGINAL", 95.0, false, blocks, List.of())
        ));
        List<DocIntelCandidate> out = extractor.extractCandidates(88L, 58L, payload, Set.of(), List.of());
        DocIntelCandidate owner = out.stream().filter(c -> "NAME_OF_THE_OWNER".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("{\"x0\":0.16500,\"y0\":0.14000,\"x1\":0.31500,\"y1\":0.16000}", owner.getBboxJson());
    }

    @Test
    void unionsMultiWordAddressAndTeluguBoundaryAcrossWords() {
        List<TextBlockPayload> blocks = List.of(
                blk("Property", 0.10, 0.30, 0.17, 0.32),
                blk("Address:", 0.18, 0.30, 0.25, 0.32),
                blk("Plot", 0.26, 0.30, 0.30, 0.32),
                blk("42,", 0.31, 0.30, 0.34, 0.32),
                blk("Jubilee", 0.35, 0.30, 0.42, 0.32),
                blk("Hills,", 0.43, 0.30, 0.49, 0.32),
                blk("Hyderabad", 0.50, 0.30, 0.60, 0.32),
                blk("30", 0.20, 0.50, 0.23, 0.52),
                blk("అడుగుల", 0.24, 0.50, 0.32, 0.52),
                blk("రోడ్డు", 0.33, 0.50, 0.40, 0.52)
        );
        DocumentOcrPayload payload = new DocumentOcrPayload("1.0", 88L, 88L, List.of(
                new PagePayload(1, "TESSERACT_OCR", List.of("latin", "telugu"),
                        "SALE DEED\nProperty Address: Plot 42, Jubilee Hills, Hyderabad\n\nSchedule of Property:\nఉత్తరం: 30 అడుగుల రోడ్డు",
                        null, "UNTRANSLATED_MANUAL_REVIEW_REQUIRED", 91.0, false, blocks, List.of())
        ));
        List<DocIntelCandidate> out = extractor.extractCandidates(88L, 58L, payload, Set.of(), List.of());

        DocIntelCandidate addr = out.stream().filter(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("{\"x0\":0.26000,\"y0\":0.30000,\"x1\":0.60000,\"y1\":0.32000}", addr.getBboxJson());

        DocIntelCandidate north = out.stream().filter(c -> "NORTH_1".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("{\"x0\":0.20000,\"y0\":0.50000,\"x1\":0.40000,\"y1\":0.52000}", north.getBboxJson());
    }

    @Test
    void returnsNullBboxWhenNoReliableMatchExists() {
        List<TextBlockPayload> blocks = List.of(blk("Unrelated", 0.1, 0.1, 0.2, 0.12));
        DocumentOcrPayload payload = new DocumentOcrPayload("1.0", 88L, 88L, List.of(
                new PagePayload(1, "TESSERACT_OCR", List.of("latin"),
                        "SALE DEED\nPurchaser: Ananya Sharma",
                        null, "ENGLISH_ORIGINAL", 95.0, false, blocks, List.of())
        ));
        List<DocIntelCandidate> out = extractor.extractCandidates(88L, 58L, payload, Set.of(), List.of());
        DocIntelCandidate owner = out.stream().filter(c -> "NAME_OF_THE_OWNER".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertNull(owner.getBboxJson());
    }

    @Test
    void stopsPropertyAddressBeforeScheduleOfPropertyWithoutBlankLine() {
        List<TextBlockPayload> blocks = List.of(
                blk("Property", 0.10, 0.30, 0.17, 0.32),
                blk("Address:", 0.18, 0.30, 0.25, 0.32),
                blk("Plot", 0.26, 0.30, 0.30, 0.32),
                blk("42,", 0.31, 0.30, 0.34, 0.32),
                blk("Jubilee", 0.35, 0.30, 0.42, 0.32),
                blk("Hills,", 0.43, 0.30, 0.49, 0.32),
                blk("Hyderabad", 0.50, 0.30, 0.60, 0.32),
                blk("Schedule", 0.10, 0.35, 0.18, 0.37),
                blk("of", 0.19, 0.35, 0.21, 0.37),
                blk("Property:", 0.22, 0.35, 0.30, 0.37)
        );
        DocumentOcrPayload payload = new DocumentOcrPayload("1.0", 88L, 88L, List.of(
                new PagePayload(1, "TESSERACT_OCR", List.of("latin"),
                        "SALE DEED\nProperty Address: Plot 42, Jubilee Hills, Hyderabad\nSchedule of Property:\nNorth: 40 ft Road",
                        null, "ENGLISH_ORIGINAL", 95.0, false, blocks, List.of())
        ));
        List<DocIntelCandidate> out = extractor.extractCandidates(88L, 58L, payload, Set.of(), List.of());

        DocIntelCandidate addr = out.stream().filter(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("Plot 42, Jubilee Hills, Hyderabad", addr.getEnglishText());
        assertFalse(addr.getEnglishText().toLowerCase().contains("schedule"));
        assertEquals("{\"x0\":0.26000,\"y0\":0.30000,\"x1\":0.60000,\"y1\":0.32000}", addr.getBboxJson());

        DocIntelCandidate north = out.stream().filter(c -> "NORTH_1".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("40 ft Road", north.getEnglishText());
    }

    @Test
    void stopsPropertyAddressBeforeSpaceJoinedScheduleOfProperty() {
        List<TextBlockPayload> blocks = List.of(
                blk("Property", 0.10, 0.30, 0.17, 0.32),
                blk("Address:", 0.18, 0.30, 0.25, 0.32),
                blk("Plot", 0.26, 0.30, 0.30, 0.32),
                blk("42,", 0.31, 0.30, 0.34, 0.32),
                blk("Jubilee", 0.35, 0.30, 0.42, 0.32),
                blk("Hills,", 0.43, 0.30, 0.49, 0.32),
                blk("Hyderabad", 0.50, 0.30, 0.60, 0.32),
                blk("Schedule", 0.61, 0.30, 0.69, 0.32),
                blk("of", 0.70, 0.30, 0.72, 0.32),
                blk("Property:", 0.73, 0.30, 0.81, 0.32)
        );
        DocumentOcrPayload payload = new DocumentOcrPayload("1.0", 88L, 88L, List.of(
                new PagePayload(1, "TESSERACT_OCR", List.of("latin"),
                        "SALE DEED\nProperty Address: Plot 42, Jubilee Hills, Hyderabad Schedule of Property: North: 40 ft Road",
                        null, "ENGLISH_ORIGINAL", 95.0, false, blocks, List.of())
        ));
        List<DocIntelCandidate> out = extractor.extractCandidates(88L, 58L, payload, Set.of(), List.of());

        DocIntelCandidate addr = out.stream().filter(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("Plot 42, Jubilee Hills, Hyderabad", addr.getEnglishText());
        assertFalse(addr.getEnglishText().toLowerCase().contains("schedule"));
        assertEquals("{\"x0\":0.26000,\"y0\":0.30000,\"x1\":0.60000,\"y1\":0.32000}", addr.getBboxJson());

        DocIntelCandidate north = out.stream().filter(c -> "NORTH_1".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("40 ft Road", north.getEnglishText());
    }

    @Test
    void preservesMultilinePropertyAddressAndStopsBeforeScheduleOfProperty() {
        DocumentOcrPayload payload = new DocumentOcrPayload("1.0", 88L, 88L, List.of(
                new PagePayload(1, "TESSERACT_OCR", List.of("latin"),
                        "SALE DEED\nProperty Address: Plot 42, Road No 12\nJubilee Hills, Hyderabad 500033\nSchedule of Property:\nNorth: 40 ft Road",
                        null, "ENGLISH_ORIGINAL", 95.0, false, List.of(), List.of())
        ));
        List<DocIntelCandidate> out = extractor.extractCandidates(88L, 58L, payload, Set.of(), List.of());

        DocIntelCandidate addr = out.stream().filter(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("Plot 42, Road No 12 Jubilee Hills, Hyderabad 500033", addr.getEnglishText());
        assertFalse(addr.getEnglishText().toLowerCase().contains("schedule"));
    }

    @Test
    void preservesScheduleAAndScheduleBSeparationAndMultiScheduleDetection() {
        DocumentOcrPayload payload = new DocumentOcrPayload("1.0", 88L, 88L, List.of(
                new PagePayload(1, "TESSERACT_OCR", List.of("latin"),
                        "SALE DEED\nProperty Address: Plot 10, Banjara Hills, Hyderabad\nSchedule A (as per sale deed)\nSurvey No: 101/A\nNorth: Road\nSchedule B\nSurvey No: 102/B\nSouth: Park",
                        null, "ENGLISH_ORIGINAL", 95.0, false, List.of(), List.of())
        ));
        List<DocIntelCandidate> out = extractor.extractCandidates(88L, 58L, payload, Set.of(), List.of());

        DocIntelCandidate addr = out.stream().filter(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("Plot 10, Banjara Hills, Hyderabad", addr.getEnglishText());
        assertFalse(addr.getEnglishText().toLowerCase().contains("schedule"));
        assertTrue(out.stream().anyMatch(c -> "NORTH_1".equals(c.getFieldKey()) && "Road".equals(c.getEnglishText())));
        assertTrue(out.stream().anyMatch(c -> "SOUTH_1".equals(c.getFieldKey()) && "Park".equals(c.getEnglishText())));
        assertTrue(out.stream().allMatch(c -> "CONFLICT_SUGGESTION".equals(c.getStatus())
                || (c.getReviewFlagsJson() != null && c.getReviewFlagsJson().contains("MULTI_PROPERTY_REVIEW_REQUIRED"))));
    }

    @Test
    void capsMultiScriptOriginalLangWithoutTruncatingScriptTokensOrExceeding32Chars() {
        List<String> sixScripts = List.of("devanagari", "kannada", "latin", "malayalam", "tamil", "telugu");
        // Raw joined length is 49 chars (> VARCHAR(32))
        assertTrue(String.join(",", sixScripts).length() > 32);

        DocumentOcrPayload payload = new DocumentOcrPayload("1.0", 88L, 88L, List.of(
                new PagePayload(1, "TESSERACT_OCR", sixScripts,
                        "SALE DEED\nPurchaser: Ananya Sharma\nLand Area: 2400 sq ft",
                        null, "UNTRANSLATED_MANUAL_REVIEW_REQUIRED", 88.0, false, List.of(), List.of())
        ));
        List<DocIntelCandidate> out = extractor.extractCandidates(88L, 58L, payload, Set.of(), List.of());
        assertFalse(out.isEmpty());
        for (DocIntelCandidate c : out) {
            assertNotNull(c.getOriginalLang());
            assertTrue(c.getOriginalLang().length() <= 32, "originalLang exceeded VARCHAR(32): " + c.getOriginalLang());
            assertTrue(c.getOriginalLang().matches("[a-z]+(,[a-z]+)*(,\\+\\d+)?"),
                    "originalLang must contain whole script tokens + optional +N suffix: " + c.getOriginalLang());
            assertEquals("devanagari,kannada,latin,+3", c.getOriginalLang());
        }
        // Short lists remain completely unchanged
        assertEquals("latin,telugu", DocumentIntelligenceExtractor.formatOriginalLang(List.of("latin", "telugu")));
        assertEquals("unknown", DocumentIntelligenceExtractor.formatOriginalLang(List.of()));
    }
}

