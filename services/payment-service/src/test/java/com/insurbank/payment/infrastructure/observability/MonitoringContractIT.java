package com.insurbank.payment.infrastructure.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.insurbank.payment.support.AbstractPaymentIT;
import com.insurbank.payment.support.MonitoringFiles;
import com.insurbank.payment.support.MonitoringFiles.LabelMatcher;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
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

    /** Tiền tố của số liệu do service này sinh ra. Khớp bảng {@code OWNERS} trong {@code infra/observability/check.py}. */
    private static final String[] OWNED_PREFIXES = {"payment_", "outbox_", "process_"};

    @Autowired
    private PrometheusMeterRegistry prometheus;

    @Autowired
    private HikariDataSource pool;

    @Test
    @DisplayName("Mọi số liệu của service này mà cảnh báo và dashboard dùng đều có thật ở /actuator/prometheus")
    void shouldExposeEveryMetricUsedByAlertsAndDashboards() {
        SortedSet<String> used = MonitoringFiles.metricNames(OWNED_PREFIXES);
        assertThat(used)
                .as("tên đọc được từ rule và dashboard")
                .contains(
                        "outbox_oldest_new_age_seconds",
                        "payment_awaiting_reconciliation_oldest_age_seconds",
                        "payment_disbursement_awaiting_reconciliation_oldest_age_seconds",
                        "payment_disbursement_failed_unresolved");

        String scrape = prometheus.scrape();

        assertThat(used).allSatisfy(name -> assertThat(scrape)
                .as("thiếu số liệu %s", name)
                .containsPattern("(?m)^" + name + "[{ ]"));
    }

    @Test
    @DisplayName("Mọi giá trị nhãn mà rule lọc theo đều có thật: đổi tên giá trị cũng làm cảnh báo im lặng như đổi tên số liệu")
    void shouldExposeEveryLabelValueUsedByAlertsAndDashboards() {
        Set<LabelMatcher> used = MonitoringFiles.labelMatchers(OWNED_PREFIXES);
        assertThat(used).contains(new LabelMatcher("outbox_relay_events_total", "result", "failed"));

        String scrape = prometheus.scrape();

        assertThat(used).allSatisfy(m -> assertThat(scrape)
                .as("thiếu %s", m)
                .containsPattern("(?m)^" + m.metric() + "\\{[^}]*" + m.label() + "=\"" + Pattern.quote(m.value()) + "\""));
    }

    /**
     * Kết nối nhàn rỗi được Hikari thử lại trước khi dùng, chờ tối đa {@code validation-timeout}; {@code connection-timeout}
     * không cắt ngắn được lần thử đó. Bốn gauge nối tiếp nhau vẫn phải xong trước {@code scrape_timeout}, nếu không
     * {@code ServiceDown} bật thay cho {@code BusinessMetricUnreadable} và người trực đi khởi động lại nhầm thứ.
     */
    @Test
    @DisplayName("DB treo thì lần scrape vẫn xong đúng hạn, gauge là NaN")
    void shouldAnswerScrapeInTimeWhenDatabaseHangs() throws Exception {
        await().until(() -> pool.getHikariPoolMXBean().getIdleConnections() == pool.getMaximumPoolSize());
        Thread.sleep(600); // Hikari bỏ qua bước thử với kết nối vừa dùng trong 500 ms

        long start = System.nanoTime();
        String scrape = whileDatabaseHangs(
                () -> CompletableFuture.supplyAsync(prometheus::scrape).get(30, TimeUnit.SECONDS));
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

        assertThat(List.of(
                        "outbox_oldest_new_age_seconds",
                        "payment_awaiting_reconciliation_oldest_age_seconds",
                        "payment_disbursement_awaiting_reconciliation_oldest_age_seconds",
                        "payment_disbursement_failed_unresolved"))
                .allSatisfy(gauge -> assertThat(scrape).containsPattern("(?m)^" + gauge + "(\\{.*})? NaN$"));
        assertThat(elapsed).isLessThan(MonitoringFiles.scrapeTimeout());
    }
}
