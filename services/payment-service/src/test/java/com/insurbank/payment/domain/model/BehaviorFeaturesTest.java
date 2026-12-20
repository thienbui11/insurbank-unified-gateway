package com.insurbank.payment.domain.model;

import static com.insurbank.payment.domain.model.AccountActivity.Kind.OTHER;
import static com.insurbank.payment.domain.model.AccountActivity.Kind.PREMIUM_DEBIT;
import static com.insurbank.payment.domain.model.AccountActivity.Kind.SALARY_CREDIT;
import static com.insurbank.payment.domain.model.AccountActivity.Kind.THIRD_PARTY_CREDIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class BehaviorFeaturesTest {

    private static final LocalDate AS_OF = LocalDate.of(2026, 10, 24);

    private static AccountActivity on(String date, AccountActivity.Kind kind) {
        return new AccountActivity(LocalDate.parse(date), kind);
    }

    @Test
    @DisplayName("Sổ cái H5: tài khoản mới, không lương, tiền cá nhân vào 2 ngày trước khi trừ phí")
    void shouldFlagH5Ledger() {
        BehaviorFeatures features = BehaviorFeatures.from(AS_OF, LocalDate.of(2026, 9, 15), List.of(
                on("2026-09-18", THIRD_PARTY_CREDIT),
                on("2026-09-18", THIRD_PARTY_CREDIT),
                on("2026-09-20", PREMIUM_DEBIT),
                on("2026-10-02", OTHER)));

        assertThat(features.accountAgeDays()).isEqualTo(39);
        assertThat(features.salaryCredits3m()).isZero();
        assertThat(features.thirdPartyCreditBeforePremium()).isTrue();
    }

    @Test
    void shouldCountSalaryCreditsInsideWindowIncludingBothEnds() {
        BehaviorFeatures features = BehaviorFeatures.from(AS_OF, null, List.of(
                on("2026-07-23", SALARY_CREDIT), // 1 ngày trước đầu cửa sổ: không tính
                on("2026-07-24", SALARY_CREDIT), // đúng asOf - 3 tháng: tính
                on("2026-09-05", SALARY_CREDIT),
                on("2026-10-24", SALARY_CREDIT), // đúng asOf: tính
                on("2026-10-25", SALARY_CREDIT))); // sau asOf: không tính

        assertThat(features.salaryCredits3m()).isEqualTo(3);
    }

    @Test
    void shouldTreatCreditExactlySevenDaysBeforePremiumAsBeforePremium() {
        BehaviorFeatures features = BehaviorFeatures.from(AS_OF, null, List.of(
                on("2026-09-13", THIRD_PARTY_CREDIT),
                on("2026-09-20", PREMIUM_DEBIT)));

        assertThat(features.thirdPartyCreditBeforePremium()).isTrue();
    }

    @Test
    void shouldIgnoreCreditEightDaysBeforePremium() {
        BehaviorFeatures features = BehaviorFeatures.from(AS_OF, null, List.of(
                on("2026-09-12", THIRD_PARTY_CREDIT),
                on("2026-09-20", PREMIUM_DEBIT)));

        assertThat(features.thirdPartyCreditBeforePremium()).isFalse();
    }

    @Test
    void shouldTreatSameDayCreditAsBeforePremium() {
        BehaviorFeatures features = BehaviorFeatures.from(AS_OF, null, List.of(
                on("2026-09-20", THIRD_PARTY_CREDIT),
                on("2026-09-20", PREMIUM_DEBIT)));

        assertThat(features.thirdPartyCreditBeforePremium()).isTrue();
    }

    @Test
    void shouldIgnoreCreditAfterPremium() {
        BehaviorFeatures features = BehaviorFeatures.from(AS_OF, null, List.of(
                on("2026-09-20", PREMIUM_DEBIT),
                on("2026-09-21", THIRD_PARTY_CREDIT)));

        assertThat(features.thirdPartyCreditBeforePremium()).isFalse();
    }

    @Test
    void shouldIgnorePremiumOutsideWindow() {
        // Phí trừ trước đầu cửa sổ: cặp tiền vào / trừ phí đó đã quá 3 tháng
        BehaviorFeatures features = BehaviorFeatures.from(AS_OF, null, List.of(
                on("2026-07-20", THIRD_PARTY_CREDIT),
                on("2026-07-23", PREMIUM_DEBIT)));

        assertThat(features.thirdPartyCreditBeforePremium()).isFalse();
    }

    @Test
    void shouldIgnoreCreditBeforeWindowEvenIfPremiumInside() {
        BehaviorFeatures features = BehaviorFeatures.from(AS_OF, null, List.of(
                on("2026-07-22", THIRD_PARTY_CREDIT),
                on("2026-07-25", PREMIUM_DEBIT)));

        assertThat(features.thirdPartyCreditBeforePremium()).isFalse();
    }

    @Test
    void shouldLeaveAccountAgeUnknownWithoutOpeningDate() {
        BehaviorFeatures features = BehaviorFeatures.from(AS_OF, null, List.of());

        assertThat(features.accountAgeDays()).isNull();
        assertThat(features.salaryCredits3m()).isZero();
        assertThat(features.thirdPartyCreditBeforePremium()).isFalse();
    }

    @Test
    void shouldReportZeroAgeForAccountOpenedAfterAsOf() {
        BehaviorFeatures features = BehaviorFeatures.from(AS_OF, AS_OF.plusDays(3), List.of());

        assertThat(features.accountAgeDays()).isZero();
    }

    @Test
    void shouldStartWindowThreeCalendarMonthsBeforeAsOf() {
        assertThat(BehaviorFeatures.windowStart(AS_OF)).isEqualTo(LocalDate.of(2026, 7, 24));
        // Cuối tháng: 31/05 - 3 tháng = 28/02 (không nhuận), không tràn sang tháng 3
        assertThat(BehaviorFeatures.windowStart(LocalDate.of(2027, 5, 31))).isEqualTo(LocalDate.of(2027, 2, 28));
    }

    @Test
    void shouldRejectMissingAsOf() {
        assertThatThrownBy(() -> BehaviorFeatures.from(null, null, List.of()))
                .isInstanceOf(NullPointerException.class);
    }
}
