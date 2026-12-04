package com.insurbank.payment.application.port.in;

import java.time.Duration;
import java.util.Objects;

/** Kết quả {@link CreateManualPaymentUseCase}. Adapter web map 1-1 sang HTTP. */
public sealed interface ManualPaymentResult {

    /**
     * Đã có payment cho request này.
     *
     * @param replayed {@code true}: trả lại kết quả đã lưu, không gọi ngân hàng lần nữa
     */
    record Completed(PaymentView payment, boolean replayed) implements ManualPaymentResult {

        public Completed {
            Objects.requireNonNull(payment, "payment");
        }

        /** 201 khi đã có kết quả cuối; 202 khi chưa chắc (UNKNOWN/PROCESSING), client tra lại bằng GET. */
        public int responseStatus() {
            return payment.status().isTerminal() ? 201 : 202;
        }
    }

    /** Từ chối nghiệp vụ, đã lưu vào idempotency. */
    record Rejected(Rejection rejection, String detail, boolean replayed) implements ManualPaymentResult {

        public Rejected {
            Objects.requireNonNull(rejection, "rejection");
        }
    }

    /**
     * Request cùng khóa đang chạy, hoặc hợp đồng đang có lệnh tiền khác: chưa làm gì, KHÔNG lưu, client thử lại sau
     * {@code retryAfter}.
     */
    record Busy(Duration retryAfter) implements ManualPaymentResult {}

    /** Cùng Idempotency-Key nhưng nội dung khác lần đầu: không xử lý, không lưu (ADR-0006, 422). */
    record KeyReused() implements ManualPaymentResult {}
}
