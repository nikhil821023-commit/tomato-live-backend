package com.tomato.live;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.dispatch.DispatchService;
import com.tomato.live.dispatch.OfferService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import com.tomato.live.auth.AuthUser;
import com.tomato.live.auth.Role;
import com.tomato.live.orders.OrderDtos.StatusRequest;
import com.tomato.live.orders.OrderService;
import com.tomato.live.orders.OrderStatus;


import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DispatchRaceTest extends AbstractIntegrationTest {

    @Autowired DispatchService dispatcher;
    @Autowired OfferService offers;
    @Autowired OrderService orderService;

    private final AuthUser admin = new AuthUser(UUID.randomUUID(), Role.ADMIN);


    private String tryAccept(UUID rider, UUID offer) {
        try {
            offers.accept(rider, offer);
            return "ACCEPTED";
        } catch (ApiException e) {
            return e.getCode().name();
        }
    }

    @Test
    void parallel_dispatch_of_one_order_creates_exactly_one_live_offer() throws Exception {
        UUID rest = restaurant(22.5690, 88.3590);
        UUID cust = customer(22.58, 88.37);
        for (int i = 0; i < 5; i++) rider(22.5700 + i * 0.001, 88.3600, 2);
        UUID order = insertOrder(cust, rest, "READY", true);

        race(24, () -> dispatcher.dispatch(order));

        assertThat(count("SELECT count(*) FROM dispatch_offers WHERE order_id = ?", order)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'", order))
                .isEqualTo(1);
    }

    @Test
    void a_rider_with_one_free_slot_wins_only_one_of_five_competing_accepts() throws Exception {
        UUID rest = restaurant(22.5690, 88.3590);
        UUID cust = customer(22.58, 88.37);
        UUID rider = rider(22.5700, 88.3600, 1);

        List<Callable<String>> accepts = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            UUID order = insertOrder(cust, rest, "READY", true);
            UUID offer = insertOffer(order, rider, "PENDING", IN_30S);
            accepts.add(() -> tryAccept(rider, offer));
        }
        List<String> results = raceAll(accepts);

        assertThat(results.stream().filter("ACCEPTED"::equals)).hasSize(1);
        assertThat(results.stream().filter("RIDER_AT_CAPACITY"::equals)).hasSize(4);
        assertThat(count("SELECT active_load FROM users WHERE id = ?", rider)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM orders WHERE rider_id = ?", rider)).isEqualTo(1);
    }

    @Test
    void ten_parallel_accepts_of_the_same_offer_assign_the_order_once() throws Exception {
        UUID rest = restaurant(22.5690, 88.3590);
        UUID cust = customer(22.58, 88.37);
        UUID rider = rider(22.5700, 88.3600, 2);
        UUID order = insertOrder(cust, rest, "READY", true);
        UUID offer = insertOffer(order, rider, "PENDING", IN_30S);

        race(10, () -> tryAccept(rider, offer));

        assertThat(count("SELECT active_load FROM users WHERE id = ?", rider)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM dispatch_offers WHERE order_id = ? AND status = 'ACCEPTED'", order))
                .isEqualTo(1);
    }

    @Test
    void an_accept_after_the_timeout_is_rejected_and_the_order_goes_to_the_next_rider() throws Exception {
        UUID rest = restaurant(22.5690, 88.3590);
        UUID cust = customer(22.58, 88.37);
        UUID nearRider = rider(22.5695, 88.3595, 2);     // closest, so offered first
        UUID farRider = rider(22.5800, 88.3700, 2);
        UUID order = insertOrder(cust, rest, "READY", true);

        // The near rider's offer is already past its 30 seconds
        UUID staleOffer = insertOffer(order, nearRider, "PENDING", ALREADY_EXPIRED);

        // Dispatch retires it and moves on to the next rider
        dispatcher.dispatch(order);
        UUID newHolder = jdbc.queryForObject(
                "SELECT rider_id FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'", UUID.class, order);
        assertThat(newHolder).isEqualTo(farRider);
        assertThat(jdbc.queryForObject("SELECT status FROM dispatch_offers WHERE id = ?", String.class, staleOffer))
                .isEqualTo("EXPIRED");

        // The late accept fails, and nothing about the order or the rider changes
        assertThatThrownBy(() -> offers.accept(nearRider, staleOffer))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getCode()).isEqualTo(ErrorCode.OFFER_EXPIRED));
        assertThat(count("SELECT active_load FROM users WHERE id = ?", nearRider)).isZero();
        assertThat(jdbc.queryForObject("SELECT rider_id FROM orders WHERE id = ?", UUID.class, order)).isNull();

        // The new holder can accept
        UUID liveOffer = jdbc.queryForObject(
                "SELECT id FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'", UUID.class, order);
        offers.accept(farRider, liveOffer);
        assertThat(jdbc.queryForObject("SELECT rider_id FROM orders WHERE id = ?", UUID.class, order))
                .isEqualTo(farRider);
    }

    @Test
    void an_accept_does_not_expire_an_offer_that_is_still_inside_its_window() {
        UUID rest = restaurant(22.5690, 88.3590);
        UUID cust = customer(22.58, 88.37);
        UUID rider = rider(22.5700, 88.3600, 2);
        UUID order = insertOrder(cust, rest, "READY", true);
        UUID offer = insertOffer(order, rider, "PENDING", IN_30S);

        assertThat(tryAccept(rider, offer)).isEqualTo("ACCEPTED");
    }

    @Test
    void stress_many_orders_many_riders_never_double_assigns_or_overfills() throws Exception {
        final int riderCount = 10, capacity = 2, orderCount = 40;
        UUID rest = restaurant(22.5726, 88.3639);
        UUID cust = customer(22.58, 88.37);

        List<UUID> riders = new ArrayList<>();
        for (int i = 0; i < riderCount; i++) riders.add(rider(22.5700 + i * 0.001, 88.3600, capacity));
        List<UUID> orders = new ArrayList<>();
        for (int i = 0; i < orderCount; i++) orders.add(insertOrder(cust, rest, "READY", true));

        Set<String> unexpected = ConcurrentHashMap.newKeySet();
        Set<String> allowed = Set.of("ACCEPTED", "RIDER_AT_CAPACITY", "OFFER_EXPIRED", "CONFLICT");

        for (int round = 0; round < 30 && assigned() < riderCount * capacity; round++) {
            // every order is dispatched twice, all at once
            List<Callable<Object>> dispatches = new ArrayList<>();
            for (UUID o : orders) {
                dispatches.add(() -> dispatcher.dispatch(o));
                dispatches.add(() -> dispatcher.dispatch(o));
            }
            raceAll(dispatches);

            // every rider accepts every offer they hold, all at once
            List<Callable<Object>> accepts = new ArrayList<>();
            for (UUID r : riders) {
                for (OfferService.OfferView v : offers.pending(r)) {
                    accepts.add(() -> {
                        String result = tryAccept(r, v.offerId());
                        if (!allowed.contains(result)) unexpected.add(result);
                        return result;
                    });
                }
            }
            raceAll(accepts);
        }

        assertThat(unexpected).isEmpty();
        // 40 orders, 20 total slots: every slot filled, never more
        assertThat(assigned()).isEqualTo(riderCount * capacity);

        // No order has two winners
        assertThat(count("SELECT count(*) FROM (SELECT order_id FROM dispatch_offers WHERE status = 'ACCEPTED' "
                + "GROUP BY order_id HAVING count(*) > 1) x")).isZero();
        // No rider over capacity
        assertThat(count("SELECT count(*) FROM users WHERE role = 'RIDER' AND active_load > capacity")).isZero();
        // Every rider's counter matches the orders they really carry
        assertThat(count("SELECT count(*) FROM users u WHERE u.role = 'RIDER' AND u.active_load <> "
                + "(SELECT count(*) FROM orders o WHERE o.rider_id = u.id AND o.status IN ('READY','PICKED_UP'))"))
                .isZero();
        // Every assigned order has exactly the matching accepted offer
        assertThat(count("SELECT count(*) FROM orders o WHERE o.rider_id IS NOT NULL AND NOT EXISTS "
                + "(SELECT 1 FROM dispatch_offers d WHERE d.order_id = o.id AND d.rider_id = o.rider_id "
                + "AND d.status = 'ACCEPTED')")).isZero();
    }


    @Test
    void delivering_an_assigned_order_releases_rider_capacity() {
        UUID rest = restaurant(22.5690, 88.3590);
        UUID cust = customer(22.58, 88.37);
        UUID rider = rider(22.5700, 88.3600, 2);
        UUID order = insertOrder(cust, rest, "READY", true);

        UUID offer = insertOffer(order, rider, "ACCEPTED", IN_30S);

        jdbc.update(
                "UPDATE orders SET rider_id = ? WHERE id = ?",
                rider, order
        );
        jdbc.update(
                "UPDATE users SET active_load = 1 WHERE id = ?",
                rider
        );

        orderService.changeStatus(
                admin, order,
                new StatusRequest(OrderStatus.PICKED_UP, "Test pickup")
        );

        orderService.changeStatus(
                admin, order,
                new StatusRequest(OrderStatus.DELIVERED, "Test delivery")
        );

        assertThat(count(
                "SELECT active_load FROM users WHERE id = ?", rider
        )).isZero();

        assertThat(jdbc.queryForObject(
                "SELECT status FROM orders WHERE id = ?",
                String.class, order
        )).isEqualTo("DELIVERED");
    }

    @Test
    void cancelling_an_assigned_order_releases_rider_capacity() {
        UUID rest = restaurant(22.5690, 88.3590);
        UUID cust = customer(22.58, 88.37);
        UUID rider = rider(22.5700, 88.3600, 2);
        UUID order = insertOrder(cust, rest, "READY", true);

        insertOffer(order, rider, "ACCEPTED", IN_30S);

        jdbc.update(
                "UPDATE orders SET rider_id = ? WHERE id = ?",
                rider, order
        );
        jdbc.update(
                "UPDATE users SET active_load = 1 WHERE id = ?",
                rider
        );

        orderService.changeStatus(
                admin, order,
                new StatusRequest(OrderStatus.CANCELLED, "Test cancellation")
        );

        assertThat(count(
                "SELECT active_load FROM users WHERE id = ?", rider
        )).isZero();

        assertThat(jdbc.queryForObject(
                "SELECT status FROM orders WHERE id = ?",
                String.class, order
        )).isEqualTo("CANCELLED");
    }

    @Test
    void cancelling_an_unassigned_order_cancels_pending_offer_without_releasing_capacity() {
        UUID rest = restaurant(22.5690, 88.3590);
        UUID cust = customer(22.58, 88.37);
        UUID rider = rider(22.5700, 88.3600, 2);
        UUID order = insertOrder(cust, rest, "READY", true);

        UUID offer = insertOffer(order, rider, "PENDING", IN_30S);

        orderService.changeStatus(
                admin, order,
                new StatusRequest(OrderStatus.CANCELLED, "Test cancellation")
        );

        assertThat(count(
                "SELECT active_load FROM users WHERE id = ?", rider
        )).isZero();

        assertThat(jdbc.queryForObject(
                "SELECT status FROM dispatch_offers WHERE id = ?",
                String.class, offer
        )).isEqualTo("CANCELLED");

        assertThat(jdbc.queryForObject(
                "SELECT rider_id FROM orders WHERE id = ?",
                UUID.class, order
        )).isNull();
    }

    private int assigned() {
        return count("SELECT count(*) FROM orders WHERE rider_id IS NOT NULL");
    }

}