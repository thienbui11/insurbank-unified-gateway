package com.insurbank.payment.domain.model;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Ba đặc trưng hành vi tài khoản gửi cho thẩm định bồi thường (tín hiệu {@code BEHAVIOR_ANOMALY} bên AI, ca H5). Chỉ số
 * đếm rời Payment, không có giao dịch thô.
 *
 * <ul>
 *   <li>{@code accountAgeDays}: số ngày từ ngày mở tài khoản tới {@code asOf}; {@code null} khi ngân hàng không cho
 *       biết ngày mở. Tài khoản mở sau {@code asOf} tính là 0 (AI coi là tài khoản mới, đúng tinh thần tín hiệu).
 *   <li>{@code salaryCredits3m}: số bút toán lương trong cửa sổ.
 *   <li>{@code thirdPartyCreditBeforePremium}: có tiền cá nhân khác chuyển vào trong 7 ngày trước (hoặc cùng ngày) một
 *       lần trừ phí, cả hai nằm trong cửa sổ.
 * </ul>
 *
 * <p>Cửa sổ là {@code [asOf - 3 tháng, asOf]} theo ngày nghiệp vụ, gồm cả hai đầu. Tính theo ngày, không theo giờ:
 * bút toán cùng ngày với lần trừ phí tính là "trước" vì không biết chắc thứ tự trong ngày. Sai theo hướng này chỉ đưa
 * hồ sơ sang người duyệt (AI chỉ cộng điểm gian lận, Java không tự từ chối), nên chọn hướng thận trọng.
 */
public record BehaviorFeatures(Integer accountAgeDays, int salaryCredits3m, boolean thirdPartyCreditBeforePremium) {

    static final int WINDOW_MONTHS = 3;
    static final int CREDIT_BEFORE_PREMIUM_DAYS = 7;

    public BehaviorFeatures {
        if (accountAgeDays != null && accountAgeDays < 0) {
            throw new IllegalArgumentException("accountAgeDays âm: " + accountAgeDays);
        }
        if (salaryCredits3m < 0) {
            throw new IllegalArgumentException("salaryCredits3m âm: " + salaryCredits3m);
        }
    }

    /**
     * Ngày đầu cửa sổ. {@code minusMonths} dồn về ngày cuối tháng khi tháng đích ngắn hơn (31/05 → 28/02), không tràn
     * sang tháng sau.
     */
    public static LocalDate windowStart(LocalDate asOf) {
        return Objects.requireNonNull(asOf, "asOf").minusMonths(WINDOW_MONTHS);
    }

    /**
     * @param openedOn ngày mở tài khoản, {@code null} nếu không biết
     * @param activities bút toán của tài khoản; bút toán ngoài cửa sổ bị bỏ qua nên adapter có thể đọc rộng hơn
     */
    public static BehaviorFeatures from(LocalDate asOf, LocalDate openedOn, Collection<AccountActivity> activities) {
        LocalDate start = windowStart(asOf);
        List<AccountActivity> inWindow = activities.stream()
                .filter(a -> !a.bookedOn().isBefore(start) && !a.bookedOn().isAfter(asOf))
                .toList();

        int salaryCredits = (int) inWindow.stream()
                .filter(a -> a.kind() == AccountActivity.Kind.SALARY_CREDIT)
                .count();
        boolean creditBeforePremium = inWindow.stream()
                .filter(a -> a.kind() == AccountActivity.Kind.PREMIUM_DEBIT)
                .anyMatch(premium -> inWindow.stream()
                        .filter(a -> a.kind() == AccountActivity.Kind.THIRD_PARTY_CREDIT)
                        .anyMatch(credit -> isWithinDaysBefore(credit.bookedOn(), premium.bookedOn())));

        return new BehaviorFeatures(accountAge(openedOn, asOf), salaryCredits, creditBeforePremium);
    }

    private static boolean isWithinDaysBefore(LocalDate credit, LocalDate premium) {
        return !credit.isAfter(premium) && !credit.isBefore(premium.minusDays(CREDIT_BEFORE_PREMIUM_DAYS));
    }

    private static Integer accountAge(LocalDate openedOn, LocalDate asOf) {
        if (openedOn == null) {
            return null;
        }
        return (int) Math.max(0, ChronoUnit.DAYS.between(openedOn, asOf));
    }
}
