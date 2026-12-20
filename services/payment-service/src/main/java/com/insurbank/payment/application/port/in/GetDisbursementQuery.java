package com.insurbank.payment.application.port.in;

import java.util.Optional;

/** Tra cứu lệnh chi theo mã hồ sơ bồi thường, chỉ đọc. Trang web hiện "Đã chi" mà Policy không cần biết kết quả chi. */
public interface GetDisbursementQuery {

    /** @return rỗng nếu claim chưa có lệnh chi (chưa duyệt, hoặc sự kiện {@code ClaimApproved} chưa tới) */
    Optional<DisbursementView> findByClaimId(String claimId);
}
