package com.tomato.live.tracking;

import com.tomato.live.auth.AuthUser;
import com.tomato.live.orders.OrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Tracking")
public class TrackingController {

    private final OrderService orders;
    private final TrackingHub hub;

    public TrackingController(OrderService orders, TrackingHub hub) {
        this.orders = orders;
        this.hub = hub;
    }

    @GetMapping("/{id}/track")
    @Operation(
            summary = "Live order tracking (Server-Sent Events)",
            description = "Streams text/event-stream. Auth: Authorization: Bearer <jwt>, or ?access_token=<jwt> "
                    + "for browser EventSource. Event names: snapshot (sent once on connect), "
                    + "status (order status or rider assignment changed), location (rider pinged). "
                    + "Every event's data is the full current state as JSON. Comment lines (keepalive) "
                    + "arrive every 15s. The stream ends after DELIVERED or CANCELLED.")
    public SseEmitter track(@AuthenticationPrincipal AuthUser user,
                            @PathVariable UUID id,
                            HttpServletResponse response) {
        orders.get(user, id);                       // 404 / 403 as normal JSON errors, before any streaming starts
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");   // stops nginx-style proxies from buffering the stream
        return hub.subscribe(id);
    }
}