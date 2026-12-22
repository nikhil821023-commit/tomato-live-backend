package com.tomato.live.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.EmptySqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

@Component
public class DispatchMaintenance {

    private static final Logger log = LoggerFactory.getLogger(DispatchMaintenance.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final DispatchQueue queue;

    public DispatchMaintenance(NamedParameterJdbcTemplate jdbc, DispatchQueue queue) {
        this.jdbc = jdbc;
        this.queue = queue;
    }

    /** Offers that nobody accepted within 30 seconds: expire them and send the order to the next rider. */
    @Scheduled(fixedDelay = 1000)
    public void expireOffers() {
        try {
            List<UUID> orders = jdbc.query(
                    "UPDATE dispatch_offers SET status = 'EXPIRED', responded_at = clock_timestamp() "
                            + "WHERE status = 'PENDING' AND expires_at <= clock_timestamp() RETURNING order_id",
                    EmptySqlParameterSource.INSTANCE,
                    (rs, i) -> rs.getObject(1, UUID.class));
            orders.forEach(queue::enqueue);
        } catch (Exception e) {
            log.warn("Offer expiry sweep failed: {}", e.toString());
        }
    }

    /**
     * The safety net. Any READY order with no rider and no live offer gets queued again:
     * covers a lost queue push, a crashed worker, "no rider nearby yet" and riders who just came online.
     */
    @Scheduled(fixedDelayString = "${app.dispatch.reconcile-interval-ms:3000}")
    public void reconcile() {
        try {
            List<UUID> stuck = jdbc.query(
                    "SELECT o.id FROM orders o WHERE o.status = 'READY' AND o.rider_id IS NULL "
                            + "AND NOT EXISTS (SELECT 1 FROM dispatch_offers p WHERE p.order_id = o.id "
                            + "  AND p.status = 'PENDING' AND p.expires_at > clock_timestamp()) "
                            + "ORDER BY o.updated_at LIMIT 500",
                    EmptySqlParameterSource.INSTANCE,
                    (rs, i) -> rs.getObject(1, UUID.class));
            stuck.forEach(queue::enqueueIfAbsent);
        } catch (Exception e) {
            log.warn("Dispatch reconcile failed: {}", e.toString());
        }
    }
}