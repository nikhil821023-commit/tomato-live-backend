package com.tomato.live.orders;

import com.tomato.live.auth.AuthUser;
import com.tomato.live.auth.Role;
import com.tomato.live.auth.User;
import com.tomato.live.auth.UserRepository;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.orders.OrderDtos.CreateOrderRequest;
import com.tomato.live.orders.OrderDtos.ItemRequest;
import com.tomato.live.orders.OrderDtos.StatusRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

@Service
public class OrderService {

    private final OrderRepository orders;
    private final OrderEventRepository events;
    private final OrderCreator creator;
    private final UserRepository users;
    private final ApplicationEventPublisher publisher;
    private final boolean requirePayment;

    public OrderService(OrderRepository orders, OrderEventRepository events, OrderCreator creator,
                        UserRepository users, ApplicationEventPublisher publisher,
                        @Value("${app.orders.require-payment}") boolean requirePayment) {
        this.orders = orders;
        this.events = events;
        this.creator = creator;
        this.users = users;
        this.publisher = publisher;
        this.requirePayment = requirePayment;
    }

    // ---------------------------------------------------------------- create

    /** Not @Transactional on purpose, see OrderCreator. */
    public Order create(AuthUser actor, String idempotencyKey, CreateOrderRequest req) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 100) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "Idempotency-Key must be 1 to 100 characters");
        }
        if ((req.deliveryLat() == null) != (req.deliveryLng() == null)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR,
                    "delivery_lat and delivery_lng must be sent together");
        }

        String hash = fingerprint(req);

        // Fast path: same customer + same key -> return the original order
        var existing = orders.findByCustomerIdAndIdempotencyKey(actor.id(), idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), hash);
        }

        User restaurant = users.findById(req.restaurantId())
                .filter(u -> u.getRole() == Role.RESTAURANT)
                .orElseThrow(() -> ApiException.notFound("Restaurant not found"));
        User customer = users.findById(actor.id())
                .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED, "User no longer exists"));

        Order order = new Order();
        order.setId(UUID.randomUUID());
        order.setCustomerId(customer.getId());
        order.setRestaurantId(restaurant.getId());
        order.setStatus(OrderStatus.PLACED);
        order.setPaid(false);
        order.setIdempotencyKey(idempotencyKey);
        order.setRequestHash(hash);
        order.setDeliveryLat(req.deliveryLat() != null ? req.deliveryLat() : customer.getLat());
        order.setDeliveryLng(req.deliveryLng() != null ? req.deliveryLng() : customer.getLng());

        BigDecimal total = BigDecimal.ZERO;
        for (ItemRequest i : req.items()) {
            order.getItems().add(new OrderItem(i.name().trim(), i.quantity(), i.price()));
            total = total.add(i.price().multiply(BigDecimal.valueOf(i.quantity())));
        }
        order.setTotal(total.setScale(2, RoundingMode.HALF_UP));

        try {
            return creator.insert(order);
        } catch (DataIntegrityViolationException race) {
            // Two parallel requests with the same key: the loser lands here
            return orders.findByCustomerIdAndIdempotencyKey(actor.id(), idempotencyKey)
                    .map(o -> replay(o, hash))
                    .orElseThrow(() -> race);
        }
    }

    private Order replay(Order existing, String hash) {
        if (!existing.getRequestHash().equals(hash)) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "Idempotency-Key was already used with a different request");
        }
        return existing;
    }

    private String fingerprint(CreateOrderRequest req) {
        StringBuilder sb = new StringBuilder()
                .append(req.restaurantId()).append('|')
                .append(req.deliveryLat()).append('|')
                .append(req.deliveryLng()).append('|');
        for (ItemRequest i : req.items()) {
            sb.append(i.name().trim()).append(':')
                    .append(i.quantity()).append(':')
                    .append(i.price().stripTrailingZeros().toPlainString()).append(';');
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ read

    @Transactional(readOnly = true)
    public Order get(AuthUser actor, UUID id) {
        Order order = orders.findById(id).orElseThrow(() -> ApiException.notFound("Order not found"));
        assertAccess(actor, order);
        return order;
    }

    // ---------------------------------------------------------------- status

    @Transactional
    public Order changeStatus(AuthUser actor, UUID id, StatusRequest req) {
        // Row lock: two simultaneous status changes on one order run one after the other
        Order order = orders.findByIdForUpdate(id).orElseThrow(() -> ApiException.notFound("Order not found"));
        assertAccess(actor, order);

        OrderStatus from = order.getStatus();
        OrderStatus to = req.status();

        if (from == OrderStatus.ACCEPTED && to == OrderStatus.ACCEPTED
                && OrderStateMachine.roleMayTarget(actor.role(), to)) {
            return order;
        }


        if (!OrderStateMachine.isLegal(from, to)) {
            throw new ApiException(ErrorCode.ILLEGAL_TRANSITION,
                    "Cannot move order from " + from + " to " + to);
        }
        if (!OrderStateMachine.roleMayTarget(actor.role(), to)) {
            throw ApiException.forbidden("Role " + actor.role() + " cannot set status " + to);
        }
        if (to == OrderStatus.CANCELLED && !OrderStateMachine.cancelAllowed(actor.role(), from)) {
            throw new ApiException(ErrorCode.ILLEGAL_TRANSITION,
                    "Role " + actor.role() + " cannot cancel an order that is " + from);
        }
        if (to == OrderStatus.ACCEPTED && requirePayment && !order.isPaid()) {
            throw new ApiException(ErrorCode.PAYMENT_REQUIRED, "Order cannot be accepted before payment succeeds");
        }
        if (to == OrderStatus.PICKED_UP && order.getRiderId() == null) {
            throw new ApiException(ErrorCode.CONFLICT, "No rider is assigned to this order");
        }

        order.setStatus(to);
        orders.save(order);
        events.save(OrderEvent.of(order.getId(), from, to, actor.id()));
        publisher.publishEvent(new OrderStatusChangedEvent(order.getId(), from, to));
        return order;
    }

    // ---------------------------------------------------------------- access

    private void assertAccess(AuthUser actor, Order order) {
        boolean allowed = switch (actor.role()) {
            case ADMIN -> true;
            case CUSTOMER -> order.getCustomerId().equals(actor.id());
            case RESTAURANT -> order.getRestaurantId().equals(actor.id());
            case RIDER -> actor.id().equals(order.getRiderId());
        };
        if (!allowed) {
            throw ApiException.forbidden("You do not have access to this order");
        }
    }
}