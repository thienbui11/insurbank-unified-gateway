package com.insurbank.policy.domain.model;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * Phần của hợp đồng cần cho bồi thường: sản phẩm, nghiệp vụ, số tiền bảo hiểm, thời hạn. Tách khỏi {@link Policy} (vốn
 * chỉ mang dữ liệu thu phí) để luồng thu phí không phải nạp thêm cột nó không dùng.
 *
 * <p>Thời hạn nửa mở {@code [effectiveDate, expiryDate)}, giống {@code ck_policy_dates} ở V1.
 */
public record PolicyCoverage(
        UUID policyId,
        String productCode,
        LineOfBusiness lineOfBusiness,
        Money sumInsured,
        LocalDate effectiveDate,
        LocalDate expiryDate) {

    public PolicyCoverage {
        Objects.requireNonNull(policyId, "policyId");
        Objects.requireNonNull(productCode, "productCode");
        Objects.requireNonNull(lineOfBusiness, "lineOfBusiness");
        Objects.requireNonNull(sumInsured, "sumInsured");
        new PolicyPeriod(effectiveDate, expiryDate); // kiểm tra expiry > effective
    }

    public boolean covers(LocalDate eventDate) {
        return new PolicyPeriod(effectiveDate, expiryDate).contains(eventDate);
    }

    /**
     * Năm hợp đồng chứa {@code eventDate}: các mốc kỷ niệm của {@code effectiveDate}, năm cuối cắt tại
     * {@code expiryDate}. Hạn mức năm tính theo năm hợp đồng chứ không theo năm dương lịch.
     *
     * <p>Không dùng thẳng {@code ChronoUnit.YEARS.between}: hợp đồng bắt đầu 29/02 có mốc kỷ niệm 28/02 ở năm không
     * nhuận, mà {@code YEARS.between(2024-02-29, 2025-02-28)} = 0, nên ngày 28/02/2025 vừa rơi ra ngoài năm thứ nhất
     * (kết thúc 28/02/2025) vừa không vào năm thứ hai. Ở đây dời mốc tới khi ngày sự kiện nằm trước mốc kế tiếp.
     */
    public PolicyPeriod policyYearOf(LocalDate eventDate) {
        if (!covers(eventDate)) {
            throw new IllegalArgumentException(
                    "Ngày " + eventDate + " ngoài thời hạn " + effectiveDate + " .. " + expiryDate);
        }
        long years = ChronoUnit.YEARS.between(effectiveDate, eventDate);
        while (!eventDate.isBefore(effectiveDate.plusYears(years + 1))) {
            years++;
        }
        LocalDate start = effectiveDate.plusYears(years);
        LocalDate end = effectiveDate.plusYears(years + 1);
        return new PolicyPeriod(start, end.isAfter(expiryDate) ? expiryDate : end);
    }
}
