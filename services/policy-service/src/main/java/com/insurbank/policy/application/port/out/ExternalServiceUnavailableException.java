package com.insurbank.policy.application.port.out;

import java.time.Duration;
import java.util.Objects;

/**
 * Dịch vụ ngoài (AI, Payment, máy chủ token) không trả lời, trả 5xx, timeout hoặc circuit breaker đang mở. Lỗi tạm
 * thời: bên gọi hẹn lại, không coi là kết luận về hồ sơ.
 */
public class ExternalServiceUnavailableException extends RuntimeException {

    private final transient Duration retryAfter;

    /**
     * Thông báo có tên loại lỗi gốc để người trực phân biệt Keycloak với dịch vụ được gọi. Không có nội dung lỗi: phản
     * hồi của dịch vụ ngoài có thể chứa dữ liệu hồ sơ.
     *
     * @param retryAfter gợi ý của dịch vụ (header {@code Retry-After}); {@code null} nếu không có
     */
    public ExternalServiceUnavailableException(String service, Duration retryAfter, Throwable cause) {
        super(Objects.requireNonNull(service) + " không sẵn sàng"
                + (cause == null ? "" : " (" + cause.getClass().getSimpleName() + ")"), cause);
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
