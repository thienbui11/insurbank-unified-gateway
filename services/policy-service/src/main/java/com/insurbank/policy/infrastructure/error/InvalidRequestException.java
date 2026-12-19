package com.insurbank.policy.infrastructure.error;

/**
 * Đầu vào sai mà Bean Validation không bắt được (header, mã claim, mã tiền tệ). Luôn thành 400 với {@code code} cho
 * sẵn.
 */
public class InvalidRequestException extends RuntimeException {

    private final String code;

    public InvalidRequestException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
