package com.insurbank.policy.infrastructure.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.insurbank.policy.support.AbstractPolicyIT;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

/**
 * Mỗi test chạy trong một transaction bị hủy sau đó: gauge đọc cùng luồng nên thấy dữ liệu của test, còn hồ sơ của các IT
 * khác (dùng chung DB) được xóa tạm mà không mất thật.
 */
@Transactional
class ClaimSubmissionMetricsIT extends AbstractPolicyIT {

    @Autowired
    private MeterRegistry meters;

    private UUID policy;

    @BeforeEach
    void onlyClaimsOfThisTest() {
        jdbc.update("DELETE FROM policy.claim_submission_history");
        jdbc.update("DELETE FROM policy.claim_submission");
        policy = insertPolicy("ACTIVE", 30);
    }

    @Test
    @DisplayName("Không có hồ sơ đang xử lý thì là 0, không phải NaN: NaN dành cho lúc không đọc được DB")
    void shouldBeZeroWithoutOpenClaims() {
        assertThat(oldestOpenAge()).isZero();
    }

    @Test
    @DisplayName("Tính từ lúc nộp của hồ sơ đang xử lý lâu nhất, không phải từ lần thử gần nhất")
    void shouldMeasureOldestOpenClaimSinceSubmission() {
        insertOpen("OCR_PENDING", Duration.ofMinutes(40));
        insertOpen("ASSESSING", Duration.ofMinutes(5));

        assertThat(oldestOpenAge()).isCloseTo(2400, within(5.0));
    }

    @Test
    @DisplayName("Hồ sơ chờ người duyệt không phải là kẹt")
    void shouldIgnoreClaimsWaitingForReviewer() {
        UUID id = insertOpen("OCR_PENDING", Duration.ofDays(1));
        jdbc.update(
                """
                UPDATE policy.claim_submission
                SET status = 'AWAITING_REVIEW', next_attempt_at = NULL, assessment = '{}', assessment_id = ?,
                    behavior_status = 'PROVIDED'
                WHERE id = ?
                """,
                UUID.randomUUID(),
                id);

        assertThat(oldestOpenAge()).isZero();
    }

    @Test
    @DisplayName("Truy vấn dùng partial index của hồ sơ đang xử lý, không quét cả bảng hồ sơ đã xong")
    void shouldUsePartialIndex() {
        jdbc.execute("SET LOCAL enable_seqscan = off");

        List<String> plan = jdbc.queryForList("EXPLAIN " + ClaimSubmissionMetrics.OLDEST_OPEN, String.class);

        assertThat(String.join("\n", plan)).contains("ix_claim_submission_due");
    }

    private double oldestOpenAge() {
        return meters.get("policy.claim_submission.oldest.open.age").gauge().value();
    }

    /** Hồ sơ nộp cách đây {@code age}, vừa được thử lại (updated_at là bây giờ). */
    private UUID insertOpen(String status, Duration age) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO policy.claim_submission (id, claim_id, policy_id, benefit, event_date, invoice_type, client_id,
                    idempotency_key, request_hash, submitted_by, status, ocr_job_id, next_attempt_at, created_at, updated_at)
                VALUES (?, ?, ?, 'OUTPATIENT', DATE '2026-06-01', 'HOSPITAL', 'it', ?, ?, 'it', ?, ?, now(),
                    now() - make_interval(secs => ?), now())
                """,
                id,
                "CLM-IT-" + id.toString().substring(0, 12),
                policy,
                id.toString(),
                "0".repeat(64),
                status,
                UUID.randomUUID(),
                (double) age.toSeconds());
        return id;
    }
}
