package com.tomato.live.payments;

import com.tomato.live.payments.PaymentDtos.WebhookResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments")
public class PaymentController {

    private final WebhookSignatureVerifier verifier;
    private final PaymentService payments;

    public PaymentController(WebhookSignatureVerifier verifier, PaymentService payments) {
        this.verifier = verifier;
        this.payments = payments;
    }

    /**
     * Public endpoint: no JWT, the signature is the authentication.
     * The body is taken as raw bytes because the HMAC is computed over exactly what was sent.
     */
    @PostMapping("/webhook")
    public WebhookResponse webhook(
            @RequestHeader(value = "X-Signature", required = false) String signature,
            @RequestBody(required = false) byte[] rawBody) {
        byte[] body = rawBody != null ? rawBody : new byte[0];
        verifier.verify(signature, body);
        return payments.process(body);
    }
}