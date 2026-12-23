package com.tomato.live;

import com.tomato.live.auth.AuthUser;
import com.tomato.live.auth.Role;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.orders.OrderDtos.CreateOrderRequest;
import com.tomato.live.orders.OrderDtos.ItemRequest;
import com.tomato.live.orders.OrderService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderIdempotencyTest extends AbstractIntegrationTest {

    @Autowired OrderService orders;

    private CreateOrderRequest request(UUID restaurant, int quantity) {
        return new CreateOrderRequest(restaurant,
                List.of(new ItemRequest("Biryani", quantity, new BigDecimal("180"))), null, null);
    }

    @Test
    void ten_parallel_requests_with_one_key_create_one_order() throws Exception {
        UUID cust = customer(22.58, 88.37);
        UUID rest = restaurant(22.57, 88.36);
        AuthUser actor = new AuthUser(cust, Role.CUSTOMER);
        CreateOrderRequest req = request(rest, 2);

        List<UUID> ids = race(10, () -> orders.create(actor, "key-1", req).getId());

        assertThat(Set.copyOf(ids)).hasSize(1);
        assertThat(count("SELECT count(*) FROM orders WHERE customer_id = ?", cust)).isEqualTo(1);
    }

    @Test
    void a_retry_returns_the_original_order() {
        UUID cust = customer(22.58, 88.37);
        UUID rest = restaurant(22.57, 88.36);
        AuthUser actor = new AuthUser(cust, Role.CUSTOMER);

        UUID first = orders.create(actor, "key-1", request(rest, 2)).getId();
        UUID second = orders.create(actor, "key-1", request(rest, 2)).getId();

        assertThat(second).isEqualTo(first);
    }

    @Test
    void the_same_key_with_a_different_body_is_a_conflict() {
        UUID cust = customer(22.58, 88.37);
        UUID rest = restaurant(22.57, 88.36);
        AuthUser actor = new AuthUser(cust, Role.CUSTOMER);

        orders.create(actor, "key-1", request(rest, 2));

        assertThatThrownBy(() -> orders.create(actor, "key-1", request(rest, 5)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getCode()).isEqualTo(ErrorCode.CONFLICT));
    }

    @Test
    void two_customers_may_use_the_same_key() {
        UUID rest = restaurant(22.57, 88.36);
        AuthUser a = new AuthUser(customer(22.58, 88.37), Role.CUSTOMER);
        AuthUser b = new AuthUser(customer(22.59, 88.38), Role.CUSTOMER);

        UUID first = orders.create(a, "same-key", request(rest, 1)).getId();
        UUID second = orders.create(b, "same-key", request(rest, 1)).getId();

        assertThat(second).isNotEqualTo(first);
    }
}