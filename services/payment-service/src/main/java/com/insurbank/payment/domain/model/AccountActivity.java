package com.insurbank.payment.domain.model;

import java.time.LocalDate;
import java.util.Objects;

/**
 * Một bút toán trên tài khoản khách, rút gọn còn đúng điều cần để tính {@link BehaviorFeatures}: ngày nghiệp vụ và
 * loại. Không mang số tiền, tên người chuyển hay số tài khoản (tối thiểu hóa dữ liệu, Luật 91/2025): cái gì không dùng
 * thì không đi qua domain.
 *
 * <p>Loại do adapter ngân hàng phân nhóm (VD ngân hàng giả lập: chiều {@code C} + nhóm {@code SALARY} là
 * {@link Kind#SALARY_CREDIT}). Domain không biết mã nhóm riêng của từng core banking.
 */
public record AccountActivity(LocalDate bookedOn, Kind kind) {

    public enum Kind {
        /** Tiền lương vào tài khoản. */
        SALARY_CREDIT,
        /** Tiền một cá nhân khác chuyển vào. */
        THIRD_PARTY_CREDIT,
        /** Trừ phí bảo hiểm. */
        PREMIUM_DEBIT,
        /** Mọi bút toán khác: không ảnh hưởng đặc trưng nào. */
        OTHER
    }

    public AccountActivity {
        Objects.requireNonNull(bookedOn, "bookedOn");
        Objects.requireNonNull(kind, "kind");
    }
}
