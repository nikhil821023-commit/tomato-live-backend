package com.tomato.live;

import com.tomato.live.auth.Role;
import com.tomato.live.auth.User;
import com.tomato.live.auth.UserRepository;
import com.tomato.live.location.RiderLocationStore;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Real Postgres + real Redis, shared by every integration test class.
 * Dispatch worker threads are off (workers=0): the tests call the services directly,
 * so every race is created by the test, not by background timing.
 */
@SpringBootTest(properties = {
        "app.dispatch.workers=0",
        "app.eval.enabled=false",
        "app.support.llm.api-key=",

        // Test-only credentials
        "app.jwt.secret=test-secret-at-least-32-characters-long",
        "app.admin.email=admin@test.local",
        "app.admin.password=test-admin-password",
        "app.payments.webhook-secret=test-webhook-secret"
})
public abstract class AbstractIntegrationTest {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.data.redis.host", REDIS::getHost);
        r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    protected static final String IN_30S = "clock_timestamp() + interval '30 seconds'";
    protected static final String ALREADY_EXPIRED = "clock_timestamp() - interval '1 second'";

    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected StringRedisTemplate redis;
    @Autowired protected UserRepository users;
    @Autowired protected RiderLocationStore locations;

    @BeforeEach
    void cleanState() {
        jdbc.execute("TRUNCATE payment_events, order_events, order_items, dispatch_offers, orders, users "
                + "RESTART IDENTITY CASCADE");
        redis.execute((RedisCallback<Object>) c -> {
            c.serverCommands().flushAll();
            return null;
        });
    }

    // ---------------------------------------------------------------- data

    protected UUID newUser(Role role, double lat, double lng, int capacity) {
        User u = User.create(role.name().toLowerCase(), null, null, role, lat, lng);
        u.setCapacity(capacity);
        users.save(u);
        return u.getId();
    }

    /** A rider who has just pinged from the given position. */
    protected UUID rider(double lat, double lng, int capacity) {
        UUID id = newUser(Role.RIDER, lat, lng, capacity);
        locations.record(id, lat, lng, System.currentTimeMillis());
        return id;
    }

    protected UUID restaurant(double lat, double lng) {
        return newUser(Role.RESTAURANT, lat, lng, 2);
    }

    protected UUID customer(double lat, double lng) {
        return newUser(Role.CUSTOMER, lat, lng, 2);
    }

    protected UUID insertOrder(UUID customer, UUID restaurant, String status, boolean paid) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO orders (id, customer_id, restaurant_id, status, total, paid, delivery_lat, "
                        + "delivery_lng, idempotency_key, request_hash) VALUES (?,?,?,?,?,?,?,?,?,?)",
                id, customer, restaurant, status, new BigDecimal("360.00"), paid, 22.58, 88.37, "seed-" + id, "seed");
        return id;
    }

    protected UUID insertOffer(UUID order, UUID rider, String status, String expiresAtSql) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO dispatch_offers (id, order_id, rider_id, status, expires_at) VALUES (?,?,?,?,"
                + expiresAtSql + ")", id, order, rider, status);
        return id;
    }

    protected int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    // ---------------------------------------------------------------- races

    /** Runs every task at (almost) the same instant and returns the results. A thrown exception fails the test. */
    protected <T> List<T> raceAll(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, Math.min(tasks.size(), 48)));
        CountDownLatch go = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        for (Callable<T> t : tasks) {
            futures.add(pool.submit(() -> {
                go.await();
                return t.call();
            }));
        }
        go.countDown();
        List<T> results = new ArrayList<>();
        try {
            for (Future<T> f : futures) results.add(f.get(90, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        return results;
    }

    protected <T> List<T> race(int threads, Callable<T> task) throws Exception {
        List<Callable<T>> list = new ArrayList<>();
        for (int i = 0; i < threads; i++) list.add(task);
        return raceAll(list);
    }
}