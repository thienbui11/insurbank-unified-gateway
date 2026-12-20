package com.insurbank.policy.domain.model;

/**
 * Loại chứng từ gửi OCR, suy từ nghiệp vụ của hợp đồng (người nhập không chọn): hợp đồng sức khỏe đọc hóa đơn viện
 * phí, hợp đồng xe đọc hóa đơn garage. Phiếu sửa chữa viết tay của AI chưa nhận qua đường này.
 */
public enum InvoiceType {
    HOSPITAL,
    GARAGE;

    public static InvoiceType of(LineOfBusiness lineOfBusiness) {
        return switch (lineOfBusiness) {
            case HEALTH -> HOSPITAL;
            case MOTOR -> GARAGE;
            default -> throw new IllegalArgumentException("Chưa nhận hồ sơ bồi thường cho nghiệp vụ " + lineOfBusiness);
        };
    }
}
