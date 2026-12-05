package com.insurbank.payment.infrastructure.observability;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Gauge {@code payment.awaiting.reconciliation.oldest.age} (giây): payment {@code PROCESSING}/{@code UNKNOWN} lâu
 * nhất chưa chốt (ADR-0012).
 *
 * <p>Job đối soát tự xử lý phần lớn ca treo trong vài phút. Gauge vượt ngưỡng (VD 30 phút) nghĩa là ngân hàng không trả
 * lời tra cứu hoặc job không chạy: kỳ phí bị chặn (UNKNOWN nằm trong partial unique index) và cần người xử lý.
 */
@Component
class StuckPaymentMetrics {

    /** Dùng partial index {@code ix_payment_reconcile}. */
    private static final String OLDEST = """
            SELECT min(updated_at) FROM payment.payment WHERE status IN ('PROCESSING', 'UNKNOWN')
            """;

    private final JdbcTemplate jdbc;
    private final Clock clock;

    StuckPaymentMetrics(JdbcTemplate jdbc, Clock clock, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.clock = clock;
        Gauge.builder("payment.awaiting.reconciliation.oldest.age", this, StuckPaymentMetrics::oldestAgeSeconds)
                .baseUnit("seconds")
                .description("Tuổi payment PROCESSING/UNKNOWN lâu nhất; tăng mãi nghĩa là đối soát bị kẹt (ADR-0012)")
                .register(meters);
    }

    private double oldestAgeSeconds() {
        try {
            Timestamp oldest = jdbc.queryForObject(OLDEST, Timestamp.class);
            return oldest == null ? 0 : Duration.between(oldest.toInstant(), clock.instant()).toSeconds();
        } catch (RuntimeException e) {
            return Double.NaN; // DB lỗi: không có số liệu, không làm hỏng lần scrape
        }
    }
}
