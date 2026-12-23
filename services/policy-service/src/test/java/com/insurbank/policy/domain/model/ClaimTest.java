package com.insurbank.policy.domain.model;

import static com.insurbank.policy.domain.model.ClaimFixtures.vnd;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Bất biến của {@link Claim} lặp lại các CHECK của V5: domain từ chối trước khi DB phải từ chối. */
class ClaimTest {

    private static Claim claim(Money claimed, Money proposed, ClaimAdjudication adjudication, int fraudScore) {
        return new Claim(ClaimFixtures.CLAIM_ROW_ID, ClaimFixtures.CLAIM_ID, PolicyFixtures.POLICY_ID,
                Benefit.INPATIENT, ClaimFixtures.EVENT_DATE, ClaimFixtures.REQUEST_KEY, claimed, proposed,
                adjudication, null, List.of("SK-4.1"), fraudScore, null, null, "system:auto", PolicyFixtures.NOW);
    }

    private static ClaimAdjudication approve(String amount) {
        return ClaimAdjudication.decide(ClaimDecision.APPROVE, vnd(amount), Optional.empty());
    }

    @Test
    void shouldBuildE2Claim() {
        Claim e2 = ClaimFixtures.partialE2();

        assertThat(e2.isApproved()).isTrue();
        assertThat(e2.approved()).isEqualTo(vnd("8000000"));
        assertThat(e2.decision()).isEqualTo(ClaimDecision.PARTIAL);
        assertThat(e2.limitCharge().remainingAfter()).isEqualTo(vnd("0"));
    }

    @Test
    @DisplayName("Đề xuất của AI không được vượt số khách yêu cầu")
    void shouldRejectProposalAboveClaimedAmount() {
        assertThatThrownBy(() -> claim(vnd("100"), vnd("101"), approve("101"), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRejectApprovedAmountAboveProposal() {
        assertThatThrownBy(() -> claim(vnd("500"), vnd("100"), approve("200"), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Quyết định APPROVE nghĩa là duyệt đúng số đề xuất; bị cắt thì phải là PARTIAL")
    void shouldRejectApproveDecisionWithCutAmount() {
        assertThatThrownBy(() -> claim(vnd("500"), vnd("300"), approve("200"), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Hồ sơ từ ngưỡng SIU (60) không bao giờ thành claim đã quyết định")
    void shouldRejectFraudScoreFromSiuThreshold() {
        assertThatThrownBy(() -> claim(vnd("100"), vnd("100"), approve("100"), 60))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRequireCitedClausesAndCopyThem() {
        List<String> clauses = new ArrayList<>(List.of("SK-4.1"));
        Claim c = new Claim(ClaimFixtures.CLAIM_ROW_ID, ClaimFixtures.CLAIM_ID, PolicyFixtures.POLICY_ID,
                Benefit.INPATIENT, ClaimFixtures.EVENT_DATE, ClaimFixtures.REQUEST_KEY, vnd("100"), vnd("100"),
                approve("100"), null, clauses, 0, null, null, "system:auto", PolicyFixtures.NOW);
        clauses.add("SK-9.9");

        assertThat(c.citedClauses()).containsExactly("SK-4.1");
        assertThatThrownBy(() -> new Claim(ClaimFixtures.CLAIM_ROW_ID, ClaimFixtures.CLAIM_ID,
                        PolicyFixtures.POLICY_ID, Benefit.INPATIENT, ClaimFixtures.EVENT_DATE,
                        ClaimFixtures.REQUEST_KEY, vnd("100"), vnd("100"), approve("100"), null, List.of(), 0, null,
                        null, "system:auto", PolicyFixtures.NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRejectInconsistentAdjudication() {
        assertThatThrownBy(() -> new ClaimAdjudication(
                        ClaimStatus.APPROVED, ClaimDecision.APPROVE, Money.zero("VND"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClaimAdjudication(ClaimStatus.REJECTED, ClaimDecision.REJECT, vnd("1"),
                        ClaimRejectionReason.LIMIT_EXHAUSTED))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClaimAdjudication(
                        ClaimStatus.REJECTED, ClaimDecision.REJECT, Money.zero("VND"), null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldValidateRequestKey() {
        assertThatThrownBy(() -> new RequestKey("claim-api", "idem-key-0001", "short"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RequestKey(" ", "idem-key-0001", "a".repeat(64)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
