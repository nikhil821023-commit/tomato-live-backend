package com.tomato.live.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tomato.live.auth.AuthUser;
import com.tomato.live.auth.Role;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.support.SupportDtos.DelayAssessment;
import com.tomato.live.tracking.LatLng;
import com.tomato.live.tracking.TrackingDtos.RiderPoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Component
public class SupportTools {

    private static final Logger log = LoggerFactory.getLogger(SupportTools.class);

    /** Per-request state: who is asking, and what the tools have loaded so far. */
    public static class Context {
        final AuthUser actor;
        final UUID defaultOrderId;
        final Set<String> used = new LinkedHashSet<>();
        OrderFacts lastFacts;
        DelayAssessment lastAssessment;

        Context(AuthUser actor, UUID defaultOrderId) {
            this.actor = actor;
            this.defaultOrderId = defaultOrderId;
        }
    }

    private final FactsLoader facts;
    private final DelayClassifier classifier;
    private final ObjectMapper om;

    public SupportTools(FactsLoader facts, DelayClassifier classifier, ObjectMapper om) {
        this.facts = facts;
        this.classifier = classifier;
        this.om = om;
    }

    public Context newContext(AuthUser actor, UUID defaultOrderId) {
        return new Context(actor, defaultOrderId);
    }

    // ----------------------------------------------------------------- specs

    public ArrayNode specs() {
        ArrayNode a = om.createArrayNode();
        a.add(tool("get_order_status",
                "Current status, payment state, timeline of status changes with timestamps, and the ETA of an order. "
                        + "Use for 'where is my order?' and 'what is the status?'.", true));
        a.add(tool("get_rider_location",
                "The assigned rider's last known position, whether they are online, and their distance from the "
                        + "restaurant and from the customer. Use for 'where is my order / my rider?'.", true));
        a.add(tool("get_delay_analysis",
                "Whether the order is late and the reason, computed from real timings and dispatch history. "
                        + "Use for 'why is it late?' and 'why is it taking so long?'.", true));
        a.add(tool("list_my_orders",
                "The customer's most recent orders (id, status, time). Use only when the customer is asking "
                        + "about an order other than the current one.", false));
        return a;
    }

    private ObjectNode tool(String name, String description, boolean takesOrderId) {
        ObjectNode t = om.createObjectNode();
        t.put("name", name);
        t.put("description", description);
        ObjectNode schema = t.putObject("input_schema");
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        if (takesOrderId) {
            props.putObject("order_id")
                    .put("type", "string")
                    .put("description", "Order id (UUID). Optional: defaults to the customer's current order.");
        }
        return t;
    }

    // --------------------------------------------------------------- execute

    public Object execute(String name, JsonNode input, Context ctx) {
        ctx.used.add(name);
        try {
            return switch (name) {
                case "get_order_status" -> orderStatus(ctx, input);
                case "get_rider_location" -> riderLocation(ctx, input);
                case "get_delay_analysis" -> delayAnalysis(ctx, input);
                case "list_my_orders" -> listMyOrders(ctx);
                default -> map("error", "unknown_tool");
            };
        } catch (Exception e) {
            log.warn("Support tool {} failed: {}", name, e.toString());
            return map("error", "lookup_failed");
        }
    }

    private Object orderStatus(Context ctx, JsonNode input) {
        OrderFacts f = resolve(ctx, input);
        if (f == null) return notFound();

        List<Map<String, Object>> timeline = new ArrayList<>();
        f.reached().entrySet().stream()
                .sorted(Map.Entry.comparingByValue())
                .forEach(e -> timeline.add(map("status", e.getKey().name(), "at", e.getValue())));

        return map(
                "order_id", f.orderId(),
                "status", f.status().name(),
                "paid", f.paid(),
                "total", f.total(),
                "item_count", f.itemCount(),
                "placed_at", f.createdAt(),
                "timeline", timeline,
                "rider_assigned", f.riderId() != null,
                "eta_seconds", f.etaSeconds(),
                "eta_stage", f.etaStage(),
                "as_of", Instant.now());
    }

    private Object riderLocation(Context ctx, JsonNode input) {
        OrderFacts f = resolve(ctx, input);
        if (f == null) return notFound();
        if (f.riderId() == null) {
            return map("order_id", f.orderId(), "rider_assigned", false, "status", f.status().name());
        }
        RiderPoint r = f.rider();
        if (r == null || r.lat() == null || r.lng() == null) {
            return map("order_id", f.orderId(), "rider_assigned", true, "location_known", false);
        }
        LatLng pos = new LatLng(r.lat(), r.lng());
        return map(
                "order_id", f.orderId(),
                "rider_assigned", true,
                "location_known", true,
                "lat", r.lat(),
                "lng", r.lng(),
                "online", r.online(),
                "last_seen_seconds_ago", Duration.between(r.updatedAt(), Instant.now()).getSeconds(),
                "distance_to_restaurant_km", f.pickup() == null ? null : round2(pos.distanceKm(f.pickup())),
                "distance_to_customer_km", f.destination() == null ? null : round2(pos.distanceKm(f.destination())),
                "as_of", Instant.now());
    }

    private Object delayAnalysis(Context ctx, JsonNode input) {
        OrderFacts f = resolve(ctx, input);
        if (f == null) return notFound();
        DelayAssessment a = classifier.assess(f);
        ctx.lastAssessment = a;
        return a;
    }

    private Object listMyOrders(Context ctx) {
        if (ctx.actor.role() != Role.CUSTOMER) return map("error", "not_available_for_this_role");
        return map("orders", facts.recentOrders(ctx.actor.id(), 5));
    }

    // --------------------------------------------------------------- helpers

    /** Loads the order, but only if the caller may see it. Missing and forbidden look identical. */
    private OrderFacts resolve(Context ctx, JsonNode input) {
        UUID id;
        String raw = input == null ? "" : input.path("order_id").asText("");
        if (!raw.isBlank()) {
            try {
                id = UUID.fromString(raw.trim());
            } catch (IllegalArgumentException e) {
                return null;
            }
        } else {
            id = ctx.defaultOrderId;
        }
        if (id == null) return null;

        OrderFacts f = facts.load(id).orElse(null);
        if (f == null) return null;
        boolean allowed = ctx.actor.role() == Role.ADMIN || f.customerId().equals(ctx.actor.id());
        if (!allowed) return null;

        ctx.lastFacts = f;
        return f;
    }

    private Map<String, Object> notFound() {
        return map("error", "order_not_found");
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    /** Unused import guard for OrderStatus in switch-heavy callers. */
    static boolean terminal(OrderStatus s) {
        return s == OrderStatus.DELIVERED || s == OrderStatus.CANCELLED;
    }
}