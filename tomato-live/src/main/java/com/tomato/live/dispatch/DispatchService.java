package com.tomato.live.dispatch;

import com.tomato.live.dispatch.DispatchEvents.OfferCreated;
import com.tomato.live.location.RiderLocationStore;
import com.tomato.live.location.RiderLocationStore.NearbyRider;
import com.tomato.live.orders.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    public enum Outcome {NOT_APPLICABLE, WAITING, OFFERED, NO_RIDER}

    private record Target(OrderStatus status, UUID riderId, Double lat, Double lng) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final RiderLocationStore locations;
    private final ApplicationEventPublisher publisher;
    private final double radiusKm;
    private final int offerTtlSeconds;
    private final int candidateLimit;

    public DispatchService(NamedParameterJdbcTemplate jdbc, RiderLocationStore locations,
                           ApplicationEventPublisher publisher,
                           @Value("${app.dispatch.radius-km}") double radiusKm,
                           @Value("${app.dispatch.offer-ttl-seconds}") int offerTtlSeconds,
                           @Value("${app.dispatch.candidate-limit:25}") int candidateLimit) {
        this.jdbc = jdbc;
        this.locations = locations;
        this.publisher = publisher;
        this.radiusKm = radiusKm;
        this.offerTtlSeconds = offerTtlSeconds;
        this.candidateLimit = candidateLimit;
    }

    /**
     * Safe to call any number of times, from any number of workers, for the same order.
     * The order row lock serialises everyone who touches this order.
     */
    @Transactional
    public Outcome dispatch(UUID orderId) {
        Target order = lockOrder(orderId);
        if (order == null || order.status() != OrderStatus.READY || order.riderId() != null) {
            return Outcome.NOT_APPLICABLE;            // already assigned, cancelled or moved on
        }

        // Retire an offer whose 30 seconds are up (the sweeper may not have reached it yet)
        MapSqlParameterSource byOrder = new MapSqlParameterSource("o", orderId);
        jdbc.update("UPDATE dispatch_offers SET status = 'EXPIRED', responded_at = clock_timestamp() "
                + "WHERE order_id = :o AND status = 'PENDING' AND expires_at <= clock_timestamp()", byOrder);

        Integer live = jdbc.queryForObject(
                "SELECT count(*) FROM dispatch_offers WHERE order_id = :o AND status = 'PENDING'",
                byOrder, Integer.class);
        if (live != null && live > 0) {
            return Outcome.WAITING;                   // someone is already deciding
        }

        if (order.lat() == null || order.lng() == null) {
            log.warn("Order {} has no pickup or delivery coordinates; cannot dispatch", orderId);
            return Outcome.NO_RIDER;
        }

        // Nearest online riders from Redis, then filter by capacity in the database
        List<NearbyRider> nearby = locations.findNearby(order.lat(), order.lng(), radiusKm, candidateLimit);
        if (nearby.isEmpty()) {
            return Outcome.NO_RIDER;
        }
        List<UUID> ids = nearby.stream().map(NearbyRider::riderId).toList();

        // Serialise everyone competing for these riders, in a fixed order, BEFORE checking capacity.
        // Without this, parallel workers all see the same free slot and over-offer one rider.
        lockRiders(ids);
        UUID chosen = firstEligible(nearby, eligible(ids, orderId, true));
        if (chosen == null) {
            // everyone nearby already had a turn: start another round
            chosen = firstEligible(nearby, eligible(ids, orderId, false));
        }
        if (chosen == null) {
            return Outcome.NO_RIDER;
        }

        UUID offerId = UUID.randomUUID();
        // Cannot violate the one-pending-offer index: we hold the order lock. The index is a safety net.
        List<OffsetDateTime> expires = jdbc.query(
                "INSERT INTO dispatch_offers (id, order_id, rider_id, status, expires_at) "
                        + "VALUES (:id, :o, :r, 'PENDING', clock_timestamp() + (:ttl * interval '1 second')) "
                        + "RETURNING expires_at",
                new MapSqlParameterSource().addValue("id", offerId).addValue("o", orderId)
                        .addValue("r", chosen).addValue("ttl", offerTtlSeconds),
                (rs, i) -> rs.getObject(1, OffsetDateTime.class));

        publisher.publishEvent(new OfferCreated(offerId, orderId, chosen, expires.get(0).toInstant()));
        return Outcome.OFFERED;
    }

    // --------------------------------------------------------------- helpers

    private Target lockOrder(UUID orderId) {
        List<Target> rows = jdbc.query(
                "SELECT o.status, o.rider_id, "
                        + " CASE WHEN r.lat IS NOT NULL AND r.lng IS NOT NULL THEN r.lat ELSE o.delivery_lat END AS lat, "
                        + " CASE WHEN r.lat IS NOT NULL AND r.lng IS NOT NULL THEN r.lng ELSE o.delivery_lng END AS lng "
                        + "FROM orders o JOIN users r ON r.id = o.restaurant_id "
                        + "WHERE o.id = :o FOR UPDATE OF o",
                new MapSqlParameterSource("o", orderId),
                (rs, i) -> new Target(
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getObject("rider_id", UUID.class),
                        (Double) rs.getObject("lat"),
                        (Double) rs.getObject("lng")));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Riders with room left, counting offers they are still deciding on. */
    private Set<UUID> eligible(List<UUID> ids, UUID orderId, boolean skipAlreadyOffered) {
        String sql = "SELECT u.id FROM users u WHERE u.id IN (:ids) AND u.role = 'RIDER' "
                + "AND u.active_load + (SELECT count(*) FROM dispatch_offers p WHERE p.rider_id = u.id "
                + "    AND p.status = 'PENDING' AND p.expires_at > clock_timestamp()) < u.capacity "
                + (skipAlreadyOffered
                ? "AND NOT EXISTS (SELECT 1 FROM dispatch_offers h WHERE h.order_id = :o AND h.rider_id = u.id)"
                : "");
        List<UUID> found = jdbc.query(sql,
                new MapSqlParameterSource().addValue("ids", ids).addValue("o", orderId),
                (rs, i) -> rs.getObject(1, UUID.class));
        return new HashSet<>(found);
    }

    /** nearby is sorted nearest first, so the first match is the nearest eligible rider. */
    private UUID firstEligible(List<NearbyRider> nearby, Set<UUID> eligible) {
        for (NearbyRider r : nearby) {
            if (eligible.contains(r.riderId())) return r.riderId();
        }
        return null;
    }
    /** ORDER BY id: every worker takes the locks in the same sequence, so overlapping candidate lists cannot deadlock. */
    private void lockRiders(List<UUID> ids) {
        jdbc.query("SELECT id FROM users WHERE id IN (:ids) ORDER BY id FOR UPDATE",
                new MapSqlParameterSource("ids", ids),
                (rs, i) -> rs.getObject(1, UUID.class));
    }
}