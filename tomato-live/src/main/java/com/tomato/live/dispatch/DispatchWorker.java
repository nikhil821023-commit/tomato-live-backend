package com.tomato.live.dispatch;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** N threads pulling order ids off the Redis queue. Dispatch never runs inside an HTTP request. */
@Component
public class DispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final DispatchQueue queue;
    private final DispatchService dispatcher;
    private final int workers;

    private volatile boolean running;
    private ExecutorService pool;

    public DispatchWorker(DispatchQueue queue, DispatchService dispatcher,
                          @Value("${app.dispatch.workers:4}") int workers) {
        this.queue = queue;
        this.dispatcher = dispatcher;
        this.workers = workers;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (workers <= 0) {
            log.warn("Dispatch workers are disabled (app.dispatch.workers={})", workers);
            return;
        }
        running = true;
        AtomicInteger n = new AtomicInteger();
        pool = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "dispatch-worker-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        for (int i = 0; i < workers; i++) {
            pool.submit(this::loop);
        }
        log.info("Started {} dispatch workers", workers);
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (pool != null) pool.shutdownNow();
    }

    private void loop() {
        while (running) {
            try {
                UUID orderId = queue.poll(Duration.ofSeconds(2)).orElse(null);
                if (orderId == null) continue;
                DispatchService.Outcome outcome = dispatcher.dispatch(orderId);
                log.debug("Dispatch {} -> {}", orderId, outcome);
            } catch (Exception e) {
                if (!running) return;
                // Never die: the reconciler re-queues anything that was lost mid-flight
                log.warn("Dispatch worker error: {}", e.toString());
                sleepQuietly(500);
            }
        }
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}