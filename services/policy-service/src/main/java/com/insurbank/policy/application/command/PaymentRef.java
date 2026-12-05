package com.insurbank.policy.application.command;

import com.insurbank.policy.domain.model.Money;
import java.util.UUID;

/** Phần chung của hai sự kiện kết quả, dùng để đối chiếu với kỳ phí trước khi ghi nhận. */
public record PaymentRef(
        UUID eventId, UUID paymentId, UUID policyId, UUID premiumScheduleId, int installmentNo, Money amount) {}
