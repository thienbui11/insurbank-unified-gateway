package com.insurbank.policy.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    void shouldNormalizeScaleSoEqualAmountsAreEqual() {
        assertThat(Money.of("500000", "VND")).isEqualTo(Money.of(new BigDecimal("500000.00"), "VND"));
        assertThat(Money.of("1.5", "VND").amount()).isEqualByComparingTo("1.50");
    }

    @Test
    void shouldRejectMoreThanTwoDecimalPlacesInsteadOfRounding() {
        assertThatThrownBy(() -> Money.of("1.005", "VND")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldNotTreatDifferentCurrenciesAsEqual() {
        assertThat(Money.of("10", "VND")).isNotEqualTo(Money.of("10", "USD"));
    }

    @Test
    void shouldAddSubtractAndCompareInSameCurrency() {
        Money limit = Money.of("100000000", "VND");
        Money used = Money.of("92000000", "VND");

        assertThat(limit.subtract(used)).isEqualTo(Money.of("8000000", "VND"));
        assertThat(used.add(Money.of("8000000", "VND"))).isEqualTo(limit);
        assertThat(limit.isGreaterThan(used)).isTrue();
        assertThat(used.isGreaterThan(used)).isFalse();
        assertThat(Money.of("15000000", "VND").min(Money.of("8000000", "VND"))).isEqualTo(Money.of("8000000", "VND"));
        assertThat(Money.zero("VND").isPositive()).isFalse();
    }

    @Test
    void shouldRefuseArithmeticAcrossCurrencies() {
        assertThatThrownBy(() -> Money.of("10", "VND").add(Money.of("10", "USD")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.of("10", "VND").min(Money.of("10", "USD")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
