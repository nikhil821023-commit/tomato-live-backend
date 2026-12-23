package com.tomato.live;

import com.tomato.live.auth.Role;
import com.tomato.live.orders.OrderStateMachine;
import com.tomato.live.orders.OrderStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static com.tomato.live.orders.OrderStatus.*;
import static org.assertj.core.api.Assertions.assertThat;

class OrderStateMachineTest {

    @Test
    void the_happy_path_is_legal() {
        assertThat(OrderStateMachine.isLegal(PLACED, ACCEPTED)).isTrue();
        assertThat(OrderStateMachine.isLegal(ACCEPTED, READY)).isTrue();
        assertThat(OrderStateMachine.isLegal(READY, PICKED_UP)).isTrue();
        assertThat(OrderStateMachine.isLegal(PICKED_UP, DELIVERED)).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
            "PLACED,READY", "PLACED,PICKED_UP", "PLACED,DELIVERED",
            "ACCEPTED,PICKED_UP", "ACCEPTED,DELIVERED", "READY,ACCEPTED", "READY,DELIVERED",
            "PICKED_UP,READY", "PICKED_UP,CANCELLED",
            "DELIVERED,CANCELLED", "DELIVERED,PLACED", "CANCELLED,ACCEPTED", "CANCELLED,PLACED"
    })
    void skipping_going_backwards_and_leaving_a_final_state_are_illegal(OrderStatus from, OrderStatus to) {
        assertThat(OrderStateMachine.isLegal(from, to)).isFalse();
    }

    @Test
    void cancellation_windows_depend_on_the_role() {
        assertThat(OrderStateMachine.cancelAllowed(Role.CUSTOMER, PLACED)).isTrue();
        assertThat(OrderStateMachine.cancelAllowed(Role.CUSTOMER, ACCEPTED)).isTrue();
        assertThat(OrderStateMachine.cancelAllowed(Role.CUSTOMER, READY)).isFalse();

        assertThat(OrderStateMachine.cancelAllowed(Role.RESTAURANT, READY)).isTrue();
        assertThat(OrderStateMachine.cancelAllowed(Role.RESTAURANT, PICKED_UP)).isFalse();

        assertThat(OrderStateMachine.cancelAllowed(Role.RIDER, PLACED)).isFalse();
        assertThat(OrderStateMachine.cancelAllowed(Role.ADMIN, READY)).isTrue();
    }

    @Test
    void each_role_can_only_request_its_own_statuses() {
        assertThat(OrderStateMachine.roleMayTarget(Role.RIDER, PICKED_UP)).isTrue();
        assertThat(OrderStateMachine.roleMayTarget(Role.RIDER, READY)).isFalse();
        assertThat(OrderStateMachine.roleMayTarget(Role.CUSTOMER, ACCEPTED)).isFalse();
        assertThat(OrderStateMachine.roleMayTarget(Role.RESTAURANT, DELIVERED)).isFalse();
        assertThat(OrderStateMachine.roleMayTarget(Role.ADMIN, DELIVERED)).isTrue();
    }
}