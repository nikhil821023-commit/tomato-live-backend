package com.tomato.live.payments;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.orders.Order;
import com.tomato.live.orders.OrderEvent;
import com.tomato.live.orders.OrderEventRepository;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.orders.OrderStatusChangedEvent;
import com.tomato.live.payments.PaymentDtos.WebhookResponse;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.UUID;

@Service
public class PaymentService {

    private static final String PAYMENT_SUCCEEDED = "payment.succeeded";

    private final JdbcTemplate jdbc;
    private final OrderRepository orders;
    private final OrderEventRepository events;
    private final ApplicationEventPublisher publisher;
    private final ObjectMapper mapper;

    public PaymentService(JdbcTemplate jdbc, OrderRepository orders, OrderEventRepository events,
                          ApplicationEventPublisher publisher, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.events = events;
        this.publisher = publisher;
        this.mapper = mapper;
    }

    /** Called only AFTER the signature has been verified. */
    @Transactional
    public WebhookResponse process(byte[] rawBody) {
        JsonNode root = parse(rawBody);
        String eventId = requiredText(root, "id");
        String type = requiredText(root, "type");

        if (!PAYMENT_SUCCEEDED.equals(type)) {
            // Valid, signed, but not something we act on
            return new WebhookResponse(true, "ignored", null, null);
        }

        JsonNode data = root.get("data");
        if (data == null || !data.isObject()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "Missing field: data");
        }
        UUID orderId = parseUuid(requiredText(data, "order_id"));
        BigDecimal amount = parseAmount(data.get("amount"));

        // 1. Row lock: events for the same order are processed one after the other
        Order order = orders.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found"));

        if (order.getTotal().compareTo(amount) != 0) {
            throw new ApiException(ErrorCode.CONFLICT, "Payment amount does not match the order total");
        }

        // 2. Claim the event id. Replays (and parallel duplicates, which wait on the unique index) get 0 rows.
        int claimed = jdbc.update(
                "INSERT INTO payment_events (id, type, order_id, amount) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (id) DO NOTHING",
                eventId, type, orderId, amount);
        if (claimed == 0) {
            return new WebhookResponse(true, "duplicate", orderId, order.getStatus());
        }

        // 3. A second successful payment event for an already-paid order changes nothing
        if (order.isPaid()) {
            return new WebhookResponse(true, "already_paid", orderId, order.getStatus());
        }

        // 4. Mark paid, and accept the order if it is still waiting for payment
        order.setPaid(true);
        if (order.getStatus() == OrderStatus.PLACED) {
            order.setStatus(OrderStatus.ACCEPTED);
            events.save(OrderEvent.of(orderId, OrderStatus.PLACED, OrderStatus.ACCEPTED, null));
            publisher.publishEvent(new OrderStatusChangedEvent(orderId, OrderStatus.PLACED, OrderStatus.ACCEPTED));
        }
        // (a payment landing on a CANCELLED order is recorded as paid; refunds are out of scope)
        orders.save(order);

        return new WebhookResponse(true, "processed", orderId, order.getStatus());
    }

    // ----------------------------------------------------------------- parse

    private JsonNode parse(byte[] raw) {
        try {
            JsonNode node = mapper.readTree(raw);
            if (node == null || !node.isObject()) {
                throw ApiException.badRequest("Webhook body must be a JSON object");
            }
            return node;
        } catch (JsonProcessingException e) {
            throw ApiException.badRequest("Webhook body is not valid JSON");
        } catch (java.io.IOException e) {
            throw ApiException.badRequest("Could not read webhook body");
        }
    }

    private String requiredText(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || !v.isTextual() || v.asText().isBlank() || v.asText().length() > 100) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "Missing or invalid field: " + field);
        }
        return v.asText();
    }

    private UUID parseUuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "order_id is not a valid id");
        }
    }

    private BigDecimal parseAmount(JsonNode n) {
        if (n == null || !(n.isNumber() || n.isTextual())) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "Missing or invalid field: amount");
        }
        try {
            BigDecimal value = n.isNumber() ? n.decimalValue() : new BigDecimal(n.asText().trim());
            if (value.signum() < 0) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR, "amount must not be negative");
            }
            return value;
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "amount is not a number");
        }
    }
}