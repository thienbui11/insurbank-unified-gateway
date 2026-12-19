package com.insurbank.policy.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ClaimAdjudicationTest {

    private static Money vnd(String amount) {
        return Money.of(amount, "VND");
    }

    @Test
    @DisplayName("Còn đủ hạn mức: duyệt đúng số AI đề xuất, giữ quyết định của AI")
    void shouldApproveProposedAmountWhenLimitSuffices() {
        ClaimAdjudication a = ClaimAdjudication.decide(
                ClaimDecision.APPROVE, vnd("21838000"), Optional.of(vnd("100000000")));

        assertThat(a.status()).isEqualTo(ClaimStatus.APPROVED);
        assertThat(a.decision()).isEqualTo(ClaimDecision.APPROVE);
        assertThat(a.approved()).isEqualTo(vnd("21838000"));
        assertThat(a.rejectionReason()).isNull();
    }

    @Test
    @DisplayName("E2: đề xuất 15 triệu, còn 8 triệu → PARTIAL 8 triệu")
    void shouldCutToRemainingLimitAsPartial() {
        ClaimAdjudication a = ClaimAdjudication.decide(
                ClaimDecision.APPROVE, vnd("15000000"), Optional.of(vnd("8000000")));

        assertThat(a.status()).isEqualTo(ClaimStatus.APPROVED);
        assertThat(a.decision()).isEqualTo(ClaimDecision.PARTIAL);
        assertThat(a.approved()).isEqualTo(vnd("8000000"));
    }

    @Test
    void shouldKeepAiPartialWhenNotCut() {
        ClaimAdjudication a = ClaimAdjudication.decide(ClaimDecision.PARTIAL, vnd("880000"), Optional.empty());

        assertThat(a.decision()).isEqualTo(ClaimDecision.PARTIAL);
        assertThat(a.approved()).isEqualTo(vnd("880000"));
    }

    @Test
    @DisplayName("Quyền lợi không có hạn mức năm: duyệt đúng số đề xuất")
    void shouldApproveProposedWhenBenefitHasNoAnnualLimit() {
        ClaimAdjudication a = ClaimAdjudication.decide(ClaimDecision.APPROVE, vnd("960000"), Optional.empty());

        assertThat(a.approved()).isEqualTo(vnd("960000"));
        assertThat(a.decision()).isEqualTo(ClaimDecision.APPROVE);
    }

    @Test
    @DisplayName("Hết hạn mức: REJECTED với lý do LIMIT_EXHAUSTED, số duyệt bằng 0")
    void shouldRejectWhenLimitExhausted() {
        ClaimAdjudication a = ClaimAdjudication.decide(ClaimDecision.APPROVE, vnd("6000000"), Optional.of(vnd("0")));

        assertThat(a.status()).isEqualTo(ClaimStatus.REJECTED);
        assertThat(a.decision()).isEqualTo(ClaimDecision.REJECT);
        assertThat(a.approved()).isEqualTo(Money.zero("VND"));
        assertThat(a.rejectionReason()).isEqualTo(ClaimRejectionReason.LIMIT_EXHAUSTED);
    }

    @Test
    @DisplayName("Chỉ nhận đề xuất APPROVE hoặc PARTIAL: REJECT của AI không đi qua đường duyệt chi")
    void shouldRefuseAiRejectAsInput() {
        assertThatThrownBy(() -> ClaimAdjudication.decide(ClaimDecision.REJECT, vnd("100"), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRefuseNonPositiveProposalOrCurrencyMismatch() {
        assertThatThrownBy(() -> ClaimAdjudication.decide(ClaimDecision.APPROVE, vnd("0"), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ClaimAdjudication.decide(
                        ClaimDecision.APPROVE, vnd("100"), Optional.of(Money.of("100", "USD"))))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
