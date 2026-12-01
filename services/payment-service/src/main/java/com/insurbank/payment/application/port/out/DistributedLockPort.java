package com.insurbank.payment.application.port.out;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * Khóa phân tán giữa các pod (ADR-0006, lớp 1 trong 3 lớp chống trừ trùng).
 *
 * <p>Mục đích duy nhất là <b>giảm tranh chấp</b>: hai pod cùng xử lý một hợp đồng thì một pod chờ, thay vì cả hai
 * cùng ghi DB rồi một bên thua ràng buộc. Lock KHÔNG phải cơ chế đảm bảo đúng đắn: nó có thể mất (GC pause, Redis
 * failover) nên use case vẫn phải dựa vào inbox, khóa idempotency và partial unique index trong DB.
 */
public interface DistributedLockPort {

    /**
     * Chạy {@code action} trong khi giữ khóa {@code key}; nhả khóa khi xong, kể cả khi {@code action} ném lỗi.
     *
     * @param waitTime thời gian chờ tối đa để lấy khóa
     * @return kết quả của {@code action}
     * @throws LockNotAcquiredException không lấy được khóa trong {@code waitTime}; {@code action} chưa chạy
     */
    <T> T callWithLock(String key, Duration waitTime, Supplier<T> action);
}
