package com.insurbank.policy.application.port.in;

import java.util.UUID;

/**
 * Sự kiện thanh toán không khớp dữ liệu của Policy: không có kỳ phí / hợp đồng đó, hoặc kỳ không thuộc hợp đồng, sai
 * số kỳ, sai số tiền. Đây là lỗi dữ liệu, giao lại cũng vẫn sai: consumer không retry mà chuyển sang DLT để điều tra.
 */
public class InconsistentPaymentResultException extends RuntimeException {

    public InconsistentPaymentResultException(UUID eventId, String message) {
        super("Sự kiện " + eventId + ": " + message);
    }
}
