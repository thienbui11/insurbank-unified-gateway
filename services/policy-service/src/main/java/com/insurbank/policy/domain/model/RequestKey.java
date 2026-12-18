package com.insurbank.policy.domain.model;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Định danh request duyệt claim cho idempotency (ADR-0006): {@code clientId} lấy từ JWT, khóa từ header
 * {@code Idempotency-Key}, {@code requestHash} = SHA-256 nội dung chuẩn hóa (64 ký tự hex).
 */
public record RequestKey(String clientId, String idempotencyKey, String requestHash) {

    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");

    public RequestKey {
        requireText(clientId, "clientId", 64);
        requireText(idempotencyKey, "idempotencyKey", 128);
        Objects.requireNonNull(requestHash, "requestHash");
        if (!SHA256_HEX.matcher(requestHash).matches()) {
            throw new IllegalArgumentException("requestHash phải là SHA-256 hex");
        }
    }

    private static void requireText(String value, String name, int maxLength) {
        Objects.requireNonNull(value, name);
        if (value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException(name + " phải có 1-" + maxLength + " ký tự");
        }
    }
}
