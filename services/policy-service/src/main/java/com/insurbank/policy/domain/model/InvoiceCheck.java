package com.insurbank.policy.domain.model;

/** Mức tin được vào định danh hóa đơn mà OCR đọc ra. Chỉ {@link #VERIFIED} được tự duyệt (ADR-0017). */
public enum InvoiceCheck {
    /** Đủ mã số thuế, ký hiệu, số hóa đơn và cổng hóa đơn điện tử xác nhận khớp. */
    VERIFIED,
    /** Đủ bộ ba nhưng tra cứu không khớp, không thấy hoặc không tra được: có thể OCR đọc sai một chữ số. */
    UNVERIFIED,
    /** Thiếu một phần của bộ ba (phiếu viết tay, ảnh mờ, AI đã dọn kết quả): không kiểm trùng được. */
    MISSING
}
