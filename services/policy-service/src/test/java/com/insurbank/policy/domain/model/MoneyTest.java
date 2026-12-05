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
}
