package com.tomato.live.orders;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "order_events")
@Getter
@NoArgsConstructor
public class OrderEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private UUID orderId;

    @Enumerated(EnumType.STRING)
    private OrderStatus fromStatus;

    @Enumerated(EnumType.STRING)
    private OrderStatus toStatus;

    private UUID actorId;

    private Instant createdAt;

    public static OrderEvent of(UUID orderId, OrderStatus from, OrderStatus to, UUID actorId) {
        OrderEvent e = new OrderEvent();
        e.orderId = orderId;
        e.fromStatus = from;
        e.toStatus = to;
        e.actorId = actorId;
        e.createdAt = Instant.now();
        return e;
    }
}