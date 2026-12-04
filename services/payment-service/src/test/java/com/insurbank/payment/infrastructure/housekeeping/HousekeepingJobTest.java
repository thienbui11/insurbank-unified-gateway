package com.insurbank.payment.infrastructure.housekeeping;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Kiểm tra cấu hình, không cần DB (phần xóa theo lô nằm ở HousekeepingIT). */
class HousekeepingJobTest {

    @Test
    @DisplayName("Cấu hình nhầm 30m thay vì 30d bị chặn lúc khởi động, không xóa sạch inbox")
    void rejectsRetentionShorterThanOneDay() {
        assertThatThrownBy(() -> job(Duration.ofDays(7), Duration.ofMinutes(30), 5000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("processed-event-retention");
        assertThatThrownBy(() -> job(Duration.ofHours(1), Duration.ofDays(30), 5000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outbox-sent-retention");
    }

    @Test
    void rejectsNonPositiveBatchSize() {
        assertThatThrownBy(() -> job(Duration.ofDays(7), Duration.ofDays(30), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static HousekeepingJob job(Duration outbox, Duration inbox, int batchSize) {
        return new HousekeepingJob(null, Clock.systemUTC(), new SimpleMeterRegistry(), outbox, inbox, batchSize, 100);
    }
}
