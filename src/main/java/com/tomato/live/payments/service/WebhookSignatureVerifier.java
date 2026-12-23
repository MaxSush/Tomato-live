package com.tomato.live.payments.service;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.payments.config.PaymentProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;

@Component
public class WebhookSignatureVerifier {

    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final byte[] secretBytes;
    private final long toleranceSeconds;

    public WebhookSignatureVerifier(PaymentProperties properties)
    {
        if (properties.webhookSecret() == null || properties.webhookSecret().isBlank()) {
            throw new IllegalArgumentException("app.payments.webhook-secret must not be blank");
        }
        this.secretBytes = properties.webhookSecret().getBytes(StandardCharsets.UTF_8);
        this.toleranceSeconds = properties.webhookToleranceSeconds();
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw unauthorized("Missing X-Signature header");
        }

        String timestampPart = null;
        String signaturePart = null;
        for (String segment : signatureHeader.split(",")) {
            String trimmed = segment.trim();
            if (trimmed.startsWith("t=")) {
                timestampPart = trimmed.substring(2).trim();
            } else if (trimmed.startsWith("v1=")) {
                signaturePart = trimmed.substring(3).trim();
            }
        }

        if (timestampPart == null || timestampPart.isEmpty() || signaturePart == null || signaturePart.isEmpty()) {
            throw unauthorized("Malformed X-Signature header");
        }

        long timestampSeconds;
        try {
            timestampSeconds = Long.parseLong(timestampPart);
        } catch (NumberFormatException ex) {
            throw unauthorized("Invalid webhook timestamp");
        }

        long nowSeconds = Instant.now().getEpochSecond();
        if (timestampSeconds < nowSeconds - toleranceSeconds || timestampSeconds > nowSeconds + toleranceSeconds) {
            throw unauthorized("Webhook timestamp is outside the allowed tolerance window");
        }

        String expectedHex = computeHmacHex(timestampPart, rawBody);
        byte[] expectedBytes = expectedHex.getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = signaturePart.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);

        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            throw unauthorized("Invalid webhook signature");
        }

    }

    public String computeHmacHex(String timestampSeconds, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALGORITHM));
            mac.update(timestampSeconds.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) '.');
            mac.update(rawBody);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", ex);
        }
    }

    private ApiException unauthorized(String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE", message);
    }
}
