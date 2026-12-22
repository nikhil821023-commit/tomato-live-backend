package com.tomato.live.support;

import com.tomato.live.orders.OrderStatus;
import com.tomato.live.support.SupportDtos.DelayAssessment;
import com.tomato.live.support.SupportDtos.DelayCategory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Rule-based, deterministic. An order's life is five stages. Each has a time limit.
 * The stage that overshot its limit by the most is the reason. Works for running AND finished orders.
 */
@Component
public class DelayClassifier {

    private record Stage(String name, Instant start, Instant end, boolean ongoing, long limit) {
        long seconds() {
            return Math.max(0, Duration.between(start, end).getSeconds());
        }

        long excess() {
            return seconds() - limit;
        }
    }

    private final long slaSeconds;
    private final long paymentLimit;
    private final long preparationLimit;
    private final long assignmentLimit;
    private final long pickupLimit;
    private final long transitLimit;

    public DelayClassifier(@Value("${app.support.delay.sla-seconds}") long slaSeconds,
                           @Value("${app.support.delay.payment-seconds}") long paymentLimit,
                           @Value("${app.support.delay.preparation-seconds}") long preparationLimit,
                           @Value("${app.support.delay.assignment-seconds}") long assignmentLimit,
                           @Value("${app.support.delay.pickup-seconds}") long pickupLimit,
                           @Value("${app.support.delay.transit-seconds}") long transitLimit) {
        this.slaSeconds = slaSeconds;
        this.paymentLimit = paymentLimit;
        this.preparationLimit = preparationLimit;
        this.assignmentLimit = assignmentLimit;
        this.pickupLimit = pickupLimit;
        this.transitLimit = transitLimit;
    }

    public DelayAssessment assess(OrderFacts f) {
        return assess(f, Instant.now());
    }

    public DelayAssessment assess(OrderFacts f, Instant now) {
        Map<String, Object> evidence = new LinkedHashMap<>();

        if (f.status() == OrderStatus.CANCELLED) {
            return new DelayAssessment(f.orderId(), f.status(), false, false, DelayCategory.NONE,
                    "The order was cancelled.", evidence);
        }

        List<Stage> stages = stages(f, now);
        Map<String, Object> stageSeconds = new LinkedHashMap<>();
        stages.forEach(s -> stageSeconds.put(s.name(), s.seconds()));
        evidence.put("stage_seconds", stageSeconds);

        Stage worst = stages.stream()
                .filter(s -> s.excess() > 0)
                .max(Comparator.comparingLong(Stage::excess))
                .orElse(null);

        Instant end = f.reached().getOrDefault(OrderStatus.DELIVERED, now);
        long total = Math.max(0, Duration.between(f.createdAt(), end).getSeconds());
        boolean overSla = total > slaSeconds;
        evidence.put("total_seconds", total);
        evidence.put("target_total_seconds", slaSeconds);

        boolean late = worst != null || overSla;
        if (!late) {
            String ok = f.status() == OrderStatus.DELIVERED
                    ? "The order was delivered within the expected time."
                    : "The order is on schedule.";
            return new DelayAssessment(f.orderId(), f.status(), false, false, DelayCategory.NONE, ok, evidence);
        }

        boolean riderOffline = f.rider() != null && !f.rider().online();
        evidence.put("offers_sent", f.offersSent());
        evidence.put("offers_expired", f.offersExpired());
        evidence.put("offers_declined", f.offersDeclined());
        if (f.riderId() != null) evidence.put("rider_online", !riderOffline);

        DelayCategory category;
        boolean ongoing;
        if (worst == null) {
            category = DelayCategory.SLOW_OVERALL;
            ongoing = f.status() != OrderStatus.DELIVERED;
        } else {
            ongoing = worst.ongoing();
            evidence.put("primary_stage", worst.name());
            evidence.put("primary_stage_seconds", worst.seconds());
            evidence.put("primary_stage_limit_seconds", worst.limit());
            category = switch (worst.name()) {
                case "payment" -> DelayCategory.PAYMENT_PENDING;
                case "preparation" -> DelayCategory.RESTAURANT_SLOW;
                case "assignment" -> f.offersSent() == 0 ? DelayCategory.NO_RIDER_NEARBY : DelayCategory.OFFERS_NOT_ACCEPTED;
                case "pickup" -> (ongoing && riderOffline) ? DelayCategory.RIDER_OFFLINE : DelayCategory.RIDER_DELAYED_TO_PICKUP;
                default -> (ongoing && riderOffline) ? DelayCategory.RIDER_OFFLINE : DelayCategory.IN_TRANSIT_DELAY;
            };
        }

        return new DelayAssessment(f.orderId(), f.status(), true, ongoing, category,
                summary(category, worst, f, total, ongoing), evidence);
    }

    // ---------------------------------------------------------------- stages

    private List<Stage> stages(OrderFacts f, Instant now) {
        Map<OrderStatus, Instant> r = f.reached();
        Instant accepted = r.get(OrderStatus.ACCEPTED);
        Instant ready = r.get(OrderStatus.READY);
        Instant picked = r.get(OrderStatus.PICKED_UP);
        Instant delivered = r.get(OrderStatus.DELIVERED);
        Instant assigned = f.assignedAt();
        boolean finished = f.status() == OrderStatus.DELIVERED || f.status() == OrderStatus.CANCELLED;

        List<Stage> out = new ArrayList<>();
        add(out, "payment", f.createdAt(), accepted, finished, now, paymentLimit);
        add(out, "preparation", accepted, ready, finished, now, preparationLimit);
        add(out, "assignment", ready, assigned != null ? assigned : picked, finished, now, assignmentLimit);
        add(out, "pickup", assigned, picked, finished, now, pickupLimit);
        add(out, "transit", picked, delivered, finished, now, transitLimit);
        return out;
    }

    private void add(List<Stage> out, String name, Instant start, Instant end,
                     boolean finished, Instant now, long limit) {
        if (start == null) return;                                   // the order never reached this stage
        if (end != null) {
            out.add(new Stage(name, start, end, false, limit));      // completed stage
        } else if (!finished) {
            out.add(new Stage(name, start, now, true, limit));       // the stage the order is in right now
        }
    }

    // --------------------------------------------------------------- wording

    private String summary(DelayCategory c, Stage w, OrderFacts f, long totalSeconds, boolean ongoing) {
        long mins = w == null ? 0 : mins(w.seconds());
        long limit = w == null ? 0 : mins(w.limit());
        return switch (c) {
            case PAYMENT_PENDING -> ongoing
                    ? "Payment has not been confirmed yet; the order has been waiting " + mins + " min."
                    : "Payment confirmation took " + mins + " min.";
            case RESTAURANT_SLOW -> ongoing
                    ? "The restaurant has been preparing the order for " + mins + " min (usually " + limit + " min or less)."
                    : "The restaurant took " + mins + " min to prepare the order (usually " + limit + " min or less).";
            case NO_RIDER_NEARBY -> (ongoing
                    ? "No rider has been available near the restaurant for " + mins + " min."
                    : "No rider was available near the restaurant for " + mins + " min.");
            case OFFERS_NOT_ACCEPTED -> f.offersSent() + " rider(s) were asked to take the order"
                    + (ongoing ? " but none has accepted yet; " : "; ") + "finding a rider took " + mins + " min.";
            case RIDER_DELAYED_TO_PICKUP -> ongoing
                    ? "A rider was assigned " + mins + " min ago and has not picked the food up yet."
                    : "The rider took " + mins + " min to reach the restaurant and pick the food up.";
            case RIDER_OFFLINE -> "The assigned rider has stopped sending location updates, so the delay cannot be explained by distance alone.";
            case IN_TRANSIT_DELAY -> ongoing
                    ? "The delivery has been on the road for " + mins + " min (usually " + limit + " min or less)."
                    : "The delivery took " + mins + " min on the road (usually " + limit + " min or less).";
            case SLOW_OVERALL -> "No single step was unusually slow, but the order has taken " + mins(totalSeconds)
                    + " min overall (target " + mins(slaSeconds) + " min).";
            case NONE -> "The order is on schedule.";
        };
    }

    private long mins(long seconds) {
        return Math.round(seconds / 60.0);
    }
}