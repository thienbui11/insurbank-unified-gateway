package com.insurbank.payment.application.port.in;

/**
 * Đối soát payment treo ({@code PROCESSING} quá lâu, {@code UNKNOWN}) với ngân hàng (ADR-0007, ADR-0012).
 *
 * <p>Chỉ hỏi ngân hàng, <b>không bao giờ gửi lại lệnh trừ tiền</b>. Payment nào chưa chốt được (ngân hàng chưa trả
 * lời, lệnh có thể vẫn đang trên đường) thì giữ nguyên cho lượt sau. Chạy song song trên nhiều pod vẫn an toàn: mỗi
 * payment chỉ được chốt một lần nhờ optimistic lock.
 */
public interface ReconcilePaymentsUseCase {

    /** Một lượt đối soát. Lỗi của một payment không làm dừng cả lượt. */
    ReconciliationSummary reconcileStuckPayments();
}
