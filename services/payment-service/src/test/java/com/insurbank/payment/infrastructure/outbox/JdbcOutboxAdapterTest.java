package com.insurbank.payment.infrastructure.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.payment.domain.event.PaymentSucceeded;
import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.infrastructure.tracing.TracingHarness;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;

class JdbcOutboxAdapterTest {

    private final List<Object> inserted = new ArrayList<>();
    private final JdbcTemplate jdbc = new JdbcTemplate() {
        @Override
        public int update(String sql, Object... args) {
            inserted.addAll(List.of(args));
            return 1;
        }
    };

    @Test
    @DisplayName("Thư viện lần vết hỏng trong transaction thu tiền: sự kiện vẫn được ghi, mã nghiệp vụ còn nguyên")
    void shouldWriteEventWhenTracingIsBroken() {
        JdbcOutboxAdapter adapter = new JdbcOutboxAdapter(jdbc, new ObjectMapper(), TracingHarness.broken());

        PaymentSucceeded event = event();
        try (MDC.MDCCloseable ignored = MDC.putCloseable("correlation_id", "corr-1")) {
            adapter.append(event);
        }

        assertThat(inserted).contains(event.eventId(), "{\"correlation_id\":\"corr-1\"}");
    }

    private static PaymentSucceeded event() {
        Instant now = Instant.parse("2027-01-01T03:00:00Z");
        InstallmentCharge charge = new InstallmentCharge(
                UUID.randomUUID(), UUID.randomUUID(), 1, "CUS-IT", "ACCTKN-IT", Money.of("250000", "VND"));
        return new PaymentSucceeded(
                UUID.randomUUID(), now, UUID.randomUUID(), charge, PaymentChannel.AUTO_DEBIT, "MCB-IT", now);
    }
}
