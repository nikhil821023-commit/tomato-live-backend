package com.tomato.live.location;

import com.tomato.live.auth.AuthUser;
import com.tomato.live.auth.Role;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.location.LocationDtos.*;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Rider location")
public class LocationController {

    private final RiderLocationStore store;
    private final ApplicationEventPublisher publisher;
    private final double defaultRadiusKm;

    public LocationController(RiderLocationStore store, ApplicationEventPublisher publisher,
                              @Value("${app.dispatch.radius-km}") double defaultRadiusKm) {
        this.store = store;
        this.publisher = publisher;
        this.defaultRadiusKm = defaultRadiusKm;
    }

    /** Rider app calls this every ~5 seconds. Redis only: no database read or write. */
    @PostMapping("/{id}/location")
    public PingResponse ping(@AuthenticationPrincipal AuthUser user,
                             @PathVariable UUID id,
                             @Valid @RequestBody PingRequest req) {
        assertSelfOrAdmin(user, id);
        long now = System.currentTimeMillis();
        store.record(id, req.lat(), req.lng(), now);
        Instant at = Instant.ofEpochMilli(now);
        publisher.publishEvent(new RiderLocationUpdatedEvent(id, req.lat(), req.lng(), at));
        return new PingResponse(id, req.lat(), req.lng(), at);
    }

    @GetMapping("/{id}/location")
    public PositionResponse position(@AuthenticationPrincipal AuthUser user, @PathVariable UUID id) {
        assertSelfOrAdmin(user, id);
        return store.position(id)
                .map(p -> new PositionResponse(p.riderId(), p.lat(), p.lng(), p.lastSeenAt(), p.online()))
                .orElseThrow(() -> ApiException.notFound("No location for this rider (never pinged, or went offline)"));
    }

    /** Admin/debug view of the nearest-rider query that dispatch uses in Phase 4. */
    @GetMapping("/nearby")
    @PreAuthorize("hasRole('ADMIN')")
    public List<NearbyResponse> nearby(@RequestParam double lat,
                                       @RequestParam double lng,
                                       @RequestParam(name = "radius_km", required = false) Double radiusKm,
                                       @RequestParam(defaultValue = "20") int limit) {
        if (lat < -90 || lat > 90 || lng < -180 || lng > 180) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "lat or lng out of range");
        }
        double radius = radiusKm != null ? radiusKm : defaultRadiusKm;
        if (radius <= 0 || radius > 50) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "radius_km must be between 0 and 50");
        }
        return store.findNearby(lat, lng, radius, Math.max(1, Math.min(limit, 100))).stream()
                .map(r -> new NearbyResponse(r.riderId(), r.distanceKm(), r.lat(), r.lng()))
                .toList();
    }

    private void assertSelfOrAdmin(AuthUser user, UUID riderId) {
        if (user.role() == Role.ADMIN) return;
        if (user.role() != Role.RIDER || !user.id().equals(riderId)) {
            throw ApiException.forbidden("You can only access your own location");
        }
    }
}