package com.tomato.live.support;

import com.tomato.live.auth.AuthUser;
import com.tomato.live.support.SupportDtos.AskRequest;
import com.tomato.live.support.SupportDtos.AskResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/support")
@Tag(name = "AI support")
public class SupportController {

    private final SupportService support;

    public SupportController(SupportService support) {
        this.support = support;
    }

    @PostMapping("/ask")
    @PreAuthorize("hasAnyRole('CUSTOMER','ADMIN')")
    @Operation(summary = "Ask about an order ('where is my order?', 'why is it late?')",
            description = "Answers are grounded in real order data through tool calls. "
                    + "order_id is optional for customers (defaults to their current order). "
                    + "status, eta_seconds, late and delay_category always come from the database, never from the model.")
    public AskResponse ask(@AuthenticationPrincipal AuthUser user, @Valid @RequestBody AskRequest req) {
        return support.ask(user, req);
    }
}