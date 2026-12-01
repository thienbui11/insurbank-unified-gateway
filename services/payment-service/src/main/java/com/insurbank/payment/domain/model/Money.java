package com.insurbank.payment.domain.model;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Currency;
import java.util.Objects;

/**
 * Số tiền + đơn vị tiền tệ (ADR-0008, G3).
 *
 * <p>Luôn chuẩn hóa về scale 2 để khớp {@code NUMERIC(19,2)} và Avro {@code decimal(19,2)}. Giá trị có hơn 2
 * chữ số thập phân bị từ chối thay vì làm tròn ngầm: làm tròn tiền là quyết định nghiệp vụ, không phải việc của
 * value object. Nhờ chuẩn hóa scale, {@code equals} của record an toàn ({@code 1.0} và {@code 1.00} bằng nhau).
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

    public boolean isPositive() {
        return amount.signum() > 0;
    }

    public String currencyCode() {
        return currency.getCurrencyCode();
    }

    @Override
    public String toString() {
        return amount.toPlainString() + " " + currency.getCurrencyCode();
    }
}
