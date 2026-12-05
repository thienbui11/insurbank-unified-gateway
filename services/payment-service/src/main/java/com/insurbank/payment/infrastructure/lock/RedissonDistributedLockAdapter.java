package com.insurbank.payment.infrastructure.lock;

import com.insurbank.payment.application.port.out.DistributedLockPort;
import com.insurbank.payment.application.port.out.LockNotAcquiredException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@link DistributedLockPort} bằng Redisson {@link RLock} (ADR-0006).
 *
 * <ul>
 *   <li><b>{@code tryLock(wait)} không truyền leaseTime</b>: Redisson bật watchdog, cứ 10 s gia hạn lock thêm 30 s
 *       chừng nào luồng còn giữ. Đặt leaseTime cố định thì lock có thể hết hạn giữa lúc đang chờ ngân hàng; không có
 *       lease thì pod chết vẫn tự nhả sau tối đa 30 s vì watchdog chết theo.
 *   <li><b>Chỉ nhả lock của chính mình</b>: lock có thể đã mất (Redis failover, watchdog không gia hạn kịp); khi đó
 *       {@code unlock()} sẽ ném lỗi hoặc nhả lock của pod khác, nên kiểm tra {@code isHeldByCurrentThread()} trước.
 *   <li><b>Lỗi khi nhả lock không che kết quả</b>: tiền đã trừ xong mà ném lỗi ở {@code finally} thì caller tưởng thất
 *       bại; chỉ ghi log, lock tự hết hạn khi watchdog dừng.
 *   <li>Redis sập khi đang lấy lock: lỗi Redisson nổi lên, use case không chạy và Kafka giao lại sau (fail-closed):
 *       thà thu chậm còn hơn chạy thiếu một lớp bảo vệ.
 * </ul>
 */
@Component
public class RedissonDistributedLockAdapter implements DistributedLockPort {

    private static final Logger log = LoggerFactory.getLogger(RedissonDistributedLockAdapter.class);

    private final RedissonClient redisson;

    public RedissonDistributedLockAdapter(RedissonClient redisson) {
        this.redisson = redisson;
    }

    @Override
    public <T> T callWithLock(String key, Duration waitTime, Supplier<T> action) {
        RLock lock = redisson.getLock(key);
        boolean acquired;
        try {
            acquired = lock.tryLock(waitTime.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LockNotAcquiredException(key, waitTime, e);
        }
        if (!acquired) {
            throw new LockNotAcquiredException(key, waitTime);
        }
        try {
            return action.get();
        } finally {
            release(lock, key);
        }
    }

    private static void release(RLock lock, String key) {
        try {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            } else {
                log.warn("Mất Redis lock {} trước khi xử lý xong; ràng buộc DB vẫn chặn trừ trùng", key);
            }
        } catch (RuntimeException e) {
            log.warn("Không nhả được Redis lock {}, lock sẽ tự hết hạn: {}", key, e.toString());
        }
    }
}
