package com.insurbank.policy.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ClaimSubmissionTest {

    private static final Instant NOW = Instant.parse("2026-10-24T03:00:00Z");
    private static final SubmissionRetryPolicy RETRY = new SubmissionRetryPolicy(
            List.of(Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(10)), 8);
    private static final RequestKey KEY = new RequestKey("insurbank-web", "key-12345678", "a".repeat(64));

    private static ClaimSubmission submitted() {
        UUID id = UUID.fromString("0193a9e2-0000-7000-8000-00c0ffee1234");
        return ClaimSubmission.submit(id, ClaimSubmission.claimIdOf(id, LocalDate.of(2026, 10, 24)),
                UUID.randomUUID(), Benefit.INPATIENT, LocalDate.of(2026, 10, 20), InvoiceType.HOSPITAL, null, KEY,
                "officer", UUID.randomUUID(), NOW);
    }

    private static Assessment approveAssessment() {
        return new Assessment(UUID.randomUUID(), AssessmentDecision.APPROVE, Money.of("100", "VND"),
                Money.of("100", "VND"), Money.of("100", "VND"), 0, List.of("SK-4.3"), List.of(), "{}");
    }

    @Test
    void shouldStartWaitingForOcrAndBeDueImmediately() {
        ClaimSubmission s = submitted();

        assertThat(s.status()).isEqualTo(ClaimSubmissionStatus.OCR_PENDING);
        assertThat(s.nextAttemptAt()).isEqualTo(NOW);
        assertThat(s.attempts()).isZero();
        assertThat(s.claimId()).isEqualTo("CLM-2026-00C0FFEE1234");
    }

    @Test
    void shouldBuildClaimIdFromRandomTailOfUuid() {
        // 12 hex cuối là phần ngẫu nhiên của UUIDv7: hai hồ sơ cùng mili giây vẫn khác mã
        UUID id = UUID.fromString("0193a9e2-7c4d-7abc-9def-0123456789ab");
        assertThat(ClaimSubmission.claimIdOf(id, LocalDate.of(2027, 1, 3))).isEqualTo("CLM-2027-0123456789AB");
    }

    @Test
    void shouldWaitForOcrWithoutCountingAttempt() {
        ClaimSubmission s = submitted().waitForOcr(NOW.plusSeconds(5), NOW);

        assertThat(s.status()).isEqualTo(ClaimSubmissionStatus.OCR_PENDING);
        assertThat(s.attempts()).isZero();
        assertThat(s.nextAttemptAt()).isEqualTo(NOW.plusSeconds(5));
    }

    @Test
    void shouldBackOffTransientFailuresThenFailAfterMaxAttempts() {
        ClaimSubmission s = submitted();
        List<Duration> expected = List.of(Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMinutes(2),
                Duration.ofMinutes(10), Duration.ofMinutes(10), Duration.ofMinutes(10), Duration.ofMinutes(10));
        for (Duration delay : expected) {
            s = s.afterTransientFailure(ClaimSubmissionStatus.ASSESSING, RETRY, NOW);
            assertThat(s.status()).isEqualTo(ClaimSubmissionStatus.ASSESSING);
            assertThat(s.nextAttemptAt()).isEqualTo(NOW.plus(delay));
        }
        assertThat(s.attempts()).isEqualTo(7);

        ClaimSubmission failed = s.afterTransientFailure(ClaimSubmissionStatus.ASSESSING, RETRY, NOW);

        assertThat(failed.status()).isEqualTo(ClaimSubmissionStatus.FAILED);
        assertThat(failed.failureCode()).isEqualTo(ClaimSubmission.AI_UNAVAILABLE);
        assertThat(failed.attempts()).isEqualTo(8);
        assertThat(failed.nextAttemptAt()).isNull();
    }

    @Test
    void shouldRescheduleAssessmentWithoutCountingAttemptWhenOcrNotReady() {
        ClaimSubmission s = submitted().retryAssessmentLater(NOW.plusSeconds(3), NOW);

        assertThat(s.status()).isEqualTo(ClaimSubmissionStatus.ASSESSING);
        assertThat(s.attempts()).isZero();
    }

    @Test
    void shouldWaitForReviewAfterAssessment() {
        ClaimSubmission s = submitted().assessed(approveAssessment(), BehaviorStatus.UNAVAILABLE, NOW);

        assertThat(s.status()).isEqualTo(ClaimSubmissionStatus.AWAITING_REVIEW);
        assertThat(s.nextAttemptAt()).isNull();
        assertThat(s.behaviorStatus()).isEqualTo(BehaviorStatus.UNAVAILABLE);
    }

    @Test
    void shouldApproveOrRejectOnlyFromAwaitingReview() {
        ClaimSubmission awaiting = submitted().assessed(approveAssessment(), BehaviorStatus.PROVIDED, NOW);

        ClaimSubmission approved = awaiting.approve(ApprovalChannel.AUTO_APPROVER, null, NOW);
        assertThat(approved.status()).isEqualTo(ClaimSubmissionStatus.APPROVED);
        assertThat(approved.reviewedBy()).isEqualTo("system:auto");
        assertThat(approved.decidedAt()).isEqualTo(NOW);

        ClaimSubmission rejected = awaiting.reject(SubmissionRejection.REVIEWER_REJECTED, "reviewer", KEY, NOW);
        assertThat(rejected.status()).isEqualTo(ClaimSubmissionStatus.REJECTED);
        assertThat(rejected.reviewKey()).isEqualTo(KEY);

        assertThatThrownBy(() -> submitted().approve("reviewer", KEY, NOW))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> approved.reject(SubmissionRejection.REVIEWER_REJECTED, "reviewer", KEY, NOW))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Bốn mắt (ADR-0022): người nộp không duyệt, cũng không từ chối được hồ sơ của chính mình")
    void shouldNotLetSubmitterDecideOwnClaim() {
        ClaimSubmission awaiting = submitted().assessed(approveAssessment(), BehaviorStatus.PROVIDED, NOW);

        assertThat(awaiting.canBeDecidedBy("officer")).isFalse();
        assertThat(awaiting.canBeDecidedBy("reviewer")).isTrue();
        assertThatThrownBy(() -> awaiting.approve("officer", KEY, NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("chính người nộp");
        assertThatThrownBy(() -> awaiting.reject(SubmissionRejection.REVIEWER_REJECTED, "officer", KEY, NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("chính người nộp");
    }

    @Test
    void shouldFailWithCodeAndStopScheduling() {
        ClaimSubmission failed = submitted().fail("claim-ocr-result-purged", NOW);

        assertThat(failed.status()).isEqualTo(ClaimSubmissionStatus.FAILED);
        assertThat(failed.failureCode()).isEqualTo("claim-ocr-result-purged");
        assertThat(failed.nextAttemptAt()).isNull();
        assertThatThrownBy(() -> failed.waitForOcr(NOW, NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void shouldRejectInconsistentState() {
        ClaimSubmission s = submitted();
        assertThatThrownBy(() -> new ClaimSubmission(s.id(), s.claimId(), s.policyId(), s.benefit(), s.eventDate(),
                        s.invoiceType(), null, KEY, "officer", ClaimSubmissionStatus.AWAITING_REVIEW, s.ocrJobId(), null,
                        null, null, null, null, 0, null, null, null, null, 0L, NOW, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRejectInvoiceTypeOfOtherLineOfBusiness() {
        assertThat(InvoiceType.of(LineOfBusiness.HEALTH)).isEqualTo(InvoiceType.HOSPITAL);
        assertThat(InvoiceType.of(LineOfBusiness.MOTOR)).isEqualTo(InvoiceType.GARAGE);
        assertThatThrownBy(() -> InvoiceType.of(LineOfBusiness.LIFE)).isInstanceOf(IllegalArgumentException.class);
    }
}
