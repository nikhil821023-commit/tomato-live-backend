package com.tomato.live;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.payments.PaymentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentWebhookTest extends AbstractIntegrationTest {

    @Autowired PaymentService payments;

    private static byte[] body(String eventId, UUID order, int amount) {
        return ("{\"id\":\"" + eventId + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""
                + order + "\",\"amount\":" + amount + "}}").getBytes(StandardCharsets.UTF_8);
    }

    private UUID placedOrder() {
        return insertOrder(customer(22.58, 88.37), restaurant(22.57, 88.36), "PLACED", false);
    }

    @Test
    void the_same_event_delivered_ten_times_in_parallel_is_applied_once() throws Exception {
        UUID order = placedOrder();
        byte[] payload = body("evt_1", order, 360);

        List<String> results = race(10, () -> payments.process(payload).result());

        assertThat(results.stream().filter("processed"::equals)).hasSize(1);
        assertThat(results.stream().filter("duplicate"::equals)).hasSize(9);
        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, order))
                .isEqualTo("ACCEPTED");
        assertThat(jdbc.queryForObject("SELECT paid FROM orders WHERE id = ?", Boolean.class, order)).isTrue();
        assertThat(count("SELECT count(*) FROM payment_events WHERE order_id = ?", order)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM order_events WHERE order_id = ? AND to_status = 'ACCEPTED'", order))
                .isEqualTo(1);
    }

    @Test
    void a_wrong_amount_is_rejected_and_the_order_stays_unpaid() {
        UUID order = placedOrder();

        assertThatThrownBy(() -> payments.process(body("evt_bad", order, 1)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getCode()).isEqualTo(ErrorCode.CONFLICT));

        assertThat(jdbc.queryForObject("SELECT paid FROM orders WHERE id = ?", Boolean.class, order)).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, order))
                .isEqualTo("PLACED");
        assertThat(count("SELECT count(*) FROM payment_events")).isZero();
    }

    @Test
    void a_second_payment_event_for_a_paid_order_changes_nothing() {
        UUID order = placedOrder();
        assertThat(payments.process(body("evt_1", order, 360)).result()).isEqualTo("processed");

        assertThat(payments.process(body("evt_2", order, 360)).result()).isEqualTo("already_paid");
        assertThat(count("SELECT count(*) FROM order_events WHERE order_id = ? AND to_status = 'ACCEPTED'", order))
                .isEqualTo(1);
    }

    @Test
    void an_event_for_an_unknown_order_is_a_404() {
        assertThatThrownBy(() -> payments.process(body("evt_x", UUID.randomUUID(), 360)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }
}