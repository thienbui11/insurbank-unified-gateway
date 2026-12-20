package com.insurbank.payment.application.port.in;

/**
 * Đối soát lệnh chi bồi thường treo ({@code PROCESSING} quá lâu, {@code UNKNOWN}) với ngân hàng (ADR-0012, thiết kế
 * tuần 9 mục 6).
 *
 * <p>Chỉ hỏi ngân hàng, <b>không bao giờ gửi lại lệnh chi tiền</b>. Lệnh chi nào chưa chốt được thì giữ nguyên cho
 * lượt sau. Chạy song song trên nhiều pod vẫn an toàn: mỗi lệnh chi chỉ được chốt một lần nhờ optimistic lock.
 */
public interface ReconcileDisbursementsUseCase {

    /** Một lượt đối soát. Lỗi của một lệnh chi không làm dừng cả lượt. */
    ReconciliationSummary reconcileStuckDisbursements();
}
