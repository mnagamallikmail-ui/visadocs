package com.provaluer.service;

import com.provaluer.model.DocIntelCandidate;
import com.provaluer.service.DocumentIntelligenceExtractor.DocumentOcrPayload;
import com.provaluer.service.DocumentIntelligenceExtractor.DocumentType;
import com.provaluer.service.DocumentIntelligenceExtractor.PagePayload;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 7I: isolated synthetic acceptance tests for regional languages
 * (Hindi, Tamil, Kannada, Malayalam + English/Telugu regressions),
 * template 57-61 field-mapping acceptance, and cross-page/schedule isolation.
 * Does NOT modify production extraction rules or touch production data.
 */
public class DocumentIntelligencePhase7IRegionalAcceptanceTest {

    private final DocumentIntelligenceFieldAllowlist allowlist = new DocumentIntelligenceFieldAllowlist();
    private final DocumentIntelligenceExtractor extractor = new DocumentIntelligenceExtractor(allowlist);

    private DocumentOcrPayload singlePage(String text, double conf, String transStatus, List<String> scripts) {
        return new DocumentOcrPayload("1.0", 10L, 10L, List.of(
                new PagePayload(1, "TESSERACT_OCR", scripts, text, null, transStatus, conf, conf < 60.0, List.of(), List.of())
        ));
    }

    private void assertRegionalBoundariesAndSafety(String text, String scriptName, String expectedNorthToken) {
        List<DocIntelCandidate> out = extractor.extractCandidates(
                10L, 58L,
                singlePage(text, 86.0, "UNTRANSLATED_MANUAL_REVIEW_REQUIRED", List.of(scriptName)),
                Set.of(), List.of());

        DocIntelCandidate north = out.stream().filter(c -> "NORTH_1".equals(c.getFieldKey())).findFirst()
                .orElseThrow(() -> new AssertionError(scriptName + ": expected NORTH_1 candidate"));
        assertTrue(north.getOriginalText().contains(expectedNorthToken),
                scriptName + ": original text should be preserved");
        assertEquals("UNTRANSLATED_FLAGGED", north.getTranslationMode());
        assertTrue(north.getReviewFlagsJson().contains("MANUAL_ENGLISH_REVIEW_REQUIRED"));

        assertTrue(out.stream().anyMatch(c -> "SOUTH_1".equals(c.getFieldKey())), scriptName + ": expected SOUTH_1");
        assertTrue(out.stream().anyMatch(c -> "EAST_1".equals(c.getFieldKey())), scriptName + ": expected EAST_1");
        assertTrue(out.stream().anyMatch(c -> "WEST_1".equals(c.getFieldKey())), scriptName + ": expected WEST_1");
        assertTrue(out.stream().anyMatch(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey())), scriptName + ": expected PROPERTY_ADDRESS");
        assertTrue(out.stream().anyMatch(c -> "LAND_AREA".equals(c.getFieldKey())), scriptName + ": expected LAND_AREA");

        // Never emit site-actual *_2 boundaries or invented keys
        assertTrue(out.stream().noneMatch(c -> c.getFieldKey().endsWith("_2")));
        assertTrue(out.stream().noneMatch(c -> c.getFieldKey().contains("SURVEY") || c.getFieldKey().contains("PLOT_NO")));
        assertTrue(out.stream().allMatch(c -> c.getReviewFlagsJson().contains("MANUAL_ENGLISH_REVIEW_REQUIRED")));
        assertTrue(out.stream().allMatch(c -> "UNVERIFIED_DRAFT".equals(c.getStatus()) || "CONFLICT_SUGGESTION".equals(c.getStatus())));
    }

    @Test
    void hindiLabelsExtractBoundariesAddressAndExtentWithManualReview() {
        String hi = """
                Sale Deed
                मालिक: राजेश वर्मा
                संपत्ति पता: प्लॉट नंबर 12, जयपुर, राजस्थान
                क्षेत्रफल: 1800 sq ft
                Schedule of Property
                उत्तर: 40 फीट सड़क
                दक्षिण: प्लॉट नंबर 11
                पूर्व: खुला प्लॉट
                पश्चिम: पड़ोसी का मकान
                """;
        assertRegionalBoundariesAndSafety(hi, "devanagari", "40 फीट");
    }

    @Test
    void tamilLabelsExtractBoundariesAddressAndExtentWithManualReview() {
        String ta = """
                Sale Deed
                உரிமையாளர்: கார்த்திக் குமார்
                சொத்து முகவரி: மனை எண் 15, சென்னை, தமிழ்நாடு
                பரப்பளவு: 2100 sq ft
                Schedule of Property
                வடக்கு: 30 அடி சாலை
                தெற்கு: மனை எண் 14
                கிழக்கு: காலி இடம்
                மேற்கு: அண்டை வீடு
                """;
        assertRegionalBoundariesAndSafety(ta, "tamil", "30 அடி");
    }

    @Test
    void kannadaLabelsExtractBoundariesAddressAndExtentWithManualReview() {
        String kn = """
                Sale Deed
                ಮಾಲೀಕ: ರಮೇಶ್ ರಾವ್
                ಆಸ್ತಿ ವಿಳಾಸ: ಪ್ಲಾಟ್ ಸಂಖ್ಯೆ 22, ಬೆಂಗಳೂರು, ಕರ್ನಾಟಕ
                ವಿಸ್ತೀರ್ಣ: 1650 sq ft
                Schedule of Property
                ಉತ್ತರ: 40 ಅಡಿ ರಸ್ತೆ
                ದಕ್ಷಿಣ: ಪ್ಲಾಟ್ ಸಂಖ್ಯೆ 21
                ಪೂರ್ವ: ಖಾಲಿ ನಿವೇಶನ
                ಪಶ್ಚಿಮ: ನೆರೆಯ ಮನೆ
                """;
        assertRegionalBoundariesAndSafety(kn, "kannada", "40 ಅಡಿ");
    }

    @Test
    void malayalamLabelsExtractBoundariesAddressAndExtentWithManualReview() {
        String ml = """
                Sale Deed
                ഉടമ: അനിൽ കുമാർ
                വസ്തു വിലാസം: പ്ലോട്ട് നമ്പർ 9, കൊച്ചി, കേരളം
                വിസ്തീർണ്ണം: 1950 sq ft
                Schedule of Property
                വടക്ക്: 30 അടി റോഡ്
                തെക്ക്: പ്ലോട്ട് നമ്പർ 8
                കിഴക്ക്: തുറന്ന സ്ഥലം
                പടിഞ്ഞാറ്: അയൽ വീട്
                """;
        assertRegionalBoundariesAndSafety(ml, "malayalam", "30 അടി");
    }

    @Test
    void template57FlatExtractsBuildingExtentsAndRespectsAllowlist() {
        String flatDeed = """
                SALE DEED
                Doc.No. 789/2025
                Purchaser: Priya Reddy
                Owner Address: Flat 101, Madhapur, Hyderabad
                Property Address: Flat 402, Sky Tower, Kondapur, Hyderabad
                Carpet Area: 1120 Sq.Ft
                Plinth Area: 1310 Sq.Ft
                Saleable Area: 1480 Sq.Ft
                Undivided Land Share: 48.5 Sq.Yd
                Land Area: 5000 Sq.Yd
                Schedule of Property
                North: Corridor
                South: Flat 401
                """;
        List<DocIntelCandidate> out = extractor.extractCandidates(
                20L, 57L,
                singlePage(flatDeed, 94.0, "ENGLISH_ORIGINAL", List.of("latin")),
                Set.of(), List.of());

        assertTrue(out.stream().anyMatch(c -> "NAME_OF_THE_OWNER".equals(c.getFieldKey()) && c.getEnglishText().contains("Priya Reddy")));
        assertTrue(out.stream().anyMatch(c -> "OWNER_ADDRESS".equals(c.getFieldKey()) && c.getEnglishText().contains("Madhapur")));
        assertTrue(out.stream().anyMatch(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey()) && c.getEnglishText().contains("Kondapur")));
        assertTrue(out.stream().anyMatch(c -> "CARPET_AREA".equals(c.getFieldKey()) && "1120.00 Sq.Ft".equals(c.getNormalizedValue())));
        assertTrue(out.stream().anyMatch(c -> "PLINTH_AREA".equals(c.getFieldKey()) && "1310.00 Sq.Ft".equals(c.getNormalizedValue())));
        assertTrue(out.stream().anyMatch(c -> "SALEABLE_AREA".equals(c.getFieldKey()) && "1480.00 Sq.Ft".equals(c.getNormalizedValue())));
        assertTrue(out.stream().anyMatch(c -> "UNDIVIDED_LAND_AREA".equals(c.getFieldKey())
                && "436.50 Sq.Ft (proposed from 48.5 Sq.Yd)".equals(c.getNormalizedValue())
                && "Sq.Yd".equals(c.getOriginalUnit())));

        // Template 57 does NOT allow LAND_AREA, while verified *_1 deed boundaries are now allowed (Phase 7T)
        assertTrue(out.stream().noneMatch(c -> "LAND_AREA".equals(c.getFieldKey())));
        assertTrue(out.stream().anyMatch(c -> "NORTH_1".equals(c.getFieldKey())));
        assertTrue(out.stream().anyMatch(c -> "SOUTH_1".equals(c.getFieldKey())));
    }

    @Test
    void templates58Through61AcceptAllCoreLandAndBoundaryFields() {
        String deed = """
                SALE DEED
                Purchaser: Vikram Nair
                Owner Address: 14 MG Road, Secunderabad
                Property Address: Plot 77, Miyapur, Hyderabad
                Land Area: 2400 Sq.Ft
                Schedule of Property
                North: 40 ft Road
                South: Plot 76
                East: Open Land
                West: Plot 78
                """;
        DocumentOcrPayload payload = singlePage(deed, 95.0, "ENGLISH_ORIGINAL", List.of("latin"));
        assertEquals(DocumentType.SALE_DEED, extractor.classifyDocument(payload));

        for (long templateId : new long[]{58L, 59L, 60L, 61L}) {
            List<DocIntelCandidate> out = extractor.extractCandidates(30L, templateId, payload, Set.of(), List.of());
            for (String expectedKey : List.of(
                    "NAME_OF_THE_OWNER", "PROPERTY_ADDRESS", "OWNER_ADDRESS",
                    "LAND_AREA", "NORTH_1", "SOUTH_1", "EAST_1", "WEST_1")) {
                assertTrue(out.stream().anyMatch(c -> expectedKey.equals(c.getFieldKey())),
                        "Template " + templateId + " missing " + expectedKey);
            }
            assertTrue(out.stream().noneMatch(c -> allowlist.isHardExcluded(c.getFieldKey())));
        }
    }

    @Test
    void crossPageAndScheduleIsolationPreventsValueLeakage() {
        String p1 = """
                SALE DEED
                Schedule A
                Property Address: Plot 10, Jubilee Hills
                Hyderabad
                """;
        String p2 = """
                Schedule B
                Property Address: Plot 99, Gachibowli
                North: 30 ft Lane
                """;
        DocumentOcrPayload payload = new DocumentOcrPayload("1.0", 40L, 40L, List.of(
                new PagePayload(1, "TESSERACT_OCR", List.of("latin"), p1, null, "ENGLISH_ORIGINAL", 93.0, false, List.of(), List.of()),
                new PagePayload(2, "TESSERACT_OCR", List.of("latin"), p2, null, "ENGLISH_ORIGINAL", 93.0, false, List.of(), List.of())
        ));
        List<DocIntelCandidate> out = extractor.extractCandidates(40L, 58L, payload, Set.of(), List.of());

        DocIntelCandidate p1Addr = out.stream()
                .filter(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey()) && Integer.valueOf(1).equals(c.getPageNumber()))
                .findFirst().orElseThrow();
        assertTrue(p1Addr.getEnglishText().contains("Hyderabad"));
        assertFalse(p1Addr.getEnglishText().contains("Gachibowli"));
        assertFalse(p1Addr.getEnglishText().contains("Schedule B"));

        DocIntelCandidate p2Addr = out.stream()
                .filter(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey()) && Integer.valueOf(2).equals(c.getPageNumber()))
                .findFirst().orElseThrow();
        assertTrue(p2Addr.getEnglishText().contains("Gachibowli"));
        assertFalse(p2Addr.getEnglishText().contains("30 ft Lane"));
        assertEquals("CONFLICT_SUGGESTION", p1Addr.getStatus());
        assertEquals("CONFLICT_SUGGESTION", p2Addr.getStatus());
    }
}

