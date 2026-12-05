package com.insurbank.policy.application.port.in;

import com.insurbank.policy.application.command.RecordPaymentFailedCommand;
import com.insurbank.policy.application.command.RecordPaymentSucceededCommand;

/**
 * Ghi nhận kết quả thu phí từ Payment ({@code PaymentSucceeded} / {@code PaymentFailed}) vào kỳ phí và hợp đồng.
 *
 * <p>Idempotent theo {@code eventId} (inbox). Sự kiện không khớp dữ liệu của Policy ném
 * {@link InconsistentPaymentResultException}: giao lại cũng không khớp, nên consumer chuyển sang DLT.
 */
public interface RecordPaymentResultUseCase {

    PaymentResultOutcome recordSucceeded(RecordPaymentSucceededCommand command);

    PaymentResultOutcome recordFailed(RecordPaymentFailedCommand command);
}
