package com.insurbank.payment.domain.model;

/** Kênh phát sinh payment, khớp {@code CHECK (channel IN ('AUTO_DEBIT','MANUAL_API'))}. */
public enum PaymentChannel {
    AUTO_DEBIT,
    MANUAL_API
}
