package com.insurbank.policy.infrastructure.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.insurbank.policy.support.AbstractPolicyIT;
import com.insurbank.policy.support.MonitoringFiles;
import com.insurbank.policy.support.MonitoringFiles.LabelMatcher;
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
@TestPropertySource(properties = {
    "insurbank.outbox.relay.enabled=true",
    // Job có mặt để có counter của nó, nhưng không chạy trong lúc test
    "insurbank.claim-submission.enabled=true",
    "insurbank.claim-submission.initial-delay-ms=3600000"
})
class MonitoringContractIT extends AbstractPolicyIT {

    /** Tiền tố của số liệu do service này sinh ra. Khớp bảng {@code OWNERS} trong {@code infra/observability/check.py}. */
    private static final String[] OWNED_PREFIXES = {"policy_", "outbox_", "resilience4j_", "process_"};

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
                        "policy_claim_submission_oldest_open_age_seconds",
                        "resilience4j_circuitbreaker_not_permitted_calls_total");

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
     * không cắt ngắn được lần thử đó. Các gauge đọc DB chờ nối tiếp nhau; tổng thời gian vượt {@code scrape_timeout} thì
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
                        "policy_claim_submission_oldest_open_age_seconds"))
                .allSatisfy(gauge -> assertThat(scrape).containsPattern("(?m)^" + gauge + "(\\{.*})? NaN$"));
        assertThat(elapsed).isLessThan(MonitoringFiles.scrapeTimeout());
    }
}
