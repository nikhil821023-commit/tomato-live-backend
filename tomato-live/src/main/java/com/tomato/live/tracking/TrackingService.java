package com.tomato.live.tracking;

import com.tomato.live.location.RiderLocationStore;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.tracking.TrackingDtos.RiderPoint;
import com.tomato.live.tracking.TrackingDtos.TrackEvent;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class TrackingService {

    private final NamedParameterJdbcTemplate jdbc;
    private final RiderLocationStore locations;
    private final EtaCalculator etaCalculator;

    public TrackingService(NamedParameterJdbcTemplate jdbc, RiderLocationStore locations,
                           EtaCalculator etaCalculator) {
        this.jdbc = jdbc;
        this.locations = locations;
        this.etaCalculator = etaCalculator;
    }

    public Optional<OrderSnapshot> loadOrder(UUID orderId) {
        List<OrderSnapshot> rows = jdbc.query(
                "SELECT o.id, o.status, o.rider_id, o.delivery_lat, o.delivery_lng, "
                        + "       r.lat AS pickup_lat, r.lng AS pickup_lng "
                        + "FROM orders o JOIN users r ON r.id = o.restaurant_id WHERE o.id = :id",
                new MapSqlParameterSource("id", orderId),
                (rs, i) -> new OrderSnapshot(
                        rs.getObject("id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getObject("rider_id", UUID.class),
                        LatLng.ofNullable((Double) rs.getObject("pickup_lat"), (Double) rs.getObject("pickup_lng")),
                        LatLng.ofNullable((Double) rs.getObject("delivery_lat"), (Double) rs.getObject("delivery_lng"))));
        return rows.stream().findFirst();
    }

    /** Looks the rider's last known position up in Redis. */
    public TrackEvent buildEvent(String type, OrderSnapshot order) {
        RiderPoint rider = null;
        if (order.riderId() != null) {
            rider = locations.position(order.riderId())
                    .map(p -> new RiderPoint(p.riderId(), p.lat(), p.lng(), p.lastSeenAt(), p.online()))
                    .orElse(new RiderPoint(order.riderId(), null, null, null, false));
        }
        return buildEvent(type, order, rider);
    }

    /** Used for live pings, where the position is already in hand. */
    public TrackEvent buildEvent(String type, OrderSnapshot order, RiderPoint rider) {
        LatLng riderPos = rider == null ? null : LatLng.ofNullable(rider.lat(), rider.lng());
        EtaCalculator.Eta eta = etaCalculator.compute(
                order.status(), order.riderId() != null, riderPos, order.pickup(), order.destination());
        return new TrackEvent(type, order.orderId(), order.status(), rider,
                order.pickup(), order.destination(),
                eta.seconds(), eta.at(), eta.stage(), Instant.now());
    }
}