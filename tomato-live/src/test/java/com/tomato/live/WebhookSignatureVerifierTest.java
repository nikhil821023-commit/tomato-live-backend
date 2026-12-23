package com.tomato.live;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.payments.WebhookSignatureVerifier;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;

class WebhookSignatureVerifierTest {

    private static final String SECRET = "whsec_aiopen_r2_test";
    private static final String BODY = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"x\",\"amount\":360}}";

    private final WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(SECRET, 300);

    private static String sign(String secret, long t, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal((t + "." + body).getBytes(StandardCharsets.UTF_8)));
    }

    private static String header(long t, String sig) {
        return "t=" + t + ",v1=" + sig;
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }

    private void assertRejected(String header, String body) {
        assertThatThrownBy(() -> verifier.verify(header, body.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getCode()).isEqualTo(ErrorCode.INVALID_SIGNATURE));
    }

    @Test
    void a_correct_fresh_signature_is_accepted() throws Exception {
        long t = now();
        assertThatCode(() -> verifier.verify(header(t, sign(SECRET, t, BODY)), BODY.getBytes(StandardCharsets.UTF_8)))
                .doesNotThrowAnyException();
    }

    @Test
    void a_changed_body_is_rejected() throws Exception {
        long t = now();
        assertRejected(header(t, sign(SECRET, t, BODY)), BODY.replace("360", "1"));
    }

    @Test
    void a_signature_made_with_the_wrong_secret_is_rejected() throws Exception {
        long t = now();
        assertRejected(header(t, sign("not-the-secret", t, BODY)), BODY);
    }

    @Test
    void an_old_timestamp_is_rejected_even_with_a_valid_signature() throws Exception {
        long t = now() - 3600;
        assertRejected(header(t, sign(SECRET, t, BODY)), BODY);
    }

    @Test
    void a_timestamp_far_in_the_future_is_rejected() throws Exception {
        long t = now() + 3600;
        assertRejected(header(t, sign(SECRET, t, BODY)), BODY);
    }

    @Test
    void a_signature_cannot_be_moved_to_a_newer_timestamp() throws Exception {
        long old = now() - 3600;
        assertRejected(header(now(), sign(SECRET, old, BODY)), BODY);
    }

    @Test
    void missing_and_malformed_headers_are_rejected() {
        assertRejected(null, BODY);
        assertRejected("", BODY);
        assertRejected("garbage", BODY);
        assertRejected("t=abc,v1=00", BODY);
        assertRejected("t=" + now(), BODY);
    }

    @Test
    void one_valid_signature_among_several_is_enough() throws Exception {
        long t = now();
        String h = "t=" + t + ",v1=" + sign("old-secret", t, BODY) + ",v1=" + sign(SECRET, t, BODY);
        assertThatCode(() -> verifier.verify(h, BODY.getBytes(StandardCharsets.UTF_8))).doesNotThrowAnyException();
    }
}