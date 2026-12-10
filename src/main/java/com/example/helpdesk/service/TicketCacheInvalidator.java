package com.example.helpdesk.service;

import com.example.helpdesk.model.Priority;
import com.example.helpdesk.model.TicketStatus;
import java.util.Objects;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public class TicketCacheInvalidator {

    private static final String TICKET_COUNTS = "ticketCounts";
    private static final String DASHBOARD_COUNTERS = "dashboardCounters";

    private final CacheManager cacheManager;

    public TicketCacheInvalidator(CacheManager cacheManager) {
        this.cacheManager = cacheManager;
    }

    public void ticketCreated(Priority priority) {
        invalidateAfterCommit(() -> {
            evict(TICKET_COUNTS, TicketStatus.OPEN.name());
            evict(DASHBOARD_COUNTERS, "unassigned");
            if (priority == Priority.HIGH) evict(DASHBOARD_COUNTERS, "highPriority");
        });
    }

    public void ticketChanged(
            TicketStatus oldStatus,
            TicketStatus newStatus,
            Priority oldPriority,
            Priority newPriority,
            Long oldTechnicianId,
            Long newTechnicianId) {
        boolean statusChanged = oldStatus != newStatus;
        boolean priorityChanged = oldPriority != newPriority;
        boolean highPriorityCountChanged =
                oldPriority != newPriority && (oldPriority == Priority.HIGH || newPriority == Priority.HIGH);
        boolean assignmentChanged = !Objects.equals(oldTechnicianId, newTechnicianId);
        if (!statusChanged && !priorityChanged && !assignmentChanged) return;

        invalidateAfterCommit(() -> {
            if (statusChanged) {
                evict(TICKET_COUNTS, oldStatus.name());
                evict(TICKET_COUNTS, newStatus.name());
            }
            if (statusChanged || priorityChanged) evict(DASHBOARD_COUNTERS, "overdue");
            if (highPriorityCountChanged) evict(DASHBOARD_COUNTERS, "highPriority");
            if (assignmentChanged) {
                evict(DASHBOARD_COUNTERS, "unassigned");
                evictAssigned(oldTechnicianId);
                evictAssigned(newTechnicianId);
            }
        });
    }

    private void invalidateAfterCommit(Runnable eviction) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    eviction.run();
                }
            });
            return;
        }
        eviction.run();
    }

    private void evictAssigned(Long technicianId) {
        if (technicianId != null) evict(DASHBOARD_COUNTERS, "assigned:" + technicianId);
    }

    private void evict(String cacheName, String key) {
        Cache cache = cacheManager.getCache(cacheName);
        if (cache != null) cache.evict(key);
    }
}
