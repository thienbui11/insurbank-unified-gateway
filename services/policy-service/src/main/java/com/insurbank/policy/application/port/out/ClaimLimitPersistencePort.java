package com.insurbank.policy.application.port.out;

import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.BenefitLimitRule;
import com.insurbank.policy.domain.model.ClaimLimit;
import java.util.Optional;

/**
 * Cấu hình hạn mức theo sản phẩm ({@code product_benefit_limit}) và hạn mức đã dùng theo năm hợp đồng
 * ({@code claim_limit}). Gọi khi đã giữ khóa dòng {@code policy}: mọi thay đổi hạn mức của một hợp đồng đi tuần tự.
 */
public interface ClaimLimitPersistencePort {

    Optional<BenefitLimitRule> findRule(String productCode, Benefit benefit);

    /**
     * Trả dòng hạn mức của ({@code policyId}, {@code benefit}, {@code period.start}); chưa có thì tạo từ {@code fresh}
     * ({@code INSERT ... ON CONFLICT DO NOTHING} rồi đọc lại). Dòng đã có giữ nguyên hạn mức đã chụp.
     */
    ClaimLimit openIfAbsent(ClaimLimit fresh);

    /**
     * Lưu {@code used} mới. Version khác DB thì ném lỗi xung đột optimistic lock (không bao giờ ghi đè).
     *
     * @return dòng sau khi lưu (version mới)
     */
    ClaimLimit update(ClaimLimit limit);
}
