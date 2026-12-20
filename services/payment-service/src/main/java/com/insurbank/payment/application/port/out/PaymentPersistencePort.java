package com.insurbank.payment.application.port.out;

import com.insurbank.payment.domain.exception.ActivePaymentAlreadyExistsException;
import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentStatus;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Lưu trữ payment và lịch sử trạng thái. Mọi method phải được gọi trong transaction của use case. */
public interface PaymentPersistencePort {

    Optional<Payment> findById(UUID paymentId);

    Optional<Payment> findByIdempotencyKey(String idempotencyKey);

    /**
     * Payment mới nhất của kỳ phí (theo {@code created_at}), bất kể trạng thái. Payment thành công luôn là mới nhất vì
     * partial unique index chặn tạo payment mới sau nó.
     */
    Optional<Payment> findLatestByPremiumScheduleId(UUID premiumScheduleId);

    /** Payment đang hiệu lực của kỳ phí (tối đa một, nhờ {@code uq_payment_active_per_installment}). */
    Optional<Payment> findActiveByPremiumScheduleId(UUID premiumScheduleId);

    /**
     * Payment đang chờ đối soát ({@code PROCESSING}, {@code UNKNOWN}) không đổi từ trước {@code updatedBefore}, xếp
     * theo {@code (updatedAt, id)} và bắt đầu SAU {@code after} (keyset paging, dùng index {@code ix_payment_reconcile}).
     *
     * <p>Keyset thay vì "lấy N dòng cũ nhất": những payment ngân hàng mãi chưa trả lời không làm các payment sau
     * chúng bị bỏ đói trong mọi lượt chạy.
     *
     * @param after con trỏ trang trước, {@link UnresolvedCursor#START} cho trang đầu
     */
    List<Payment> findAwaitingReconciliation(Instant updatedBefore, UnresolvedCursor after, int limit);

    /** Vị trí cuối của một trang khi duyệt payment chờ đối soát. */
    record UnresolvedCursor(Instant updatedAt, UUID id) {

        public static final UnresolvedCursor START = new UnresolvedCursor(Instant.EPOCH, new UUID(0L, 0L));

        public UnresolvedCursor {
            Objects.requireNonNull(updatedAt, "updatedAt");
            Objects.requireNonNull(id, "id");
        }

        public static UnresolvedCursor after(Payment payment) {
            return new UnresolvedCursor(payment.updatedAt(), payment.id());
        }

        /** Cùng cách duyệt cho lệnh chi bồi thường ({@link DisbursementPersistencePort}). */
        public static UnresolvedCursor after(Disbursement disbursement) {
            return new UnresolvedCursor(disbursement.updatedAt(), disbursement.id());
        }
    }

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
