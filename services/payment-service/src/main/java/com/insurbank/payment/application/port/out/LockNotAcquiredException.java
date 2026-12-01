package com.insurbank.payment.application.port.out;

import java.time.Duration;

/**
 * Không lấy được khóa phân tán trong thời gian chờ: một luồng/pod khác đang xử lý cùng hợp đồng.
 *
 * <p>Chưa có gì được ghi hay gọi ra ngoài, nên an toàn để caller thử lại sau. Với luồng Kafka, consumer để lỗi này
 * nổi lên và Kafka giao lại message sau một khoảng backoff (ADR-0006: "không lấy được lock thì không xử lý").
 */
public class LockNotAcquiredException extends RuntimeException {

    private final String lockKey;

    public LockNotAcquiredException(String lockKey, Duration waited) {
        this(lockKey, waited, null);
    }

    public LockNotAcquiredException(String lockKey, Duration waited, Throwable cause) {
        super("Không lấy được khóa " + lockKey + " sau " + waited.toMillis() + " ms", cause);
        this.lockKey = lockKey;
    }

    public String lockKey() {
        return lockKey;
    }
}
