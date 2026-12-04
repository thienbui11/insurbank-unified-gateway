package com.insurbank.payment.application.port.out;

import com.insurbank.payment.application.port.in.PaymentView;
import com.insurbank.payment.application.port.in.Rejection;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Bảng {@code payment.idempotency_key} (V2, ADR-0006): mỗi {@code (clientId, Idempotency-Key)} chỉ được xử lý một
 * lần. Mọi method chạy trong transaction do use case mở.
 */
public interface IdempotencyPort {

    /** Lease: quá hạn mà vẫn {@code IN_PROGRESS} nghĩa là request trước đã chết, request sau được tiếp quản. */
    Duration LEASE = Duration.ofSeconds(30);

    /** Bản ghi có hiệu lực 24 giờ, sau đó job dọn theo {@code expires_at}. */
    Duration RETENTION = Duration.ofHours(24);

    /**
     * Giành quyền xử lý khóa. Phải chạy trong transaction RIÊNG và commit ngay, để request song song cùng khóa nhìn
     * thấy bản ghi {@code IN_PROGRESS}.
     */
    Claim claim(IdempotencyKey key, String requestHash, Instant now);

    /**
     * Ghi kết quả cuối. Chạy trong CÙNG transaction với kết quả trừ tiền (TX2, ADR-0007), nên không bao giờ có cảnh
     * tiền đã trừ mà khóa vẫn {@code IN_PROGRESS} hoặc ngược lại.
     *
     * @return {@code false} nếu khóa đã được ghi kết quả trước đó (request tiếp quản sau khi hết lease đã ghi trước).
     *     Không ném lỗi: không được làm hỏng commit của kết quả trừ tiền.
     */
    boolean complete(IdempotencyKey key, StoredResponse response, Instant now);

    /** Xóa khóa còn {@code IN_PROGRESS} để client gửi lại được (lỗi 5xx, lỗi tạm thời). */
    void release(IdempotencyKey key);

    record IdempotencyKey(String clientId, String key) {

        public IdempotencyKey {
            Objects.requireNonNull(clientId, "clientId");
            Objects.requireNonNull(key, "key");
        }

        @Override
        public String toString() {
            return "IdempotencyKey[clientId=" + clientId + "]";
        }
    }

    /** Kết quả {@link #claim}, đúng các hàng trong bảng của ADR-0006. */
    sealed interface Claim {

        /** Chèn được bản ghi mới, hoặc tiếp quản bản ghi hết lease. */
        record Acquired(boolean takenOver) implements Claim {}

        /** Đã {@code COMPLETED}: trả lại response đã lưu. */
        record Replay(StoredResponse response) implements Claim {}

        /** Request đầu còn đang chạy (lease còn hạn). */
        record InProgress(Instant lockedUntil) implements Claim {}

        /** Cùng khóa, khác {@code request_hash}. */
        record RequestMismatch() implements Claim {}
    }

    /**
     * Response được lưu: hoặc một payment, hoặc một lỗi nghiệp vụ. Chỉ lưu kết quả cuối của request (2xx, 4xx nghiệp
     * vụ), không lưu lỗi tạm thời.
     */
    record StoredResponse(int status, PaymentView payment, Rejection rejection, String detail) {

        public StoredResponse {
            if ((payment == null) == (rejection == null)) {
                throw new IllegalArgumentException("StoredResponse phải có đúng một trong payment hoặc rejection");
            }
        }

        public static StoredResponse of(PaymentView payment, int status) {
            return new StoredResponse(status, payment, null, null);
        }

        public static StoredResponse of(Rejection rejection, String detail) {
            return new StoredResponse(rejection.responseStatus(), null, rejection, detail);
        }
    }
}
