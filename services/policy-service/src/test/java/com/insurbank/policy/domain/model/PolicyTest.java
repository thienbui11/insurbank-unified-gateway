package com.insurbank.policy.domain.model;

import static com.insurbank.policy.domain.model.PolicyFixtures.NOW;
import static com.insurbank.policy.domain.model.PolicyFixtures.policy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.policy.domain.exception.InvalidPolicyTransitionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class PolicyTest {

    @Test
    void shouldEnterGraceAndProduceHistoryRow() {
        PolicyTransition t = policy(PolicyStatus.ACTIVE).enterGrace("Kỳ 9 thu thất bại", "system:test", NOW);

        assertThat(t.policy().status()).isEqualTo(PolicyStatus.GRACE);
        assertThat(t.policy().version()).isEqualTo(3L);
        assertThat(t.change().from()).isEqualTo(PolicyStatus.ACTIVE);
        assertThat(t.change().to()).isEqualTo(PolicyStatus.GRACE);
        assertThat(t.change().changedBy()).isEqualTo("system:test");
        assertThat(t.change().changedAt()).isEqualTo(NOW);
    }

    @Test
    void shouldReactivateAndLapseOnlyFromGrace() {
        assertThat(policy(PolicyStatus.GRACE).reactivate("r", "s", NOW).policy().status())
                .isEqualTo(PolicyStatus.ACTIVE);
        assertThat(policy(PolicyStatus.GRACE).lapse("r", "s", NOW).policy().status()).isEqualTo(PolicyStatus.LAPSED);

        assertThatThrownBy(() -> policy(PolicyStatus.ACTIVE).lapse("r", "s", NOW))
                .isInstanceOf(InvalidPolicyTransitionException.class);
        assertThatThrownBy(() -> policy(PolicyStatus.LAPSED).reactivate("r", "s", NOW))
                .isInstanceOf(InvalidPolicyTransitionException.class);
    }

    @ParameterizedTest
    @EnumSource(value = PolicyStatus.class, names = {"ACTIVE", "GRACE"})
    void shouldCollectPremiumOnlyWhileInForce(PolicyStatus status) {
        assertThat(status.collectsPremium()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = PolicyStatus.class, names = {"PENDING_ISSUE", "LAPSED", "CANCELLED", "EXPIRED"})
    void shouldNotCollectPremiumOtherwise(PolicyStatus status) {
        assertThat(status.collectsPremium()).isFalse();
    }

    @Test
    void shouldTruncateReasonToColumnLength() {
        PolicyTransition t = policy(PolicyStatus.ACTIVE).enterGrace("x".repeat(500), "s", NOW);

        assertThat(t.change().reason()).hasSize(200);
    }

    @Test
    void shouldNotExposeAccountReferenceInToString() {
        assertThat(policy(PolicyStatus.ACTIVE).toString()).doesNotContain("ACCTKN");
    }
}
