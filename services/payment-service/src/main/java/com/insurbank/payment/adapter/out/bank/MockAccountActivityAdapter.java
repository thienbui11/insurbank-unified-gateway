package com.insurbank.payment.adapter.out.bank;

import com.insurbank.payment.application.port.out.AccountActivityPort;
import com.insurbank.payment.domain.model.AccountActivity;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Hoạt động tài khoản từ ngân hàng giả lập ({@code mock_core_bank.account.opened_on} ở V10 local,
 * {@code ledger_entry} ở V5). Chỉ profile {@code local}/{@code test}, giống {@link MockCoreBankAdapter}.
 *
 * <ul>
 *   <li>Phân nhóm: chiều {@code C} + {@code SALARY} là lương, {@code C} + {@code TRANSFER_IN} là tiền cá nhân khác
 *       chuyển vào, {@code D} + {@code PREMIUM} là trừ phí. Bút toán khác không ảnh hưởng đặc trưng nào nên lọc ngay
 *       trong SQL, không kéo về ứng dụng.
 *   <li>Ngày nghiệp vụ theo múi giờ {@code insurbank.mock-bank.business-zone} (mặc định Asia/Ho_Chi_Minh): bút toán
 *       23:30 ngày 19/09 giờ Việt Nam là ngày 19/09, dù UTC đã sang ngày khác.
 *   <li>Lọc {@code booked_at} theo khoảng thời điểm (không ép kiểu cột) để PostgreSQL dùng
 *       {@code ix_ledger_account_time} và chỉ quét các partition tháng liên quan.
 * </ul>
 *
 * <p>Không có transaction: đọc thường, giống gọi một API chỉ đọc của ngân hàng.
 */
@Component
@Profile({"local", "test"})
class MockAccountActivityAdapter implements AccountActivityPort {

    private static final String FIND_ACCOUNT = """
            SELECT id, opened_on FROM mock_core_bank.account WHERE account_ref = ?
            """;
    private static final String FIND_ACTIVITY = """
            SELECT booked_at, direction, category FROM mock_core_bank.ledger_entry
            WHERE account_id = ? AND booked_at >= ? AND booked_at < ?
              AND ((direction = 'C' AND category IN ('SALARY', 'TRANSFER_IN'))
                OR (direction = 'D' AND category = 'PREMIUM'))
            ORDER BY booked_at
            """;

    private record Account(UUID id, LocalDate openedOn) {}

    private final JdbcTemplate jdbc;
    private final ZoneId businessZone;

    MockAccountActivityAdapter(
            JdbcTemplate jdbc, @Value("${insurbank.mock-bank.business-zone:Asia/Ho_Chi_Minh}") ZoneId businessZone) {
        this.jdbc = jdbc;
        this.businessZone = businessZone;
    }

    @Override
    public Optional<AccountHistory> findHistory(String accountRef, LocalDate from, LocalDate to) {
        Optional<Account> account = jdbc.query(FIND_ACCOUNT,
                        (rs, row) -> new Account(
                                rs.getObject("id", UUID.class), rs.getObject("opened_on", LocalDate.class)),
                        accountRef)
                .stream()
                .findFirst();
        return account.map(a -> new AccountHistory(a.openedOn(), activities(a.id(), from, to)));
    }

    private List<AccountActivity> activities(UUID accountId, LocalDate from, LocalDate to) {
        Timestamp start = Timestamp.from(from.atStartOfDay(businessZone).toInstant());
        Timestamp end = Timestamp.from(to.plusDays(1).atStartOfDay(businessZone).toInstant());
        return jdbc.query(FIND_ACTIVITY,
                (rs, row) -> new AccountActivity(
                        rs.getTimestamp("booked_at").toInstant().atZone(businessZone).toLocalDate(),
                        kindOf(rs.getString("direction"), rs.getString("category"))),
                accountId, start, end);
    }

    private static AccountActivity.Kind kindOf(String direction, String category) {
        return switch (direction + ":" + category) {
            case "C:SALARY" -> AccountActivity.Kind.SALARY_CREDIT;
            case "C:TRANSFER_IN" -> AccountActivity.Kind.THIRD_PARTY_CREDIT;
            case "D:PREMIUM" -> AccountActivity.Kind.PREMIUM_DEBIT;
            default -> AccountActivity.Kind.OTHER;
        };
    }
}
