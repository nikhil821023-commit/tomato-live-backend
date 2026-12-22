package com.tomato.live.tracking;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.tracking.TrackingDtos.RiderPoint;
import com.tomato.live.tracking.TrackingDtos.TrackEvent;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Holds the SSE connections that are open on THIS instance and pushes events to them.
 * Events arrive from Redis pub/sub (see TrackingRedisConfig), so every instance
 * serves its own viewers.
 */
@Component
public class TrackingHub {

    private static final Logger log = LoggerFactory.getLogger(TrackingHub.class);
    private static final int SHARDS = 4;

    private static final class Watched {
        final Set<SseEmitter> emitters = ConcurrentHashMap.newKeySet();
        volatile OrderSnapshot snapshot;
    }

    private final TrackingService tracking;
    private final long timeoutMs;
    private final ExecutorService[] shards = new ExecutorService[SHARDS];
    private final ConcurrentMap<UUID, Watched> watched = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, Set<UUID>> ordersByRider = new ConcurrentHashMap<>();

    public TrackingHub(TrackingService tracking,
                       @Value("${app.tracking.stream-timeout-minutes:60}") long timeoutMinutes) {
        this.tracking = tracking;
        this.timeoutMs = timeoutMinutes * 60_000;
        AtomicInteger n = new AtomicInteger();
        for (int i = 0; i < SHARDS; i++) {
            shards[i] = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "tracking-push-" + n.incrementAndGet());
                t.setDaemon(true);
                return t;
            });
        }
    }

    @PreDestroy
    public void shutdown() {
        for (ExecutorService s : shards) s.shutdownNow();
    }

    // ------------------------------------------------------------- subscribe

    /** The caller has already checked that this user may see this order. */
    public SseEmitter subscribe(UUID orderId) {
        OrderSnapshot snap = tracking.loadOrder(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found"));

        SseEmitter emitter = new SseEmitter(timeoutMs);
        emitter.onCompletion(() -> drop(orderId, emitter));
        emitter.onTimeout(emitter::complete);
        emitter.onError(t -> drop(orderId, emitter));

        add(orderId, emitter, snap);
        // Sent on the order's own shard so it cannot overtake or be overtaken by live events
        shard(orderId).execute(() -> sendInitial(orderId, emitter, snap));
        return emitter;
    }

    private void sendInitial(UUID orderId, SseEmitter emitter, OrderSnapshot fallback) {
        try {
            Watched w = watched.get(orderId);
            OrderSnapshot snap = (w != null && w.snapshot != null) ? w.snapshot : fallback;
            if (!send(emitter, tracking.buildEvent("snapshot", snap))) {
                drop(orderId, emitter);
                return;
            }
            if (isTerminal(snap.status())) {
                emitter.complete();       // a finished order: one snapshot, then the stream ends
            }
        } catch (Exception e) {
            log.warn("Initial tracking event failed for {}: {}", orderId, e.toString());
        }
    }

    // ----------------------------------------------------- incoming messages

    /** "riderId,lat,lng,epochMillis" from Redis channel tracking:location */
    public void handleLocationMessage(String payload) {
        try {
            String[] p = payload.split(",");
            onLocation(UUID.fromString(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2]),
                    Instant.ofEpochMilli(Long.parseLong(p[3])));
        } catch (Exception e) {
            log.debug("Ignoring bad location message '{}': {}", payload, e.toString());
        }
    }

    /** "orderId" from Redis channel tracking:order (status changed or rider assigned) */
    public void handleOrderMessage(String payload) {
        try {
            onOrderChanged(UUID.fromString(payload.trim()));
        } catch (Exception e) {
            log.debug("Ignoring bad order message '{}': {}", payload, e.toString());
        }
    }

    private void onLocation(UUID riderId, double lat, double lng, Instant at) {
        Set<UUID> orders = ordersByRider.get(riderId);
        if (orders == null || orders.isEmpty()) return;       // nobody here watches this rider

        for (UUID orderId : List.copyOf(orders)) {
            shard(orderId).execute(() -> {
                try {
                    Watched w = watched.get(orderId);
                    if (w == null) {
                        unindexRider(orderId, riderId);        // stale index entry
                        return;
                    }
                    OrderSnapshot snap = w.snapshot;
                    if (snap == null || !riderId.equals(snap.riderId())) return;
                    RiderPoint point = new RiderPoint(riderId, lat, lng, at, true);
                    broadcast(orderId, w, tracking.buildEvent("location", snap, point));
                } catch (Exception e) {
                    log.warn("Location push failed for order {}: {}", orderId, e.toString());
                }
            });
        }
    }

    private void onOrderChanged(UUID orderId) {
        if (!watched.containsKey(orderId)) return;             // nobody on this instance cares
        shard(orderId).execute(() -> {
            try {
                Watched w = watched.get(orderId);
                if (w == null) return;
                OrderSnapshot fresh = tracking.loadOrder(orderId).orElse(null);
                if (fresh == null) return;

                OrderSnapshot old = w.snapshot;
                w.snapshot = fresh;
                if (old != null && !Objects.equals(old.riderId(), fresh.riderId())) {
                    unindexRider(orderId, old.riderId());
                    indexRider(orderId, fresh.riderId());
                }

                broadcast(orderId, w, tracking.buildEvent("status", fresh));
                if (isTerminal(fresh.status())) {
                    for (SseEmitter e : w.emitters) {
                        try {
                            e.complete();
                        } catch (Exception ignored) {
                            // already closed
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("Status push failed for order {}: {}", orderId, e.toString());
            }
        });
    }

    // ------------------------------------------------------------- heartbeat

    /** A comment line every 15s keeps proxies from closing idle streams and reveals dead clients. */
    @Scheduled(fixedDelayString = "${app.tracking.heartbeat-ms:15000}")
    public void heartbeat() {
        for (UUID orderId : watched.keySet()) {
            shard(orderId).execute(() -> {
                Watched w = watched.get(orderId);
                if (w == null) return;
                for (SseEmitter e : w.emitters) {
                    try {
                        e.send(SseEmitter.event().comment("keepalive"));
                    } catch (Exception ex) {
                        discard(orderId, e);
                    }
                }
            });
        }
    }

    // --------------------------------------------------------------- helpers

    private void broadcast(UUID orderId, Watched w, TrackEvent event) {
        for (SseEmitter e : w.emitters) {
            if (!send(e, event)) {
                discard(orderId, e);
            }
        }
    }

    private boolean send(SseEmitter emitter, TrackEvent event) {
        try {
            emitter.send(SseEmitter.event()
                    .id(Long.toString(event.at().toEpochMilli()))
                    .name(event.type())
                    .data(event, MediaType.APPLICATION_JSON));
            return true;
        } catch (Exception e) {                // IOException, or IllegalStateException if already completed
            return false;
        }
    }

    private void discard(UUID orderId, SseEmitter emitter) {
        drop(orderId, emitter);
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // already closed
        }
    }

    private void add(UUID orderId, SseEmitter emitter, OrderSnapshot snap) {
        watched.compute(orderId, (id, w) -> {
            if (w == null) w = new Watched();
            w.emitters.add(emitter);
            w.snapshot = snap;
            return w;
        });
        indexRider(orderId, snap.riderId());
    }

    private void drop(UUID orderId, SseEmitter emitter) {
        watched.computeIfPresent(orderId, (id, w) -> {
            w.emitters.remove(emitter);
            if (!w.emitters.isEmpty()) return w;
            OrderSnapshot s = w.snapshot;
            if (s != null) unindexRider(orderId, s.riderId());
            return null;                       // last viewer left: forget the order
        });
    }

    private void indexRider(UUID orderId, UUID riderId) {
        if (riderId == null) return;
        ordersByRider.compute(riderId, (k, set) -> {
            if (set == null) set = ConcurrentHashMap.newKeySet();
            set.add(orderId);
            return set;
        });
    }

    private void unindexRider(UUID orderId, UUID riderId) {
        if (riderId == null) return;
        ordersByRider.computeIfPresent(riderId, (k, set) -> {
            set.remove(orderId);
            return set.isEmpty() ? null : set;
        });
    }

    private boolean isTerminal(OrderStatus s) {
        return s == OrderStatus.DELIVERED || s == OrderStatus.CANCELLED;
    }

    private ExecutorService shard(UUID orderId) {
        return shards[Math.floorMod(orderId.hashCode(), SHARDS)];
    }
}