package com.tomato.live.orders;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OrderDtos {

    private OrderDtos() {
    }

    public record ItemRequest(
            @NotBlank @Size(max = 120) String name,
            @JsonAlias("qty") @Min(1) @Max(100) int quantity,
            @JsonAlias({"unit_price", "unitPrice"}) @NotNull @DecimalMin("0.0") BigDecimal price
    ) {
    }

    public record CreateOrderRequest(
            @NotNull UUID restaurantId,
            @NotEmpty @Size(max = 50) @Valid List<ItemRequest> items,
            @DecimalMin("-90.0") @DecimalMax("90.0") Double deliveryLat,
            @DecimalMin("-180.0") @DecimalMax("180.0") Double deliveryLng
    ) {
    }

    public record StatusRequest(@NotNull OrderStatus status, @Size(max = 200) String reason) {
    }

    public record ItemResponse(String name, int quantity, BigDecimal price) {
    }

    public record OrderResponse(
            UUID id,
            OrderStatus status,
            BigDecimal total,
            boolean paid,
            UUID customerId,
            UUID restaurantId,
            UUID riderId,
            List<ItemResponse> items,
            Double deliveryLat,
            Double deliveryLng,
            Instant createdAt,
            Instant updatedAt
    ) {
        public static OrderResponse from(Order o) {
            return new OrderResponse(
                    o.getId(), o.getStatus(), o.getTotal(), o.isPaid(),
                    o.getCustomerId(), o.getRestaurantId(), o.getRiderId(),
                    o.getItems().stream()
                            .map(i -> new ItemResponse(i.getName(), i.getQuantity(), i.getUnitPrice()))
                            .toList(),
                    o.getDeliveryLat(), o.getDeliveryLng(),
                    o.getCreatedAt(), o.getUpdatedAt());
        }
    }
}