package com.insurbank.payment.application.port.in;

import com.insurbank.payment.application.command.CreateManualPaymentCommand;

/**
 * Thu một kỳ phí qua API (kênh {@code MANUAL_API}, ADR-0013): thu lại kỳ mà auto-debit đã thất bại, theo dữ liệu kỳ
 * phí của lần thu trước.
 *
 * <p>Idempotent theo {@code (clientId, Idempotency-Key)} (ADR-0006): gửi lại cùng khóa và cùng nội dung nhận lại đúng
 * kết quả lần đầu, không trừ tiền lần hai. Lỗi không lường trước (5xx) thì khóa được giải phóng để client gửi lại; nếu
 * tiền đã bị trừ, lần gửi lại tìm thấy payment cũ.
 */
public interface CreateManualPaymentUseCase {

    ManualPaymentResult create(CreateManualPaymentCommand command);
}
