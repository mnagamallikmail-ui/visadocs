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
 * Phase 7B: synthetic accuracy & safety tests for document-type classification,
 * bounded multiline extraction, 6-language boundary/address labels, and owner safety.
 */
public class DocumentIntelligencePhase7BExtractorTest {

    private final DocumentIntelligenceFieldAllowlist allowlist = new DocumentIntelligenceFieldAllowlist();
    private final DocumentIntelligenceExtractor extractor = new DocumentIntelligenceExtractor(allowlist);

    private DocumentOcrPayload doc(String text, double conf, String transStatus, List<String> scripts) {
        return new DocumentOcrPayload("1.0", 1L, 1L, List.of(
                new PagePayload(1, "TESSERACT_OCR", scripts, text, null, transStatus, conf, conf < 60.0, List.of(), List.of())
        ));
    }

    @Test
    void classifiesAllDocumentTypesAndReturnsUnknownWhenInsufficientEvidence() {
        assertEquals(DocumentType.SALE_DEED, extractor.classifyDocument(doc("Sale Deed executed today", 92, "ENGLISH_ORIGINAL", List.of("latin"))));
        assertEquals(DocumentType.LINK_DEED, extractor.classifyDocument(doc("Link Document / Previous Sale Deed No 45/2018", 92, "ENGLISH_ORIGINAL", List.of("latin"))));
        assertEquals(DocumentType.ENCUMBRANCE_CERTIFICATE, extractor.classifyDocument(doc("Encumbrance Certificate Form 15", 92, "ENGLISH_ORIGINAL", List.of("latin"))));
        assertEquals(DocumentType.PROPERTY_TAX_RECORD, extractor.classifyDocument(doc("GHMC Property Tax Receipt", 92, "ENGLISH_ORIGINAL", List.of("latin"))));
        assertEquals(DocumentType.BUILDING_PERMISSION, extractor.classifyDocument(doc("Building Permission Order", 92, "ENGLISH_ORIGINAL", List.of("latin"))));
        assertEquals(DocumentType.LAYOUT_APPROVAL, extractor.classifyDocument(doc("HMDA Layout Approval Proceedings", 92, "ENGLISH_ORIGINAL", List.of("latin"))));
        assertEquals(DocumentType.LAND_CONVERSION_ORDER, extractor.classifyDocument(doc("NALA Land Conversion Order", 92, "ENGLISH_ORIGINAL", List.of("latin"))));
        assertEquals(DocumentType.REVENUE_RECORD, extractor.classifyDocument(doc("Pahani Adangal Record", 92, "ENGLISH_ORIGINAL", List.of("latin"))));
        assertEquals(DocumentType.LEASE_DEED, extractor.classifyDocument(doc("Lease Deed for Commercial Space", 92, "ENGLISH_ORIGINAL", List.of("latin"))));
        assertEquals(DocumentType.UNKNOWN, extractor.classifyDocument(doc("General correspondence letter", 92, "ENGLISH_ORIGINAL", List.of("latin"))));
    }

    @Test
    void simpleEnglishSaleDeedExtractsOwnerAddressAreaAndBoundaries() {
        String text = """
                Sale Deed Doc.No. 1234/2024
                Purchaser: Rajesh Kumar
                Property Address: Plot No 12, Jubilee Hills
                Hyderabad, Telangana
                Land Area: 2400 Sq.Ft
                Schedule of Property:
                North: 40 ft Wide Road
                South: Plot No 11
                East: Open Plot
                West: Neighbor House
                """;
        List<DocIntelCandidate> out = extractor.extractCandidates(1L, 58L, doc(text, 94.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());
        assertTrue(out.stream().anyMatch(c -> "NAME_OF_THE_OWNER".equals(c.getFieldKey()) && c.getEnglishText().contains("Rajesh Kumar")));
        assertTrue(out.stream().anyMatch(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey()) && c.getEnglishText().contains("Hyderabad")));
        assertTrue(out.stream().anyMatch(c -> "LAND_AREA".equals(c.getFieldKey()) && "2400.00 Sq.Ft".equals(c.getNormalizedValue())));
        assertTrue(out.stream().anyMatch(c -> "NORTH_1".equals(c.getFieldKey()) && c.getEnglishText().contains("40 ft Wide Road")));
        assertTrue(out.stream().noneMatch(c -> c.getFieldKey().endsWith("_2"))); // Never writes site-actual *_2
    }

    @Test
    void linkDeedAndEcNeverInferCurrentOwnerFromBuyerOrSeller() {
        String linkText = """
                Link Document / Previous Sale Deed
                Vendor: Old Seller
                Purchaser: Historical Buyer
                Land Area: 1500 Sq.Yd
                """;
        List<DocIntelCandidate> linkOut = extractor.extractCandidates(1L, 58L, doc(linkText, 93.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());
        assertTrue(linkOut.stream().noneMatch(c -> "NAME_OF_THE_OWNER".equals(c.getFieldKey())));

        String ecText = """
                Encumbrance Certificate (Form 15)
                Owner: Party A
                Claimant: Party B
                """;
        List<DocIntelCandidate> ecOut = extractor.extractCandidates(1L, 58L, doc(ecText, 93.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());
        assertTrue(ecOut.stream().noneMatch(c -> "NAME_OF_THE_OWNER".equals(c.getFieldKey())));
    }

    @Test
    void teluguBoundariesAndAddressAreMappedWithManualReviewFlag() {
        String te = """
                విక్రయ దస్తావేజు
                Schedule of Property
                ఉత్తరం: 30 అడుగుల రోడ్డు
                దక్షిణం: ప్లాట్ నంబర్ 8
                తూర్పు: ఖాళీ స్థలం
                పడమర: పొరుగు ఇల్లు
                """;
        List<DocIntelCandidate> out = extractor.extractCandidates(1L, 58L, doc(te, 84.0, "UNTRANSLATED_MANUAL_REVIEW_REQUIRED", List.of("telugu")), Set.of(), List.of());
        assertTrue(out.stream().anyMatch(c -> "NORTH_1".equals(c.getFieldKey()) && c.getReviewFlagsJson().contains("MANUAL_ENGLISH_REVIEW_REQUIRED")));
        assertTrue(out.stream().anyMatch(c -> "SOUTH_1".equals(c.getFieldKey())));
        assertTrue(out.stream().anyMatch(c -> "EAST_1".equals(c.getFieldKey())));
        assertTrue(out.stream().anyMatch(c -> "WEST_1".equals(c.getFieldKey())));
        assertTrue(out.stream().allMatch(c -> "UNTRANSLATED_FLAGGED".equals(c.getTranslationMode())));
    }

    @Test
    void multilineAddressAndBoundariesStopAtNextLabel() {
        String text = """
                Sale Deed
                Property Address: H.No 8-2-293, Road No 36
                Banjara Hills, Hyderabad
                Land Area: 1800 Sq.Ft
                Schedule of Property
                North: 60 ft Main Road
                Near Metro Station
                South: Plot No 9
                """;
        List<DocIntelCandidate> out = extractor.extractCandidates(1L, 58L, doc(text, 92.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());
        DocIntelCandidate addr = out.stream().filter(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertTrue(addr.getEnglishText().contains("Banjara Hills"));
        assertFalse(addr.getEnglishText().contains("1800"));
        DocIntelCandidate north = out.stream().filter(c -> "NORTH_1".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertTrue(north.getEnglishText().contains("Near Metro Station"));
        assertFalse(north.getEnglishText().contains("Plot No 9"));
    }

    @Test
    void flagsMultiPropertyMultipleSchedulesConflictingExtentsAndExistingFields() {
        String text = """
                Sale Deed
                Schedule A
                Sy.No. 45/1
                Land Area: 2000 Sq.Ft
                Schedule B
                Sy.No. 88/2
                Land Area: 2400 Sq.Ft
                """;
        List<DocIntelCandidate> out = extractor.extractCandidates(1L, 58L, doc(text, 90.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of("LAND_AREA"), List.of());
        List<DocIntelCandidate> areas = out.stream().filter(c -> "LAND_AREA".equals(c.getFieldKey())).toList();
        assertEquals(2, areas.size());
        assertTrue(areas.stream().allMatch(c -> "CONFLICT_SUGGESTION".equals(c.getStatus())));
        assertTrue(areas.stream().allMatch(c -> c.getReviewFlagsJson().contains("MULTI_PROPERTY_REVIEW_REQUIRED")));
        // Never invents unapproved SURVEY_NO or PLOT_NO keys (template 58 uses verified PLOT_NO_SURVEY_NO_1)
        assertTrue(out.stream().noneMatch(c -> "SURVEY_NO".equals(c.getFieldKey()) || "PLOT_NO".equals(c.getFieldKey())));
    }

    @Test
    void flagsLowConfidenceUnknownDocAndMissingOwnerSafely() {
        String text = "Property note without deed heading\nLand Area: 1200 Sq.Ft";
        List<DocIntelCandidate> out = extractor.extractCandidates(1L, 58L, doc(text, 48.0, "ENGLISH_ORIGINAL", List.of("latin")), Set.of(), List.of());
        assertTrue(out.stream().noneMatch(c -> "NAME_OF_THE_OWNER".equals(c.getFieldKey())));
        DocIntelCandidate area = out.stream().filter(c -> "LAND_AREA".equals(c.getFieldKey())).findFirst().orElseThrow();
        assertTrue(area.getReviewFlagsJson().contains("HANDWRITING_BEST_EFFORT_REVIEW"));
        assertTrue(area.getReviewFlagsJson().contains("DOC_TYPE_UNKNOWN_REVIEW_REQUIRED"));
    }

    @Test
    void currentSaleDeedWithRecitalLinkDeedAndEcReferencesRemainsSaleDeed() {
        String p1 = """
                SALE DEED
                Doc.No. 5555/2025
                Vendee: Ananya Sharma
                Vendor: Old Owner Pvt Ltd
                Property Address: Plot No 44, Gachibowli, Hyderabad
                Land Area: 2200 Sq.Ft
                """;
        String p2 = """
                RECITALS
                Whereas title is derived from previous sale deed / link document No. 112/2014.
                Whereas Encumbrance Certificate Form 15 is enclosed herewith.
                """;
        DocumentOcrPayload payload = new DocumentOcrPayload("1.0", 2L, 2L, List.of(
                new PagePayload(1, "TESSERACT_OCR", List.of("latin"), p1, null, "ENGLISH_ORIGINAL", 94.0, false, List.of(), List.of()),
                new PagePayload(2, "TESSERACT_OCR", List.of("latin"), p2, null, "ENGLISH_ORIGINAL", 94.0, false, List.of(), List.of())
        ));

        assertEquals(DocumentType.SALE_DEED, extractor.classifyDocument(payload));
        List<DocIntelCandidate> out = extractor.extractCandidates(2L, 58L, payload, Set.of(), List.of());
        assertTrue(out.stream().anyMatch(c -> "NAME_OF_THE_OWNER".equals(c.getFieldKey()) && c.getEnglishText().contains("Ananya Sharma")));
        assertTrue(out.stream().noneMatch(c -> "NAME_OF_THE_OWNER".equals(c.getFieldKey()) && c.getEnglishText().contains("Old Owner")));
    }

    @Test
    void conflictingHeaderTypesAndPoorTitleOcrReturnUnknownSafely() {
        String conflictHeader = "Sale Deed / Encumbrance Certificate Form 15 / Property Tax Receipt";
        assertEquals(DocumentType.UNKNOWN, extractor.classifyDocument(doc(conflictHeader, 90.0, "ENGLISH_ORIGINAL", List.of("latin"))));

        String garbledTitle = "S4l3 D33d :::\nVendor: Somebody\nLand Area: 900 Sq.Ft";
        assertEquals(DocumentType.UNKNOWN, extractor.classifyDocument(doc(garbledTitle, 42.0, "ENGLISH_ORIGINAL", List.of("latin"))));
    }

    @Test
    void multilingualSaleDeedHeadingClassifiesAsSaleDeedEvenWithPage2EcMention() {
        DocumentOcrPayload payload = new DocumentOcrPayload("1.0", 3L, 3L, List.of(
                new PagePayload(1, "TESSERACT_OCR", List.of("telugu"), "విక్రయ దస్తావేజు\nవిస్తీర్ణం: 200 చదరపు గజాలు", null, "UNTRANSLATED_MANUAL_REVIEW_REQUIRED", 82.0, false, List.of(), List.of()),
                new PagePayload(2, "TESSERACT_OCR", List.of("latin"), "Encumbrance Certificate Form 15 attached", null, "ENGLISH_ORIGINAL", 92.0, false, List.of(), List.of())
        ));
        assertEquals(DocumentType.SALE_DEED, extractor.classifyDocument(payload));
    }
}

