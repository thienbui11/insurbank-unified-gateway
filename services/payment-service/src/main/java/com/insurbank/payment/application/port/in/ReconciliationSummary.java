package com.insurbank.payment.application.port.in;

import java.util.Collection;

/**
 * Kết quả một lượt đối soát, dùng chung cho payment ({@link ReconcilePaymentsUseCase}) và lệnh chi bồi thường
 * ({@link ReconcileDisbursementsUseCase}).
 *
 * @param succeeded chốt {@code SUCCEEDED} (ngân hàng đã trừ / đã ghi có); với payment kèm outbox
 *     {@code PaymentSucceeded}
 * @param failed chốt {@code FAILED} (ngân hàng từ chối, hoặc không có lệnh và lệnh đã hết hạn); với payment kèm outbox
 *     {@code PaymentFailed}
 * @param unresolved ngân hàng chưa có kết quả cuối: giữ nguyên, lượt sau hỏi lại
 * @param skipped đã được luồng/pod khác chốt, hoặc (payment) hợp đồng đang bị khóa
 * @param errors không hỏi được ngân hàng hoặc lỗi DB: giữ nguyên, lượt sau hỏi lại
 */
public record ReconciliationSummary(int succeeded, int failed, int unresolved, int skipped, int errors) {

    public static final ReconciliationSummary EMPTY = new ReconciliationSummary(0, 0, 0, 0, 0);

    /** Kết quả đối soát một payment hoặc một lệnh chi. */
    public enum Outcome {
        SUCCEEDED,
        FAILED,
        UNRESOLVED,
        SKIPPED,
        ERROR
    }

    public static ReconciliationSummary of(Collection<Outcome> outcomes) {
        int[] n = new int[Outcome.values().length];
        outcomes.forEach(o -> n[o.ordinal()]++);
        return new ReconciliationSummary(
                n[Outcome.SUCCEEDED.ordinal()],
                n[Outcome.FAILED.ordinal()],
                n[Outcome.UNRESOLVED.ordinal()],
                n[Outcome.SKIPPED.ordinal()],
                n[Outcome.ERROR.ordinal()]);
    }

    public int examined() {
        return succeeded + failed + unresolved + skipped + errors;
    }

    public int count(Outcome outcome) {
        return switch (outcome) {
            case SUCCEEDED -> succeeded;
            case FAILED -> failed;
            case UNRESOLVED -> unresolved;
            case SKIPPED -> skipped;
            case ERROR -> errors;
        };
    }
}
