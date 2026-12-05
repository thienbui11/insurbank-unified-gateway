package com.insurbank.policy.domain.event;

import static com.insurbank.policy.domain.model.PolicyFixtures.NOW;
import static com.insurbank.policy.domain.model.PolicyFixtures.collecting;
import static com.insurbank.policy.domain.model.PolicyFixtures.dueSchedule;
import static com.insurbank.policy.domain.model.PolicyFixtures.policy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.policy.domain.model.PolicyStatus;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PremiumDueTest {

    private static final UUID EVENT_ID = UUID.fromString("0193f000-0000-7000-8000-00000000e001");

    @Test
    void shouldCarryInstallmentAndPolicyDataWithAttemptNumber() {
        PremiumDue event = PremiumDue.of(EVENT_ID, NOW, collecting(2), policy(PolicyStatus.GRACE));

        assertThat(event.premiumScheduleId()).isEqualTo(collecting(2).id());
        assertThat(event.collectAttempt()).isEqualTo(2);
        assertThat(event.debitAccountRef()).isEqualTo("ACCTKN-00187-01");
        assertThat(event.amount().amount()).isEqualByComparingTo("500000");
        assertThat(event.eventType()).isEqualTo("PremiumDue");
    }

    @Test
    void shouldRefuseInstallmentNotInCollection() {
        assertThatThrownBy(() -> PremiumDue.of(EVENT_ID, NOW, dueSchedule(), policy(PolicyStatus.ACTIVE)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRefuseLapsedPolicy() {
        assertThatThrownBy(() -> PremiumDue.of(EVENT_ID, NOW, collecting(1), policy(PolicyStatus.LAPSED)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
