package com.example.helpdesk.events;

import java.util.List;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class TicketCacheInvalidationListener {

    private static final List<String> CACHE_NAMES = List.of("ticketCounts", "dashboardCounters");

    private final CacheManager cacheManager;

    public TicketCacheInvalidationListener(CacheManager cacheManager) {
        this.cacheManager = cacheManager;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void invalidateTicketCounters(TicketEvent event) {
        for (String cacheName : CACHE_NAMES) {
            Cache cache = cacheManager.getCache(cacheName);
            if (cache != null) cache.clear();
        }
    }
}
