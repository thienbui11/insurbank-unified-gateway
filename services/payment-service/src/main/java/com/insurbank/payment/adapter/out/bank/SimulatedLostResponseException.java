package com.insurbank.payment.adapter.out.bank;

import java.util.UUID;

/**
 * Ngân hàng giả lập đã xử lý lệnh nhưng "mất phản hồi" (chỉ profile {@code local}/{@code test}). Với Payment Service
 * đây là một lỗi mạng bất kỳ: không biết tiền đã bị trừ hay chưa, nên payment phải về {@code UNKNOWN} chờ đối soát.
 */
class SimulatedLostResponseException extends RuntimeException {

    SimulatedLostResponseException(UUID externalRef) {
        super("Mất phản hồi từ ngân hàng cho lệnh " + externalRef + " (mô phỏng)");
    }
}
