package com.insurbank.policy.application.port.out;

import java.time.LocalDate;
import java.util.Optional;

/**
 * Đặc trưng hành vi tài khoản từ Payment Service ({@code GET /v1/accounts/{accountRef}/behavior-features}). Chỉ ba số,
 * không giao dịch thô.
 *
 * <p>Không gọi trong transaction DB. Lỗi tạm thời: {@link ExternalServiceUnavailableException}.
 */
public interface BehaviorFeaturesPort {

    /** @return rỗng nếu ngân hàng không có tài khoản này */
    Optional<BehaviorFeatures> features(String accountRef, LocalDate asOf);

    /** @param accountAgeDays {@code null} khi ngân hàng không cho biết ngày mở tài khoản */
    record BehaviorFeatures(Integer accountAgeDays, int salaryCredits3m, boolean thirdPartyCreditBeforePremium) {}
}
