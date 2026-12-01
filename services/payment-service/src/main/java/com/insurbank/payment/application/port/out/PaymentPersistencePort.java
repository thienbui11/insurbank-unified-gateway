package com.insurbank.payment.application.port.out;

import com.insurbank.payment.domain.exception.ActivePaymentAlreadyExistsException;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentStatus;
import java.util.Optional;
import java.util.UUID;

/** Lưu trữ payment và lịch sử trạng thái. Mọi method phải được gọi trong transaction của use case. */
public interface PaymentPersistencePort {

    Optional<Payment> findById(UUID paymentId);

    Optional<Payment> findByIdempotencyKey(String idempotencyKey);

    /** Payment đang hiệu lực của kỳ phí (tối đa một, nhờ {@code uq_payment_active_per_installment}). */
    Optional<Payment> findActiveByPremiumScheduleId(UUID premiumScheduleId);

    /**
     * INSERT payment mới và ghi lịch sử {@code null → PENDING}; flush ngay để vi phạm ràng buộc lộ ra tại đây.
     *
     * @return payment kèm version do DB gán
     * @throws ActivePaymentAlreadyExistsException kỳ phí đã có payment còn hiệu lực
     */
    Payment insert(Payment payment);

    /**
     * Lưu trạng thái mới với optimistic lock theo {@link Payment#version()} và ghi một dòng lịch sử.
     *
     * @return payment kèm version mới
     * @throws org.springframework.dao.OptimisticLockingFailureException bản ghi đã bị luồng khác đổi
     */
    Payment update(Payment payment, PaymentStatus fromStatus);
}
