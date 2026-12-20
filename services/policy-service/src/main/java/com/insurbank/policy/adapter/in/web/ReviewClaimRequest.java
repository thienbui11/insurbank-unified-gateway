package com.insurbank.policy.adapter.in.web;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body của {@code POST /v1/claims/{claimId}/review}.
 *
 * @param approvedAmount số người duyệt chốt; bỏ trống = dùng số AI đề xuất. Chỉ hạ được, không vượt
 *     {@code coveredAmount} của báo cáo thẩm định
 */
record ReviewClaimRequest(
        @NotNull @Pattern(regexp = "APPROVE|REJECT") String decision,
        @Valid ApproveClaimRequest.MoneyDto approvedAmount,
        @Size(max = 500) String note) {}
