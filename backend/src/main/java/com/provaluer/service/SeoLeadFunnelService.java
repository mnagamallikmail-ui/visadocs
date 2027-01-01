package com.provaluer.service;

import com.provaluer.dto.SeoAnalyticsDtos.CrmAggregateTotals;
import com.provaluer.repository.OrderRepository;
import com.provaluer.repository.ValuationLeadRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

/**
 * Strictly read-only aggregate counts from existing CRM leads and orders.
 * Returns zero customer PII and performs zero joins to GA4 client sessions.
 */
@Service
public class SeoLeadFunnelService {

    private final ValuationLeadRepository valuationLeadRepository;
    private final OrderRepository orderRepository;

    public SeoLeadFunnelService(
            ValuationLeadRepository valuationLeadRepository,
            OrderRepository orderRepository) {
        this.valuationLeadRepository = valuationLeadRepository;
        this.orderRepository = orderRepository;
    }

    @Transactional(readOnly = true)
    public CrmAggregateTotals getDateBoundedCrmTotals(LocalDate startDate, LocalDate endDate) {
        LocalDateTime start = startDate.atStartOfDay();
        LocalDateTime end = endDate.atTime(LocalTime.MAX);
        long leadsCount = valuationLeadRepository.countByCreatedAtBetween(start, end);
        long ordersCount = orderRepository.countByIsDeletedFalseAndCreatedAtBetween(start, end);
        return new CrmAggregateTotals(leadsCount, ordersCount);
    }
}

