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
 * nhất chưa chốt (ADR-0012). Gauge {@code payment.disbursement.awaiting.reconciliation.oldest.age}: tương tự cho lệnh
 * chi bồi thường (khách hàng chưa nhận được tiền bồi thường).
 *
 * <p>Job đối soát tự xử lý phần lớn ca treo trong vài phút. Gauge vượt ngưỡng (VD 30 phút) nghĩa là ngân hàng không trả
 * lời tra cứu hoặc job không chạy: kỳ phí bị chặn (UNKNOWN nằm trong partial unique index) và cần người xử lý.
 *
 * <p>Gauge {@code payment.disbursement.failed.unresolved}: số khoản bồi thường chi thất bại mà chưa ai chi lại hay chi tay
 * (ADR-0023). Đo trạng thái trong DB, không đếm sự kiện: cảnh báo chỉ tắt khi việc đã được xử lý, và không mất khi pod khởi
 * động lại.
 */
@Component
class StuckPaymentMetrics {

    /** Dùng partial index {@code ix_payment_reconcile}. */
    private static final String OLDEST = """
            SELECT min(updated_at) FROM payment.payment WHERE status IN ('PROCESSING', 'UNKNOWN')
            """;

    /** Dùng partial index {@code ix_disbursement_reconcile} (V8). */
    private static final String OLDEST_DISBURSEMENT = """
            SELECT min(updated_at) FROM payment.disbursement WHERE status IN ('PROCESSING', 'UNKNOWN')
            """;

    /**
     * Lệnh {@code FAILED} chưa có lệnh nào chi lại nó. Chi lại lại thất bại thì chính lệnh mới đó được đếm, nên mỗi hồ sơ
     * còn dở tính một. Dùng {@code ix_disbursement_failed} (V11) và {@code uq_disbursement_idempotency}.
     */
    private static final String FAILED_UNRESOLVED = """
            SELECT count(*) FROM payment.disbursement f
            WHERE f.status = 'FAILED'
              AND NOT EXISTS (SELECT 1 FROM payment.disbursement r WHERE r.idempotency_key = 'retry:' || f.id)
            """;

    private final JdbcTemplate jdbc;
    private final Clock clock;

    StuckPaymentMetrics(JdbcTemplate jdbc, Clock clock, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.clock = clock;
        Gauge.builder("payment.awaiting.reconciliation.oldest.age", this, m -> m.oldestAgeSeconds(OLDEST))
                .baseUnit("seconds")
                .description("Tuổi payment PROCESSING/UNKNOWN lâu nhất; tăng mãi nghĩa là đối soát bị kẹt (ADR-0012)")
                .register(meters);
        Gauge.builder(
                        "payment.disbursement.awaiting.reconciliation.oldest.age",
                        this,
                        m -> m.oldestAgeSeconds(OLDEST_DISBURSEMENT))
                .baseUnit("seconds")
                .description("Tuổi lệnh chi bồi thường PROCESSING/UNKNOWN lâu nhất; tăng mãi nghĩa là đối soát bị kẹt")
                .register(meters);
        Gauge.builder("payment.disbursement.failed.unresolved", this, StuckPaymentMetrics::failedUnresolved)
                .description("Số lệnh chi bồi thường thất bại chưa ai chi lại hay chi tay (ADR-0023)")
                .register(meters);
    }

    private double failedUnresolved() {
        try {
            Long failed = jdbc.queryForObject(FAILED_UNRESOLVED, Long.class);
            return failed == null ? Double.NaN : failed;
        } catch (RuntimeException e) {
            return Double.NaN; // như oldestAgeSeconds
        }
    }

    private double oldestAgeSeconds(String sql) {
        try {
            Timestamp oldest = jdbc.queryForObject(sql, Timestamp.class);
            return oldest == null ? 0 : Duration.between(oldest.toInstant(), clock.instant()).toSeconds();
        } catch (RuntimeException e) {
            return Double.NaN; // DB lỗi: không có số liệu, không làm hỏng lần scrape
        }
    }
}
