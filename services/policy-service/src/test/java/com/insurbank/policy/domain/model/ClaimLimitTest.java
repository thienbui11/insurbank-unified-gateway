package com.insurbank.policy.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ClaimLimitTest {

    private static final PolicyPeriod YEAR = new PolicyPeriod(LocalDate.of(2026, 1, 5), LocalDate.of(2027, 1, 5));

    private static ClaimLimit limit(String used) {
        return new ClaimLimit(PolicyFixtures.POLICY_ID, Benefit.INPATIENT, YEAR, Money.of("100000000", "VND"),
                Money.of(used, "VND"), 4L);
    }

    @Test
    void shouldOpenWithNothingUsed() {
        ClaimLimit opened = ClaimLimit.open(PolicyFixtures.POLICY_ID, Benefit.INPATIENT, YEAR,
                Money.of("100000000", "VND"));

        assertThat(opened.used()).isEqualTo(Money.zero("VND"));
        assertThat(opened.remaining()).isEqualTo(Money.of("100000000", "VND"));
        assertThat(opened.version()).isNull();
    }

    @Test
    @DisplayName("E2: đã dùng 92 triệu thì còn 8 triệu; trừ 8 triệu thì hết")
    void shouldConsumeRemainingLimit() {
        ClaimLimit e2 = limit("92000000");

        assertThat(e2.remaining()).isEqualTo(Money.of("8000000", "VND"));
        ClaimLimit after = e2.consume(Money.of("8000000", "VND"));
        assertThat(after.used()).isEqualTo(Money.of("100000000", "VND"));
        assertThat(after.remaining()).isEqualTo(Money.zero("VND"));
        assertThat(after.version()).as("version giữ nguyên, adapter so khi lưu").isEqualTo(4L);
    }

    @Test
    void shouldRefuseToConsumeMoreThanRemaining() {
        assertThatThrownBy(() -> limit("92000000").consume(Money.of("8000000.01", "VND")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRefuseNonPositiveConsumption() {
        assertThatThrownBy(() -> limit("0").consume(Money.zero("VND"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRejectUsedAboveLimitOrNegative() {
        assertThatThrownBy(() -> limit("100000000.01")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> limit("-1")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRejectMixedCurrencies() {
        assertThatThrownBy(() -> new ClaimLimit(PolicyFixtures.POLICY_ID, Benefit.INPATIENT, YEAR,
                        Money.of("100", "VND"), Money.of("1", "USD"), null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
