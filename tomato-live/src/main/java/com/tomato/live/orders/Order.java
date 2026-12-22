package com.tomato.live.orders;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "orders")
@Getter
@Setter
@NoArgsConstructor
public class Order {

    @Id
    private UUID id;

    @Version
    private Long version;

    private UUID customerId;
    private UUID restaurantId;

    /** Set by dispatch (Phase 4) when a rider accepts. */
    private UUID riderId;

    @Enumerated(EnumType.STRING)
    private OrderStatus status;

    private BigDecimal total;

    /** Flipped to true by the payment webhook (Phase 3). */
    private boolean paid;

    private Double deliveryLat;
    private Double deliveryLng;

    private String idempotencyKey;
    private String requestHash;

    private Instant createdAt;
    private Instant updatedAt;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "order_items", joinColumns = @JoinColumn(name = "order_id"))
    private List<OrderItem> items = new ArrayList<>();

    @PrePersist
    void onCreate() {
        createdAt = Instant.now();
        updatedAt = createdAt;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}