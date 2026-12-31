package com.insurbank.policy.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class AssessmentTest {

    private static Money vnd(String amount) {
        return amount == null ? null : Money.of(amount, "VND");
    }

    private static Assessment assessment(
            AssessmentDecision decision, String claimed, String covered, String approved, Integer fraud) {
        return new Assessment(UUID.randomUUID(), decision, vnd(claimed), vnd(covered), vnd(approved), fraud,
                List.of("SK-4.3"), List.of(), "{}");
    }

    /** H1: hồ sơ sạch, AI duyệt đủ. */
    private static Assessment h1() {
        return assessment(AssessmentDecision.APPROVE, "21838000", "21838000", "21838000", 0);
    }

    @Nested
    class Route {

        @Test
        @DisplayName("H1: APPROVE, điểm 0, có số, có dữ liệu ngân hàng → tự duyệt")
        void shouldAutoApproveCleanCaseWithBehaviorData() {
            assertThat(h1().route(BehaviorStatus.PROVIDED, InvoiceCheck.VERIFIED)).isEqualTo(AssessmentRoute.AUTO_APPROVE);
        }

        @Test
        @DisplayName("Thiếu dữ liệu ngân hàng → người duyệt, dù AI đề xuất duyệt (ca H5 không được lọt lưới)")
        void shouldSendToReviewWithoutBehaviorData() {
            assertThat(h1().route(BehaviorStatus.UNAVAILABLE, InvoiceCheck.VERIFIED)).isEqualTo(AssessmentRoute.REVIEW);
        }

        @Test
        void shouldSendScoreThirtyToReview() {
            Assessment e3 = assessment(AssessmentDecision.PARTIAL, "1200000", "1200000", "960000", 30);
            assertThat(e3.route(BehaviorStatus.PROVIDED, InvoiceCheck.VERIFIED)).isEqualTo(AssessmentRoute.REVIEW);

            Assessment score29 = assessment(AssessmentDecision.PARTIAL, "1200000", "1200000", "960000", 29);
            assertThat(score29.route(BehaviorStatus.PROVIDED, InvoiceCheck.VERIFIED)).isEqualTo(AssessmentRoute.AUTO_APPROVE);
        }

        @Test
        @DisplayName("H5: MANUAL_REVIEW, AI tạm giữ không ghi số → người duyệt")
        void shouldSendManualReviewToReview() {
            Assessment h5 = assessment(AssessmentDecision.MANUAL_REVIEW, "55200000", "50000000", null, 50);
            assertThat(h5.route(BehaviorStatus.PROVIDED, InvoiceCheck.VERIFIED)).isEqualTo(AssessmentRoute.REVIEW);
        }

        @Test
        void shouldSendSiuReferralToReview() {
            Assessment h4 = assessment(AssessmentDecision.SIU_REFERRAL, "30000000", "30000000", null, 75);
            assertThat(h4.route(BehaviorStatus.PROVIDED, InvoiceCheck.VERIFIED)).isEqualTo(AssessmentRoute.REVIEW);
        }

        @Test
        @DisplayName("M4: AI REJECT (lái xe có cồn) → từ chối, không qua người duyệt")
        void shouldRejectWhenAiRejects() {
            Assessment m4 = assessment(AssessmentDecision.REJECT, "15000000", "0", "0", 0);
            assertThat(m4.route(BehaviorStatus.PROVIDED, InvoiceCheck.VERIFIED)).isEqualTo(AssessmentRoute.REJECT);
        }

        @Test
        void shouldNotAutoApproveWithoutPositiveAmountOrScoreOrClauses() {
            assertThat(assessment(AssessmentDecision.APPROVE, "100", "100", null, 0).route(BehaviorStatus.PROVIDED, InvoiceCheck.VERIFIED))
                    .isEqualTo(AssessmentRoute.REVIEW);
            assertThat(assessment(AssessmentDecision.APPROVE, "100", "100", "0", 0).route(BehaviorStatus.PROVIDED, InvoiceCheck.VERIFIED))
                    .isEqualTo(AssessmentRoute.REVIEW);
            assertThat(assessment(AssessmentDecision.APPROVE, "100", "100", "100", null).route(BehaviorStatus.PROVIDED, InvoiceCheck.VERIFIED))
                    .isEqualTo(AssessmentRoute.REVIEW);
            Assessment noClauses = new Assessment(UUID.randomUUID(), AssessmentDecision.APPROVE, vnd("100"),
                    vnd("100"), vnd("100"), 0, List.of(), List.of(), "{}");
            assertThat(noClauses.route(BehaviorStatus.PROVIDED, InvoiceCheck.VERIFIED)).isEqualTo(AssessmentRoute.REVIEW);
        }

        @Test
        void shouldNotAutoApproveAmountAboveClaimed() {
            Assessment inconsistent = assessment(AssessmentDecision.APPROVE, "100", "200", "200", 0);
            assertThat(inconsistent.route(BehaviorStatus.PROVIDED, InvoiceCheck.VERIFIED)).isEqualTo(AssessmentRoute.REVIEW);
        }
    }

    @Nested
    class InvoiceRoute {

        @Test
        @DisplayName("Chỉ hóa đơn đã tra cứu khớp mới được tự duyệt: đọc sai một chữ số là lọt qua kiểm trùng")
        void shouldAutoApproveOnlyVerifiedInvoice() {
            assertThat(h1().route(BehaviorStatus.PROVIDED, InvoiceCheck.VERIFIED))
                    .isEqualTo(AssessmentRoute.AUTO_APPROVE);
            assertThat(h1().route(BehaviorStatus.PROVIDED, InvoiceCheck.UNVERIFIED)).isEqualTo(AssessmentRoute.REVIEW);
            assertThat(h1().route(BehaviorStatus.PROVIDED, InvoiceCheck.MISSING)).isEqualTo(AssessmentRoute.REVIEW);
        }

        @Test
        void shouldStillRejectWhenAiRejectsUnverifiedInvoice() {
            Assessment m4 = assessment(AssessmentDecision.REJECT, "15000000", "0", "0", 0);

            assertThat(m4.route(BehaviorStatus.PROVIDED, InvoiceCheck.MISSING)).isEqualTo(AssessmentRoute.REJECT);
        }
    }

    @Nested
    class ReviewApproval {

        @Test
        void shouldUseAiAmountWhenReviewerEntersNone() {
            Assessment e3 = assessment(AssessmentDecision.PARTIAL, "1200000", "1200000", "960000", 30);

            assertThat(e3.checkReviewApproval(null))
                    .isEqualTo(new ReviewCheck.Approvable(vnd("960000"), ClaimDecision.PARTIAL));
        }

        @Test
        @DisplayName("H5: AI tạm giữ, người duyệt nhập số dưới trần → duyệt PARTIAL")
        void shouldAcceptReviewerAmountUpToCoveredAmount() {
            Assessment h5 = assessment(AssessmentDecision.MANUAL_REVIEW, "55200000", "50000000", null, 50);

            assertThat(h5.checkReviewApproval(vnd("50000000")))
                    .isEqualTo(new ReviewCheck.Approvable(vnd("50000000"), ClaimDecision.PARTIAL));
            assertThat(h5.checkReviewApproval(vnd("50000000.01")))
                    .isEqualTo(new ReviewCheck.Refused(ReviewRefusal.AMOUNT_ABOVE_CAP));
        }

        @Test
        void shouldRequireAmountWhenAiHeldIt() {
            Assessment h5 = assessment(AssessmentDecision.MANUAL_REVIEW, "55200000", "50000000", null, 50);

            assertThat(h5.checkReviewApproval(null)).isEqualTo(new ReviewCheck.Refused(ReviewRefusal.AMOUNT_REQUIRED));
        }

        @Test
        void shouldRefuseSiuWhateverTheAmount() {
            Assessment h4 = assessment(AssessmentDecision.SIU_REFERRAL, "30000000", "30000000", null, 60);

            assertThat(h4.checkReviewApproval(vnd("1000"))).isEqualTo(new ReviewCheck.Refused(ReviewRefusal.SIU_REFERRAL));
        }

        @Test
        void shouldRefuseNonPositiveAmount() {
            assertThat(h1().checkReviewApproval(vnd("0")))
                    .isEqualTo(new ReviewCheck.Refused(ReviewRefusal.AMOUNT_NOT_POSITIVE));
        }

        @Test
        void shouldRefuseWhenAssessmentHasNoReliableAmountOrScore() {
            assertThat(assessment(AssessmentDecision.MANUAL_REVIEW, null, null, null, null).checkReviewApproval(vnd("1")))
                    .isEqualTo(new ReviewCheck.Refused(ReviewRefusal.NOT_APPROVABLE));
            assertThat(assessment(AssessmentDecision.MANUAL_REVIEW, "100", "100", null, null).checkReviewApproval(vnd("1")))
                    .isEqualTo(new ReviewCheck.Refused(ReviewRefusal.NOT_APPROVABLE));
        }

        @Test
        void shouldKeepAiDecisionWhenReviewerConfirmsAiAmount() {
            Assessment motor = assessment(AssessmentDecision.APPROVE, "10000000", "10000000", "9500000", 10);

            // AI "APPROVE" sau khấu trừ: giữ nguyên quyết định của AI
            assertThat(motor.checkReviewApproval(vnd("9500000")))
                    .isEqualTo(new ReviewCheck.Approvable(vnd("9500000"), ClaimDecision.APPROVE));
            // Người duyệt hạ thấp hơn đề xuất: PARTIAL
            assertThat(motor.checkReviewApproval(vnd("9000000")))
                    .isEqualTo(new ReviewCheck.Approvable(vnd("9000000"), ClaimDecision.PARTIAL));
        }

        @Test
        void shouldTreatFullClaimedAmountAsApprove() {
            Assessment manual = assessment(AssessmentDecision.MANUAL_REVIEW, "1000000", "1000000", null, 40);

            assertThat(manual.checkReviewApproval(vnd("1000000")))
                    .isEqualTo(new ReviewCheck.Approvable(vnd("1000000"), ClaimDecision.APPROVE));
        }
    }

    @Test
    void shouldRejectOutOfRangeFraudScore() {
        assertThatThrownBy(() -> assessment(AssessmentDecision.APPROVE, "1", "1", "1", 101))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
