package com.example.helpdesk.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.example.helpdesk.model.Priority;
import com.example.helpdesk.model.TicketStatus;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;

class TicketCacheInvalidatorTest {

    @Test
    void evictsCountersAffectedByTicketChangesAndPreservesUnrelatedCounts() {
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("ticketCounts", "dashboardCounters");
        Cache ticketCounts = cacheManager.getCache("ticketCounts");
        Cache dashboardCounters = cacheManager.getCache("dashboardCounters");
        ticketCounts.put("OPEN", 5L);
        ticketCounts.put("IN_PROGRESS", 3L);
        ticketCounts.put("CLOSED", 1L);
        dashboardCounters.put("overdue", 2L);
        dashboardCounters.put("highPriority", 4L);
        dashboardCounters.put("unassigned", 6L);
        dashboardCounters.put("assigned:101", 1L);
        dashboardCounters.put("assigned:202", 2L);

        TicketCacheInvalidator invalidator = new TicketCacheInvalidator(cacheManager);
        invalidator.ticketChanged(
                TicketStatus.OPEN, TicketStatus.IN_PROGRESS, Priority.MEDIUM, Priority.HIGH, 101L, 202L);

        assertNull(ticketCounts.get("OPEN"));
        assertNull(ticketCounts.get("IN_PROGRESS"));
        assertEquals(1L, ticketCounts.get("CLOSED", Long.class));
        assertNull(dashboardCounters.get("overdue"));
        assertNull(dashboardCounters.get("highPriority"));
        assertNull(dashboardCounters.get("unassigned"));
        assertNull(dashboardCounters.get("assigned:101"));
        assertNull(dashboardCounters.get("assigned:202"));
    }

    @Test
    void evictsCreationCountersWithoutClearingOtherStatuses() {
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("ticketCounts", "dashboardCounters");
        Cache ticketCounts = cacheManager.getCache("ticketCounts");
        Cache dashboardCounters = cacheManager.getCache("dashboardCounters");
        ticketCounts.put("OPEN", 5L);
        ticketCounts.put("CLOSED", 1L);
        dashboardCounters.put("unassigned", 6L);
        dashboardCounters.put("highPriority", 4L);

        new TicketCacheInvalidator(cacheManager).ticketCreated(Priority.HIGH);

        assertNull(ticketCounts.get("OPEN"));
        assertEquals(1L, ticketCounts.get("CLOSED", Long.class));
        assertNull(dashboardCounters.get("unassigned"));
        assertNull(dashboardCounters.get("highPriority"));
    }
}
