package com.tomato.live.orders;

import com.tomato.live.auth.Role;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static com.tomato.live.orders.OrderStatus.*;

public final class OrderStateMachine {

    private static final Map<OrderStatus, Set<OrderStatus>> LEGAL = new EnumMap<>(OrderStatus.class);

    static {
        LEGAL.put(PLACED, EnumSet.of(ACCEPTED, CANCELLED));
        LEGAL.put(ACCEPTED, EnumSet.of(READY, CANCELLED));
        LEGAL.put(READY, EnumSet.of(PICKED_UP, CANCELLED));
        LEGAL.put(PICKED_UP, EnumSet.of(DELIVERED));          // no cancelling once food is on the road
        LEGAL.put(DELIVERED, EnumSet.noneOf(OrderStatus.class));
        LEGAL.put(CANCELLED, EnumSet.noneOf(OrderStatus.class));
    }

    private OrderStateMachine() {
    }

    public static boolean isLegal(OrderStatus from, OrderStatus to) {
        return LEGAL.get(from).contains(to);
    }

    /** Which target statuses each role is allowed to request at all. */
    public static boolean roleMayTarget(Role role, OrderStatus to) {
        return switch (role) {
            case ADMIN -> true;
            case RESTAURANT -> to == ACCEPTED || to == READY || to == CANCELLED;
            case RIDER -> to == PICKED_UP || to == DELIVERED;
            case CUSTOMER -> to == CANCELLED;
        };
    }

    public static boolean cancelAllowed(Role role, OrderStatus from) {
        return switch (role) {
            case ADMIN -> true;
            case RESTAURANT -> from == PLACED || from == ACCEPTED || from == READY;
            case CUSTOMER -> from == PLACED || from == ACCEPTED;
            case RIDER -> false;
        };
    }
}