package com.insurbank.policy.domain.model;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Currency;
import java.util.Objects;

/**
 * Số tiền + đơn vị tiền tệ (ADR-0008, G3).
 *
 * <p>Cùng khuôn với Payment nhưng là bản riêng của Policy: các service không chia sẻ code, chỉ chia sẻ hợp đồng
 * (ADR-0001). Luôn chuẩn hóa về scale 2 để khớp {@code NUMERIC(19,2)} và Avro {@code decimal(19,2)}; giá trị có hơn 2
 * chữ số thập phân bị từ chối thay vì làm tròn ngầm. Nhờ chuẩn hóa scale, {@code equals} của record an toàn
 * ({@code 1.0} và {@code 1.00} bằng nhau).
 */
public record Money(BigDecimal amount, Currency currency) {

    public static final int SCALE = 2;

    public Money {
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(currency, "currency");
        try {
            amount = amount.setScale(SCALE, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Số tiền chỉ được có tối đa 2 chữ số thập phân: " + amount, e);
        }
    }

    public static Money of(String amount, String currencyCode) {
        return new Money(new BigDecimal(amount), Currency.getInstance(currencyCode));
    }

    public static Money of(BigDecimal amount, String currencyCode) {
        return new Money(amount, Currency.getInstance(currencyCode));
    }

    public static Money zero(String currencyCode) {
        return of(BigDecimal.ZERO, currencyCode);
    }

    public boolean isPositive() {
        return amount.signum() > 0;
    }

    public boolean isNegative() {
        return amount.signum() < 0;
    }

    public Money add(Money other) {
        return new Money(amount.add(sameCurrency(other).amount), currency);
    }

    public Money subtract(Money other) {
        return new Money(amount.subtract(sameCurrency(other).amount), currency);
    }

    /** So bằng {@code compareTo}, không bằng {@code equals} của {@link BigDecimal} (G3). */
    public boolean isGreaterThan(Money other) {
        return amount.compareTo(sameCurrency(other).amount) > 0;
    }

    public Money min(Money other) {
        return isGreaterThan(other) ? other : this;
    }

    public boolean sameCurrencyAs(Money other) {
        return currency.equals(other.currency);
    }

    /** Cộng trừ khác đơn vị tiền là lỗi lập trình, không âm thầm quy đổi. */
    private Money sameCurrency(Money other) {
        Objects.requireNonNull(other, "other");
        if (!sameCurrencyAs(other)) {
            throw new IllegalArgumentException("Khác đơn vị tiền: " + currencyCode() + " và " + other.currencyCode());
        }
        return other;
    }

    public String currencyCode() {
        return currency.getCurrencyCode();
    }

    @Override
    public String toString() {
        return amount.toPlainString() + " " + currency.getCurrencyCode();
    }
}
