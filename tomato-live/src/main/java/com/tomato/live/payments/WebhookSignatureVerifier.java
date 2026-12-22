package com.tomato.live.payments;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Header format:  X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
 * The signature covers the RAW bytes of the request, so we never re-serialise the JSON before checking.
 */
@Component
public class WebhookSignatureVerifier {

    private final byte[] secret;
    private final long toleranceSeconds;

    public WebhookSignatureVerifier(@Value("${app.payments.webhook-secret}") String secret,
                                    @Value("${app.payments.tolerance-seconds}") long toleranceSeconds) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.toleranceSeconds = toleranceSeconds;
    }

    /** Throws INVALID_SIGNATURE (401) unless the header is well formed, correct and fresh. */
    public void verify(String header, byte[] rawBody) {
        if (header == null || header.isBlank()) {
            throw invalid("Missing X-Signature header");
        }

        Long timestamp = null;
        List<byte[]> candidates = new ArrayList<>();
        for (String part : header.split(",")) {
            int eq = part.indexOf('=');
            if (eq < 1) continue;
            String key = part.substring(0, eq).trim();
            String value = part.substring(eq + 1).trim();
            if (key.equals("t")) {
                try {
                    timestamp = Long.parseLong(value);
                } catch (NumberFormatException e) {
                    throw invalid("Malformed X-Signature header");
                }
            } else if (key.equals("v1")) {
                try {
                    candidates.add(HexFormat.of().parseHex(value));
                } catch (IllegalArgumentException ignored) {
                    // a malformed candidate simply cannot match
                }
            }
        }
        if (timestamp == null || candidates.isEmpty()) {
            throw invalid("Malformed X-Signature header");
        }

        byte[] expected = hmac(timestamp, rawBody);
        boolean match = false;
        for (byte[] candidate : candidates) {
            match |= MessageDigest.isEqual(expected, candidate);     // constant-time compare
        }
        if (!match) {
            throw invalid("Signature mismatch");
        }

        // Checked after the signature so a forger learns nothing about our clock rules
        long skew = Math.abs(Instant.now().getEpochSecond() - timestamp);
        if (skew > toleranceSeconds) {
            throw invalid("Timestamp outside the allowed tolerance");
        }
    }

    private byte[] hmac(long timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private ApiException invalid(String message) {
        return new ApiException(ErrorCode.INVALID_SIGNATURE, message);
    }
}