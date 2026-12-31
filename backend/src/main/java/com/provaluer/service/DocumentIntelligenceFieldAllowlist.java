package com.provaluer.service;

import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Phase 3A explicit per-template factual-field allowlist.
 * Default-deny for unknown template IDs and unknown field keys.
 *
 * Derived from verified read-only production template metadata (IDs 57-61, SBI COMM_VAL_STD v2).
 * Never allows calculated fields, valuation values/rates, tables, site-actual *_2 boundaries,
 * caveats, or professional opinions.
 */
@Component
public class DocumentIntelligenceFieldAllowlist {

    private static final Set<String> FLAT_57_ALLOWED = Set.of(
            "NAME_OF_THE_OWNER",
            "OWNER_ADDRESS",
            "PROPERTY_ADDRESS",
            "CARPET_AREA",
            "PLINTH_AREA",
            "SALEABLE_AREA",
            "UNDIVIDED_LAND_AREA",
            "EAST_1",
            "WEST_1",
            "NORTH_1",
            "SOUTH_1",
            "FLOOR_ON_WHICH_THIS_PROPERTY_IS_LOCATED_1",
            "TOTAL_NO_OF_FLOORS_1",
            "STRUCTURE_TYPE",
            "BUILDING_PLAN_1",
            "FLOOR_PLAN_1",
            "ALLOTMENT_DATE",
            "BRANCH_NAME",
            "LIST_OF_DOCUMENTS_1"
    );

    private static final Set<String> LAND_AND_BUILDING_ALLOWED = Set.of(
            "NAME_OF_THE_OWNER",
            "OWNER_ADDRESS",
            "PROPERTY_ADDRESS",
            "PROPERTY_DESCRIPTION",
            "LAND_AREA",
            "LAND_MARK",
            "EAST_1",
            "WEST_1",
            "NORTH_1",
            "SOUTH_1",
            "APPROVED_LAND_USE_1",
            "STATUS_OF_TENURE_1",
            "ALLOTMENT_DATE",
            "BRANCH_NAME",
            "LIST_OF_DOCUMENTS_1"
    );

    private static final Set<String> LAND_ONLY_ALLOWED = Set.of(
            "NAME_OF_THE_OWNER",
            "OWNER_ADDRESS",
            "PROPERTY_ADDRESS",
            "PROPERTY_DESCRIPTION",
            "LAND_AREA",
            "LAND_MARK",
            "EAST_1",
            "WEST_1",
            "NORTH_1",
            "SOUTH_1",
            "APPROVED_LAND_USE_1",
            "STATUS_OF_TENURE_1",
            "ALLOTMENT_DATE",
            "BRANCH_NAME",
            "LIST_OF_DOCUMENTS_1"
    );

    private static final Set<String> LAND_AND_BUILDING_58_ALLOWED = Set.of(
            "NAME_OF_THE_OWNER",
            "OWNER_ADDRESS",
            "PROPERTY_ADDRESS",
            "PROPERTY_DESCRIPTION",
            "LAND_AREA",
            "LAND_MARK",
            "EAST_1",
            "WEST_1",
            "NORTH_1",
            "SOUTH_1",
            "PLOT_NO_SURVEY_NO_1",
            "DOCUMENTS_PERUSED",
            "APPROVED_LAND_USE_1",
            "STATUS_OF_TENURE_1",
            "ALLOTMENT_DATE",
            "BRANCH_NAME",
            "LIST_OF_DOCUMENTS_1"
    );

    private static final Map<Long, Set<String>> TEMPLATE_ALLOWLISTS = Map.of(
            57L, FLAT_57_ALLOWED,
            58L, LAND_AND_BUILDING_58_ALLOWED,
            59L, LAND_AND_BUILDING_ALLOWED,
            60L, LAND_ONLY_ALLOWED,
            61L, LAND_ONLY_ALLOWED
    );

    public static final Set<String> DEED_BOUNDARY_KEYS = Set.of("EAST_1", "WEST_1", "NORTH_1", "SOUTH_1");
    public static final Set<String> SITE_ACTUAL_BOUNDARY_KEYS = Set.of("EAST_2", "WEST_2", "NORTH_2", "SOUTH_2");

    private static final Set<String> HARD_EXCLUDED_EXACT = Set.of(
            "N1", "N2", "N3", "N4", "N5",
            "LAND_TABLE", "BUILDING_TABLE", "COMPOSITE_PROPERTY_TABLE",
            "GOVT_RATE", "MARKET_RATE_FLAT", "20%_MORE", "GOOGLE_COORDINATES",
            "SARFAESI", "VIOLATIONS",
            "EAST_2", "WEST_2", "NORTH_2", "SOUTH_2"
    );

    public static String canonicalKey(String rawKey) {
        if (rawKey == null) {
            return "";
        }
        return rawKey.trim().toUpperCase(Locale.ROOT);
    }

    public boolean isHardExcluded(String rawKey) {
        String key = canonicalKey(rawKey);
        if (key.isEmpty()) {
            return true;
        }
        if (HARD_EXCLUDED_EXACT.contains(key)) {
            return true;
        }
        return key.startsWith("CALC:")
                || key.startsWith("IMG_")
                || key.startsWith("CAVEATS_")
                || key.startsWith("SPECIAL_REMARKS_")
                || key.startsWith("RATE_PER_UNIT_")
                || key.contains("_VALUE")
                || key.endsWith("_RATE")
                || key.endsWith("_TABLE")
                || key.matches("^N[1-5]$");
    }

    /**
     * Strict default-deny allowlist check.
     * Unknown templates and unknown keys ALWAYS return false.
     */
    public boolean isAllowed(Long templateId, String rawKey) {
        if (templateId == null) {
            return false;
        }
        String key = canonicalKey(rawKey);
        if (isHardExcluded(key)) {
            return false;
        }
        Set<String> allowed = TEMPLATE_ALLOWLISTS.get(templateId);
        if (allowed == null) {
            return false;
        }
        return allowed.contains(key);
    }

    /**
     * Verifies deed/TIR/adjoining boundary eligibility for *_1 keys.
     * Requires explicit deed/TIR/adjoining source context; rejects site-actual context.
     */
    public boolean isDeedBoundaryContextAllowed(Long templateId, String rawKey, boolean hasDeedOrAdjoiningContext, boolean isSiteActualContext) {
        String key = canonicalKey(rawKey);
        if (SITE_ACTUAL_BOUNDARY_KEYS.contains(key)) {
            return false;
        }
        if (!DEED_BOUNDARY_KEYS.contains(key)) {
            return false;
        }
        return isAllowed(templateId, key) && hasDeedOrAdjoiningContext && !isSiteActualContext;
    }

    public Set<String> getAllowedKeysForTemplate(Long templateId) {
        if (templateId == null) {
            return Collections.emptySet();
        }
        return TEMPLATE_ALLOWLISTS.getOrDefault(templateId, Collections.emptySet());
    }

    public Set<Long> getVerifiedTemplateIds() {
        return TEMPLATE_ALLOWLISTS.keySet();
    }
}

