package com.insurbank.policy.domain.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ClaimIntakeTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 10, 24);

    private static ClaimIntake intake(PolicyStatus status, String rulesVersion) {
        PolicyCoverage coverage = new PolicyCoverage(UUID.randomUUID(), "HEALTH_GOLD", LineOfBusiness.HEALTH,
                Money.of("200000000", "VND"), LocalDate.of(2026, 9, 20), LocalDate.of(2027, 9, 20));
        return new ClaimIntake(coverage, status, "ACCTKN-00932-01", rulesVersion);
    }

    @Test
    void shouldAcceptInForceClaimInsideCoverage() {
        assertThat(intake(PolicyStatus.ACTIVE, "SK-2026.1").check(Benefit.INPATIENT, TODAY, TODAY)).isEmpty();
        assertThat(intake(PolicyStatus.GRACE, "SK-2026.1").check(Benefit.OUTPATIENT, TODAY, TODAY)).isEmpty();
    }

    @Test
    void shouldRefuseLapsedPolicy() {
        assertThat(intake(PolicyStatus.LAPSED, "SK-2026.1").check(Benefit.INPATIENT, TODAY, TODAY))
                .contains(ClaimIntake.Problem.POLICY_NOT_IN_FORCE);
    }

    @Test
    void shouldRefuseEventOutsideCoverageOrInFuture() {
        ClaimIntake intake = intake(PolicyStatus.ACTIVE, "SK-2026.1");

        assertThat(intake.check(Benefit.INPATIENT, LocalDate.of(2026, 9, 19), TODAY))
                .contains(ClaimIntake.Problem.EVENT_OUTSIDE_COVERAGE);
        assertThat(intake.check(Benefit.INPATIENT, TODAY.plusDays(1), TODAY))
                .contains(ClaimIntake.Problem.EVENT_IN_FUTURE);
    }

    @Test
    void shouldRefuseBenefitOfOtherLineOfBusiness() {
        assertThat(intake(PolicyStatus.ACTIVE, "SK-2026.1").check(Benefit.MOTOR, TODAY, TODAY))
                .contains(ClaimIntake.Problem.BENEFIT_NOT_COVERED);
    }

    @Test
    void shouldRefuseProductWithoutRulesVersion() {
        assertThat(intake(PolicyStatus.ACTIVE, null).check(Benefit.INPATIENT, TODAY, TODAY))
                .contains(ClaimIntake.Problem.PRODUCT_RULES_UNKNOWN);
    }
}
