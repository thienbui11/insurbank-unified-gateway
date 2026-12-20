package com.insurbank.payment.application.port.out;

import com.insurbank.payment.domain.model.AccountActivity;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Đọc hoạt động tài khoản khách từ core banking, phục vụ đặc trưng hành vi cho thẩm định bồi thường.
 *
 * <p>Tách khỏi {@link CoreBankPort}: port đó di chuyển tiền (trừ nợ, ghi có, tra cứu lệnh), port này chỉ đọc, có thể là
 * một API khác của ngân hàng với quyền khác. Không gọi trong transaction DB (bất biến 4): production là HTTP.
 */
public interface AccountActivityPort {

    /**
     * Ngày mở và các bút toán có ngày nghiệp vụ trong {@code [from, to]} của tài khoản {@code accountRef} (token tài
     * khoản, không phải số tài khoản thật).
     *
     * @return rỗng nếu ngân hàng không có tài khoản này
     */
    Optional<AccountHistory> findHistory(String accountRef, LocalDate from, LocalDate to);

    /** @param openedOn {@code null} khi ngân hàng không cho biết ngày mở */
    record AccountHistory(LocalDate openedOn, List<AccountActivity> activities) {

        public AccountHistory {
            activities = List.copyOf(Objects.requireNonNull(activities, "activities"));
        }
    }
}
