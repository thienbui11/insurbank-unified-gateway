package com.insurbank.policy.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class BenefitLimitRuleTest {

    private static final Money SUM_INSURED = Money.of("550000000", "VND");

    @Test
    void shouldUseFixedAnnualLimit() {
        BenefitLimitRule rule = new BenefitLimitRule(Benefit.INPATIENT, LimitBasis.FIXED, Money.of("100000000", "VND"));

        assertThat(rule.annualLimit(SUM_INSURED)).contains(Money.of("100000000", "VND"));
    }

    @Test
    void shouldUseSumInsuredAsLimit() {
        BenefitLimitRule rule = new BenefitLimitRule(Benefit.MOTOR, LimitBasis.SUM_INSURED, null);

        assertThat(rule.annualLimit(SUM_INSURED)).contains(SUM_INSURED);
    }

    @Test
    void shouldHaveNoAnnualLimit() {
        BenefitLimitRule rule = new BenefitLimitRule(Benefit.OUTPATIENT, LimitBasis.NONE, null);

        assertThat(rule.annualLimit(SUM_INSURED)).isEmpty();
    }

    @Test
    void shouldRequireAmountExactlyForFixedBasis() {
        assertThatThrownBy(() -> new BenefitLimitRule(Benefit.INPATIENT, LimitBasis.FIXED, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BenefitLimitRule(Benefit.MOTOR, LimitBasis.SUM_INSURED, SUM_INSURED))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BenefitLimitRule(Benefit.INPATIENT, LimitBasis.FIXED, Money.zero("VND")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldKnowLineOfBusinessOfEachBenefit() {
        assertThat(Benefit.INPATIENT.lineOfBusiness()).isEqualTo(LineOfBusiness.HEALTH);
        assertThat(Benefit.OUTPATIENT.lineOfBusiness()).isEqualTo(LineOfBusiness.HEALTH);
        assertThat(Benefit.MOTOR.lineOfBusiness()).isEqualTo(LineOfBusiness.MOTOR);
    }
}
