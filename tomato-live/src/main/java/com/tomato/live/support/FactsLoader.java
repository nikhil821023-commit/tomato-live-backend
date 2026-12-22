package com.tomato.live.support;

import com.tomato.live.orders.OrderStatus;
import com.tomato.live.tracking.OrderSnapshot;
import com.tomato.live.tracking.TrackingDtos.TrackEvent;
import com.tomato.live.tracking.TrackingService;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Component
public class FactsLoader {

    private record Base(UUID id, UUID customerId, UUID riderId, OrderStatus status, boolean paid,
                        BigDecimal total, Instant createdAt, int itemCount) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final TrackingService tracking;

    public FactsLoader(NamedParameterJdbcTemplate jdbc, TrackingService tracking) {
        this.jdbc = jdbc;
        this.tracking = tracking;
    }

    public Optional<OrderFacts> load(UUID orderId) {
        MapSqlParameterSource p = new MapSqlParameterSource("id", orderId);

        List<Base> rows = jdbc.query(
                "SELECT o.id, o.customer_id, o.rider_id, o.status, o.paid, o.total, o.created_at, "
                        + "(SELECT count(*) FROM order_items i WHERE i.order_id = o.id) AS item_count "
                        + "FROM orders o WHERE o.id = :id",
                p,
                (rs, i) -> new Base(
                        rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        rs.getObject("rider_id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getBoolean("paid"),
                        rs.getBigDecimal("total"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                        rs.getInt("item_count")));
        if (rows.isEmpty()) return Optional.empty();
        Base b = rows.get(0);

        // When each status was first reached (from the audit trail written in Phase 1)
        Map<OrderStatus, Instant> reached = new EnumMap<>(OrderStatus.class);
        jdbc.query("SELECT to_status, min(created_at) AS at FROM order_events WHERE order_id = :id GROUP BY to_status",
                p, rs -> {
                    reached.put(OrderStatus.valueOf(rs.getString("to_status")),
                            rs.getObject("at", OffsetDateTime.class).toInstant());
                });

        // Dispatch history (Phase 4)
        Map<String, Integer> offers = new HashMap<>();
        jdbc.query("SELECT status, count(*) AS n FROM dispatch_offers WHERE order_id = :id GROUP BY status",
                p, rs -> {
                    offers.put(rs.getString("status"), rs.getInt("n"));
                });
        int sent = offers.values().stream().mapToInt(Integer::intValue).sum();

        Instant assignedAt = jdbc.query(
                "SELECT max(responded_at) FROM dispatch_offers WHERE order_id = :id AND status = 'ACCEPTED'",
                p, rs -> {
                    rs.next();
                    OffsetDateTime t = rs.getObject(1, OffsetDateTime.class);
                    return t == null ? null : t.toInstant();
                });

        // Rider position, ETA and coordinates come from the Phase 5 tracking code, so both always agree
        OrderSnapshot snap = tracking.loadOrder(orderId).orElse(null);
        TrackEvent te = snap == null ? null : tracking.buildEvent("snapshot", snap);

        return Optional.of(new OrderFacts(
                b.id(), b.customerId(), b.riderId(), b.status(), b.paid(), b.total(), b.itemCount(),
                b.createdAt(), reached, assignedAt,
                sent, offers.getOrDefault("EXPIRED", 0), offers.getOrDefault("DECLINED", 0),
                offers.getOrDefault("PENDING", 0) > 0,
                te == null ? null : te.rider(),
                snap == null ? null : snap.pickup(),
                snap == null ? null : snap.destination(),
                te == null ? null : te.etaSeconds(),
                te == null ? null : te.etaStage()));
    }

    /** The customer's newest unfinished order, or else their newest order. */
    public Optional<UUID> latestOrderId(UUID customerId) {
        List<UUID> ids = jdbc.query(
                "SELECT id FROM orders WHERE customer_id = :c "
                        + "ORDER BY (status IN ('DELIVERED', 'CANCELLED')), created_at DESC LIMIT 1",
                new MapSqlParameterSource("c", customerId),
                (rs, i) -> rs.getObject(1, UUID.class));
        return ids.stream().findFirst();
    }

    public List<Map<String, Object>> recentOrders(UUID customerId, int limit) {
        return jdbc.query(
                "SELECT id, status, created_at FROM orders WHERE customer_id = :c ORDER BY created_at DESC LIMIT :n",
                new MapSqlParameterSource().addValue("c", customerId).addValue("n", limit),
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("order_id", rs.getObject("id", UUID.class));
                    m.put("status", rs.getString("status"));
                    m.put("placed_at", rs.getObject("created_at", OffsetDateTime.class).toInstant());
                    return m;
                });
    }

    public List<UUID> activeOrderIds(int limit) {
        return jdbc.query(
                "SELECT id FROM orders WHERE status NOT IN ('DELIVERED', 'CANCELLED') ORDER BY created_at LIMIT :n",
                new MapSqlParameterSource("n", limit),
                (rs, i) -> rs.getObject(1, UUID.class));
    }
}