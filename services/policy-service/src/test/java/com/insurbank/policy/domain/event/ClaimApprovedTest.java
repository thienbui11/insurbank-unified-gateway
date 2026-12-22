package com.insurbank.policy.domain.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.ClaimAdjudication;
import com.insurbank.policy.domain.model.ClaimDecision;
import com.insurbank.policy.domain.model.ClaimFixtures;
import com.insurbank.policy.domain.model.LimitCharge;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.Policy;
import com.insurbank.policy.domain.model.PolicyFixtures;
import com.insurbank.policy.domain.model.PolicyStatus;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ClaimApprovedTest {

    private static final UUID EVENT_ID = UUID.fromString("0193f000-0000-7000-8000-000000000a01");

    @Test
    @DisplayName("Sự kiện mang số tiền Java đã chốt và tài khoản nhận = tài khoản đã ủy quyền trích phí")
    void shouldCarryFinalAmountAndPayoutAccountFromPolicy() {
        Claim e2 = ClaimFixtures.partialE2();
        Policy policy = PolicyFixtures.policy(PolicyStatus.ACTIVE);

        ClaimApproved event = ClaimApproved.of(EVENT_ID, e2, policy);

        assertThat(event.eventId()).isEqualTo(EVENT_ID);
        assertThat(event.occurredAt()).isEqualTo(e2.decidedAt());
        assertThat(event.approvedAt()).isEqualTo(e2.decidedAt());
        assertThat(event.claimId()).isEqualTo("CLM-2026-1302");
        assertThat(event.policyNumber()).isEqualTo(policy.policyNumber());
        assertThat(event.customerRef()).isEqualTo(policy.customerRef());
        assertThat(event.payoutAccountRef()).isEqualTo(policy.debitAccountRef());
        assertThat(event.claimed()).isEqualTo(Money.of("15000000", "VND"));
        assertThat(event.approved()).isEqualTo(Money.of("8000000", "VND"));
        assertThat(event.decision()).isEqualTo(ClaimDecision.PARTIAL);
        assertThat(event.citedClauses()).containsExactly("SK-4.1");
        assertThat(event.approvedBy()).isEqualTo("system:auto");
        assertThat(event.toString()).doesNotContain(policy.debitAccountRef()).doesNotContain(policy.customerRef());
    }

    @Test
    void shouldRefuseRejectedClaim() {
        Claim e2 = ClaimFixtures.partialE2();
        Claim rejected = new Claim(e2.id(), e2.claimId(), e2.policyId(), e2.benefit(), e2.eventDate(),
                e2.requestKey(), e2.claimed(), e2.proposed(),
                ClaimAdjudication.decide(ClaimDecision.APPROVE, e2.proposed(), Optional.of(Money.zero("VND"))),
                new LimitCharge(ClaimFixtures.POLICY_YEAR.start(), Money.zero("VND")), e2.citedClauses(), 0, null,
                null, "system:auto", e2.decidedAt());

        assertThatThrownBy(() -> ClaimApproved.of(EVENT_ID, rejected, PolicyFixtures.policy(PolicyStatus.ACTIVE)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRefuseClaimOfAnotherPolicy() {
        Policy other = Policy.restore(UUID.randomUUID(), "SK-OTHER", "CUS-X", "ACCTKN-X", PolicyStatus.ACTIVE, 30,
                1L, PolicyFixtures.NOW);

        assertThatThrownBy(() -> ClaimApproved.of(EVENT_ID, ClaimFixtures.partialE2(), other))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
