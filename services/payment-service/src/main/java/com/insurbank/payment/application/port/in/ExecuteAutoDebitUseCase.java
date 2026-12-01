package com.insurbank.payment.application.port.in;

import com.insurbank.payment.application.command.ExecuteAutoDebitCommand;
import com.insurbank.payment.application.port.out.LockNotAcquiredException;

/**
 * Thu phí tự động một kỳ phí từ tài khoản ngân hàng của khách.
 *
 * <p>Idempotent: gọi lại với cùng lệnh (Kafka giao lặp, pod khác cùng xử lý) không bao giờ trừ tiền lần hai mà trả
 * về payment đã có. Không ném lỗi khi ngân hàng từ chối hay timeout: kết quả nằm trong {@link AutoDebitResult}.
 */
public interface ExecuteAutoDebitUseCase {

    /**
     * @throws LockNotAcquiredException hợp đồng đang được xử lý ở luồng/pod khác; chưa ghi gì, chưa gọi ngân hàng,
     *     caller gọi lại sau (luồng Kafka: để message được giao lại)
     */
    AutoDebitResult execute(ExecuteAutoDebitCommand command);
}
