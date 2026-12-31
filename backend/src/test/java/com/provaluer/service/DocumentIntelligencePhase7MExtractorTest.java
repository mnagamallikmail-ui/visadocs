package com.provaluer.service;

import com.provaluer.model.DocIntelCandidate;
import com.provaluer.service.DocumentIntelligenceExtractor.DocumentOcrPayload;
import com.provaluer.service.DocumentIntelligenceExtractor.PagePayload;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 7M regression tests covering the three real Tesseract OCR extraction defects
 * discovered in Phase 7L (space-joined paragraph lines):
 * 1. Four boundaries merged into NORTH_1.
 * 2. Property Address mis-tagged as OWNER_ADDRESS when both share one OCR paragraph.
 * 3. LIST_OF_DOCUMENTS_1 falsely matching "SALE DEED Doc" instead of "Doc.No. 4521/2025".
 */
public class DocumentIntelligencePhase7MExtractorTest {

    private final DocumentIntelligenceFieldAllowlist allowlist = new DocumentIntelligenceFieldAllowlist();
    private final DocumentIntelligenceExtractor extractor = new DocumentIntelligenceExtractor(allowlist);

    private DocumentOcrPayload ocr(String text, double conf, String transStatus, List<String> scripts) {
        return new DocumentOcrPayload("1.0", 90L, 90L, List.of(
                new PagePayload(1, "TESSERACT_OCR", scripts, text, null, transStatus, conf, conf < 60.0, List.of(), List.of())
        ));
    }

    @Test
    void splitsFourEnglishBoundariesJoinedOnOneOcrLine() {
        String line = "SALE DEED Doc.No. 4521/2025 Schedule of Property: "
                + "North: 40 ft Wide Road South: Plot No 41 East: Open Plot West: Neighbor House";
        List<DocIntelCandidate> out = extractor.extractCandidates(
                90L, 58L, ocr(line, 96.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());

        assertEquals("40 ft Wide Road", out.stream().filter(c -> "NORTH_1".equals(c.getFieldKey())).findFirst().orElseThrow().getEnglishText());
        assertEquals("Plot No 41", out.stream().filter(c -> "SOUTH_1".equals(c.getFieldKey())).findFirst().orElseThrow().getEnglishText());
        assertEquals("Open Plot", out.stream().filter(c -> "EAST_1".equals(c.getFieldKey())).findFirst().orElseThrow().getEnglishText());
        assertEquals("Neighbor House", out.stream().filter(c -> "WEST_1".equals(c.getFieldKey())).findFirst().orElseThrow().getEnglishText());
        assertTrue(out.stream().noneMatch(c -> c.getFieldKey().endsWith("_2")));
    }

    @Test
    void splitsFourTeluguBoundariesJoinedOnOneOcrLine() {
        String line = "SALE DEED విక్రయ దస్తావేజు Schedule of Property: "
                + "ఉత్తరం: 30 అడుగుల రోడ్డు దక్షిణం: ప్లాట్ 7 తూర్పు: ఖాళీ స్థలం పడమర: పొరుగు ఇల్లు";
        List<DocIntelCandidate> out = extractor.extractCandidates(
                90L, 58L, ocr(line, 83.0, "UNTRANSLATED_MANUAL_REVIEW_REQUIRED", List.of("latin", "telugu")), Set.of(), List.of());

        DocIntelCandidate north = out.stream().filter(c -> "NORTH_1".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertTrue(north.getOriginalText().contains("30 అడుగుల రోడ్డు"));
        assertFalse(north.getOriginalText().contains("దక్షిణం"));
        assertTrue(out.stream().anyMatch(c -> "SOUTH_1".equals(c.getFieldKey()) && c.getOriginalText().contains("ప్లాట్ 7")));
        assertTrue(out.stream().anyMatch(c -> "EAST_1".equals(c.getFieldKey()) && c.getOriginalText().contains("ఖాళీ స్థలం")));
        assertTrue(out.stream().anyMatch(c -> "WEST_1".equals(c.getFieldKey()) && c.getOriginalText().contains("పొరుగు ఇల్లు")));
        assertTrue(out.stream().allMatch(c -> c.getReviewFlagsJson().contains("MANUAL_ENGLISH_REVIEW_REQUIRED")));
    }

    @Test
    void separatesOwnerAndPropertyAddressOnOneSpaceJoinedOcrLine() {
        String line = "SALE DEED Doc.No. 4521/2025 Vendor: Old Seller Pvt Ltd Purchaser: Ananya Sharma "
                + "Owner Address: Plot 14, Madhapur, Hyderabad "
                + "Property Address: Plot 42, Jubilee Hills, Hyderabad "
                + "Land Area: 2400 sq ft";
        List<DocIntelCandidate> out = extractor.extractCandidates(
                90L, 58L, ocr(line, 96.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());

        DocIntelCandidate ownerAddr = out.stream().filter(c -> "OWNER_ADDRESS".equals(c.getFieldKey())).findFirst().orElseThrow();
        DocIntelCandidate propAddr = out.stream().filter(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertEquals("Plot 14, Madhapur, Hyderabad", ownerAddr.getEnglishText());
        assertEquals("Plot 42, Jubilee Hills, Hyderabad", propAddr.getEnglishText());
        assertEquals("UNVERIFIED_DRAFT", ownerAddr.getStatus());
        assertEquals("UNVERIFIED_DRAFT", propAddr.getStatus());
    }

    @Test
    void deedDocumentNumberIgnoresSaleDeedHeadingAndCapturesRealDocNo() {
        String line = "SALE DEED Doc.No. 4521/2025 Purchaser: Ananya Sharma Land Area: 2400 sq ft";
        List<DocIntelCandidate> out = extractor.extractCandidates(
                90L, 58L, ocr(line, 96.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());

        List<DocIntelCandidate> docs = out.stream().filter(c -> "LIST_OF_DOCUMENTS_1".equals(c.getFieldKey())).toList();
        assertEquals(1, docs.size());
        assertEquals("Doc.No. 4521/2025", docs.get(0).getEnglishText());
        assertFalse(docs.get(0).getEnglishText().toUpperCase().contains("SALE DEED"));

        String titleOnly = "SALE DEED Doc executed by vendor without document number";
        List<DocIntelCandidate> titleOut = extractor.extractCandidates(
                90L, 58L, ocr(titleOnly, 92.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());
        assertTrue(titleOut.stream().noneMatch(c -> "LIST_OF_DOCUMENTS_1".equals(c.getFieldKey())));
    }

    @Test
    void missingBoundaryDirectionAndMultilineBoundaryStillWorkSafely() {
        String text = """
                Sale Deed
                Schedule of Property
                North: 60 ft Main Road
                Near Metro Station
                East: Open Plot
                """;
        List<DocIntelCandidate> out = extractor.extractCandidates(
                90L, 58L, ocr(text, 92.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());

        DocIntelCandidate north = out.stream().filter(c -> "NORTH_1".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertTrue(north.getEnglishText().contains("Near Metro Station"));
        assertFalse(north.getEnglishText().contains("Open Plot"));
        assertTrue(out.stream().anyMatch(c -> "EAST_1".equals(c.getFieldKey())));
        assertTrue(out.stream().noneMatch(c -> "SOUTH_1".equals(c.getFieldKey()) || "WEST_1".equals(c.getFieldKey())));
    }

    @Test
    void separatesIndicOwnerAndPropertyAddressesOnOneLine() {
        String hi = "Sale Deed मालिक पता: मकान 10, जयपुर संपत्ति पता: प्लॉट 25, जयपुर क्षेत्रफल: 1200 sq ft";
        List<DocIntelCandidate> out = extractor.extractCandidates(
                90L, 58L, ocr(hi, 86.0, "UNTRANSLATED_MANUAL_REVIEW_REQUIRED", List.of("devanagari")), Set.of(), List.of());
        assertTrue(out.stream().anyMatch(c -> "OWNER_ADDRESS".equals(c.getFieldKey()) && c.getOriginalText().contains("मकान 10")));
        assertTrue(out.stream().anyMatch(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey()) && c.getOriginalText().contains("प्लॉट 25")));
    }

    @Test
    void splitsHindiTamilKannadaMalayalamBoundariesOnOneLine() {
        String hi = "Sale Deed Schedule of Property उत्तर: 40 फीट सड़क दक्षिण: प्लॉट 11 पूर्व: खाली जमीन पश्चिम: मकान";
        String ta = "Sale Deed Schedule of Property வடக்கு: 30 அடி சாலை தெற்கு: மனை 14 கிழக்கு: காலி இடம் மேற்கு: வீடு";
        String kn = "Sale Deed Schedule of Property ಉತ್ತರ: 40 ಅಡಿ ರಸ್ತೆ ದಕ್ಷಿಣ: ಪ್ಲಾಟ್ 21 ಪೂರ್ವ: ಖಾಲಿ ಜಾಗ ಪಶ್ಚಿಮ: ಮನೆ";
        String ml = "Sale Deed Schedule of Property വടക്ക്: 30 അടി റോഡ് തെക്ക്: പ്ലോട്ട് 8 കിഴക്ക്: സ്ഥലം പടിഞ്ഞാറ്: വീട്";
        for (String[] pair : new String[][]{{hi, "devanagari"}, {ta, "tamil"}, {kn, "kannada"}, {ml, "malayalam"}}) {
            List<DocIntelCandidate> out = extractor.extractCandidates(
                    90L, 58L, ocr(pair[0], 85.0, "UNTRANSLATED_MANUAL_REVIEW_REQUIRED", List.of(pair[1])), Set.of(), List.of());
            assertTrue(out.stream().anyMatch(c -> "NORTH_1".equals(c.getFieldKey())), pair[1] + " NORTH_1");
            assertTrue(out.stream().anyMatch(c -> "SOUTH_1".equals(c.getFieldKey())), pair[1] + " SOUTH_1");
            assertTrue(out.stream().anyMatch(c -> "EAST_1".equals(c.getFieldKey())), pair[1] + " EAST_1");
            assertTrue(out.stream().anyMatch(c -> "WEST_1".equals(c.getFieldKey())), pair[1] + " WEST_1");
        }
    }
}

