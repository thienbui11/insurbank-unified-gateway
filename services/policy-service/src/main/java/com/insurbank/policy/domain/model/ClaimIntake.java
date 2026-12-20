package com.insurbank.policy.domain.model;

import java.time.LocalDate;
import java.util.Objects;
import java.util.Optional;

/**
 * Phần hợp đồng cần để nhận và thẩm định một hồ sơ nộp qua web: thời hạn và sản phẩm ({@link PolicyCoverage}), trạng
 * thái, token tài khoản (hỏi Payment đặc trưng hành vi) và phiên bản bộ điều khoản AI dùng.
 *
 * <p>Kiểm ở đây là kiểm sớm để không tốn một lần OCR cho hồ sơ chắc chắn bị từ chối; lần kiểm quyết định vẫn nằm ở
 * {@code ClaimDecisionCore} dưới khóa {@code policy} (hợp đồng có thể mất hiệu lực trong lúc chờ thẩm định).
 *
 * @param rulesVersion {@code product.rules_version}; {@code null} thì không nộp được, không đoán phiên bản
 */
public record ClaimIntake(PolicyCoverage coverage, PolicyStatus status, String debitAccountRef, String rulesVersion) {

    public enum Problem {
        POLICY_NOT_IN_FORCE,
        EVENT_IN_FUTURE,
        EVENT_OUTSIDE_COVERAGE,
        BENEFIT_NOT_COVERED,
        PRODUCT_RULES_UNKNOWN
    }

    public ClaimIntake {
        Objects.requireNonNull(coverage, "coverage");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(debitAccountRef, "debitAccountRef");
    }

    /** @param today ngày nghiệp vụ hôm nay (giờ Việt Nam) */
    public Optional<Problem> check(Benefit benefit, LocalDate eventDate, LocalDate today) {
        if (!status.inForce()) {
            return Optional.of(Problem.POLICY_NOT_IN_FORCE);
        }
        if (eventDate.isAfter(today)) {
            return Optional.of(Problem.EVENT_IN_FUTURE);
        }
        if (!coverage.covers(eventDate)) {
            return Optional.of(Problem.EVENT_OUTSIDE_COVERAGE);
        }
        if (benefit.lineOfBusiness() != coverage.lineOfBusiness()) {
            return Optional.of(Problem.BENEFIT_NOT_COVERED);
        }
        if (rulesVersion == null || rulesVersion.isBlank()) {
            return Optional.of(Problem.PRODUCT_RULES_UNKNOWN);
        }
        return Optional.empty();
    }

    public InvoiceType invoiceType() {
        return InvoiceType.of(coverage.lineOfBusiness());
    }
}
