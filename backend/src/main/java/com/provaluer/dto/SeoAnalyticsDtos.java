package com.provaluer.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Typed DTOs for the Super Admin-only SEO & Lead Analytics dashboard.
 * Contains strictly aggregate analytics and operational metadata — zero credentials or customer PII.
 */
public final class SeoAnalyticsDtos {

    private SeoAnalyticsDtos() {}

    public enum SeoDomain {
        PRO_VALUER("^(www\\.)?provaluer\\.in$", "sc-domain:provaluer.in", "https://www.provaluer.in/"),
        VISADOCS("^(www\\.)?visadocs\\.online$", null, null);

        private final String ga4HostRegex;
        private final String gscProperty;
        private final String bingSiteUrl;

        SeoDomain(String ga4HostRegex, String gscProperty, String bingSiteUrl) {
            this.ga4HostRegex = ga4HostRegex;
            this.gscProperty = gscProperty;
            this.bingSiteUrl = bingSiteUrl;
        }

        public String getGa4HostRegex() { return ga4HostRegex; }
        public String getGscProperty() { return gscProperty; }
        public String getBingSiteUrl() { return bingSiteUrl; }
    }

    public enum SourceStatus {
        OK,
        UNAVAILABLE,
        NOT_AUTHORIZED,
        ERROR,
        PARTIAL
    }

    public record AnalyticsEnvelope<T>(
            SeoDomain domain,
            String startDate,
            String endDate,
            String timeZone,
            Instant lastSyncedAt,
            boolean cacheHit,
            Map<String, SourceStatus> sourceStatus,
            List<String> warnings,
            T data
    ) {}

    public record GscSummary(
            long clicks,
            long impressions,
            double ctr,
            double avgPosition
    ) {}

    public record GscRow(
            String key,
            long clicks,
            long impressions,
            double ctr,
            Double avgPosition
    ) {}

    public record GscGenAiPageRow(
            String page,
            long clicks,
            long impressions,
            double ctr
    ) {}

    public record GscData(
            GscSummary totals,
            List<GscRow> topQueries,
            List<GscRow> topPages,
            List<GscRow> countries,
            List<GscRow> devices,
            List<GscGenAiPageRow> generativeAiPages,
            String generativeAiNote
    ) {}

    public record BingSummary(
            long clicks,
            long impressions
    ) {}

    public record BingQueryRow(
            String query,
            long clicks,
            long impressions,
            Double avgPosition
    ) {}

    public record BingSitemapRow(
            String url,
            String status,
            int urlCount
    ) {}

    public record BingData(
            BingSummary totals,
            List<BingQueryRow> topQueries,
            List<BingSitemapRow> sitemaps,
            Integer crawlIssuesCount
    ) {}

    public record Ga4Totals(
            long sessions,
            long engagedSessions,
            long activeUsers,
            double engagementRate,
            long eventCount
    ) {}

    public record Ga4BreakdownRow(
            String dimension,
            long sessions,
            long activeUsers,
            double engagementRate,
            long eventCount
    ) {}

    public record Ga4EventCount(
            String eventName,
            long eventCount,
            long sessions
    ) {}

    public record Ga4Data(
            Ga4Totals totals,
            List<Ga4BreakdownRow> sourceMedium,
            List<Ga4BreakdownRow> devices,
            List<Ga4BreakdownRow> aiReferrals,
            List<Ga4EventCount> topEvents,
            List<Ga4Totals> trendPlaceholder
    ) {}

    public record CrmAggregateTotals(
            long leadsCount,
            long ordersCount
    ) {}

    public record LeadsData(
            String cutoverDate,
            Map<String, Ga4EventCount> newEvents,
            Map<String, Ga4EventCount> legacyEvents,
            CrmAggregateTotals crmTotals,
            String attributionStatus
    ) {}

    public record OverviewData(
            Ga4Totals ga4Summary,
            GscSummary gscSummary,
            BingSummary bingSummary,
            long contactIntentEvents,
            CrmAggregateTotals crmTotals,
            long generativeAiClicks,
            long generativeAiImpressions
    ) {}

    public record ProviderHealth(
            String name,
            boolean configured,
            SourceStatus status,
            Instant lastSuccessAt,
            String lastErrorCode,
            long ttlSeconds
    ) {}

    public record HealthData(
            List<ProviderHealth> providers,
            String ga4PropertyId,
            boolean googleAdsLinked,
            long cacheTtlSeconds,
            long refreshCooldownSeconds,
            Instant nextAllowedRefreshAt
    ) {}

    public record RefreshResponse(
            Instant refreshedAt,
            Instant nextAllowedRefreshAt,
            Map<String, SourceStatus> sourceStatus
    ) {}
}

