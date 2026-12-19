package com.insurbank.payment.application.port.out;

import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.DisbursementStatus;
import java.util.Optional;

/** Lưu trữ lệnh chi bồi thường và lịch sử trạng thái. Mọi method phải được gọi trong transaction của use case. */
public interface DisbursementPersistencePort {

    Optional<Disbursement> findByIdempotencyKey(String idempotencyKey);

    /**
     * INSERT lệnh chi mới và ghi lịch sử {@code null → PENDING}, trừ khi claim đã có lệnh chi (unique
     * {@code uq_disbursement_idempotency}).
     *
     * <p>Không ném lỗi khi trùng: lỗi ràng buộc làm PostgreSQL hủy cả transaction (mất luôn dòng inbox vừa ghi), còn
     * {@code ON CONFLICT DO NOTHING} cho use case đọc tiếp lệnh chi đã có trong cùng transaction. Nếu luồng khác đang
     * INSERT cùng khóa mà chưa commit, câu lệnh chờ luồng đó kết thúc rồi mới quyết định.
     *
     * @return lệnh chi kèm version do DB gán; rỗng nếu claim đã có lệnh chi
     */
    Optional<Disbursement> insertIfAbsent(Disbursement pending);

    /**
     * Lưu trạng thái mới với optimistic lock theo {@link Disbursement#version()} và ghi một dòng lịch sử.
     *
     * @return lệnh chi kèm version mới
     * @throws org.springframework.dao.OptimisticLockingFailureException bản ghi đã bị luồng khác đổi (VD đối soát)
     */
    Disbursement update(Disbursement disbursement, DisbursementStatus fromStatus);
}
