package com.insurbank.payment.application.port.in;

/**
 * Lý do nghiệp vụ từ chối thu phí qua API (ADR-0013). Đây là kết quả cuối của request nên được lưu vào
 * {@code idempotency_key} và trả lại y hệt khi client gửi lại cùng khóa (ADR-0006: lưu cả lỗi nghiệp vụ 4xx).
 *
 * <p>{@code responseStatus} nằm ở đây (không ở adapter web) vì nó là một phần của bản ghi idempotency mà use case ghi
 * trong cùng commit với kết quả; adapter web và bản ghi lưu phải luôn khớp nhau.
 */
public enum Rejection {
    /** Kỳ phí chưa từng có payment ở Payment Service: MANUAL_API chỉ thu lại kỳ đã thu tự động thất bại. */
    INSTALLMENT_NOT_COLLECTABLE(422),
    /** Kỳ phí đã được thu thành công. */
    INSTALLMENT_ALREADY_PAID(409),
    /** Kỳ phí đang có lần thu chưa kết thúc (PENDING/PROCESSING/UNKNOWN): câu hỏi Q1, mặc định không cho thu chồng. */
    PAYMENT_IN_PROGRESS(409),
    /** Số tiền client gửi khác phí của kỳ: client đang nhìn dữ liệu cũ, không thu theo số tiền của client. */
    AMOUNT_MISMATCH(422);

    private final int responseStatus;

    Rejection(int responseStatus) {
        this.responseStatus = responseStatus;
    }

    public int responseStatus() {
        return responseStatus;
    }
}
