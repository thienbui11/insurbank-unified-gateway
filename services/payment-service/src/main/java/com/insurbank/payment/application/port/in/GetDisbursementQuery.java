package com.insurbank.payment.application.port.in;

import java.util.List;

/** Tra cứu lệnh chi theo mã hồ sơ bồi thường, chỉ đọc. Trang web hiện "Đã chi" mà Policy không cần biết kết quả chi. */
public interface GetDisbursementQuery {

    /**
     * Mọi lần chi của hồ sơ, mới nhất trước: lần đầu, và các lần chi lại sau khi thất bại (ADR-0023). Phần tử đầu là
     * tình trạng hiện tại.
     *
     * @return rỗng nếu claim chưa có lệnh chi (chưa duyệt, hoặc sự kiện {@code ClaimApproved} chưa tới)
     */
    List<DisbursementView> findByClaimId(String claimId);
}
