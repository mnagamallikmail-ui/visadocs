package com.provaluer.service;

import com.provaluer.model.DocIntelCandidate;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

public class DocumentIntelligencePhase4DTest {

    private final DocumentIntelligenceExtractor extractor =
            new DocumentIntelligenceExtractor(new DocumentIntelligenceFieldAllowlist());

    @Test
    void hyphenatedWorkerHostnameProducesValidJavaUriWhileUnderscoreDoesNot() {
        URI valid = URI.create("http://doc-intel-worker:8091/internal/v1/process");
        assertEquals("doc-intel-worker", valid.getHost());
        assertEquals(8091, valid.getPort());

        URI invalid = URI.create("http://doc_intel_worker:8091/internal/v1/process");
        assertNull(invalid.getHost(), "Java RFC 2396 URI parser rejects underscores in hostname");
    }

    @Test
    void ownerAndAddressStopAtAdjacentLabelsOnCollapsedOcrLine() {
        String collapsed = "Owner Name: Horizon Pilot Estates Property Address Plot 88 Jubilee Hills Hyderabad Land Area: 2400 sq ft";
        var payload = new DocumentIntelligenceExtractor.DocumentOcrPayload(
                "1.0", 1L, 1L,
                List.of(new DocumentIntelligenceExtractor.PagePayload(
                        1, "TESSERACT_OCR", List.of("latin"),
                        collapsed, collapsed, "ENGLISH_ORIGINAL",
                        90.0, false, List.of(), List.of()
                ))
        );

        List<DocIntelCandidate> candidates = extractor.extractCandidates(100L, 58L, payload, Set.of(), List.of());
        Map<String, String> byKey = candidates.stream()
                .collect(Collectors.toMap(DocIntelCandidate::getFieldKey, DocIntelCandidate::getEnglishText, (a, b) -> a));

        assertEquals("Horizon Pilot Estates", byKey.get("NAME_OF_THE_OWNER"));
        assertEquals("Plot 88 Jubilee Hills Hyderabad", byKey.get("PROPERTY_ADDRESS"));
        assertEquals("2400 sq ft", byKey.get("LAND_AREA"));
    }

    @Test
    void preservesSeparateMultilineValuesMixedIndicAndConflictsWithoutOverwriting() {
        String text = """
                Owner Name: Alpha Holdings Pvt Ltd
                Property Address: Plot 12, Road 4, Banjara Hills, Hyderabad 500034
                Land Area: 1800 sq yd
                యజమాని: బీటా ఎస్టేట్స్
                """;
        var payload = new DocumentIntelligenceExtractor.DocumentOcrPayload(
                "1.0", 2L, 2L,
                List.of(new DocumentIntelligenceExtractor.PagePayload(
                        1, "TESSERACT_OCR", List.of("latin", "telugu"),
                        text, text, "UNTRANSLATED_MANUAL_REVIEW_REQUIRED",
                        86.0, false, List.of(), List.of()
                ))
        );

        List<DocIntelCandidate> candidates = extractor.extractCandidates(100L, 58L, payload, Set.of(), List.of());
        List<DocIntelCandidate> owners = candidates.stream()
                .filter(c -> "NAME_OF_THE_OWNER".equals(c.getFieldKey()))
                .toList();
        assertEquals(2, owners.size(), "Two distinct owner lines must both be captured as conflict");
        assertTrue(owners.stream().allMatch(c -> "CONFLICT_SUGGESTION".equals(c.getStatus())));

        DocIntelCandidate addr = candidates.stream()
                .filter(c -> "PROPERTY_ADDRESS".equals(c.getFieldKey()))
                .findFirst().orElseThrow();
        assertEquals("Plot 12, Road 4, Banjara Hills, Hyderabad 500034", addr.getEnglishText());
    }
}

