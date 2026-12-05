package com.insurbank.policy.application.service;

import static com.insurbank.policy.domain.model.PolicyFixtures.POLICY_ID;
import static com.insurbank.policy.domain.model.PolicyFixtures.policy;
import static com.insurbank.policy.domain.model.PolicyFixtures.schedule;
import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.policy.application.port.in.LapseOverduePoliciesUseCase.LapseRunResult;
import com.insurbank.policy.domain.model.GracePeriodRule;
import com.insurbank.policy.domain.model.Policy;
import com.insurbank.policy.domain.model.PolicyStatus;
import com.insurbank.policy.domain.model.ScheduleStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class LapseOverduePoliciesServiceTest {

    private static final GracePeriodRule RULE =
            new GracePeriodRule(Duration.ofDays(1), 5, ZoneId.of("Asia/Ho_Chi_Minh"));
    // Kỳ 9 đến hạn 15/11, ân hạn 30 ngày → ngày cuối 15/12
    private static final Instant ON_LAST_GRACE_DAY = Instant.parse("2026-12-15T16:59:00Z"); // 15/12 23:59 VN
    private static final Instant AFTER_GRACE = Instant.parse("2026-12-15T17:30:00Z"); // 16/12 00:30 VN

    private final InMemoryPolicyStore store = new InMemoryPolicyStore();

    private LapseOverduePoliciesService service(Instant now, int batchSize) {
        return new LapseOverduePoliciesService(
                store, store, RULE, Clock.fixed(now, ZoneOffset.UTC), store, store, batchSize);
    }

    @Test
    @DisplayName("Hết ân hạn mà còn nợ (lỗi không thử lại được, không còn sự kiện nào): job chuyển LAPSED")
    void shouldLapseGracePolicyWhoseOldestArrearIsPastGrace() {
        store.with(policy(PolicyStatus.GRACE)).with(schedule(ScheduleStatus.OVERDUE).collectAttempts(1).build());

        LapseRunResult result = service(AFTER_GRACE, 100).lapseExpiredGracePolicies();

        assertThat(result).isEqualTo(new LapseRunResult(1, 1, 0));
        assertThat(store.policies.get(POLICY_ID).status()).isEqualTo(PolicyStatus.LAPSED);
        assertThat(store.history).singleElement().satisfies(h -> {
            assertThat(h.changedBy()).isEqualTo("system:lapse-job");
            assertThat(h.reason()).contains("kỳ 9");
        });
    }

    @Test
    void shouldNotLapseOnLastGraceDay() {
        store.with(policy(PolicyStatus.GRACE)).with(schedule(ScheduleStatus.OVERDUE).collectAttempts(1).build());

        assertThat(service(ON_LAST_GRACE_DAY, 100).lapseExpiredGracePolicies().lapsed()).isZero();
        assertThat(store.policies.get(POLICY_ID).status()).isEqualTo(PolicyStatus.GRACE);
    }

    @Test
    void shouldPageThroughCandidatesAndLapseEachInOwnTransaction() {
        for (int i = 0; i < 5; i++) {
            Policy p = Policy.restore(UUID.randomUUID(), "SK-" + i, "CUS-" + i, "ACCTKN-" + i, PolicyStatus.GRACE, 30,
                    0L, AFTER_GRACE);
            store.with(p).with(schedule(ScheduleStatus.OVERDUE).id(UUID.randomUUID()).policyId(p.id())
                    .collectAttempts(1).build());
        }

        LapseRunResult result = service(AFTER_GRACE, 2).lapseExpiredGracePolicies();

        assertThat(result.lapsed()).isEqualTo(5);
        assertThat(store.policies.values()).allMatch(p -> p.status() == PolicyStatus.LAPSED);
        // Mỗi hợp đồng ghi trong một transaction riêng (các transaction chỉ đọc để lấy trang không có lần ghi)
        assertThat(store.writes).hasSize(5);
        assertThat(store.writes.stream().map(w -> w.substring(0, w.indexOf(':')))).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("Một hợp đồng lỗi không chặn các hợp đồng còn lại")
    void shouldContinueWhenOnePolicyFails() {
        store.with(policy(PolicyStatus.GRACE)).with(schedule(ScheduleStatus.OVERDUE).collectAttempts(1).build());
        Policy broken = Policy.restore(UUID.randomUUID(), "SK-B", "CUS-B", "ACCTKN-B", PolicyStatus.GRACE, 30,
                null, AFTER_GRACE); // version null → kho giả ném lỗi khi lưu
        store.with(broken).with(schedule(ScheduleStatus.OVERDUE).id(UUID.randomUUID()).policyId(broken.id())
                .collectAttempts(1).build());

        LapseRunResult result = service(AFTER_GRACE, 100).lapseExpiredGracePolicies();

        assertThat(result.lapsed()).isEqualTo(1);
        assertThat(result.errors()).isEqualTo(1);
    }
}
