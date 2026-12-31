package com.insurbank.payment.application.port.out;

import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.application.port.out.PaymentPersistencePort.UnresolvedCursor;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Lưu trữ lệnh chi bồi thường và lịch sử trạng thái. Mọi method phải được gọi trong transaction của use case. */
public interface DisbursementPersistencePort {

    Optional<Disbursement> findByIdempotencyKey(String idempotencyKey);

    Optional<Disbursement> findById(UUID id);

    /** Mọi lần chi của một claim, mới nhất trước: lần đầu, và các lần chi lại sau khi thất bại. */
    List<Disbursement> findByClaimId(String claimId);

    /**
     * Lệnh chi chờ đối soát ({@code PROCESSING}/{@code UNKNOWN}) đứng yên từ trước {@code updatedBefore}, sau
     * {@code after} theo thứ tự {@code (updated_at, id)} (index một phần {@code ix_disbursement_reconcile}, V8).
     *
     * <p>Keyset thay vì "lấy N dòng cũ nhất": lệnh chi ngân hàng mãi chưa trả lời không bỏ đói các lệnh sau nó.
     */
    List<Disbursement> findAwaitingReconciliation(Instant updatedBefore, UnresolvedCursor after, int limit);

    /**
     * INSERT lệnh chi mới và ghi lịch sử {@code null → PENDING}, trừ khi đã có lệnh cùng khóa idempotency
     * ({@code uq_disbursement_idempotency}) hoặc claim còn một lệnh chi chưa thất bại
     * ({@code uq_disbursement_active_per_claim}, ADR-0023).
     *
     * <p>Không ném lỗi khi trùng: lỗi ràng buộc làm PostgreSQL hủy cả transaction (mất luôn dòng inbox vừa ghi), còn
     * {@code ON CONFLICT DO NOTHING} cho use case đọc tiếp lệnh chi đã có trong cùng transaction. Nếu luồng khác đang
     * INSERT cùng khóa mà chưa commit, câu lệnh chờ luồng đó kết thúc rồi mới quyết định.
     *
     * @return lệnh chi kèm version do DB gán; rỗng nếu trùng; caller đọc lại theo khóa, không thấy là dữ liệu sai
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
