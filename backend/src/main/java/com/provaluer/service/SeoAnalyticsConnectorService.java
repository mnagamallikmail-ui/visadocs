package com.provaluer.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.provaluer.dto.SeoAnalyticsDtos.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Server-side read-only connector service for Google Search Console, Bing Webmaster Tools,
 * and Google Analytics 4. Never exposes credentials, never returns mock values as live data,
 * and keeps Pro Valuer and Visadocs strictly separated by hostname / authorization scope.
 */
@Service
public class SeoAnalyticsConnectorService {

    private static final Logger log = LoggerFactory.getLogger(SeoAnalyticsConnectorService.class);
    public static final String TIME_ZONE = "Asia/Calcutta";
    public static final ZoneId ZONE_ID = ZoneId.of(TIME_ZONE);
    public static final String EVENT_CUTOVER_DATE = "2027-01-01";
    public static final long REFRESH_COOLDOWN_SECONDS = 300L;

    private static final List<String> NEW_LEAD_EVENTS = List.of(
            "lead_whatsapp_click", "lead_call_click", "service_page_open", "google_review_click");
    private static final List<String> LEGACY_LEAD_EVENTS = List.of(
            "whatsapp_clicked", "phone_clicked", "service_card_click");
    private static final Pattern AI_REFERRAL_PATTERN = Pattern.compile(
            "chatgpt|openai|perplexity|claude|gemini|copilot|bard|grok", Pattern.CASE_INSENSITIVE);

    private static final String GOOGLE_SCOPES =
            "https://www.googleapis.com/auth/webmasters.readonly https://www.googleapis.com/auth/analytics.readonly";

    private final ObjectMapper objectMapper;
    private final SeoLeadFunnelService leadFunnelService;
    private final HttpClient httpClient;

    private final String googleKeyPath;
    private final String bingApiKey;
    private final String ga4PropertyId;
    private final long cacheTtlSeconds;

    private final ConcurrentHashMap<String, CacheEntry<?>> cache = new ConcurrentHashMap<>();
    private final AtomicLong lastRefreshEpochSeconds = new AtomicLong(0L);
    private volatile String cachedAccessToken;
    private volatile Instant accessTokenExpiry = Instant.EPOCH;

    private volatile Instant gscLastSuccess;
    private volatile String gscLastErrorCode;
    private volatile Instant bingLastSuccess;
    private volatile String bingLastErrorCode;
    private volatile Instant ga4LastSuccess;
    private volatile String ga4LastErrorCode;

    private record CacheEntry<T>(T value, Instant storedAt, Instant expiresAt) {
        boolean isValid() {
            return Instant.now().isBefore(expiresAt);
        }
    }

    public SeoAnalyticsConnectorService(
            ObjectMapper objectMapper,
            SeoLeadFunnelService leadFunnelService,
            @Value("${seo.analytics.google-key-path:${SEO_GSC_GA4_KEY_PATH:}}") String googleKeyPath,
            @Value("${seo.analytics.bing-api-key:${SEO_BING_API_KEY:}}") String bingApiKey,
            @Value("${seo.analytics.ga4-property-id:${SEO_GA4_PROPERTY_ID:556477452}}") String ga4PropertyId,
            @Value("${seo.analytics.cache-ttl-minutes:${SEO_CACHE_TTL_MINUTES:45}}") long cacheTtlMinutes) {
        this.objectMapper = objectMapper;
        this.leadFunnelService = leadFunnelService;
        this.googleKeyPath = googleKeyPath == null ? "" : googleKeyPath.trim();
        this.bingApiKey = bingApiKey == null ? "" : bingApiKey.trim();
        this.ga4PropertyId = ga4PropertyId == null ? "" : ga4PropertyId.trim();
        this.cacheTtlSeconds = Math.max(60L, cacheTtlMinutes * 60L);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public boolean isGoogleConfigured() {
        return !googleKeyPath.isEmpty() && Files.isRegularFile(Path.of(googleKeyPath));
    }

    public boolean isGa4Configured() {
        return isGoogleConfigured() && !ga4PropertyId.isEmpty();
    }

    public boolean isBingConfigured() {
        return !bingApiKey.isEmpty();
    }

    public AnalyticsEnvelope<GscData> getGsc(SeoDomain domain, LocalDate start, LocalDate end, int limit) {
        String key = "gsc:" + domain + ":" + start + ":" + end + ":" + limit;
        CacheEntry<AnalyticsEnvelope<GscData>> hit = getCached(key);
        if (hit != null) {
            return withCacheHit(hit.value(), true);
        }

        List<String> warnings = new ArrayList<>();
        if (domain.getGscProperty() == null) {
            warnings.add("Google Search Console property is not authorized for " + domain + ".");
            var env = new AnalyticsEnvelope<GscData>(
                    domain, start.toString(), end.toString(), TIME_ZONE, Instant.now(), false,
                    Map.of("gsc", SourceStatus.NOT_AUTHORIZED), warnings, null);
            putCached(key, env);
            return env;
        }
        if (!isGoogleConfigured()) {
            warnings.add("Google Search Console server-side credentials are not configured on this environment.");
            var env = new AnalyticsEnvelope<GscData>(
                    domain, start.toString(), end.toString(), TIME_ZONE, Instant.now(), false,
                    Map.of("gsc", SourceStatus.UNAVAILABLE), warnings, null);
            putCached(key, env);
            return env;
        }

        try {
            String token = getGoogleAccessToken();
            String siteEncoded = URLEncoder.encode(domain.getGscProperty(), StandardCharsets.UTF_8);
            String url = "https://www.googleapis.com/webmasters/v3/sites/" + siteEncoded + "/searchAnalytics/query";

            JsonNode overallTotals = postJson(url, token, buildGscBody(start, end, List.of(), 1, null));
            JsonNode queries = postJson(url, token, buildGscBody(start, end, List.of("query"), limit, null));
            JsonNode pages = postJson(url, token, buildGscBody(start, end, List.of("page"), limit, null));
            JsonNode countries = postJson(url, token, buildGscBody(start, end, List.of("country"), Math.min(limit, 25), null));
            JsonNode devices = postJson(url, token, buildGscBody(start, end, List.of("device"), 5, null));

            GscSummary totals = parseGscSummary(overallTotals);
            List<GscGenAiPageRow> genAiPages = List.of();
            String genAiNote = "Official generativeAi scope (AI Overviews / AI Mode; query and position omitted by Google API).";
            SourceStatus status = SourceStatus.OK;
            try {
                // Google generativeAi scope omits query and position dimensions.
                JsonNode genAi = postJson(url, token, buildGscBody(start, end, List.of("page"), limit, "generativeAi"));
                genAiPages = parseGscGenAiPages(genAi);
            } catch (Exception ex) {
                status = SourceStatus.PARTIAL;
                warnings.add("GSC generativeAi scope unavailable for this request.");
            }

            gscLastSuccess = Instant.now();
            gscLastErrorCode = null;
            GscData data = new GscData(
                    totals,
                    parseGscRows(queries),
                    parseGscRows(pages),
                    parseGscRows(countries),
                    parseGscRows(devices),
                    genAiPages,
                    genAiNote
            );
            var env = new AnalyticsEnvelope<>(
                    domain, start.toString(), end.toString(), TIME_ZONE, Instant.now(), false,
                    Map.of("gsc", status), warnings, data);
            putCached(key, env);
            return env;
        } catch (Exception ex) {
            gscLastErrorCode = sanitizeErrorCode(ex);
            log.warn("[SeoAnalytics] GSC request failed: {}", gscLastErrorCode);
            warnings.add("Google Search Console request failed (" + gscLastErrorCode + ").");
            return new AnalyticsEnvelope<>(
                    domain, start.toString(), end.toString(), TIME_ZONE, Instant.now(), false,
                    Map.of("gsc", SourceStatus.ERROR), warnings, null);
        }
    }

    public AnalyticsEnvelope<BingData> getBing(SeoDomain domain, LocalDate start, LocalDate end, int limit) {
        String key = "bing:" + domain + ":" + start + ":" + end + ":" + limit;
        CacheEntry<AnalyticsEnvelope<BingData>> hit = getCached(key);
        if (hit != null) {
            return withCacheHit(hit.value(), true);
        }

        List<String> warnings = new ArrayList<>();
        if (domain.getBingSiteUrl() == null) {
            warnings.add("Bing Webmaster Tools site is not authorized for " + domain + ".");
            var env = new AnalyticsEnvelope<BingData>(
                    domain, start.toString(), end.toString(), TIME_ZONE, Instant.now(), false,
                    Map.of("bing", SourceStatus.NOT_AUTHORIZED), warnings, null);
            putCached(key, env);
            return env;
        }
        if (!isBingConfigured()) {
            warnings.add("Bing Webmaster API key is not configured on this environment.");
            var env = new AnalyticsEnvelope<BingData>(
                    domain, start.toString(), end.toString(), TIME_ZONE, Instant.now(), false,
                    Map.of("bing", SourceStatus.UNAVAILABLE), warnings, null);
            putCached(key, env);
            return env;
        }

        try {
            String siteEncoded = URLEncoder.encode(domain.getBingSiteUrl(), StandardCharsets.UTF_8);
            String keyEncoded = URLEncoder.encode(bingApiKey, StandardCharsets.UTF_8);
            String qUrl = "https://ssl.bing.com/webmaster/api.svc/json/GetQueryStats?siteUrl=" + siteEncoded + "&apikey=" + keyEncoded;
            String fUrl = "https://ssl.bing.com/webmaster/api.svc/json/GetFeeds?siteUrl=" + siteEncoded + "&apikey=" + keyEncoded;
            String cUrl = "https://ssl.bing.com/webmaster/api.svc/json/GetCrawlIssues?siteUrl=" + siteEncoded + "&apikey=" + keyEncoded;

            JsonNode qNode = getJson(qUrl);
            JsonNode fNode = getJson(fUrl);
            JsonNode cNode = getJson(cUrl);

            Map<String, long[]> agg = new LinkedHashMap<>();
            long totalClicks = 0L;
            long totalImpr = 0L;
            for (JsonNode row : qNode.path("d")) {
                LocalDate rowDate = parseBingDate(row.path("Date").asText(""));
                if (rowDate != null && (rowDate.isBefore(start) || rowDate.isAfter(end))) {
                    continue;
                }
                String query = row.path("Query").asText("");
                long clicks = row.path("Clicks").asLong(0);
                long impr = row.path("Impressions").asLong(0);
                totalClicks += clicks;
                totalImpr += impr;
                long[] acc = agg.computeIfAbsent(query, k -> new long[2]);
                acc[0] += clicks;
                acc[1] += impr;
            }

            List<BingQueryRow> topQueries = agg.entrySet().stream()
                    .sorted((a, b) -> Long.compare(b.getValue()[1], a.getValue()[1]))
                    .limit(limit)
                    .map(e -> new BingQueryRow(e.getKey(), e.getValue()[0], e.getValue()[1], null))
                    .toList();

            List<BingSitemapRow> sitemaps = new ArrayList<>();
            for (JsonNode f : fNode.path("d")) {
                sitemaps.add(new BingSitemapRow(
                        f.path("Url").asText(""),
                        f.path("Status").asText("Unknown"),
                        f.path("UrlCount").asInt(0)
                ));
            }
            int crawlIssuesCount = cNode.path("d").isArray() ? cNode.path("d").size() : 0;

            bingLastSuccess = Instant.now();
            bingLastErrorCode = null;
            BingData data = new BingData(new BingSummary(totalClicks, totalImpr), topQueries, sitemaps, crawlIssuesCount);
            warnings.add("Bing does not expose a public AI-search API; AI rankings are unavailable.");
            var env = new AnalyticsEnvelope<>(
                    domain, start.toString(), end.toString(), TIME_ZONE, Instant.now(), false,
                    Map.of("bing", SourceStatus.OK), warnings, data);
            putCached(key, env);
            return env;
        } catch (Exception ex) {
            bingLastErrorCode = sanitizeErrorCode(ex);
            log.warn("[SeoAnalytics] Bing request failed: {}", bingLastErrorCode);
            warnings.add("Bing Webmaster request failed (" + bingLastErrorCode + ").");
            return new AnalyticsEnvelope<>(
                    domain, start.toString(), end.toString(), TIME_ZONE, Instant.now(), false,
                    Map.of("bing", SourceStatus.ERROR), warnings, null);
        }
    }

    public AnalyticsEnvelope<Ga4Data> getGa4(SeoDomain domain, LocalDate start, LocalDate end, int limit) {
        String key = "ga4:" + domain + ":" + start + ":" + end + ":" + limit;
        CacheEntry<AnalyticsEnvelope<Ga4Data>> hit = getCached(key);
        if (hit != null) {
            return withCacheHit(hit.value(), true);
        }

        List<String> warnings = new ArrayList<>();
        warnings.add("GA4 hostname filters are event-level; cross-host sessions are not guaranteed disjoint.");
        warnings.add("Rows across device/source breakdowns are non-additive; do not sum them.");
        if (!isGa4Configured()) {
            warnings.add("GA4 server-side credentials are not configured on this environment.");
            var env = new AnalyticsEnvelope<Ga4Data>(
                    domain, start.toString(), end.toString(), TIME_ZONE, Instant.now(), false,
                    Map.of("ga4", SourceStatus.UNAVAILABLE), warnings, null);
            putCached(key, env);
            return env;
        }

        try {
            String token = getGoogleAccessToken();
            String url = "https://analyticsdata.googleapis.com/v1beta/properties/" + ga4PropertyId + ":runReport";
            Map<String, Object> hostFilter = ga4HostFilter(domain);

            JsonNode totNode = postJson(url, token, buildGa4Body(start, end, List.of(),
                    List.of("sessions", "engagedSessions", "activeUsers", "engagementRate", "eventCount"), hostFilter, 1));
            JsonNode smNode = postJson(url, token, buildGa4Body(start, end, List.of("sessionSourceMedium"),
                    List.of("sessions", "activeUsers", "engagementRate", "eventCount"), hostFilter, Math.min(limit, 25)));
            JsonNode devNode = postJson(url, token, buildGa4Body(start, end, List.of("deviceCategory"),
                    List.of("sessions", "activeUsers", "engagementRate", "eventCount"), hostFilter, 10));
            JsonNode evNode = postJson(url, token, buildGa4Body(start, end, List.of("eventName"),
                    List.of("eventCount", "sessions"), hostFilter, Math.min(limit, 25)));

            List<Ga4BreakdownRow> smRows = parseGa4Breakdown(smNode);
            List<Ga4BreakdownRow> aiReferrals = smRows.stream()
                    .filter(r -> AI_REFERRAL_PATTERN.matcher(r.dimension()).find())
                    .toList();

            ga4LastSuccess = Instant.now();
            ga4LastErrorCode = null;
            Ga4Data data = new Ga4Data(
                    parseGa4Totals(totNode),
                    smRows,
                    parseGa4Breakdown(devNode),
                    aiReferrals,
                    parseGa4Events(evNode),
                    List.of()
            );
            var env = new AnalyticsEnvelope<>(
                    domain, start.toString(), end.toString(), TIME_ZONE, Instant.now(), false,
                    Map.of("ga4", SourceStatus.OK), warnings, data);
            putCached(key, env);
            return env;
        } catch (Exception ex) {
            ga4LastErrorCode = sanitizeErrorCode(ex);
            log.warn("[SeoAnalytics] GA4 request failed: {}", ga4LastErrorCode);
            warnings.add("GA4 Data API request failed (" + ga4LastErrorCode + ").");
            return new AnalyticsEnvelope<>(
                    domain, start.toString(), end.toString(), TIME_ZONE, Instant.now(), false,
                    Map.of("ga4", SourceStatus.ERROR), warnings, null);
        }
    }

    public AnalyticsEnvelope<LeadsData> getLeads(SeoDomain domain, LocalDate start, LocalDate end) {
        String key = "leads:" + domain + ":" + start + ":" + end;
        CacheEntry<AnalyticsEnvelope<LeadsData>> hit = getCached(key);
        if (hit != null) {
            return withCacheHit(hit.value(), true);
        }

        List<String> warnings = new ArrayList<>();
        warnings.add("No GA4-to-CRM join key exists; outbound contact clicks and CRM totals are reported separately.");
        warnings.add("Legacy and new contact events cut over on " + EVENT_CUTOVER_DATE + "; do not sum blindly.");

        CrmAggregateTotals crmTotals = leadFunnelService.getDateBoundedCrmTotals(start, end);
        Map<String, SourceStatus> statuses = new LinkedHashMap<>();
        statuses.put("crm", SourceStatus.OK);

        Map<String, Ga4EventCount> newEvents = null;
        Map<String, Ga4EventCount> legacyEvents = null;

        if (!isGa4Configured()) {
            statuses.put("ga4", SourceStatus.UNAVAILABLE);
            warnings.add("GA4 contact-intent events unavailable because server-side credentials are not configured.");
        } else {
            try {
                String token = getGoogleAccessToken();
                String url = "https://analyticsdata.googleapis.com/v1beta/properties/" + ga4PropertyId + ":runReport";
                List<String> allEvents = new ArrayList<>();
                allEvents.addAll(NEW_LEAD_EVENTS);
                allEvents.addAll(LEGACY_LEAD_EVENTS);

                Map<String, Object> filter = Map.of("andGroup", Map.of("expressions", List.of(
                        ga4HostFilter(domain),
                        Map.of("filter", Map.of(
                                "fieldName", "eventName",
                                "inListFilter", Map.of("values", allEvents)
                        ))
                )));

                JsonNode node = postJson(url, token, buildGa4Body(start, end,
                        List.of("eventName"), List.of("eventCount", "sessions"), filter, 50));
                Map<String, Ga4EventCount> byName = new HashMap<>();
                for (Ga4EventCount ec : parseGa4Events(node)) {
                    byName.put(ec.eventName(), ec);
                }
                newEvents = new LinkedHashMap<>();
                for (String n : NEW_LEAD_EVENTS) {
                    newEvents.put(n, byName.getOrDefault(n, new Ga4EventCount(n, 0, 0)));
                }
                legacyEvents = new LinkedHashMap<>();
                for (String l : LEGACY_LEAD_EVENTS) {
                    legacyEvents.put(l, byName.getOrDefault(l, new Ga4EventCount(l, 0, 0)));
                }
                statuses.put("ga4", SourceStatus.OK);
                ga4LastSuccess = Instant.now();
                ga4LastErrorCode = null;
            } catch (Exception ex) {
                ga4LastErrorCode = sanitizeErrorCode(ex);
                log.warn("[SeoAnalytics] GA4 leads query failed: {}", ga4LastErrorCode);
                statuses.put("ga4", SourceStatus.ERROR);
                warnings.add("GA4 contact-intent query failed (" + ga4LastErrorCode + ").");
            }
        }

        LeadsData data = new LeadsData(EVENT_CUTOVER_DATE, newEvents, legacyEvents, crmTotals, "NOT_AVAILABLE");
        var env = new AnalyticsEnvelope<>(
                domain, start.toString(), end.toString(), TIME_ZONE, Instant.now(), false,
                statuses, warnings, data);
        putCached(key, env);
        return env;
    }

    public AnalyticsEnvelope<OverviewData> getOverview(SeoDomain domain, LocalDate start, LocalDate end) {
        var ga4 = getGa4(domain, start, end, 25);
        var gsc = getGsc(domain, start, end, 10);
        var bing = getBing(domain, start, end, 10);
        var leads = getLeads(domain, start, end);

        Map<String, SourceStatus> statuses = new LinkedHashMap<>();
        statuses.putAll(ga4.sourceStatus());
        statuses.putAll(gsc.sourceStatus());
        statuses.putAll(bing.sourceStatus());
        statuses.put("crm", leads.sourceStatus().getOrDefault("crm", SourceStatus.UNAVAILABLE));

        List<String> warnings = new ArrayList<>();
        warnings.addAll(ga4.warnings());
        warnings.addAll(gsc.warnings());
        warnings.addAll(bing.warnings());
        warnings.add("Google Ads cost and ROI are unavailable (no Ads account linked).");

        long genAiClicks = 0L;
        long genAiImpr = 0L;
        if (gsc.data() != null && gsc.data().generativeAiPages() != null) {
            for (GscGenAiPageRow p : gsc.data().generativeAiPages()) {
                genAiClicks += p.clicks();
                genAiImpr += p.impressions();
            }
        }

        long contactIntent = 0L;
        if (leads.data() != null && leads.data().newEvents() != null) {
            contactIntent += leads.data().newEvents().getOrDefault("lead_whatsapp_click", new Ga4EventCount("lead_whatsapp_click", 0, 0)).eventCount();
            contactIntent += leads.data().newEvents().getOrDefault("lead_call_click", new Ga4EventCount("lead_call_click", 0, 0)).eventCount();
        }

        OverviewData data = new OverviewData(
                ga4.data() != null ? ga4.data().totals() : null,
                gsc.data() != null ? gsc.data().totals() : null,
                bing.data() != null ? bing.data().totals() : null,
                contactIntent,
                leads.data() != null ? leads.data().crmTotals() : null,
                genAiClicks,
                genAiImpr
        );
        return new AnalyticsEnvelope<>(
                domain, start.toString(), end.toString(), TIME_ZONE, Instant.now(),
                ga4.cacheHit() && gsc.cacheHit() && bing.cacheHit(),
                statuses, warnings.stream().distinct().toList(), data);
    }

    public AnalyticsEnvelope<HealthData> getHealth() {
        List<ProviderHealth> providers = List.of(
                new ProviderHealth("gsc", isGoogleConfigured(),
                        isGoogleConfigured() ? (gscLastErrorCode == null ? SourceStatus.OK : SourceStatus.ERROR) : SourceStatus.UNAVAILABLE,
                        gscLastSuccess, gscLastErrorCode, cacheTtlSeconds),
                new ProviderHealth("bing", isBingConfigured(),
                        isBingConfigured() ? (bingLastErrorCode == null ? SourceStatus.OK : SourceStatus.ERROR) : SourceStatus.UNAVAILABLE,
                        bingLastSuccess, bingLastErrorCode, cacheTtlSeconds),
                new ProviderHealth("ga4", isGa4Configured(),
                        isGa4Configured() ? (ga4LastErrorCode == null ? SourceStatus.OK : SourceStatus.ERROR) : SourceStatus.UNAVAILABLE,
                        ga4LastSuccess, ga4LastErrorCode, cacheTtlSeconds),
                new ProviderHealth("crm", true, SourceStatus.OK, Instant.now(), null, 0L)
        );
        long lastRef = lastRefreshEpochSeconds.get();
        Instant nextAllowed = lastRef == 0L ? Instant.now() : Instant.ofEpochSecond(lastRef + REFRESH_COOLDOWN_SECONDS);
        HealthData data = new HealthData(providers, ga4PropertyId, false, cacheTtlSeconds, REFRESH_COOLDOWN_SECONDS, nextAllowed);
        return new AnalyticsEnvelope<>(
                SeoDomain.PRO_VALUER, LocalDate.now(ZONE_ID).minusDays(28).toString(), LocalDate.now(ZONE_ID).minusDays(1).toString(),
                TIME_ZONE, Instant.now(), false,
                Map.of("gsc", providers.get(0).status(), "bing", providers.get(1).status(), "ga4", providers.get(2).status(), "crm", SourceStatus.OK),
                List.of(), data);
    }

    /**
     * Clears cache if cooldown has elapsed. Returns null when rate-limited (caller emits 429).
     */
    public RefreshResponse refreshCache() {
        long nowSec = Instant.now().getEpochSecond();
        while (true) {
            long prev = lastRefreshEpochSeconds.get();
            if (prev != 0L && (nowSec - prev) < REFRESH_COOLDOWN_SECONDS) {
                return null;
            }
            if (lastRefreshEpochSeconds.compareAndSet(prev, nowSec)) {
                cache.clear();
                Instant refreshed = Instant.ofEpochSecond(nowSec);
                Instant nextAllowed = Instant.ofEpochSecond(nowSec + REFRESH_COOLDOWN_SECONDS);
                Map<String, SourceStatus> statuses = Map.of(
                        "gsc", isGoogleConfigured() ? SourceStatus.OK : SourceStatus.UNAVAILABLE,
                        "bing", isBingConfigured() ? SourceStatus.OK : SourceStatus.UNAVAILABLE,
                        "ga4", isGa4Configured() ? SourceStatus.OK : SourceStatus.UNAVAILABLE,
                        "crm", SourceStatus.OK
                );
                return new RefreshResponse(refreshed, nextAllowed, statuses);
            }
        }
    }

    public long getSecondsUntilNextRefresh() {
        long prev = lastRefreshEpochSeconds.get();
        if (prev == 0L) return 0L;
        long remaining = (prev + REFRESH_COOLDOWN_SECONDS) - Instant.now().getEpochSecond();
        return Math.max(0L, remaining);
    }

    // ─── Protected HTTP seams (mockable in JUnit) ─────────────

    protected JsonNode postJson(String url, String bearerToken, Object body) throws Exception {
        String json = objectMapper.writeValueAsString(body);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + bearerToken)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("HTTP_" + resp.statusCode());
        }
        return objectMapper.readTree(resp.body());
    }

    protected JsonNode getJson(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("HTTP_" + resp.statusCode());
        }
        return objectMapper.readTree(resp.body());
    }

    protected synchronized String getGoogleAccessToken() throws Exception {
        if (cachedAccessToken != null && Instant.now().isBefore(accessTokenExpiry)) {
            return cachedAccessToken;
        }
        JsonNode creds = objectMapper.readTree(Files.readString(Path.of(googleKeyPath), StandardCharsets.UTF_8));
        String clientEmail = creds.path("client_email").asText();
        String privateKeyPem = creds.path("private_key").asText();
        String tokenUri = creds.path("token_uri").asText("https://oauth2.googleapis.com/token");

        long iat = Instant.now().getEpochSecond();
        long exp = iat + 3600L;
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        String header = b64.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String claims = b64.encodeToString(objectMapper.writeValueAsBytes(Map.of(
                "iss", clientEmail,
                "scope", GOOGLE_SCOPES,
                "aud", tokenUri,
                "iat", iat,
                "exp", exp
        )));
        String signingInput = header + "." + claims;

        String cleanPem = privateKeyPem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s+", "");
        byte[] keyBytes = Base64.getDecoder().decode(cleanPem);
        PrivateKey pk = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(keyBytes));
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(pk);
        sig.update(signingInput.getBytes(StandardCharsets.UTF_8));
        String jwt = signingInput + "." + b64.encodeToString(sig.sign());

        String form = "grant_type=" + URLEncoder.encode("urn:ietf:params:oauth:grant-type:jwt-bearer", StandardCharsets.UTF_8)
                + "&assertion=" + URLEncoder.encode(jwt, StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(tokenUri))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("OAUTH_HTTP_" + resp.statusCode());
        }
        JsonNode tokenNode = objectMapper.readTree(resp.body());
        cachedAccessToken = tokenNode.path("access_token").asText();
        accessTokenExpiry = Instant.now().plusSeconds(3000L);
        return cachedAccessToken;
    }

    // ─── Request builders & parsers ───────────────────────────

    private Map<String, Object> buildGscBody(LocalDate start, LocalDate end, List<String> dims, int limit, String scope) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("startDate", start.toString());
        body.put("endDate", end.toString());
        body.put("dimensions", dims);
        body.put("rowLimit", limit);
        body.put("type", "web");
        if (scope != null) {
            body.put("scope", scope);
        }
        return body;
    }

    private Map<String, Object> ga4HostFilter(SeoDomain domain) {
        return Map.of("filter", Map.of(
                "fieldName", "hostName",
                "stringFilter", Map.of("matchType", "FULL_REGEXP", "value", domain.getGa4HostRegex())
        ));
    }

    private Map<String, Object> buildGa4Body(LocalDate start, LocalDate end, List<String> dims,
                                             List<String> metrics, Map<String, Object> filter, int limit) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dateRanges", List.of(Map.of("startDate", start.toString(), "endDate", end.toString())));
        if (!dims.isEmpty()) {
            body.put("dimensions", dims.stream().map(d -> Map.of("name", d)).toList());
        }
        body.put("metrics", metrics.stream().map(m -> Map.of("name", m)).toList());
        if (filter != null) {
            body.put("dimensionFilter", filter);
        }
        body.put("limit", limit);
        return body;
    }

    private GscSummary parseGscSummary(JsonNode node) {
        JsonNode rows = node.path("rows");
        if (!rows.isArray() || rows.isEmpty()) {
            return new GscSummary(0, 0, 0.0, 0.0);
        }
        JsonNode r = rows.get(0);
        return new GscSummary(r.path("clicks").asLong(0), r.path("impressions").asLong(0),
                r.path("ctr").asDouble(0.0), r.path("position").asDouble(0.0));
    }

    private List<GscRow> parseGscRows(JsonNode node) {
        List<GscRow> out = new ArrayList<>();
        for (JsonNode r : node.path("rows")) {
            out.add(new GscRow(
                    r.path("keys").isArray() && !r.path("keys").isEmpty() ? r.path("keys").get(0).asText("") : "",
                    r.path("clicks").asLong(0),
                    r.path("impressions").asLong(0),
                    r.path("ctr").asDouble(0.0),
                    r.has("position") ? r.path("position").asDouble() : null
            ));
        }
        return out;
    }

    private List<GscGenAiPageRow> parseGscGenAiPages(JsonNode node) {
        List<GscGenAiPageRow> out = new ArrayList<>();
        for (JsonNode r : node.path("rows")) {
            out.add(new GscGenAiPageRow(
                    r.path("keys").isArray() && !r.path("keys").isEmpty() ? r.path("keys").get(0).asText("") : "",
                    r.path("clicks").asLong(0),
                    r.path("impressions").asLong(0),
                    r.path("ctr").asDouble(0.0)
            ));
        }
        return out;
    }

    private Ga4Totals parseGa4Totals(JsonNode node) {
        JsonNode rows = node.path("rows");
        if (!rows.isArray() || rows.isEmpty()) {
            return new Ga4Totals(0, 0, 0, 0.0, 0);
        }
        JsonNode mv = rows.get(0).path("metricValues");
        return new Ga4Totals(
                mv.path(0).path("value").asLong(0),
                mv.path(1).path("value").asLong(0),
                mv.path(2).path("value").asLong(0),
                mv.path(3).path("value").asDouble(0.0),
                mv.path(4).path("value").asLong(0)
        );
    }

    private List<Ga4BreakdownRow> parseGa4Breakdown(JsonNode node) {
        List<Ga4BreakdownRow> out = new ArrayList<>();
        for (JsonNode r : node.path("rows")) {
            JsonNode dv = r.path("dimensionValues");
            JsonNode mv = r.path("metricValues");
            out.add(new Ga4BreakdownRow(
                    dv.path(0).path("value").asText(""),
                    mv.path(0).path("value").asLong(0),
                    mv.path(1).path("value").asLong(0),
                    mv.path(2).path("value").asDouble(0.0),
                    mv.path(3).path("value").asLong(0)
            ));
        }
        return out;
    }

    private List<Ga4EventCount> parseGa4Events(JsonNode node) {
        List<Ga4EventCount> out = new ArrayList<>();
        for (JsonNode r : node.path("rows")) {
            JsonNode dv = r.path("dimensionValues");
            JsonNode mv = r.path("metricValues");
            out.add(new Ga4EventCount(
                    dv.path(0).path("value").asText(""),
                    mv.path(0).path("value").asLong(0),
                    mv.path(1).path("value").asLong(0)
            ));
        }
        return out;
    }

    private LocalDate parseBingDate(String raw) {
        if (raw == null || !raw.startsWith("/Date(")) {
            return null;
        }
        int end = raw.indexOf(')');
        if (end < 0) return null;
        String num = raw.substring(6, end).split("[+-]")[0];
        return Instant.ofEpochMilli(Long.parseLong(num)).atZone(ZONE_ID).toLocalDate();
    }

    private String sanitizeErrorCode(Exception ex) {
        String msg = ex.getMessage();
        if (msg != null && msg.matches("(HTTP|OAUTH_HTTP)_\\d{3}")) {
            return msg;
        }
        return ex.getClass().getSimpleName();
    }

    @SuppressWarnings("unchecked")
    private <T> CacheEntry<T> getCached(String key) {
        CacheEntry<?> entry = cache.get(key);
        if (entry != null && entry.isValid()) {
            return (CacheEntry<T>) entry;
        }
        cache.remove(key);
        return null;
    }

    private <T> void putCached(String key, T value) {
        Instant now = Instant.now();
        cache.put(key, new CacheEntry<>(value, now, now.plusSeconds(cacheTtlSeconds)));
    }

    private <T> AnalyticsEnvelope<T> withCacheHit(AnalyticsEnvelope<T> e, boolean hit) {
        return new AnalyticsEnvelope<>(e.domain(), e.startDate(), e.endDate(), e.timeZone(),
                e.lastSyncedAt(), hit, e.sourceStatus(), e.warnings(), e.data());
    }
}

