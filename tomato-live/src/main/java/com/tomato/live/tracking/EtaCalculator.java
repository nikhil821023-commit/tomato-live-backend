package com.tomato.live.tracking;

import com.tomato.live.orders.OrderStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
public class EtaCalculator {

    public record Eta(Integer seconds, Instant at, String stage) {
        static Eta none(String stage) {
            return new Eta(null, null, stage);
        }

        static Eta in(int seconds, String stage) {
            return new Eta(seconds, Instant.now().plusSeconds(seconds), stage);
        }
    }

    private final double speedKmh;
    private final double roadFactor;
    private final int handoverSeconds;

    public EtaCalculator(@Value("${app.tracking.speed-kmh:20}") double speedKmh,
                         @Value("${app.tracking.road-factor:1.3}") double roadFactor,
                         @Value("${app.tracking.handover-seconds:120}") int handoverSeconds) {
        this.speedKmh = speedKmh;
        this.roadFactor = roadFactor;
        this.handoverSeconds = handoverSeconds;
    }

    /** Missing data never produces a made-up number: the ETA is simply null for that stage. */
    public Eta compute(OrderStatus status, boolean riderAssigned,
                       LatLng rider, LatLng pickup, LatLng destination) {
        return switch (status) {
            case PLACED -> Eta.none("AWAITING_PAYMENT");
            case ACCEPTED -> Eta.none("PREPARING");
            case CANCELLED -> Eta.none("CANCELLED");
            case DELIVERED -> Eta.in(0, "DELIVERED");
            case READY -> {
                if (!riderAssigned) yield Eta.none("WAITING_FOR_RIDER");
                if (rider == null || pickup == null || destination == null) yield Eta.none("TO_RESTAURANT");
                yield Eta.in(travel(rider, pickup) + handoverSeconds + travel(pickup, destination),
                        "TO_RESTAURANT");
            }
            case PICKED_UP -> {
                if (rider == null || destination == null) yield Eta.none("TO_CUSTOMER");
                yield Eta.in(travel(rider, destination), "TO_CUSTOMER");
            }
        };
    }

    private int travel(LatLng a, LatLng b) {
        double hours = (a.distanceKm(b) * roadFactor) / speedKmh;
        return (int) Math.ceil(hours * 3600);
    }
}