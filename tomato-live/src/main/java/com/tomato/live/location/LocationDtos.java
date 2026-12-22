package com.tomato.live.location;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.UUID;

public final class LocationDtos {

    private LocationDtos() {
    }

    public record PingRequest(
            @JsonAlias("latitude") @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @JsonAlias({"longitude", "lon"}) @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {
    }

    public record PingResponse(UUID riderId, double lat, double lng, Instant recordedAt) {
    }

    public record PositionResponse(UUID riderId, double lat, double lng, Instant lastSeenAt, boolean online) {
    }

    public record NearbyResponse(UUID riderId, double distanceKm, double lat, double lng) {
    }
}