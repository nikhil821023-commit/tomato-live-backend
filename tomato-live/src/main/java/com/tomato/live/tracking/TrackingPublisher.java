package com.tomato.live.tracking;

import com.tomato.live.dispatch.DispatchEvents.OrderAssigned;
import com.tomato.live.location.RiderLocationUpdatedEvent;
import com.tomato.live.orders.OrderStatusChangedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class TrackingPublisher {

    public static final String LOCATION_CHANNEL = "tracking:location";
    public static final String ORDER_CHANNEL = "tracking:order";

    private static final Logger log = LoggerFactory.getLogger(TrackingPublisher.class);

    private final StringRedisTemplate redis;

    public TrackingPublisher(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @EventListener
    public void onLocation(RiderLocationUpdatedEvent e) {
        publish(LOCATION_CHANNEL,
                e.riderId() + "," + e.lat() + "," + e.lng() + "," + e.at().toEpochMilli());
    }

    /** After commit, so a subscriber that reloads the order always sees the new state. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onStatus(OrderStatusChangedEvent e) {
        publish(ORDER_CHANNEL, e.orderId().toString());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onAssigned(OrderAssigned e) {
        publish(ORDER_CHANNEL, e.orderId().toString());
    }

    private void publish(String channel, String payload) {
        try {
            redis.convertAndSend(channel, payload);
        } catch (Exception ex) {
            // Tracking is best effort: it must never fail a ping or a status change
            log.warn("Could not publish to {}: {}", channel, ex.toString());
        }
    }
}