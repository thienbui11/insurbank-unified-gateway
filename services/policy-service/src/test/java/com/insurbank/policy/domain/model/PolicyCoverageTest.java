package com.insurbank.policy.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PolicyCoverageTest {

    private static PolicyCoverage coverage(LocalDate effective, LocalDate expiry) {
        return new PolicyCoverage(PolicyFixtures.POLICY_ID, "HEALTH_GOLD", LineOfBusiness.HEALTH,
                Money.of("200000000", "VND"), effective, expiry);
    }

    @Test
    @DisplayName("Hiệu lực tính từ ngày bắt đầu (có) tới ngày hết hạn (không)")
    void shouldCoverFromEffectiveDateUntilBeforeExpiryDate() {
        PolicyCoverage c = coverage(LocalDate.of(2026, 1, 5), LocalDate.of(2027, 1, 5));

        assertThat(c.covers(LocalDate.of(2026, 1, 4))).isFalse();
        assertThat(c.covers(LocalDate.of(2026, 1, 5))).isTrue();
        assertThat(c.covers(LocalDate.of(2027, 1, 4))).isTrue();
        assertThat(c.covers(LocalDate.of(2027, 1, 5))).isFalse();
    }

    @Test
    void shouldReturnPolicyYearContainingEventDate() {
        PolicyCoverage c = coverage(LocalDate.of(2026, 1, 5), LocalDate.of(2029, 1, 5));

        assertThat(c.policyYearOf(LocalDate.of(2026, 11, 2)))
                .isEqualTo(new PolicyPeriod(LocalDate.of(2026, 1, 5), LocalDate.of(2027, 1, 5)));
        // Đúng ngày kỷ niệm là ngày đầu của năm mới
        assertThat(c.policyYearOf(LocalDate.of(2027, 1, 5)))
                .isEqualTo(new PolicyPeriod(LocalDate.of(2027, 1, 5), LocalDate.of(2028, 1, 5)));
        assertThat(c.policyYearOf(LocalDate.of(2027, 1, 4)).start()).isEqualTo(LocalDate.of(2026, 1, 5));
    }

    @Test
    @DisplayName("Hợp đồng bắt đầu 29/2: ngày 28/2 năm không nhuận vẫn thuộc năm hợp đồng mới, không rơi ra ngoài")
    void shouldHandlePolicyStartingOnLeapDay() {
        PolicyCoverage c = coverage(LocalDate.of(2024, 2, 29), LocalDate.of(2027, 2, 28));

        PolicyPeriod year2 = c.policyYearOf(LocalDate.of(2025, 2, 28));
        assertThat(year2.start()).isEqualTo(LocalDate.of(2025, 2, 28));
        assertThat(year2.contains(LocalDate.of(2025, 2, 28))).isTrue();
        assertThat(c.policyYearOf(LocalDate.of(2025, 2, 27)).start()).isEqualTo(LocalDate.of(2024, 2, 29));
    }

    @Test
    @DisplayName("Năm hợp đồng cuối bị cắt tại ngày hết hạn")
    void shouldCapLastPolicyYearAtExpiryDate() {
        PolicyCoverage c = coverage(LocalDate.of(2026, 1, 5), LocalDate.of(2027, 7, 1));

        assertThat(c.policyYearOf(LocalDate.of(2027, 3, 1)))
                .isEqualTo(new PolicyPeriod(LocalDate.of(2027, 1, 5), LocalDate.of(2027, 7, 1)));
    }

    @Test
    void shouldRefusePolicyYearOutsideCoverage() {
        PolicyCoverage c = coverage(LocalDate.of(2026, 1, 5), LocalDate.of(2027, 1, 5));

        assertThatThrownBy(() -> c.policyYearOf(LocalDate.of(2027, 2, 1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRejectEmptyPeriod() {
        assertThatThrownBy(() -> new PolicyPeriod(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 5)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
