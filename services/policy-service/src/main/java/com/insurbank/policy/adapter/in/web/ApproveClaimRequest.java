package com.insurbank.policy.adapter.in.web;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Body {@code POST /v1/claims/{claimId}/approval} (schema {@code ApproveClaimRequest} trong OpenAPI): đề xuất trong báo
 * cáo thẩm định của AI cộng dữ kiện claim. Không có người duyệt hay tài khoản nhận tiền: người duyệt lấy từ JWT, tài
 * khoản nhận là tài khoản đã ủy quyền trích phí của hợp đồng.
 *
 * <p>{@code aiDecision} nhận đủ năm giá trị của báo cáo AI để trả lỗi nghiệp vụ rõ ràng (422) thay vì lỗi định dạng khi
 * bên gọi gửi nhầm hồ sơ {@code MANUAL_REVIEW}/{@code SIU_REFERRAL}/{@code REJECT}.
 */
record ApproveClaimRequest(
        @NotNull UUID policyId,
        @NotNull @Pattern(regexp = "^(INPATIENT|OUTPATIENT|MOTOR)$") String benefit,
        @NotNull LocalDate eventDate,
        @NotNull @Valid MoneyDto claimedAmount,
        @NotNull @Valid MoneyDto proposedAmount,
        @NotNull @Pattern(regexp = "^(APPROVE|PARTIAL|MANUAL_REVIEW|SIU_REFERRAL|REJECT)$") String aiDecision,
        @NotEmpty @Size(max = 20) List<@NotNull @Pattern(regexp = "^[A-Z]{2,5}-\\d{1,2}(\\.\\d{1,2})?$") String>
                citedClauses,
        @NotNull @Min(0) @Max(100) Integer fraudScore,
        UUID assessmentId) {

    /** Số tiền dạng chuỗi thập phân để không mất chính xác qua JSON (không dùng number/double). */
    record MoneyDto(
            @NotNull @Pattern(regexp = "^\\d{1,17}(\\.\\d{1,2})?$") String amount,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency) {}
}
