package com.provaluer.controller;

import com.provaluer.dto.SeoAnalyticsDtos.*;
import com.provaluer.service.SeoAnalyticsConnectorService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/**
 * Super Admin-only SEO, AI Search & Lead Analytics API.
 * Enforced at both SecurityConfig URL matcher and @PreAuthorize method level.
 */
@RestController
@RequestMapping("/api/v1/superadmin/seo-analytics")
@PreAuthorize("hasRole('SUPER_ADMIN')")
public class SeoAnalyticsDashboardController {

    private static final int MAX_SPAN_DAYS = 366;

    private final SeoAnalyticsConnectorService connectorService;

    public SeoAnalyticsDashboardController(SeoAnalyticsConnectorService connectorService) {
        this.connectorService = connectorService;
    }

    @GetMapping("/overview")
    public ResponseEntity<?> getOverview(
            @RequestParam(defaultValue = "PRO_VALUER") String domain,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {
        DateWindow w = resolveAndValidate(domain, startDate, endDate);
        if (w.error != null) return w.error;
        return ResponseEntity.ok(connectorService.getOverview(w.domain, w.start, w.end));
    }

    @GetMapping("/gsc")
    public ResponseEntity<?> getGsc(
            @RequestParam(defaultValue = "PRO_VALUER") String domain,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(defaultValue = "25") int limit) {
        DateWindow w = resolveAndValidate(domain, startDate, endDate);
        if (w.error != null) return w.error;
        return ResponseEntity.ok(connectorService.getGsc(w.domain, w.start, w.end, clampLimit(limit)));
    }

    @GetMapping("/bing")
    public ResponseEntity<?> getBing(
            @RequestParam(defaultValue = "PRO_VALUER") String domain,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(defaultValue = "25") int limit) {
        DateWindow w = resolveAndValidate(domain, startDate, endDate);
        if (w.error != null) return w.error;
        return ResponseEntity.ok(connectorService.getBing(w.domain, w.start, w.end, clampLimit(limit)));
    }

    @GetMapping("/ga4")
    public ResponseEntity<?> getGa4(
            @RequestParam(defaultValue = "PRO_VALUER") String domain,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(defaultValue = "25") int limit) {
        DateWindow w = resolveAndValidate(domain, startDate, endDate);
        if (w.error != null) return w.error;
        return ResponseEntity.ok(connectorService.getGa4(w.domain, w.start, w.end, clampLimit(limit)));
    }

    @GetMapping("/leads")
    public ResponseEntity<?> getLeads(
            @RequestParam(defaultValue = "PRO_VALUER") String domain,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {
        DateWindow w = resolveAndValidate(domain, startDate, endDate);
        if (w.error != null) return w.error;
        return ResponseEntity.ok(connectorService.getLeads(w.domain, w.start, w.end));
    }

    @GetMapping("/health")
    public ResponseEntity<AnalyticsEnvelope<HealthData>> getHealth() {
        return ResponseEntity.ok(connectorService.getHealth());
    }

    @PostMapping("/refresh")
    public ResponseEntity<?> refresh() {
        RefreshResponse refreshed = connectorService.refreshCache();
        if (refreshed == null) {
            long retryAfter = connectorService.getSecondsUntilNextRefresh();
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter))
                    .body(Map.of(
                            "error", "REFRESH_RATE_LIMITED",
                            "message", "Manual refresh is limited to once every 5 minutes.",
                            "retryAfterSeconds", retryAfter
                    ));
        }
        return ResponseEntity.ok(refreshed);
    }

    private int clampLimit(int limit) {
        if (limit < 1) return 1;
        return Math.min(limit, 100);
    }

    private record DateWindow(SeoDomain domain, LocalDate start, LocalDate end, ResponseEntity<?> error) {}

    private DateWindow resolveAndValidate(String domainRaw, LocalDate startDate, LocalDate endDate) {
        SeoDomain domain;
        try {
            domain = SeoDomain.valueOf(domainRaw.trim().toUpperCase());
        } catch (Exception ex) {
            return new DateWindow(null, null, null, ResponseEntity.badRequest()
                    .body(Map.of("error", "INVALID_DOMAIN", "message", "Allowed values: PRO_VALUER, VISADOCS")));
        }
        LocalDate today = LocalDate.now(SeoAnalyticsConnectorService.ZONE_ID);
        LocalDate end = endDate != null ? endDate : today.minusDays(1);
        LocalDate start = startDate != null ? startDate : end.minusDays(27);
        if (start.isAfter(end)) {
            return new DateWindow(null, null, null, ResponseEntity.badRequest()
                    .body(Map.of("error", "INVALID_DATE_RANGE", "message", "startDate must not be after endDate")));
        }
        if (end.isAfter(today)) {
            return new DateWindow(null, null, null, ResponseEntity.badRequest()
                    .body(Map.of("error", "FUTURE_END_DATE", "message", "endDate cannot be in the future")));
        }
        if (ChronoUnit.DAYS.between(start, end) > MAX_SPAN_DAYS) {
            return new DateWindow(null, null, null, ResponseEntity.badRequest()
                    .body(Map.of("error", "DATE_RANGE_TOO_LARGE", "message", "Maximum span is 366 days")));
        }
        return new DateWindow(domain, start, end, null);
    }
}

