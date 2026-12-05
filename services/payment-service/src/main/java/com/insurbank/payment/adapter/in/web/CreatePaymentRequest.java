package com.insurbank.payment.adapter.in.web;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;

/**
 * Body {@code POST /v1/payments} (schema {@code CreatePaymentRequest} trong OpenAPI). Không có tài khoản trích nợ hay
 * hợp đồng: client không được chọn tài khoản bị trừ tiền (ADR-0013).
 */
record CreatePaymentRequest(@NotNull UUID premiumScheduleId, @NotNull @Valid MoneyDto amount) {

    /** Số tiền dạng chuỗi thập phân để không mất chính xác qua JSON (không dùng number/double). */
    record MoneyDto(
            @NotNull @Pattern(regexp = "^\\d{1,17}(\\.\\d{1,2})?$") String amount,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency) {}
}
