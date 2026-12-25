package com.provaluer.service;

import com.provaluer.model.DocIntelCandidate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase 3A deterministic factual-field extractor & candidate builder.
 * Consumes Phase 2C worker schema_version "1.0" page payloads.
 *
 * STRICT BOUNDARY:
 * - Produces DocIntelCandidate suggestions ONLY.
 * - NEVER writes to order_inputs, orders.input_values, autosave, valuation, or reports.
 * - NEVER overwrites existing or higher-authority values.
 * - NEVER invents translations, coordinates, or field values.
 */
@Component
public class DocumentIntelligenceExtractor {

    public record BBoxPayload(double x0, double y0, double x1, double y1) {}

    public record TextBlockPayload(String text, Double confidence, BBoxPayload bbox, String script) {}

    public record PagePayload(
            int pageNumber,
            String extractionMethod,
            List<String> detectedScripts,
            String originalText,
            String englishDictText,
            String translationStatus,
            Double avgConfidence,
            boolean handwritingSuspected,
            List<TextBlockPayload> blocks,
            List<String> warnings
    ) {}

    public record DocumentOcrPayload(
            String schemaVersion,
            Long documentId,
            Long jobId,
            List<PagePayload> pages
    ) {}

    private static final String NEXT_LABEL_BOUNDARY =
            "(?=\\s+(?:Property\\s+Address|Owner\\s+Address|Owner(?:\\s+Name)?|Land\\s+Area|Plot\\s+Area|Carpet\\s+Area|Plinth\\s+Area|Built[-\\s]?up\\s+Area|Saleable\\s+Area|Super\\s+Built[-\\s]?up\\s+Area|UDS|Undivided\\s+(?:Land\\s+)?Share|Survey\\s+No\\.?|Sy\\.?\\s*No\\.?|Plot\\s+No\\.?|Doc\\.?\\s*No\\.?|Deed\\s+No\\.?|Allotment\\s+Date|Registration\\s+Date|Extent|North|South|East|West)\\s*[:\\-#]?|\\r?\\n|$)";

    private static final Pattern OWNER_PATTERN = Pattern.compile(
            "(?:Owner(?:\\s+Name)?|Vendee|Buyer|मालिक|स्वामी|యజమాని|உரிமையாளர்|ಮಾಲೀಕ|ഉടമ)\\s*[:\\-]?\\s*([A-Za-z0-9.,&/ \\t\\p{L}\\p{M}]{2,80}?)" + NEXT_LABEL_BOUNDARY,
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    private static final Pattern ADDRESS_PATTERN = Pattern.compile(
            "(?:Property\\s+Address|Owner\\s+Address|Address)\\s*[:\\-]?\\s*([^\\n]{5,140}?)" + NEXT_LABEL_BOUNDARY,
            Pattern.CASE_INSENSITIVE);

    private static final Pattern CARPET_AREA_PATTERN = Pattern.compile(
            "(?:Carpet\\s+Area)\\s*[:\\-]?\\s*(\\d+(?:\\.\\d+)?)\\s*(sq\\.?\\s*ft\\.?|sq\\.?\\s*yd\\.?|sq\\.?\\s*m\\.?|sft)?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PLINTH_AREA_PATTERN = Pattern.compile(
            "(?:Plinth\\s+Area|Built[-\\s]?up\\s+Area)\\s*[:\\-]?\\s*(\\d+(?:\\.\\d+)?)\\s*(sq\\.?\\s*ft\\.?|sq\\.?\\s*yd\\.?|sq\\.?\\s*m\\.?|sft)?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern SALEABLE_AREA_PATTERN = Pattern.compile(
            "(?:Saleable\\s+Area|Super\\s+Built[-\\s]?up\\s+Area)\\s*[:\\-]?\\s*(\\d+(?:\\.\\d+)?)\\s*(sq\\.?\\s*ft\\.?|sq\\.?\\s*yd\\.?|sq\\.?\\s*m\\.?|sft)?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern UDS_PATTERN = Pattern.compile(
            "(?:UDS|Undivided\\s+(?:Land\\s+)?Share)\\s*[:\\-]?\\s*(\\d+(?:\\.\\d+)?)\\s*(sq\\.?\\s*ft\\.?|sq\\.?\\s*yd\\.?|sq\\.?\\s*m\\.?)?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern LAND_AREA_PATTERN = Pattern.compile(
            "(?:Land\\s+Area|Plot\\s+Area|Extent|విస్తీర్ణం|क्षेत्रफल|பரப்பளவு|ವಿಸ್ತೀರ್ಣ|വിസ്തീർണ്ണം)\\s*[:\\-]?\\s*(\\d+(?:\\.\\d+)?)\\s*(sq\\.?\\s*ft\\.?|sq\\.?\\s*yd\\.?|sq\\.?\\s*m\\.?|acres?|guntas?|cents?|hectares?|చదరపు\\s*అడుగులు|वर्ग\\s*फुट)?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    private static final Pattern DEED_DOC_PATTERN = Pattern.compile(
            "((?:Doc\\.?\\s*No\\.?|Deed\\s*No\\.?|Sale\\s+Deed)\\s*[:#\\-]?\\s*[A-Za-z0-9/\\-]+)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern SURVEY_PATTERN = Pattern.compile(
            "(?:Sy\\.?\\s*No\\.?|Survey\\s*No\\.?|Plot\\s*No\\.?)\\s*[:#\\-]?\\s*([A-Za-z0-9/\\-]+)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern BOUNDARY_PATTERN = Pattern.compile(
            "\\b(North|South|East|West)\\s*[:\\-]\\s*([^\\n,;]{2,80})",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern DATE_PATTERN = Pattern.compile(
            "(?:Allotment\\s+Date|Registration\\s+Date|Date)\\s*[:\\-]?\\s*(\\d{1,2}[/-]\\d{1,2}[/-]\\d{2,4}|\\d{4}[/-]\\d{1,2}[/-]\\d{1,2})",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern DEED_CONTEXT_HINT = Pattern.compile(
            "(?:as\\s+per\\s+(?:sale\\s+)?deed|TIR|adjoining\\s+propert|schedule\\s+of\\s+property)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern SITE_ACTUAL_CONTEXT_HINT = Pattern.compile(
            "(?:boundaries\\s*[-:]?\\s*actual|as\\s+per\\s+site|site\\s+actual|actual\\s+boundaries)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern CHAR_CONFUSION_PATTERN = Pattern.compile("(?=.*[A-Za-z])(?=.*\\d)[A-Za-z0-9/\\-]+");

    private final DocumentIntelligenceFieldAllowlist allowlist;

    public DocumentIntelligenceExtractor(DocumentIntelligenceFieldAllowlist allowlist) {
        this.allowlist = allowlist;
    }

    /**
     * Extracts candidate suggestions for a single order & template without writing to any report/order table.
     * Existing populated/higher-authority field keys MUST be passed in existingFieldKeys so conflicting OCR
     * values are always stored as CONFLICT_SUGGESTION and never treated as blank auto-drafts.
     */
    public List<DocIntelCandidate> extractCandidates(
            Long orderId,
            Long templateId,
            DocumentOcrPayload payload,
            Set<String> existingFieldKeys,
            List<DocIntelCandidate> existingCandidates) {

        if (orderId == null || templateId == null || payload == null || payload.pages() == null) {
            return Collections.emptyList();
        }
        Set<String> normalizedExisting = new HashSet<>();
        if (existingFieldKeys != null) {
            for (String k : existingFieldKeys) {
                normalizedExisting.add(DocumentIntelligenceFieldAllowlist.canonicalKey(k));
            }
        }
        Set<String> seenFingerprints = new HashSet<>();
        if (existingCandidates != null) {
            for (DocIntelCandidate c : existingCandidates) {
                if (c.getSourceFingerprint() != null) {
                    seenFingerprints.add(c.getSourceFingerprint());
                }
            }
        }

        // Detect multiple distinct survey/plot numbers across the document
        Set<String> distinctSurveyIds = new LinkedHashSet<>();
        for (PagePayload p : payload.pages()) {
            String txt = p.originalText() != null ? p.originalText() : "";
            Matcher sm = SURVEY_PATTERN.matcher(txt);
            while (sm.find()) {
                distinctSurveyIds.add(sm.group(1).trim().toUpperCase(Locale.ROOT));
            }
        }
        boolean multiPropertySuspected = distinctSurveyIds.size() > 1;

        List<DocIntelCandidate> created = new ArrayList<>();
        Map<String, List<DocIntelCandidate>> byField = new LinkedHashMap<>();

        for (PagePayload page : payload.pages()) {
            String text = page.originalText() != null ? page.originalText() : "";
            if (text.isBlank()) {
                continue;
            }
            boolean isNative = page.extractionMethod() != null && page.extractionMethod().startsWith("NATIVE_");
            String sourceType = isNative ? page.extractionMethod() : "OCR_SCANNED";
            boolean untranslatedPage = "UNTRANSLATED_MANUAL_REVIEW_REQUIRED".equals(page.translationStatus());
            boolean hasDeedCtx = DEED_CONTEXT_HINT.matcher(text).find();
            boolean isSiteCtx = SITE_ACTUAL_CONTEXT_HINT.matcher(text).find();
            BigDecimal ocrConf = scaleConf(page.avgConfidence() != null ? page.avgConfidence() : (isNative ? 99.0 : 50.0));
            String lang = (page.detectedScripts() != null && !page.detectedScripts().isEmpty())
                    ? String.join(",", page.detectedScripts()) : "unknown";

            String[] paragraphs = text.split("\\r?\\n");
            for (int pIdx = 0; pIdx < paragraphs.length; pIdx++) {
                String line = paragraphs[pIdx].trim();
                if (line.isEmpty()) continue;

                // Owner name
                extractRegexField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "NAME_OF_THE_OWNER", OWNER_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        82.0, 80.0, 90.0, isNative, untranslatedPage, multiPropertySuspected, null, null, normalizedExisting);

                // Address (only if explicitly labeled)
                if (line.toLowerCase(Locale.ROOT).contains("owner address")) {
                    extractRegexField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                            "OWNER_ADDRESS", ADDRESS_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                            80.0, 82.0, 88.0, isNative, untranslatedPage, multiPropertySuspected, null, null, normalizedExisting);
                } else if (line.toLowerCase(Locale.ROOT).contains("property address")) {
                    extractRegexField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                            "PROPERTY_ADDRESS", ADDRESS_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                            80.0, 82.0, 88.0, isNative, untranslatedPage, multiPropertySuspected, null, null, normalizedExisting);
                }

                // Distinct area fields (never conflated!)
                extractAreaField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "CARPET_AREA", CARPET_AREA_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        isNative, untranslatedPage, multiPropertySuspected, normalizedExisting);
                extractAreaField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "PLINTH_AREA", PLINTH_AREA_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        isNative, untranslatedPage, multiPropertySuspected, normalizedExisting);
                extractAreaField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "SALEABLE_AREA", SALEABLE_AREA_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        isNative, untranslatedPage, multiPropertySuspected, normalizedExisting);
                extractAreaField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "UNDIVIDED_LAND_AREA", UDS_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        isNative, untranslatedPage, multiPropertySuspected, normalizedExisting);
                extractAreaField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "LAND_AREA", LAND_AREA_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        isNative, untranslatedPage, multiPropertySuspected, normalizedExisting);

                // Deed / document identifier
                extractRegexField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "LIST_OF_DOCUMENTS_1", DEED_DOC_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        88.0, 85.0, 90.0, isNative, untranslatedPage, multiPropertySuspected, null, null, normalizedExisting);

                // Date
                extractRegexField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "ALLOTMENT_DATE", DATE_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        85.0, 75.0, 85.0, isNative, untranslatedPage, multiPropertySuspected, null, null, normalizedExisting);

                // Deed/TIR *_1 boundaries ONLY when explicit deed/adjoining context exists and NOT site-actual
                Matcher bm = BOUNDARY_PATTERN.matcher(line);
                while (bm.find()) {
                    String dirKey = bm.group(1).toUpperCase(Locale.ROOT) + "_1";
                    if (!allowlist.isDeedBoundaryContextAllowed(templateId, dirKey, hasDeedCtx, isSiteCtx)) {
                        continue;
                    }
                    String val = bm.group(2).trim();
                    addCandidate(created, byField, seenFingerprints, orderId, payload, page,
                            dirKey, bm.group(0).trim(), val, pIdx, sourceType, lang, ocrConf,
                            84.0, 86.0, 92.0, isNative, untranslatedPage, multiPropertySuspected, null, null, normalizedExisting);
                }
            }
        }

        // If >1 distinct candidate value exists for the same fieldKey, mark ALL of them CONFLICT_SUGGESTION
        for (List<DocIntelCandidate> group : byField.values()) {
            Set<String> distinctValues = new HashSet<>();
            for (DocIntelCandidate c : group) {
                distinctValues.add((c.getOriginalText() != null ? c.getOriginalText() : "").trim().toLowerCase(Locale.ROOT));
            }
            if (distinctValues.size() > 1) {
                for (DocIntelCandidate c : group) {
                    c.setStatus("CONFLICT_SUGGESTION");
                }
            }
        }

        return created;
    }

    private void extractAreaField(
            List<DocIntelCandidate> created,
            Map<String, List<DocIntelCandidate>> byField,
            Set<String> seenFingerprints,
            Long orderId,
            Long templateId,
            DocumentOcrPayload payload,
            PagePayload page,
            String fieldKey,
            Pattern pattern,
            String line,
            int pIdx,
            String sourceType,
            String lang,
            BigDecimal ocrConf,
            boolean isNative,
            boolean untranslatedPage,
            boolean multiPropertySuspected,
            Set<String> normalizedExisting) {

        if (!allowlist.isAllowed(templateId, fieldKey)) {
            return;
        }
        Matcher m = pattern.matcher(line);
        while (m.find()) {
            String num = m.group(1).trim();
            String unit = m.group(2) != null ? m.group(2).trim() : null;
            String normalizedUnit = normalizeAreaValue(num, unit);
            double semConf = (unit != null && !unit.isBlank()) ? 88.0 : 52.0;
            addCandidate(created, byField, seenFingerprints, orderId, payload, page,
                    fieldKey, m.group(0).trim(), unit != null ? num + " " + unit : num,
                    pIdx, sourceType, lang, ocrConf, 86.0, semConf, 92.0,
                    isNative, untranslatedPage, multiPropertySuspected, unit, normalizedUnit, normalizedExisting);
        }
    }

    private void extractRegexField(
            List<DocIntelCandidate> created,
            Map<String, List<DocIntelCandidate>> byField,
            Set<String> seenFingerprints,
            Long orderId,
            Long templateId,
            DocumentOcrPayload payload,
            PagePayload page,
            String fieldKey,
            Pattern pattern,
            String line,
            int pIdx,
            String sourceType,
            String lang,
            BigDecimal ocrConf,
            double extConf,
            double semConf,
            double mapConf,
            boolean isNative,
            boolean untranslatedPage,
            boolean multiPropertySuspected,
            String unit,
            String normalizedVal,
            Set<String> normalizedExisting) {

        if (!allowlist.isAllowed(templateId, fieldKey)) {
            return;
        }
        Matcher m = pattern.matcher(line);
        while (m.find()) {
            String val = m.group(1).trim();
            addCandidate(created, byField, seenFingerprints, orderId, payload, page,
                    fieldKey, m.group(0).trim(), val, pIdx, sourceType, lang, ocrConf,
                    extConf, semConf, mapConf, isNative, untranslatedPage, multiPropertySuspected,
                    unit, normalizedVal, normalizedExisting);
        }
    }

    private void addCandidate(
            List<DocIntelCandidate> created,
            Map<String, List<DocIntelCandidate>> byField,
            Set<String> seenFingerprints,
            Long orderId,
            DocumentOcrPayload payload,
            PagePayload page,
            String fieldKey,
            String rawExcerpt,
            String candidateVal,
            int paragraphIndex,
            String sourceType,
            String lang,
            BigDecimal ocrConf,
            double extConf,
            double semConf,
            double mapConf,
            boolean isNative,
            boolean untranslatedPage,
            boolean multiPropertySuspected,
            String originalUnit,
            String normalizedValue,
            Set<String> normalizedExisting) {

        String fingerprint = sha256(orderId + "|" + payload.documentId() + "|" + page.pageNumber()
                + "|" + fieldKey + "|" + rawExcerpt.trim());
        if (seenFingerprints.contains(fingerprint)) {
            return;
        }
        seenFingerprints.add(fingerprint);

        List<String> flags = new ArrayList<>();
        String bboxJson = null;
        if (!isNative) {
            BBoxPayload matched = findGroundedBbox(page.blocks(), candidateVal);
            if (matched != null) {
                if (isValidBbox(matched)) {
                    bboxJson = String.format(Locale.ROOT, "{\"x0\":%.5f,\"y0\":%.5f,\"x1\":%.5f,\"y1\":%.5f}",
                            matched.x0(), matched.y0(), matched.x1(), matched.y1());
                } else {
                    flags.add("INVALID_BBOX_DROPPED");
                }
            }
        }
        boolean hasNonLatin = candidateVal.codePoints().anyMatch(cp -> cp > 0x024F);
        String translationMode = hasNonLatin ? "UNTRANSLATED_FLAGGED" : "VERBATIM";
        String englishText = hasNonLatin ? "" : candidateVal;
        if (hasNonLatin || untranslatedPage) {
            flags.add("MANUAL_ENGLISH_REVIEW_REQUIRED");
        }
        if (multiPropertySuspected) {
            flags.add("MULTI_PROPERTY_REVIEW_REQUIRED");
        }
        if (originalUnit == null && fieldKey.contains("AREA")) {
            flags.add("UNIT_AMBIGUITY_REVIEW_REQUIRED");
        }
        if (ocrConf.doubleValue() < 90.0 && CHAR_CONFUSION_PATTERN.matcher(candidateVal).find()) {
            flags.add("CHAR_CONFUSION_CHECK_REQUIRED");
        }
        if (page.handwritingSuspected()) {
            flags.add("HANDWRITING_BEST_EFFORT_REVIEW");
        }

        DocIntelCandidate c = new DocIntelCandidate();
        c.setOrderId(orderId);
        c.setDocumentId(payload.documentId());
        c.setJobId(payload.jobId());
        c.setPageNumber(page.pageNumber());
        c.setFieldKey(fieldKey);
        c.setBboxJson(bboxJson);
        c.setOriginalText(rawExcerpt);
        c.setOriginalLang(lang);
        c.setEnglishText(englishText);
        c.setTranslationMode(translationMode);
        c.setOcrConfidence(ocrConf);
        c.setExtractionConfidence(scaleConf(extConf));
        c.setSemanticConfidence(scaleConf(semConf));
        c.setMappingConfidence(scaleConf(mapConf));
        // Diagnostic average kept in legacy confidence column; never authorizes write on its own
        c.setConfidence(ocrConf.add(c.getExtractionConfidence())
                .add(c.getSemanticConfidence()).add(c.getMappingConfidence())
                .divide(BigDecimal.valueOf(4), 2, RoundingMode.HALF_UP));
        c.setSourceType(sourceType);
        c.setExtractionMethod(page.extractionMethod());
        c.setOriginalUnit(originalUnit);
        c.setNormalizedValue(normalizedValue);
        c.setParagraphIndex(isNative ? paragraphIndex : null);
        c.setSourceFingerprint(fingerprint);
        c.setReviewFlagsJson(flags.isEmpty() ? null : "[\"" + String.join("\",\"", flags) + "\"]");
        c.setStatus(normalizedExisting.contains(fieldKey) ? "CONFLICT_SUGGESTION" : "UNVERIFIED_DRAFT");
        c.setVersion(1);

        created.add(c);
        byField.computeIfAbsent(fieldKey, k -> new ArrayList<>()).add(c);
    }

    public static boolean isValidBbox(BBoxPayload b) {
        if (b == null) return false;
        return Double.isFinite(b.x0()) && Double.isFinite(b.y0()) && Double.isFinite(b.x1()) && Double.isFinite(b.y1())
                && b.x0() >= 0.0 && b.y0() >= 0.0 && b.x1() <= 1.0 && b.y1() <= 1.0
                && b.x0() <= b.x1() && b.y0() <= b.y1();
    }

    private BBoxPayload findGroundedBbox(List<TextBlockPayload> blocks, String value) {
        if (blocks == null || blocks.isEmpty() || value == null || value.isBlank()) {
            return null;
        }
        String needle = value.trim().toLowerCase(Locale.ROOT);
        for (TextBlockPayload blk : blocks) {
            if (blk.text() != null && !blk.text().isBlank() && needle.contains(blk.text().trim().toLowerCase(Locale.ROOT))) {
                return blk.bbox();
            }
        }
        return null;
    }

    private String normalizeAreaValue(String numeric, String unit) {
        if (unit == null || unit.isBlank()) {
            return null; // Never guess unit conversion
        }
        String u = unit.toLowerCase(Locale.ROOT).replaceAll("[\\s.]", "");
        try {
            double v = Double.parseDouble(numeric);
            return switch (u) {
                case "sqft", "sft" -> String.format(Locale.ROOT, "%.2f Sq.Ft", v);
                case "sqyd", "sqyds" -> String.format(Locale.ROOT, "%.2f Sq.Ft (proposed from %s %s)", v * 9.0, numeric, unit);
                case "sqm" -> String.format(Locale.ROOT, "%.2f Sq.Ft (proposed from %s %s)", v * 10.7639, numeric, unit);
                default -> null; // Preserve original without speculative conversion
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private BigDecimal scaleConf(double value) {
        double clamped = Math.max(0.0, Math.min(100.0, value));
        return BigDecimal.valueOf(clamped).setScale(2, RoundingMode.HALF_UP);
    }

    private String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}

