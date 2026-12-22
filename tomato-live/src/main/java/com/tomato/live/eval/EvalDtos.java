package com.tomato.live.eval;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.util.List;
import java.util.UUID;

public final class EvalDtos {

    private EvalDtos() {
    }

    public record Near(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {
    }

    public record ActorsRequest(
            @Min(0) @Max(2000) Integer riders,
            @Min(0) @Max(2000) Integer restaurants,
            @Min(0) @Max(2000) Integer customers,
            @NotNull @Valid Near near,
            @Min(1) @Max(10) Integer riderCapacity      // JSON: rider_capacity
    ) {
    }

    public record RiderActor(UUID id, String token, int capacity) {
    }

    public record Actor(UUID id, String token) {
    }

    public record ActorsResponse(List<RiderActor> riders, List<Actor> restaurants, List<Actor> customers) {
    }
}