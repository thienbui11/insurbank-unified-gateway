package com.insurbank.policy.application.port.out;

import com.insurbank.policy.domain.event.ClaimApproved;
import com.insurbank.policy.domain.event.PremiumDue;

/**
 * Ghi sự kiện vào {@code outbox_event} trong CÙNG transaction với thay đổi nghiệp vụ (kỳ phí, hạn mức bồi thường)
 * (ADR-0005). Không gửi Kafka ở đây: {@code OutboxRelay} gửi sau, nên DB commit mà Kafka sập thì sự kiện không mất, DB
 * rollback thì không có sự kiện ma.
 */
public interface OutboxPort {

    void append(PremiumDue event);

    void append(ClaimApproved event);
}
