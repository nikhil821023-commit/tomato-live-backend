package com.tomato.live.dispatch;

import com.tomato.live.orders.OrderStatus;
import com.tomato.live.orders.OrderStatusChangedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class DispatchOrderListener {

    private static final Logger log = LoggerFactory.getLogger(DispatchOrderListener.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final DispatchQueue queue;

    public DispatchOrderListener(NamedParameterJdbcTemplate jdbc, DispatchQueue queue) {
        this.jdbc = jdbc;
        this.queue = queue;
    }

    /**
     * Runs INSIDE the status-change transaction, so a rider's slot is freed atomically with the
     * order reaching DELIVERED or CANCELLED. Each order reaches a terminal state once (row-locked
     * state machine), so a slot is never released twice.
     */
    @EventListener
    public void onStatusChanged(OrderStatusChangedEvent e) {
        MapSqlParameterSource p = new MapSqlParameterSource("o", e.orderId());

        if (e.to() == OrderStatus.CANCELLED) {
            jdbc.update("UPDATE dispatch_offers SET status = 'CANCELLED', responded_at = clock_timestamp() "
                    + "WHERE order_id = :o AND status = 'PENDING'", p);
        }
        if (e.to() == OrderStatus.DELIVERED || e.to() == OrderStatus.CANCELLED) {
            jdbc.update("UPDATE users SET active_load = active_load - 1 "
                    + "WHERE active_load > 0 AND id = (SELECT rider_id FROM orders WHERE id = :o)", p);
        }
    }

    /** After the commit, so the worker can never look up an order that is not visible yet. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onReady(OrderStatusChangedEvent e) {
        if (e.to() != OrderStatus.READY) return;
        try {
            queue.enqueue(e.orderId());
        } catch (Exception ex) {
            // not fatal: the reconciler finds this order within a few seconds
            log.warn("Could not enqueue order {} now: {}", e.orderId(), ex.toString());
        }
    }
}