package com.provaluer.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.provaluer.dto.SeoAnalyticsDtos.*;
import com.provaluer.repository.OrderRepository;
import com.provaluer.repository.ValuationLeadRepository;
import com.provaluer.service.SeoAnalyticsConnectorService;
import com.provaluer.service.SeoLeadFunnelService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class SeoAnalyticsDashboardControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private SeoAnalyticsConnectorService connectorService;

    @Test
    void unauthenticatedRequestsReturn401() throws Exception {
        for (String path : List.of("overview", "gsc", "bing", "ga4", "leads", "health")) {
            mockMvc.perform(get("/api/v1/superadmin/seo-analytics/" + path))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(post("/api/v1/superadmin/seo-analytics/refresh"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void adminRoleIsForbidden() throws Exception {
        mockMvc.perform(get("/api/v1/superadmin/seo-analytics/overview")).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/superadmin/seo-analytics/refresh")).andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(roles = "PA")
    void paRoleIsForbidden() throws Exception {
        mockMvc.perform(get("/api/v1/superadmin/seo-analytics/leads")).andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(roles = "SPA")
    void spaRoleIsForbidden() throws Exception {
        mockMvc.perform(get("/api/v1/superadmin/seo-analytics/ga4")).andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(roles = "CLIENT")
    void clientRoleIsForbidden() throws Exception {
        mockMvc.perform(get("/api/v1/superadmin/seo-analytics/gsc")).andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(roles = "SUPER_ADMIN")
    void superAdminGets200AndValidatesBadParams() throws Exception {
        when(connectorService.getHealth()).thenReturn(new AnalyticsEnvelope<>(
                SeoDomain.PRO_VALUER, "2026-12-04", "2026-12-31", "Asia/Calcutta",
                Instant.now(), false, Map.of("gsc", SourceStatus.UNAVAILABLE, "bing", SourceStatus.UNAVAILABLE,
                "ga4", SourceStatus.UNAVAILABLE, "crm", SourceStatus.OK),
                List.of(),
                new HealthData(List.of(), "556477452", false, 2700L, 300L, Instant.now())
        ));

        mockMvc.perform(get("/api/v1/superadmin/seo-analytics/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceStatus.gsc").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.data.googleAdsLinked").value(false));

        mockMvc.perform(get("/api/v1/superadmin/seo-analytics/overview").param("domain", "EVIL_DOMAIN"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_DOMAIN"));

        mockMvc.perform(get("/api/v1/superadmin/seo-analytics/gsc")
                        .param("startDate", "2026-12-30").param("endDate", "2026-12-01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_DATE_RANGE"));
    }

    @Test
    @WithMockUser(roles = "SUPER_ADMIN")
    void refreshRateLimitReturns429WithRetryAfter() throws Exception {
        when(connectorService.refreshCache()).thenReturn(null);
        when(connectorService.getSecondsUntilNextRefresh()).thenReturn(120L);

        mockMvc.perform(post("/api/v1/superadmin/seo-analytics/refresh"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "120"))
                .andExpect(jsonPath("$.error").value("REFRESH_RATE_LIMITED"));
    }

    @Test
    void visadocsGscAndBingReturnNotAuthorizedNeverZero() {
        SeoLeadFunnelService leadService = mock(SeoLeadFunnelService.class);
        SeoAnalyticsConnectorService svc = new SeoAnalyticsConnectorService(
                new ObjectMapper(), leadService, "", "", "556477452", 45);

        LocalDate s = LocalDate.of(2026, 12, 1);
        LocalDate e = LocalDate.of(2026, 12, 31);

        var gsc = svc.getGsc(SeoDomain.VISADOCS, s, e, 25);
        assertEquals(SourceStatus.NOT_AUTHORIZED, gsc.sourceStatus().get("gsc"));
        assertNull(gsc.data());

        var bing = svc.getBing(SeoDomain.VISADOCS, s, e, 25);
        assertEquals(SourceStatus.NOT_AUTHORIZED, bing.sourceStatus().get("bing"));
        assertNull(bing.data());
    }

    @Test
    void dateBoundedCrmTotalsUseDateFilterAndExcludeDeletedOrders() {
        ValuationLeadRepository leadRepo = mock(ValuationLeadRepository.class);
        OrderRepository orderRepo = mock(OrderRepository.class);
        when(leadRepo.countByCreatedAtBetween(any(LocalDateTime.class), any(LocalDateTime.class))).thenReturn(12L);
        when(orderRepo.countByIsDeletedFalseAndCreatedAtBetween(any(LocalDateTime.class), any(LocalDateTime.class))).thenReturn(5L);

        SeoLeadFunnelService funnel = new SeoLeadFunnelService(leadRepo, orderRepo);
        CrmAggregateTotals totals = funnel.getDateBoundedCrmTotals(
                LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));

        assertEquals(12L, totals.leadsCount());
        assertEquals(5L, totals.ordersCount());
        verify(leadRepo).countByCreatedAtBetween(any(), any());
        verify(orderRepo).countByIsDeletedFalseAndCreatedAtBetween(any(), any());
        verify(leadRepo, never()).count();
        verify(orderRepo, never()).count();
    }
}

