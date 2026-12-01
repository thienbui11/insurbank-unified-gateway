package com.insurbank.payment.adapter.out.persistence;

import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.domain.model.PaymentStatus;

/** Chuyển đổi domain ↔ entity. Viết tay thay vì MapStruct: ít field, dễ đọc khi review. */
final class PaymentPersistenceMapper {

    private PaymentPersistenceMapper() {}

    static PaymentJpaEntity toNewEntity(Payment payment) {
        PaymentJpaEntity e = new PaymentJpaEntity(payment.id());
        InstallmentCharge charge = payment.charge();
        e.setPolicyId(charge.policyId());
        e.setPremiumScheduleId(charge.premiumScheduleId());
        e.setInstallmentNo(charge.installmentNo());
        e.setCustomerRef(charge.customerRef());
        e.setDebitAccountRef(charge.debitAccountRef());
        e.setAmount(charge.amount().amount());
        e.setCurrency(charge.amount().currencyCode());
        e.setChannel(payment.channel().name());
        e.setIdempotencyKey(payment.idempotencyKey());
        e.setCreatedAt(payment.createdAt());
        copyMutableState(payment, e);
        return e;
    }

    /** Chỉ các cột được phép đổi sau khi tạo; số tiền, tài khoản, kỳ phí là bất biến. */
    static void copyMutableState(Payment payment, PaymentJpaEntity e) {
        e.setStatus(payment.status().name());
        e.setBankReference(payment.bankReference());
        e.setFailureCode(payment.failureCode());
        e.setFailureMessage(payment.failureMessage());
        e.setUpdatedAt(payment.updatedAt());
        e.setCompletedAt(payment.completedAt());
    }

    static Payment toDomain(PaymentJpaEntity e) {
        return Payment.restore()
                .id(e.getId())
                .charge(new InstallmentCharge(
                        e.getPolicyId(),
                        e.getPremiumScheduleId(),
                        e.getInstallmentNo(),
                        e.getCustomerRef(),
                        e.getDebitAccountRef(),
                        Money.of(e.getAmount(), e.getCurrency())))
                .channel(PaymentChannel.valueOf(e.getChannel()))
                .status(PaymentStatus.valueOf(e.getStatus()))
                .bankReference(e.getBankReference())
                .failureCode(e.getFailureCode())
                .failureMessage(e.getFailureMessage())
                .idempotencyKey(e.getIdempotencyKey())
                .version(e.getVersion())
                .createdAt(e.getCreatedAt())
                .updatedAt(e.getUpdatedAt())
                .completedAt(e.getCompletedAt())
                .build();
    }
}
