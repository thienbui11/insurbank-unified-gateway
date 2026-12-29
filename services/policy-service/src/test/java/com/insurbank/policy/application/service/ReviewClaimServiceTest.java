package com.insurbank.policy.application.service;

import static com.insurbank.policy.application.service.FakeClaimServices.assessment;
import static com.insurbank.policy.application.service.FakeClaimServices.invoice;
import static com.insurbank.policy.application.service.FakeClaimServices.vnd;
import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.policy.application.command.ReviewClaimCommand;
import com.insurbank.policy.application.command.ReviewClaimCommand.Decision;
import com.insurbank.policy.application.port.in.ClaimRefusal;
import com.insurbank.policy.application.port.in.ReviewClaimResult;
import com.insurbank.policy.domain.model.Assessment;
import com.insurbank.policy.domain.model.AssessmentDecision;
import com.insurbank.policy.domain.model.BehaviorStatus;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.BenefitLimitRule;
import com.insurbank.policy.domain.model.ClaimDecision;
import com.insurbank.policy.domain.model.ClaimFixtures;
import com.insurbank.policy.domain.model.ClaimStatus;
import com.insurbank.policy.domain.model.ClaimSubmission;
import com.insurbank.policy.domain.model.ClaimSubmissionStatus;
import com.insurbank.policy.domain.model.InvoiceType;
import com.insurbank.policy.domain.model.LimitBasis;
import com.insurbank.policy.domain.model.LineOfBusiness;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.PolicyCoverage;
import com.insurbank.policy.domain.model.PolicyFixtures;
import com.insurbank.policy.domain.model.PolicyStatus;
import com.insurbank.policy.domain.model.RequestKey;
import com.insurbank.policy.domain.model.ReviewRefusal;
import com.insurbank.policy.domain.model.SubmissionRejection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ReviewClaimServiceTest {

    private static final UUID POLICY_ID = PolicyFixtures.POLICY_ID;
    private static final Instant NOW = PolicyFixtures.NOW;
    private static final LocalDate EFFECTIVE = LocalDate.of(2026, 9, 20);
    private static final String HASH_A = "a".repeat(64);
    private static final String HASH_B = "b".repeat(64);

    private final InMemoryPolicyStore store = new InMemoryPolicyStore();
    private final AtomicLong idSeq = new AtomicLong();
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final ReviewClaimService service = new ReviewClaimService(
            store, store, new ClaimDecisionCore(store, store, store, store, this::nextId, clock), clock, store);

    private UUID nextId() {
        return new UUID(0x0193f00000007000L, 0x8000000000000000L | idSeq.incrementAndGet());
    }

    /** Hồ sơ đã thẩm định, đang chờ người duyệt. */
    private ClaimSubmission awaiting(Assessment assessment) {
        store.with(PolicyFixtures.policy(PolicyStatus.ACTIVE))
                .with(new PolicyCoverage(POLICY_ID, "HEALTH_GOLD", LineOfBusiness.HEALTH, vnd("200000000"), EFFECTIVE,
                        EFFECTIVE.plusYears(1)))
                .with("HEALTH_GOLD", new BenefitLimitRule(Benefit.INPATIENT, LimitBasis.FIXED, vnd("100000000")));
        UUID id = UUID.fromString("0193a9e2-0000-7000-8000-000000000a55");
        ClaimSubmission s = ClaimSubmission.submit(id, "CLM-2026-0000000AA55", POLICY_ID, Benefit.INPATIENT,
                        LocalDate.of(2026, 10, 24), InvoiceType.HOSPITAL, null,
                        new RequestKey("insurbank-web", "submit-key-0001", HASH_A), "officer", UUID.randomUUID(), NOW)
                .assessed(assessment, BehaviorStatus.PROVIDED, NOW)
                .withVersion(2L);
        store.submissions.put(id, s);
        return s;
    }

    private static Assessment h5() {
        return assessment(AssessmentDecision.MANUAL_REVIEW, "55200000", "50000000", null, 50);
    }

    private static ReviewClaimCommand approve(String claimId, String amount, String key, String hash) {
        return new ReviewClaimCommand(claimId, Decision.APPROVE, amount == null ? null : vnd(amount), null,
                "reviewer-01", new RequestKey("insurbank-web", key, hash));
    }

    private ClaimSubmission stored() {
        return store.submissions.values().iterator().next();
    }

    @Test
    @DisplayName("H5: người duyệt nhập 50 triệu (≤ trần) → APPROVED, claim kênh MANUAL ghi người duyệt")
    void shouldApproveWithReviewerAmount() {
        ClaimSubmission s = awaiting(h5());

        ReviewClaimResult result = service.review(approve(s.claimId(), "50000000", "review-key-01", HASH_A));

        assertThat(result).isInstanceOfSatisfying(ReviewClaimResult.Decided.class, d -> {
            assertThat(d.replayed()).isFalse();
            assertThat(d.submission().status()).isEqualTo(ClaimSubmissionStatus.APPROVED);
            assertThat(d.submission().reviewedBy()).isEqualTo("reviewer-01");
            assertThat(d.claim().status()).isEqualTo(ClaimStatus.APPROVED);
            assertThat(d.claim().approved()).isEqualTo(vnd("50000000"));
            assertThat(d.claim().decision()).isEqualTo(ClaimDecision.PARTIAL);
            assertThat(d.claim().approvedBy()).isEqualTo("reviewer-01");
            assertThat(d.claim().fraudScore()).isEqualTo(50);
            assertThat(d.claim().requestKey().idempotencyKey()).isEqualTo("submission:" + s.id());
        });
        assertThat(store.claimEvents).hasSize(1);
        assertThat(store.submissionHistory)
                .containsExactly(s.claimId() + " AWAITING_REVIEW→APPROVED by reviewer-01");
    }

    @Test
    void shouldReplaySameReviewAndRejectReusedKey() {
        ClaimSubmission s = awaiting(h5());
        service.review(approve(s.claimId(), "50000000", "review-key-01", HASH_A));

        ReviewClaimResult replay = service.review(approve(s.claimId(), "50000000", "review-key-01", HASH_A));
        ReviewClaimResult reused = service.review(approve(s.claimId(), "40000000", "review-key-01", HASH_B));

        assertThat(replay).isInstanceOfSatisfying(ReviewClaimResult.Decided.class, d -> {
            assertThat(d.replayed()).isTrue();
            assertThat(d.claim().approved()).isEqualTo(vnd("50000000"));
        });
        assertThat(reused).isInstanceOf(ReviewClaimResult.KeyReused.class);
        assertThat(store.claims).hasSize(1);
        assertThat(store.claimEvents).hasSize(1);
    }

    @Test
    void shouldRefuseSecondReviewWithOtherKey() {
        ClaimSubmission s = awaiting(h5());
        service.review(approve(s.claimId(), "50000000", "review-key-01", HASH_A));

        assertThat(service.review(approve(s.claimId(), "50000000", "review-key-02", HASH_A)))
                .isEqualTo(new ReviewClaimResult.NotAwaitingReview(ClaimSubmissionStatus.APPROVED));
    }

    @Test
    void shouldRequireAmountWhenAiHeldItAndWriteNothing() {
        ClaimSubmission s = awaiting(h5());

        assertThat(service.review(approve(s.claimId(), null, "review-key-01", HASH_A)))
                .isEqualTo(new ReviewClaimResult.Refused(ReviewRefusal.AMOUNT_REQUIRED));
        assertThat(service.review(approve(s.claimId(), "50000001", "review-key-01", HASH_A)))
                .isEqualTo(new ReviewClaimResult.Refused(ReviewRefusal.AMOUNT_ABOVE_CAP));

        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.AWAITING_REVIEW);
        assertThat(store.writes).isEmpty();
    }

    @Test
    @DisplayName("Người nộp duyệt hay từ chối hồ sơ của chính mình: SelfReview, không ghi gì; người khác vẫn duyệt được")
    void shouldRefuseSubmitterAndWriteNothing() {
        ClaimSubmission s = awaiting(h5());
        ReviewClaimCommand approveOwn = new ReviewClaimCommand(s.claimId(), Decision.APPROVE, vnd("50000000"), null,
                "officer", new RequestKey("insurbank-web", "review-key-01", HASH_A));
        ReviewClaimCommand rejectOwn = new ReviewClaimCommand(s.claimId(), Decision.REJECT, null, null,
                "officer", new RequestKey("insurbank-web", "review-key-02", HASH_B));

        assertThat(service.review(approveOwn)).isEqualTo(new ReviewClaimResult.SelfReview());
        assertThat(service.review(rejectOwn)).isEqualTo(new ReviewClaimResult.SelfReview());

        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.AWAITING_REVIEW);
        assertThat(store.writes).isEmpty();
        assertThat(service.review(approve(s.claimId(), "50000000", "review-key-03", HASH_A)))
                .isInstanceOf(ReviewClaimResult.Decided.class);
    }

    @Test
    void shouldRefuseSiuReferral() {
        ClaimSubmission s = awaiting(assessment(AssessmentDecision.SIU_REFERRAL, "30000000", "30000000", null, 75));

        assertThat(service.review(approve(s.claimId(), "1000000", "review-key-01", HASH_A)))
                .isEqualTo(new ReviewClaimResult.Refused(ReviewRefusal.SIU_REFERRAL));
    }

    @Test
    @DisplayName("Từ chối: REJECTED (REVIEWER_REJECTED), không trừ hạn mức, ghi chú vào lịch sử")
    void shouldRejectWithoutTouchingLimit() {
        ClaimSubmission s = awaiting(assessment(AssessmentDecision.SIU_REFERRAL, "30000000", "30000000", null, 75));

        ReviewClaimResult result = service.review(new ReviewClaimCommand(s.claimId(), Decision.REJECT, null,
                "Chuyển SIU", "reviewer-01", new RequestKey("insurbank-web", "review-key-01", HASH_A)));

        assertThat(result).isInstanceOfSatisfying(ReviewClaimResult.Decided.class, d -> {
            assertThat(d.claim()).isNull();
            assertThat(d.submission().rejection()).isEqualTo(SubmissionRejection.REVIEWER_REJECTED);
        });
        assertThat(store.claims).isEmpty();
        assertThat(store.claimLimits).isEmpty();
        assertThat(store.submissionHistory)
                .containsExactly(s.claimId() + " AWAITING_REVIEW→REJECTED by reviewer-01 Chuyển SIU");
    }

    @Test
    void shouldReportPolicyRefusalFromCore() {
        ClaimSubmission s = awaiting(h5());
        store.with(PolicyFixtures.policy(PolicyStatus.LAPSED));

        ReviewClaimResult result = service.review(approve(s.claimId(), "50000000", "review-key-01", HASH_A));

        assertThat(result).isInstanceOfSatisfying(ReviewClaimResult.PolicyRefused.class,
                r -> assertThat(r.refusal()).isEqualTo(ClaimRefusal.POLICY_NOT_IN_FORCE));
        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.AWAITING_REVIEW);
    }

    @Test
    void shouldReportUnknownClaim() {
        assertThat(service.review(approve("CLM-2026-NOPE", "1", "review-key-01", HASH_A)))
                .isInstanceOf(ReviewClaimResult.NotFound.class);
    }

    @Test
    void shouldUseAiAmountWhenReviewerConfirms() {
        ClaimSubmission s = awaiting(assessment(AssessmentDecision.PARTIAL, "1200000", "1200000", "960000", 30));

        ReviewClaimResult result = service.review(approve(s.claimId(), null, "review-key-01", HASH_A));

        assertThat(result).isInstanceOfSatisfying(ReviewClaimResult.Decided.class,
                d -> assertThat(d.claim().approved()).isEqualTo(Money.of("960000", "VND")));
    }

    // ------------------------------------------------------------------ hóa đơn trùng (ADR-0017)

    @Test
    @DisplayName("Hóa đơn đã được chi: người duyệt không duyệt được, hồ sơ vẫn chờ và từ chối được")
    void shouldRefuseDuplicateInvoiceThenAllowReject() {
        ClaimSubmission s = awaiting(h5()).withInvoice(invoice("VERIFIED"));
        store.submissions.put(s.id(), s);
        store.claims.add(ClaimFixtures.approvedOnOtherPolicy(s.invoice().fingerprint()));

        assertThat(service.review(approve(s.claimId(), "1000000", "review-key-01", HASH_A)))
                .isInstanceOfSatisfying(ReviewClaimResult.PolicyRefused.class, refused -> {
                    assertThat(refused.refusal()).isEqualTo(ClaimRefusal.DUPLICATE_INVOICE);
                    assertThat(refused.detail()).contains("CLM-2026-0000000BB66");
                });
        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.AWAITING_REVIEW);

        assertThat(service.review(new ReviewClaimCommand(s.claimId(), Decision.REJECT, null, "Hóa đơn đã chi",
                        "reviewer-01", new RequestKey("insurbank-web", "review-key-02", HASH_B))))
                .isInstanceOf(ReviewClaimResult.Decided.class);
        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.REJECTED);
        assertThat(store.claimEvents).isEmpty();
    }
}
