package com.tomato.live.dispatch;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.dispatch.DispatchEvents.OrderAssigned;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
public class OfferService {

    public enum Outcome {ACCEPTED, AT_CAPACITY, EXPIRED, UNAVAILABLE}

    public record AcceptResult(Outcome outcome, UUID offerId, UUID orderId, UUID riderId) {
    }

    public record OfferView(UUID offerId, UUID orderId, Instant expiresAt) {
    }

    private record OfferRow(UUID orderId, UUID riderId) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final DispatchQueue queue;
    private final ApplicationEventPublisher publisher;

    public OfferService(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager txManager,
                        DispatchQueue queue, ApplicationEventPublisher publisher) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.queue = queue;
        this.publisher = publisher;
    }

    // ------------------------------------------------------------------ list

    public List<OfferView> pending(UUID riderId) {
        return jdbc.query(
                "SELECT id, order_id, expires_at FROM dispatch_offers "
                        + "WHERE rider_id = :r AND status = 'PENDING' AND expires_at > clock_timestamp() "
                        + "ORDER BY offered_at",
                new MapSqlParameterSource("r", riderId),
                (rs, i) -> new OfferView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant()));
    }

    // ---------------------------------------------------------------- accept

    public AcceptResult accept(UUID riderId, UUID offerId) {
        AcceptResult r = tx.execute(status -> doAccept(riderId, offerId));
        return switch (r.outcome()) {
            case ACCEPTED -> r;
            case AT_CAPACITY -> {
                queue.enqueue(r.orderId());        // offer was declined; find another rider now
                throw new ApiException(ErrorCode.RIDER_AT_CAPACITY, "You are already carrying your maximum number of orders");
            }
            case EXPIRED -> {
                queue.enqueue(r.orderId());        // do not wait for the sweeper
                throw new ApiException(ErrorCode.OFFER_EXPIRED, "This offer has expired and the order moved on");
            }
            case UNAVAILABLE -> throw new ApiException(ErrorCode.OFFER_EXPIRED, "This offer is no longer available");
        };
    }

    /**
     * One transaction. Lock order: ORDER row, then OFFER row, then RIDER row, then order update.
     * Every step is a single conditional UPDATE, so the database, not Java, decides who wins.
     */
    private AcceptResult doAccept(UUID riderId, UUID offerId) {
        OfferRow offer = findOffer(offerId);
        if (offer == null || !offer.riderId().equals(riderId)) {
            throw ApiException.notFound("Offer not found");
        }
        UUID orderId = offer.orderId();
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("offer", offerId).addValue("rider", riderId).addValue("order", orderId);

        // 1. Lock the order. Dispatch, accept, cancel and status changes for this order now queue up behind us.
        jdbc.query("SELECT id FROM orders WHERE id = :order FOR UPDATE", p, (rs, i) -> rs.getObject(1, UUID.class));

        // 2. Claim the offer: only if still PENDING and not past its deadline (DB clock)
        int claimed = jdbc.update(
                "UPDATE dispatch_offers SET status = 'ACCEPTED', responded_at = clock_timestamp() "
                        + "WHERE id = :offer AND rider_id = :rider AND status = 'PENDING' "
                        + "AND expires_at > clock_timestamp()", p);
        if (claimed == 0) {
            String current = jdbc.queryForObject("SELECT status FROM dispatch_offers WHERE id = :offer", p, String.class);
            if ("ACCEPTED".equals(current)) {
                return result(Outcome.ACCEPTED, offerId, orderId, riderId);     // same rider retried: idempotent
            }
            boolean timedOut = "EXPIRED".equals(current) || "PENDING".equals(current);
            return result(timedOut ? Outcome.EXPIRED : Outcome.UNAVAILABLE, offerId, orderId, riderId);
        }

        // 3. Claim a capacity slot atomically: the WHERE clause is the limit
        int slot = jdbc.update(
                "UPDATE users SET active_load = active_load + 1 "
                        + "WHERE id = :rider AND role = 'RIDER' AND active_load < capacity", p);
        if (slot == 0) {
            jdbc.update("UPDATE dispatch_offers SET status = 'DECLINED', responded_at = clock_timestamp() "
                    + "WHERE id = :offer", p);
            return result(Outcome.AT_CAPACITY, offerId, orderId, riderId);      // commits the decline
        }

        // 4. Assign. Only a READY order with no rider can be assigned.
        int assigned = jdbc.update(
                "UPDATE orders SET rider_id = :rider, updated_at = clock_timestamp(), version = version + 1 "
                        + "WHERE id = :order AND status = 'READY' AND rider_id IS NULL", p);
        if (assigned == 0) {
            // Throwing rolls back steps 2 and 3 together: no half-finished assignment is ever visible
            throw new ApiException(ErrorCode.CONFLICT, "Order is no longer available for assignment");
        }

        publisher.publishEvent(new OrderAssigned(orderId, riderId));
        return result(Outcome.ACCEPTED, offerId, orderId, riderId);
    }

    private OfferRow findOffer(UUID offerId) {
        List<OfferRow> rows = jdbc.query(
                "SELECT order_id, rider_id FROM dispatch_offers WHERE id = :id",
                new MapSqlParameterSource("id", offerId),
                (rs, i) -> new OfferRow(rs.getObject("order_id", UUID.class), rs.getObject("rider_id", UUID.class)));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private AcceptResult result(Outcome outcome, UUID offerId, UUID orderId, UUID riderId) {
        return new AcceptResult(outcome, offerId, orderId, riderId);
    }
}