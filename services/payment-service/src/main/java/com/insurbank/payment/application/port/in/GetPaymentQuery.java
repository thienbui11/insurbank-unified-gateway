package com.insurbank.payment.application.port.in;

import java.util.Optional;
import java.util.UUID;

/** Tra cứu payment, chỉ đọc. Dùng sau khi POST trả 202 (UNKNOWN) để xem kết quả đối soát. */
public interface GetPaymentQuery {

    Optional<PaymentView> findById(UUID paymentId);
}
