package com.insurbank.payment.infrastructure.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.payment.support.AbstractPaymentIT;
import com.insurbank.payment.support.MonitoringFiles;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.util.SortedSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.test.context.TestPropertySource;

/**
 * Hợp đồng tên số liệu giữa service và {@code infra/observability}. Rule trỏ tới một tên không còn tồn tại thì không báo
 * lỗi, nó chỉ im lặng mãi; test này biến việc đó thành CI đỏ.
 *
 * <p>{@code @SpringBootTest} mặc định không tạo {@link PrometheusMeterRegistry}, nên cần
 * {@link AutoConfigureObservability}. Relay được bật vì gauge outbox nằm trong nó; ở profile test nó không tự chạy.
 */
@AutoConfigureObservability(tracing = false)
@TestPropertySource(properties = "insurbank.outbox.relay.enabled=true")
class MonitoringContractIT extends AbstractPaymentIT {

    @Autowired
    private PrometheusMeterRegistry prometheus;

    @Test
    @DisplayName("Mọi số liệu của service này mà cảnh báo và dashboard dùng đều có thật ở /actuator/prometheus")
    void shouldExposeEveryMetricUsedByAlertsAndDashboards() {
        SortedSet<String> used = MonitoringFiles.metricNames("payment_", "outbox_");
        assertThat(used)
                .as("tên đọc được từ rule và dashboard")
                .contains(
                        "outbox_oldest_new_age_seconds",
                        "payment_awaiting_reconciliation_oldest_age_seconds",
                        "payment_disbursement_awaiting_reconciliation_oldest_age_seconds");

        String scrape = prometheus.scrape();

        assertThat(used).allSatisfy(name -> assertThat(scrape)
                .as("thiếu số liệu %s", name)
                .containsPattern("(?m)^" + name + "[{ ]"));
    }
}
