package com.insurbank.payment.infrastructure.lock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.payment.application.port.out.DistributedLockPort;
import com.insurbank.payment.application.port.out.LockNotAcquiredException;
import com.insurbank.payment.support.AbstractPaymentIT;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Redisson lock trên Redis thật: chờ có giới hạn, nhả khi xong hoặc khi lỗi. */
class RedissonDistributedLockAdapterIT extends AbstractPaymentIT {

    @Autowired
    private DistributedLockPort locks;

    @Test
    void secondCallerGivesUpAfterWaitTimeWhileLockIsHeld() throws Exception {
        String key = "lock:policy:" + UUID.randomUUID();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<String> holder = pool.submit(() -> locks.callWithLock(key, Duration.ofSeconds(1), () -> {
                held.countDown();
                awaitQuietly(release);
                return "done";
            }));
            assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();

            long startNanos = System.nanoTime();
            assertThatThrownBy(() -> locks.callWithLock(key, Duration.ofMillis(300), () -> "never"))
                    .isInstanceOf(LockNotAcquiredException.class)
                    .hasMessageContaining(key);
            assertThat(Duration.ofNanos(System.nanoTime() - startNanos)).isGreaterThanOrEqualTo(Duration.ofMillis(250));

            release.countDown();
            assertThat(holder.get(10, TimeUnit.SECONDS)).isEqualTo("done");
        }
        assertThat(locks.callWithLock(key, Duration.ofMillis(100), () -> "acquired")).isEqualTo("acquired");
    }

    @Test
    void waitingCallerGetsLockAsSoonAsHolderReleases() throws Exception {
        String key = "lock:policy:" + UUID.randomUUID();
        CountDownLatch held = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            pool.submit(() -> locks.callWithLock(key, Duration.ofSeconds(1), () -> {
                held.countDown();
                sleepQuietly(300);
                return null;
            }));
            assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();

            assertThat(locks.callWithLock(key, Duration.ofSeconds(5), () -> "after-holder")).isEqualTo("after-holder");
        }
    }

    @Test
    void lockIsReleasedWhenActionThrows() throws Exception {
        String key = "lock:policy:" + UUID.randomUUID();

        assertThatThrownBy(() -> locks.callWithLock(key, Duration.ofSeconds(1), () -> {
                    throw new IllegalStateException("boom");
                }))
                .hasMessage("boom");

        // Luồng khác (RLock reentrant theo luồng nên phải thử từ luồng khác) lấy được ngay
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<String> other = pool.submit(() -> locks.callWithLock(key, Duration.ofMillis(100), () -> "free"));
            assertThat(other.get(10, TimeUnit.SECONDS)).isEqualTo("free");
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
