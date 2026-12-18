package com.insurbank.policy.domain.model;

import java.util.Objects;
import java.util.Optional;

/**
 * Hạn mức năm của một quyền lợi trong một sản phẩm ({@code policy.product_benefit_limit}).
 *
 * <p>Là bản sao có chủ ý của bảng quyền lợi bên AI Service: Java và Python không chia sẻ code (ADR-0001), và con số
 * quyết định tiền phải nằm ở phía Java. Quyền lợi không có dòng cấu hình thì use case từ chối duyệt, không coi là
 * không giới hạn.
 *
 * @param fixedLimit chỉ có (và phải dương) khi {@code basis = FIXED}
 */
public record BenefitLimitRule(Benefit benefit, LimitBasis basis, Money fixedLimit) {

    public BenefitLimitRule {
        Objects.requireNonNull(benefit, "benefit");
        Objects.requireNonNull(basis, "basis");
        if ((basis == LimitBasis.FIXED) != (fixedLimit != null)) {
            throw new IllegalArgumentException("Hạn mức cố định chỉ đi với basis FIXED: " + basis);
        }
        if (fixedLimit != null && !fixedLimit.isPositive()) {
            throw new IllegalArgumentException("Hạn mức cố định phải dương: " + fixedLimit);
        }
    }

    /**
     * @return hạn mức năm của hợp đồng có số tiền bảo hiểm {@code sumInsured}; rỗng nếu quyền lợi không có hạn
     *     mức năm
     */
    public Optional<Money> annualLimit(Money sumInsured) {
        Objects.requireNonNull(sumInsured, "sumInsured");
        return switch (basis) {
            case FIXED -> Optional.of(fixedLimit);
            case SUM_INSURED -> Optional.of(sumInsured);
            case NONE -> Optional.empty();
        };
    }
}
