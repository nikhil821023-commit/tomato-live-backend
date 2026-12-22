package com.tomato.live.location;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class OfflineRiderSweeper {

    private static final Logger log = LoggerFactory.getLogger(OfflineRiderSweeper.class);

    private final RiderLocationStore store;

    public OfflineRiderSweeper(RiderLocationStore store) {
        this.store = store;
    }

    @Scheduled(fixedDelay = 10_000)
    public void sweep() {
        try {
            int removed = store.removeOffline();
            if (removed > 0) {
                log.info("Marked {} silent rider(s) offline", removed);
            }
        } catch (Exception e) {
            log.warn("Offline sweep failed: {}", e.getMessage());
        }
    }
}