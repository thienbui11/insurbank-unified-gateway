package com.insurbank.payment.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    void shouldNormalizeScaleToTwoDecimals() {
        Money money = Money.of("250000", "VND");

        assertThat(money.amount()).isEqualByComparingTo("250000.00");
        assertThat(money.amount().scale()).isEqualTo(2);
        // Cùng giá trị khác scale vẫn bằng nhau vì đã chuẩn hóa scale trong constructor
        assertThat(money).isEqualTo(Money.of("250000.0", "VND"));
    }

    @Test
    void shouldRejectMoreThanTwoDecimals() {
        assertThatThrownBy(() -> Money.of("10.005", "VND"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("2 chữ số thập phân");
    }

    @Test
    void shouldRejectUnknownCurrency() {
        assertThatThrownBy(() -> Money.of("10", "XYZ1")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldTellWhetherAmountIsPositive() {
        assertThat(Money.of("0.01", "VND").isPositive()).isTrue();
        assertThat(new Money(BigDecimal.ZERO, java.util.Currency.getInstance("VND")).isPositive()).isFalse();
    }
}
