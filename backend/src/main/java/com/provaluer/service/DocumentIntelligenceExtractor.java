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

    public enum DocumentType {
        SALE_DEED,
        LINK_DEED,
        ENCUMBRANCE_CERTIFICATE,
        PROPERTY_TAX_RECORD,
        BUILDING_PERMISSION,
        LAYOUT_APPROVAL,
        LAND_CONVERSION_ORDER,
        REVENUE_RECORD,
        LEASE_DEED,
        UNKNOWN
    }

    private static final String NEXT_LABEL_BOUNDARY =
            "(?=\\s+(?:Property\\s+Address|Owner\\s+Address|Owner(?:\\s+Name)?|Vendor|Seller|Executant|Claimant|Purchaser|Vendee|Buyer|Land\\s+Area|Plot\\s+Area|Carpet\\s+Area|Plinth\\s+Area|Built[-\\s]?up\\s+Area|Saleable\\s+Area|Super\\s+Built[-\\s]?up\\s+Area|UDS|Undivided\\s+(?:Land\\s+)?Share|Survey\\s+No\\.?|Sy\\.?\\s*No\\.?|Plot\\s+No\\.?|Doc\\.?\\s*No\\.?|Deed\\s+No\\.?|Allotment\\s+Date|Registration\\s+Date|Extent|North|South|East|West|Schedule\\s+of\\s+Property|संपत्ति\\s+पता|मालिक\\s+पता|क्षेत्रफल|ఆస్తి\\s+చిరునామా|యజమాని\\s+చిరునామా|విస్తీర్ణం|சொத்து\\s+முகவரி|உரிமையாளர்\\s+முகவரி|பரப்பளவு|ಆಸ್ತಿ\\s+ವಿಳಾಸ|ಮಾಲೀಕ\\s+ವಿಳಾಸ|ವಿಸ್ತೀರ್ಣ|വസ്തു\\s+വിലാസം|ഉടമ\\s+വിലാസം|വിസ്തീർണ്ണം|उत्तर|दक्षिण|पूर्व|पश्चिम|ఉత్తరం|దక్షిణం|తూర్పు|పడమర|வடக்கு|தெற்கு|கிழக்கு|மேற்கு|ಉತ್ತರ|ದಕ್ಷಿಣ|ಪೂರ್ವ|ಪಶ್ಚಿಮ|വടക്ക്|തെക്ക്|കിഴക്ക്|പടിഞ്ഞാറ്)\\s*[:\\-#]?|\\r?\\n|$)";

    // Strict owner-only pattern (never matches Vendor/Seller/Executant)
    private static final Pattern OWNER_STRICT_PATTERN = Pattern.compile(
            "(?:Owner(?:\\s+Name)?|मालिक|स्वामी|యజమాని|உரிமையாளர்|ಮಾಲೀಕ|ഉടമ)\\s*[:\\-]?\\s*([A-Za-z0-9.,&/ \\t\\p{L}\\p{M}]{2,80}?)" + NEXT_LABEL_BOUNDARY,
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    // Vendee/Buyer pattern permitted ONLY on primary SALE_DEED (never on LINK_DEED / EC / LEASE_DEED)
    private static final Pattern OWNER_OR_VENDEE_PATTERN = Pattern.compile(
            "(?:Owner(?:\\s+Name)?|Vendee|Buyer|Purchaser|मालिक|स्वामी|యజమాని|உரிமையாளர்|ಮಾಲೀಕ|ഉടമ)\\s*[:\\-]?\\s*([A-Za-z0-9.,&/ \\t\\p{L}\\p{M}]{2,80}?)" + NEXT_LABEL_BOUNDARY,
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    private static final Pattern ADDRESS_PATTERN = Pattern.compile(
            "(Property\\s+Address|Owner\\s+Address|ఆస్తి\\s+చిరునామా|యజమాని\\s+చిరునామా|संपत्ति\\s+पता|मालिक\\s+पता|சொத்து\\s+முகவரி|உரிமையாளர்\\s+முகவரி|ಆಸ್ತಿ\\s+ವಿಳಾಸ|ಮಾಲೀಕ\\s+ವಿಳಾಸ|വസ്തു\\s+വിലാസം|ഉടമ\\s+വിലാസം|Address|చిరునామా|पता|முகவரி|ವಿಳಾಸ|വിലാസം)\\s*[:\\-]?\\s*([^\\n]{5,180}?)" + NEXT_LABEL_BOUNDARY,
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    private static final Pattern PROPERTY_ADDRESS_LABEL = Pattern.compile(
            "(?:property\\s+address|ఆస్తి\\s+చిరునామా|संपत्ति\\s+पता|சொத்து\\s+முகவரி|ಆಸ್ತಿ\\s+ವಿಳಾಸ|വസ്തു\\s+വിലാസം)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    private static final Pattern OWNER_ADDRESS_LABEL = Pattern.compile(
            "(?:owner\\s+address|యజమాని\\s+చిరునామా|मालिक\\s+पता|உரிமையாளர்\\s+முகவரி|ಮಾಲೀಕ\\s+ವಿಳಾಸ|ഉടമ\\s+വിലാസം)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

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
            "((?:Doc(?:ument)?\\.?\\s*No\\.?|Deed\\s*No\\.?|Reg(?:istration)?\\.?\\s*No\\.?)\\s*[:#\\-]?\\s*(?=[A-Za-z0-9/\\-]*\\d)[A-Za-z0-9/\\-]+)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern SURVEY_PATTERN = Pattern.compile(
            "(?:Sy\\.?\\s*No\\.?|Survey\\s*No\\.?|Plot\\s*No\\.?|సర్వే\\s*నంబర్|సర్వే\\s*నెం\\.?|सर्वे\\s*संख्या|खसरा\\s*संख्या|சர்வே\\s*எண்|ಸರ್ವೇ\\s*ನಂಬರ್|സർവേ\\s*നമ്പർ)\\s*[:#\\-]?\\s*([A-Za-z0-9/\\-]+)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    // Phase 7T: strict candidate pattern for PLOT_NO_SURVEY_NO_1 (requires digit; preserves label + value; excludes boundary values)
    private static final Pattern SURVEY_PLOT_FIELD_PATTERN = Pattern.compile(
            "(?<!(?:North|South|East|West|उत्तर|दक्षिण|पूर्व|पश्चिम|ఉత్తరం|దక్షిణం|తూర్పు|పడమర|வடக்கு|தெற்கு|கிழக்கு|மேற்கு|ಉತ್ತರ|ದಕ್ಷಿಣ|ಪೂರ್ವ|ಪಶ್ಚಿಮ|വടക്ക്|തെക്ക്|കിഴക്ക്|പടിഞ്ഞാറ്)\\s{0,3}[:\\-]\\s{0,3})((?:Sy\\.?\\s*No\\.?|Survey\\s*No\\.?|Plot\\s*No\\.?|సర్వే\\s*నంబర్|సర్వే\\s*నెం\\.?|सर्वे\\s*संख्या|खसरा\\s*संख्या|சர்வே\\s*எண்|ಸರ್ವೇ\\s*ನಂಬರ್|സർവേ\\s*നമ്പർ)\\s*[:#\\-]?\\s*(?=[A-Za-z0-9/\\-]*\\d)[A-Za-z0-9/\\-]+)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    private static final Pattern BOUNDARY_PATTERN = Pattern.compile(
            "(?<=^|[\\s,;])(North|South|East|West|उत्तर|दक्षिण|पूर्व|पश्चिम|ఉత్తరం|దక్షిణం|తూర్పు|పడమర|வடக்கு|தெற்கு|கிழக்கு|மேற்கு|ಉತ್ತರ|ದಕ್ಷಿಣ|ಪೂರ್ವ|ಪಶ್ಚಿಮ|വടക്ക്|തെക്ക്|കിഴക്ക്|പടിഞ്ഞാറ്)\\s*[:\\-;]\\s*([^\\n,;]{2,120}?)" + NEXT_LABEL_BOUNDARY,
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    private static final Pattern LINE_LABEL_START = Pattern.compile(
            "^\\s*(?:Property\\s+Address|Owner\\s+Address|Owner(?:\\s+Name)?|Vendor|Seller|Executant|Claimant|Purchaser|Vendee|Buyer|Land\\s+Area|Plot\\s+Area|Carpet\\s+Area|Plinth\\s+Area|Built[-\\s]?up\\s+Area|Saleable\\s+Area|Super\\s+Built[-\\s]?up\\s+Area|UDS|Undivided\\s+(?:Land\\s+)?Share|Survey\\s+No\\.?|Sy\\.?\\s*No\\.?|Plot\\s+No\\.?|Doc\\.?\\s*No\\.?|Deed\\s+No\\.?|Allotment\\s+Date|Registration\\s+Date|Extent|North|South|East|West|Schedule\\s+of\\s+Property|Schedule\\s*[-A-Z0-9]|Page\\s+\\d+|उत्तर|दक्षिण|पूर्व|पश्चिम|ఉత్తరం|దక్షిణం|తూర్పు|పడమర|வடக்கு|தெற்கு|கிழக்கு|மேற்கு|ಉತ್ತರ|ದಕ್ಷಿಣ|ಪೂರ್ವ|ಪಶ್ಚಿಮ|വടക്ക്|തെക്ക്|കിഴക്ക്|പടിഞ്ഞാറ്)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    private static final Pattern MULTILINE_ELIGIBLE_START = Pattern.compile(
            "^\\s*(?:Property\\s+Address|Owner\\s+Address|Owner(?:\\s+Name)?|North|South|East|West|उत्तर|दक्षिण|पूर्व|पश्चिम|ఉత్తరం|దక్షిణం|తూర్పు|పడమర|வடக்கு|தெற்கு|கிழக்கு|மேற்கு|ಉತ್ತರ|ದಕ್ಷಿಣ|ಪೂರ್ವ|ಪಶ್ಚಿಮ|വടക്ക്|തെക്ക്|കിഴക്ക്|പടിഞ്ഞാറ്)\\s*[:\\-]",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    private static final Pattern DATE_PATTERN = Pattern.compile(
            "(?:Allotment\\s+Date|Registration\\s+Date|Date)\\s*[:\\-]?\\s*(\\d{1,2}[/-]\\d{1,2}[/-]\\d{2,4}|\\d{4}[/-]\\d{1,2}[/-]\\d{1,2})",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern DEED_CONTEXT_HINT = Pattern.compile(
            "(?:as\\s+per\\s+(?:sale\\s+)?deed|TIR|adjoining\\s+propert|schedule\\s+of\\s+property|ఆస్తి\\s+షెడ్యూల్|संपत्ति\\s+अनुसूची)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    private static final Pattern SCHEDULE_HEADER_PATTERN = Pattern.compile(
            "(?im)^\\s*schedule\\s*(?:of\\s+property\\s*)?(?:[-:]?\\s*[A-Z0-9]+|\\bitem\\s*\\d+)",
            Pattern.CASE_INSENSITIVE);

    private static final int PRIMARY_HEADER_WINDOW_CHARS = 450;

    /**
     * Deterministic document-type classifier that prioritizes the bounded page-1 header
     * (title, heading, opening declaration) before a controlled full-text fallback.
     * - A current SALE_DEED mentioning older link deeds or an EC in recital pages stays SALE_DEED.
     * - Explicit LINK_DEED headings ("Link Document / Previous Sale Deed") stay LINK_DEED.
     * - Conflicting or ambiguous indicators return UNKNOWN (never guesses).
     */
    public DocumentType classifyDocument(DocumentOcrPayload payload) {
        if (payload == null || payload.pages() == null || payload.pages().isEmpty()) {
            return DocumentType.UNKNOWN;
        }
        String page1 = "";
        StringBuilder fullSb = new StringBuilder();
        for (PagePayload p : payload.pages()) {
            String t = p.originalText() != null ? p.originalText() : "";
            if (p.pageNumber() == 1 && page1.isEmpty()) {
                page1 = t;
            }
            if (!t.isBlank()) {
                fullSb.append(t).append('\n');
            }
        }
        if (page1.isEmpty() && payload.pages().get(0).originalText() != null) {
            page1 = payload.pages().get(0).originalText();
        }
        String fullLower = fullSb.toString().toLowerCase(Locale.ROOT);
        if (fullLower.isBlank()) {
            return DocumentType.UNKNOWN;
        }

        // 1. Bounded first-page header evidence (highest precision)
        String trimmedP1 = page1.trim();
        String headerLower = trimmedP1
                .substring(0, Math.min(PRIMARY_HEADER_WINDOW_CHARS, trimmedP1.length()))
                .toLowerCase(Locale.ROOT);
        Set<DocumentType> headerMatches = detectDocumentTypes(headerLower);
        if (!headerMatches.isEmpty()) {
            return resolveDocumentType(headerMatches, true);
        }

        // 2. Controlled fallback to full text ONLY when page-1 header has no clear title
        Set<DocumentType> fullMatches = detectDocumentTypes(fullLower);
        if (fullMatches.isEmpty()) {
            return DocumentType.UNKNOWN;
        }
        return resolveDocumentType(fullMatches, false);
    }

    private Set<DocumentType> detectDocumentTypes(String lower) {
        Set<DocumentType> matches = EnumSet.noneOf(DocumentType.class);
        if (lower.contains("encumbrance certificate") || lower.contains("form 15") || lower.contains("form 16") || lower.contains("statement of encumbrance")) {
            matches.add(DocumentType.ENCUMBRANCE_CERTIFICATE);
        }
        if (lower.contains("link document") || lower.contains("link deed") || lower.contains("previous sale deed")
                || lower.contains("prior title deed") || lower.contains("mother deed") || lower.contains("earlier deed")) {
            matches.add(DocumentType.LINK_DEED);
        }
        if (lower.contains("property tax") || lower.contains("tax receipt") || lower.contains("municipal tax")) {
            matches.add(DocumentType.PROPERTY_TAX_RECORD);
        }
        if (lower.contains("building permission") || lower.contains("building permit") || lower.contains("sanctioned plan") || lower.contains("occupancy certificate")) {
            matches.add(DocumentType.BUILDING_PERMISSION);
        }
        if (lower.contains("layout approval") || lower.contains("hmda") || lower.contains("dtcp") || lower.contains("lrs proceedings")) {
            matches.add(DocumentType.LAYOUT_APPROVAL);
        }
        if (lower.contains("land conversion") || lower.contains("nala order") || lower.contains("conversion order")) {
            matches.add(DocumentType.LAND_CONVERSION_ORDER);
        }
        if (lower.contains("pahani") || lower.contains("adangal") || lower.contains("1-b") || lower.contains("pattadar") || lower.contains("ror")) {
            matches.add(DocumentType.REVENUE_RECORD);
        }
        if (lower.contains("lease deed") || lower.contains("rental agreement") || lower.contains("tenancy agreement")) {
            matches.add(DocumentType.LEASE_DEED);
        }
        if (lower.contains("sale deed") || lower.contains("విక్రయ దస్తావేజు") || lower.contains("विक्रय पत्र")
                || lower.contains("விற்பனை பத்திரம்") || lower.contains("ಮಾರಾಟ ಪತ್ರ") || lower.contains("വിൽപ്പന ആധാരം")) {
            matches.add(DocumentType.SALE_DEED);
        }
        return matches;
    }

    private DocumentType resolveDocumentType(Set<DocumentType> matches, boolean fromHeader) {
        if (matches.size() == 1) {
            return matches.iterator().next();
        }
        // "Link Document / Previous Sale Deed" explicitly names both LINK_DEED and SALE_DEED
        if (matches.size() == 2 && matches.contains(DocumentType.LINK_DEED) && matches.contains(DocumentType.SALE_DEED)) {
            return DocumentType.LINK_DEED;
        }
        // Conflicting primary types inside header or ambiguous full-text fallback -> UNKNOWN
        return DocumentType.UNKNOWN;
    }

    private String mapBoundaryDirectionToKey(String rawDir) {
        if (rawDir == null) return null;
        return switch (rawDir.trim().toLowerCase(Locale.ROOT)) {
            case "north", "उत्तर", "ఉత్తరం", "வடக்கு", "ಉತ್ತರ", "വടക്ക്" -> "NORTH_1";
            case "south", "दक्षिण", "దక్షిణం", "தெற்கு", "ದಕ್ಷಿಣ", "തെക്ക്" -> "SOUTH_1";
            case "east", "पूर्व", "తూర్పు", "கிழக்கு", "ಪೂರ್ವ", "കിഴക്ക്" -> "EAST_1";
            case "west", "पश्चिम", "పడమర", "மேற்கு", "ಪಶ್ಚಿಮ", "പടിഞ്ഞാറ്" -> "WEST_1";
            default -> null;
        };
    }

    private List<String> normalizeWrappedLines(String pageText) {
        String[] rawLines = pageText.split("\\r?\\n");
        List<String> out = new ArrayList<>(rawLines.length);
        int i = 0;
        while (i < rawLines.length) {
            String cur = rawLines[i].trim();
            if (cur.isEmpty()) {
                i++;
                continue;
            }
            if (MULTILINE_ELIGIBLE_START.matcher(cur).find()) {
                StringBuilder joined = new StringBuilder(cur);
                int added = 0;
                while (added < 2 && (i + 1) < rawLines.length) {
                    String next = rawLines[i + 1].trim();
                    if (next.isEmpty() || LINE_LABEL_START.matcher(next).find()) {
                        break;
                    }
                    joined.append(' ').append(next);
                    i++;
                    added++;
                }
                out.add(joined.toString());
            } else {
                out.add(cur);
            }
            i++;
        }
        return out;
    }

    private static final int ORIGINAL_LANG_MAX_LEN = 32;

    /**
     * Phase 8V: formats page detectedScripts for doc_intel_candidates.original_lang (VARCHAR(32)).
     * Preserves complete comma-joined names when they fit (<= 32 chars); otherwise keeps whole
     * leading script names followed by ",+N" remaining count without chopping words mid-token.
     * Full script evidence remains preserved verbatim in doc_intel_pages.detected_scripts (VARCHAR(64)).
     */
    static String formatOriginalLang(List<String> detectedScripts) {
        if (detectedScripts == null || detectedScripts.isEmpty()) {
            return "unknown";
        }
        List<String> clean = new ArrayList<>(detectedScripts.size());
        for (String s : detectedScripts) {
            if (s != null && !s.isBlank()) {
                clean.add(s.trim());
            }
        }
        if (clean.isEmpty()) {
            return "unknown";
        }
        String joined = String.join(",", clean);
        if (joined.length() <= ORIGINAL_LANG_MAX_LEN) {
            return joined;
        }
        StringBuilder sb = new StringBuilder();
        int included = 0;
        for (int i = 0; i < clean.size(); i++) {
            String part = clean.get(i);
            int remainingAfter = clean.size() - (i + 1);
            String suffix = remainingAfter > 0 ? ",+" + remainingAfter : "";
            int candidateLen = sb.length() + (sb.length() > 0 ? 1 : 0) + part.length() + suffix.length();
            if (candidateLen > ORIGINAL_LANG_MAX_LEN) {
                break;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(part);
            included++;
        }
        int remaining = clean.size() - included;
        if (included == 0) {
            String first = clean.get(0);
            return first.length() > ORIGINAL_LANG_MAX_LEN
                    ? first.substring(0, ORIGINAL_LANG_MAX_LEN)
                    : first;
        }
        if (remaining > 0) {
            sb.append(",+").append(remaining);
        }
        return sb.toString();
    }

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

        // Classify document deterministically (never infer current owner from LINK_DEED / EC / LEASE_DEED)
        DocumentType docType = classifyDocument(payload);
        boolean allowVendeeAsOwner = (docType == DocumentType.SALE_DEED);
        Pattern activeOwnerPattern = allowVendeeAsOwner ? OWNER_OR_VENDEE_PATTERN : OWNER_STRICT_PATTERN;

        // Detect multiple distinct survey/plot numbers or multiple property schedules across the document
        Set<String> distinctSurveyIds = new LinkedHashSet<>();
        int scheduleHeaderCount = 0;
        for (PagePayload p : payload.pages()) {
            String txt = p.originalText() != null ? p.originalText() : "";
            Matcher sm = SURVEY_PATTERN.matcher(txt);
            while (sm.find()) {
                distinctSurveyIds.add(sm.group(1).trim().toUpperCase(Locale.ROOT));
            }
            Matcher shm = SCHEDULE_HEADER_PATTERN.matcher(txt);
            while (shm.find()) {
                scheduleHeaderCount++;
            }
        }
        boolean multiPropertySuspected = distinctSurveyIds.size() > 1 || scheduleHeaderCount > 1;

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
            String lang = formatOriginalLang(page.detectedScripts());

            List<String> paragraphs = normalizeWrappedLines(text);
            for (int pIdx = 0; pIdx < paragraphs.size(); pIdx++) {
                String line = paragraphs.get(pIdx);
                if (line.isEmpty()) continue;

                // Owner name (strict: Vendor/Seller never matched; Vendee/Buyer ONLY on SALE_DEED)
                if (docType != DocumentType.ENCUMBRANCE_CERTIFICATE && docType != DocumentType.LINK_DEED) {
                    extractRegexField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                            "NAME_OF_THE_OWNER", activeOwnerPattern, line, pIdx, sourceType, lang, ocrConf,
                            82.0, 80.0, 90.0, isNative, untranslatedPage, multiPropertySuspected, null, null, normalizedExisting, docType);
                }

                // Address (per-match label classification; handles Owner + Property Address in one OCR paragraph)
                Matcher am = ADDRESS_PATTERN.matcher(line);
                while (am.find()) {
                    String matchedLabel = am.group(1);
                    String addrFieldKey;
                    if (OWNER_ADDRESS_LABEL.matcher(matchedLabel).find()) {
                        addrFieldKey = "OWNER_ADDRESS";
                    } else if (PROPERTY_ADDRESS_LABEL.matcher(matchedLabel).find()) {
                        addrFieldKey = "PROPERTY_ADDRESS";
                    } else {
                        continue;
                    }
                    if (!allowlist.isAllowed(templateId, addrFieldKey)) {
                        continue;
                    }
                    String addrVal = am.group(2).trim();
                    addCandidate(created, byField, seenFingerprints, orderId, payload, page,
                            addrFieldKey, am.group(0).trim(), addrVal, pIdx, sourceType, lang, ocrConf,
                            80.0, 82.0, 88.0, isNative, untranslatedPage, multiPropertySuspected, null, null, normalizedExisting, docType);
                }

                // Distinct area fields (never conflated!)
                extractAreaField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "CARPET_AREA", CARPET_AREA_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        isNative, untranslatedPage, multiPropertySuspected, normalizedExisting, docType);
                extractAreaField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "PLINTH_AREA", PLINTH_AREA_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        isNative, untranslatedPage, multiPropertySuspected, normalizedExisting, docType);
                extractAreaField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "SALEABLE_AREA", SALEABLE_AREA_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        isNative, untranslatedPage, multiPropertySuspected, normalizedExisting, docType);
                extractAreaField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "UNDIVIDED_LAND_AREA", UDS_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        isNative, untranslatedPage, multiPropertySuspected, normalizedExisting, docType);
                extractAreaField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "LAND_AREA", LAND_AREA_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        isNative, untranslatedPage, multiPropertySuspected, normalizedExisting, docType);

                // Deed / document identifier (mapped to LIST_OF_DOCUMENTS_1 and/or template-58 DOCUMENTS_PERUSED)
                extractRegexField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "LIST_OF_DOCUMENTS_1", DEED_DOC_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        88.0, 85.0, 90.0, isNative, untranslatedPage, multiPropertySuspected, null, null, normalizedExisting, docType);
                extractRegexField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "DOCUMENTS_PERUSED", DEED_DOC_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        88.0, 85.0, 90.0, isNative, untranslatedPage, multiPropertySuspected, null, null, normalizedExisting, docType);

                // Phase 7T: Survey / Plot identifier for approved templates (e.g., template 58 PLOT_NO_SURVEY_NO_1)
                extractRegexField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "PLOT_NO_SURVEY_NO_1", SURVEY_PLOT_FIELD_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        86.0, 84.0, 88.0, isNative, untranslatedPage, multiPropertySuspected, null, null, normalizedExisting, docType);

                // Date
                extractRegexField(created, byField, seenFingerprints, orderId, templateId, payload, page,
                        "ALLOTMENT_DATE", DATE_PATTERN, line, pIdx, sourceType, lang, ocrConf,
                        85.0, 75.0, 85.0, isNative, untranslatedPage, multiPropertySuspected, null, null, normalizedExisting, docType);

                // Deed/TIR *_1 boundaries (English + 5 Indic script direction labels; never mapped to *_2 site-actual)
                Matcher bm = BOUNDARY_PATTERN.matcher(line);
                while (bm.find()) {
                    String dirKey = mapBoundaryDirectionToKey(bm.group(1));
                    if (dirKey == null || !allowlist.isDeedBoundaryContextAllowed(templateId, dirKey, hasDeedCtx, isSiteCtx)) {
                        continue;
                    }
                    String val = bm.group(2).trim();
                    addCandidate(created, byField, seenFingerprints, orderId, payload, page,
                            dirKey, bm.group(0).trim(), val, pIdx, sourceType, lang, ocrConf,
                            84.0, 86.0, 92.0, isNative, untranslatedPage, multiPropertySuspected, null, null, normalizedExisting, docType);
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
            Set<String> normalizedExisting,
            DocumentType docType) {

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
                    isNative, untranslatedPage, multiPropertySuspected, unit, normalizedUnit, normalizedExisting, docType);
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
            Set<String> normalizedExisting,
            DocumentType docType) {

        if (!allowlist.isAllowed(templateId, fieldKey)) {
            return;
        }
        Matcher m = pattern.matcher(line);
        while (m.find()) {
            String val = m.group(1).trim();
            addCandidate(created, byField, seenFingerprints, orderId, payload, page,
                    fieldKey, m.group(0).trim(), val, pIdx, sourceType, lang, ocrConf,
                    extConf, semConf, mapConf, isNative, untranslatedPage, multiPropertySuspected,
                    unit, normalizedVal, normalizedExisting, docType);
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
            Set<String> normalizedExisting,
            DocumentType docType) {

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
        if (docType != null) {
            flags.add("DOC_TYPE:" + docType.name());
            if (docType == DocumentType.UNKNOWN) {
                flags.add("DOC_TYPE_UNKNOWN_REVIEW_REQUIRED");
            }
            if (docType == DocumentType.LINK_DEED && "NAME_OF_THE_OWNER".equals(fieldKey)) {
                flags.add("LINK_DEED_HISTORICAL_OWNER_CHECK");
            }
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

    private static String normalizeBboxToken(String raw) {
        if (raw == null) return "";
        return raw.trim()
                .toLowerCase(Locale.ROOT)
                .replaceAll("^[\\s,;:.\\-–—\"'()\\[\\]]+|[\\s,;:.\\-–—\"'()\\[\\]]+$", "");
    }

    /**
     * Phase 8C: computes the normalized union bounding box spanning all contiguous
     * OCR word blocks matching the extracted phrase. Never includes unrelated neighbors
     * and returns null when evidence cannot be reliably grounded.
     */
    private BBoxPayload findGroundedBbox(List<TextBlockPayload> blocks, String value) {
        if (blocks == null || blocks.isEmpty() || value == null || value.isBlank()) {
            return null;
        }
        String[] rawTokens = value.trim().split("\\s+");
        List<String> targetTokens = new ArrayList<>();
        for (String t : rawTokens) {
            String nt = normalizeBboxToken(t);
            if (!nt.isEmpty()) {
                targetTokens.add(nt);
            }
        }
        if (targetTokens.isEmpty()) {
            return null;
        }

        List<TextBlockPayload> nonEmptyBlocks = new ArrayList<>();
        List<String> blockTokens = new ArrayList<>();
        for (TextBlockPayload blk : blocks) {
            if (blk == null || blk.text() == null) continue;
            String bt = normalizeBboxToken(blk.text());
            if (!bt.isEmpty()) {
                nonEmptyBlocks.add(blk);
                blockTokens.add(bt);
            }
        }

        // 1. Exact contiguous multi-word phrase span -> union bbox of every matched block
        int n = targetTokens.size();
        for (int i = 0; i + n <= blockTokens.size(); i++) {
            boolean allMatch = true;
            for (int j = 0; j < n; j++) {
                if (!blockTokens.get(i + j).equals(targetTokens.get(j))) {
                    allMatch = false;
                    break;
                }
            }
            if (allMatch) {
                double x0 = Double.POSITIVE_INFINITY;
                double y0 = Double.POSITIVE_INFINITY;
                double x1 = Double.NEGATIVE_INFINITY;
                double y1 = Double.NEGATIVE_INFINITY;
                boolean anyValid = false;
                for (int j = 0; j < n; j++) {
                    BBoxPayload bb = nonEmptyBlocks.get(i + j).bbox();
                    if (isValidBbox(bb)) {
                        x0 = Math.min(x0, bb.x0());
                        y0 = Math.min(y0, bb.y0());
                        x1 = Math.max(x1, bb.x1());
                        y1 = Math.max(y1, bb.y1());
                        anyValid = true;
                    }
                }
                if (anyValid) {
                    BBoxPayload union = new BBoxPayload(x0, y0, x1, y1);
                    if (isValidBbox(union)) {
                        return union;
                    }
                }
                return null;
            }
        }

        // 2. Conservative fallback: single matching block whose normalized text is contained in value
        String needle = value.trim().toLowerCase(Locale.ROOT);
        for (TextBlockPayload blk : blocks) {
            if (blk != null && blk.text() != null) {
                String bt = blk.text().trim().toLowerCase(Locale.ROOT);
                if (bt.length() >= 2 && needle.contains(bt)) {
                    return blk.bbox();
                }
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

