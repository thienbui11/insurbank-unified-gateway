package com.insurbank.policy.infrastructure.observability;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Gauge {@code policy.claim_submission.oldest.open.age} (giây): hồ sơ bồi thường nộp lâu nhất mà hệ thống chưa xử lý xong
 * (OCR hoặc thẩm định). Hồ sơ chờ người duyệt không được tính: đó là việc của người, không phải hệ thống bị kẹt.
 *
 * <p>Tính từ {@code created_at}, tức thời gian người nộp đã chờ. {@code updated_at} đổi ở mỗi lần thử lại nên tuổi theo nó
 * không bao giờ lớn. Không phụ thuộc {@code ClaimSubmissionJob}: job bị tắt mà còn hồ sơ chờ thì càng phải thấy.
 */
@Component
class ClaimSubmissionMetrics {

    /** Dùng partial index {@code ix_claim_submission_due} (V6). */
    static final String OLDEST_OPEN = """
            SELECT min(created_at) FROM policy.claim_submission WHERE status IN ('OCR_PENDING', 'ASSESSING')
            """;

    private final JdbcTemplate jdbc;
    private final Clock clock;

    ClaimSubmissionMetrics(JdbcTemplate jdbc, Clock clock, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.clock = clock;
        Gauge.builder("policy.claim_submission.oldest.open.age", this, ClaimSubmissionMetrics::oldestOpenAgeSeconds)
                .baseUnit("seconds")
                .description("Tuổi hồ sơ bồi thường OCR_PENDING/ASSESSING lâu nhất, tính từ lúc nộp")
                .register(meters);
    }

    private double oldestOpenAgeSeconds() {
        try {
            Timestamp oldest = jdbc.queryForObject(OLDEST_OPEN, Timestamp.class);
            return oldest == null ? 0 : Duration.between(oldest.toInstant(), clock.instant()).toSeconds();
        } catch (RuntimeException e) {
            return Double.NaN; // DB lỗi: không có số liệu, không làm hỏng lần scrape
        }
    }
}
