package com.insurbank.policy.infrastructure.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.policy.domain.event.ClaimApproved;
import com.insurbank.policy.domain.event.PremiumDue;
import com.insurbank.policy.domain.model.ClaimDecision;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.infrastructure.tracing.TracingHarness;
import java.time.Instant;
import java.time.LocalDate;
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
    @DisplayName("Thư viện lần vết hỏng trong transaction phát kỳ phí: sự kiện vẫn được ghi, mã nghiệp vụ còn nguyên")
    void shouldWriteEventWhenTracingIsBroken() {
        JdbcOutboxAdapter adapter = new JdbcOutboxAdapter(jdbc, new ObjectMapper(), TracingHarness.broken());

        PremiumDue event = event();
        try (MDC.MDCCloseable ignored = MDC.putCloseable("correlation_id", "corr-1")) {
            adapter.append(event);
        }

        assertThat(inserted).contains(event.eventId(), "{\"correlation_id\":\"corr-1\"}");
    }

    @Test
    @DisplayName("Duyệt hồ sơ qua HTTP: tìm log và vết của khoản chi bằng mã hồ sơ")
    void shouldCorrelatePayoutByClaimId() {
        JdbcOutboxAdapter adapter = new JdbcOutboxAdapter(jdbc, new ObjectMapper(), TracingHarness.broken());

        adapter.append(new ClaimApproved(
                UUID.randomUUID(), Instant.parse("2027-01-01T03:00:00Z"), "CLM-IT-1", UUID.randomUUID(), "IT-1", "CUS-IT",
                "ACCTKN-IT", Money.of("500000", "VND"), Money.of("400000", "VND"), ClaimDecision.APPROVE, List.of(), 5, null,
                "reviewer", Instant.parse("2027-01-01T03:00:00Z")));

        assertThat(inserted).contains("{\"correlation_id\":\"CLM-IT-1\"}");
    }

    private static PremiumDue event() {
        return new PremiumDue(
                UUID.randomUUID(), Instant.parse("2027-01-01T03:00:00Z"), UUID.randomUUID(), "IT-1", UUID.randomUUID(), 1,
                LocalDate.of(2027, 1, 1), Money.of("500000", "VND"), "CUS-IT", "ACCTKN-IT", 1);
    }
}
