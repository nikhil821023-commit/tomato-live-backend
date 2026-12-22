package com.tomato.live.orders;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class OrderCreator {

    private final OrderRepository orders;
    private final OrderEventRepository events;

    public OrderCreator(OrderRepository orders, OrderEventRepository events) {
        this.orders = orders;
        this.events = events;
    }

    @Transactional
    public Order insert(Order order) {
        // flush now so a duplicate idempotency key fails here, not at commit time
        Order saved = orders.saveAndFlush(order);
        events.save(OrderEvent.of(saved.getId(), null, OrderStatus.PLACED, saved.getCustomerId()));
        return saved;
    }
}