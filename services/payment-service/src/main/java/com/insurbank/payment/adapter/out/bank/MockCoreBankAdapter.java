package com.insurbank.payment.adapter.out.bank;

import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.IdGenerator;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Core banking giả lập trên schema {@code mock_core_bank} (V5, chỉ profile {@code local}/{@code test}, ADR-0008 G6).
 *
 * <p>Hành xử như một ngân hàng thật ở những điểm quan trọng cho demo:
 *
 * <ul>
 *   <li><b>Transaction riêng</b> ({@code REQUIRES_NEW}): ngân hàng là hệ thống khác, không chung transaction với
 *       Payment Service.
 *   <li><b>Khóa bi quan</b> {@code SELECT ... FOR UPDATE} trên tài khoản: số dư là dòng "nóng", nhiều lệnh trích
 *       cùng lúc phải xếp hàng; optimistic lock ở đây sẽ thất bại và retry hàng loạt.
 *   <li><b>Idempotent theo {@code external_ref}</b> (bảng {@code debit_request}): kiểm tra SAU khi đã khóa tài
 *       khoản, nên hai lệnh cùng ref chạy song song cũng chỉ trừ một lần.
 *   <li><b>Từ chối lệnh quá hạn</b> ({@code expiresAt}) và cho tra cứu theo {@code external_ref}: hai điều kiện để
 *       job đối soát chốt được kết quả của payment treo (ADR-0012).
 *   <li>{@code CHECK (balance >= 0)} trong DB là lưới an toàn cuối nếu code kiểm tra số dư sai.
 *   <li><b>Ghi có</b> (chi bồi thường, V9): cùng các tính chất trên với bảng idempotency riêng
 *       {@code credit_request}; tài khoản {@code FROZEN}/{@code CLOSED} bị từ chối, sổ cái ghi chiều {@code C}, nhóm
 *       {@code CLAIM_PAYOUT}.
 *   <li><b>Mô phỏng mất phản hồi</b> ({@code insurbank.mock-bank.lost-response-account-refs}, mặc định rỗng): với các
 *       tài khoản này, ngân hàng trừ tiền và commit xong rồi mới ném lỗi timeout, giống mạng đứt sau khi ngân hàng đã
 *       xử lý. Áp dụng cho cả trích nợ lẫn ghi có. Dùng cho test end-to-end của luồng UNKNOWN → đối soát (ADR-0007,
 *       ADR-0012).
 * </ul>
 *
 * <p>Production thay bằng adapter gọi API ngân hàng (timeout + circuit breaker, không retry lệnh trừ tiền). Profile
 * mặc định cố ý KHÔNG có {@link CoreBankPort}: thiếu adapter thật thì ứng dụng không khởi động, thay vì âm thầm
 * dùng ngân hàng giả.
 */
@Component
@Profile({"local", "test"})
class MockCoreBankAdapter implements CoreBankPort {

    private static final Logger log = LoggerFactory.getLogger(MockCoreBankAdapter.class);

    private static final String LOCK_ACCOUNT = """
            SELECT id, currency, balance, status FROM mock_core_bank.account
            WHERE account_ref = ? FOR UPDATE
            """;
    private static final String FIND_REQUEST = """
            SELECT result, bank_reference FROM mock_core_bank.debit_request WHERE external_ref = ?
            """;
    private static final String DEBIT_BALANCE = """
            UPDATE mock_core_bank.account
            SET balance = balance - ?, version = version + 1, updated_at = ?
            WHERE id = ? AND balance >= ?
            RETURNING balance
            """;
    private static final String INSERT_LEDGER = """
            INSERT INTO mock_core_bank.ledger_entry
                (account_id, direction, amount, balance_after, category, merchant_name, external_ref, booked_at)
            VALUES (?, 'D', ?, ?, 'PREMIUM', 'InsurBank', ?, ?)
            """;
    private static final String INSERT_REQUEST = """
            INSERT INTO mock_core_bank.debit_request
                (external_ref, account_id, amount, result, bank_reference, created_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """;

    private static final String FIND_CREDIT = """
            SELECT result, bank_reference FROM mock_core_bank.credit_request WHERE external_ref = ?
            """;
    private static final String CREDIT_BALANCE = """
            UPDATE mock_core_bank.account
            SET balance = balance + ?, version = version + 1, updated_at = ?
            WHERE id = ?
            RETURNING balance
            """;
    private static final String INSERT_CREDIT_LEDGER = """
            INSERT INTO mock_core_bank.ledger_entry
                (account_id, direction, amount, balance_after, category, merchant_name, external_ref, booked_at)
            VALUES (?, 'C', ?, ?, 'CLAIM_PAYOUT', 'InsurBank', ?, ?)
            """;
    private static final String INSERT_CREDIT = """
            INSERT INTO mock_core_bank.credit_request
                (external_ref, account_id, amount, result, bank_reference, created_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate bankTx;
    private final IdGenerator ids;
    private final Clock clock;
    private final Set<String> lostResponseAccountRefs;

    MockCoreBankAdapter(
            JdbcTemplate jdbc,
            PlatformTransactionManager txManager,
            IdGenerator ids,
            Clock clock,
            @Value("${insurbank.mock-bank.lost-response-account-refs:}") Set<String> lostResponseAccountRefs) {
        this.jdbc = jdbc;
        this.lostResponseAccountRefs = Set.copyOf(lostResponseAccountRefs);
        this.ids = ids;
        this.clock = clock;
        this.bankTx = new TransactionTemplate(txManager);
        this.bankTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.bankTx.setTimeout(5); // giây: chờ khóa tài khoản quá lâu → lỗi → use case ghi UNKNOWN
    }

    @Override
    public BankDebitOutcome debit(DebitInstruction instruction) {
        BankDebitOutcome outcome = bankTx.execute(status -> debitInBankTransaction(instruction));
        if (lostResponseAccountRefs.contains(instruction.accountRef())) {
            // Transaction của ngân hàng đã commit: tiền (nếu được duyệt) đã bị trừ, chỉ phản hồi là mất
            log.warn("Mock bank: mô phỏng mất phản hồi cho lệnh {} (kết quả thật: {})",
                    instruction.externalRef(), outcome == null ? null : outcome.getClass().getSimpleName());
            throw new SimulatedLostResponseException(instruction.externalRef());
        }
        return outcome;
    }

    /**
     * Tra cứu theo {@code external_ref} trong {@code debit_request}. Lệnh bị từ chối mà không ghi bản ghi (tài khoản
     * không tồn tại, sai loại tiền, quá hạn) trả {@code NotFound}: với Payment Service kết quả là như nhau, tiền chưa
     * bị trừ.
     */
    @Override
    public DebitInquiry inquire(UUID externalRef) {
        List<DebitInquiry> found = bankTx.execute(status -> jdbc.query(
                FIND_REQUEST,
                (rs, i) -> inquiryOf(rs.getString("result"), rs.getString("bank_reference")),
                externalRef));
        return found == null || found.isEmpty() ? new DebitInquiry.NotFound() : found.getFirst();
    }

    private static DebitInquiry inquiryOf(String result, String bankReference) {
        return switch (replay(result, bankReference)) {
            case BankDebitOutcome.Approved a -> new DebitInquiry.Approved(a.bankReference());
            case BankDebitOutcome.Declined d -> new DebitInquiry.Declined(d.code(), d.message(), d.retryable());
            case BankDebitOutcome.Unknown u -> new DebitInquiry.InProgress();
        };
    }

    @Override
    public BankCreditOutcome credit(CreditInstruction instruction) {
        BankCreditOutcome outcome = bankTx.execute(status -> creditInBankTransaction(instruction));
        if (lostResponseAccountRefs.contains(instruction.accountRef())) {
            log.warn("Mock bank: mô phỏng mất phản hồi cho lệnh ghi có {} (kết quả thật: {})",
                    instruction.externalRef(), outcome == null ? null : outcome.getClass().getSimpleName());
            throw new SimulatedLostResponseException(instruction.externalRef());
        }
        return outcome;
    }

    /** Tra cứu theo {@code external_ref} trong {@code credit_request}; lệnh từ chối mà không ghi bản ghi → NotFound. */
    @Override
    public CreditInquiry inquireCredit(UUID externalRef) {
        List<BankCreditOutcome> found = bankTx.execute(status -> jdbc.query(
                FIND_CREDIT,
                (rs, i) -> replayCredit(rs.getString("result"), rs.getString("bank_reference")),
                externalRef));
        if (found == null || found.isEmpty()) {
            return new CreditInquiry.NotFound();
        }
        return switch (found.getFirst()) {
            case BankCreditOutcome.Credited c -> new CreditInquiry.Credited(c.bankReference());
            case BankCreditOutcome.Declined d -> new CreditInquiry.Declined(d.code(), d.message());
            case BankCreditOutcome.Unknown u -> new CreditInquiry.InProgress();
        };
    }

    private BankCreditOutcome creditInBankTransaction(CreditInstruction in) {
        Optional<Account> locked = lockAccount(in.accountRef());
        if (locked.isEmpty()) {
            return new BankCreditOutcome.Declined("ACCOUNT_NOT_FOUND", "Không tìm thấy tài khoản nhận tiền");
        }
        Account account = locked.get();

        // Đã khóa tài khoản rồi mới kiểm tra external_ref: lệnh trùng chạy song song cũng chỉ ghi có một lần
        List<BankCreditOutcome> previous = jdbc.query(
                FIND_CREDIT, (rs, i) -> replayCredit(rs.getString("result"), rs.getString("bank_reference")),
                in.externalRef());
        if (!previous.isEmpty()) {
            log.info("Mock bank: lệnh ghi có {} đã xử lý, trả lại kết quả cũ", in.externalRef());
            return previous.getFirst();
        }

        Instant now = clock.instant();
        if (now.isAfter(in.expiresAt())) {
            log.warn("Mock bank: lệnh ghi có {} đến sau hạn {}, từ chối", in.externalRef(), in.expiresAt());
            return new BankCreditOutcome.Declined("INSTRUCTION_EXPIRED", "Lệnh ghi có đã hết hiệu lực");
        }
        if (!account.currency().equals(in.amount().currencyCode())) {
            return new BankCreditOutcome.Declined("CURRENCY_MISMATCH", "Tài khoản khác loại tiền");
        }
        BigDecimal amount = in.amount().amount();
        if (!"ACTIVE".equals(account.status())) {
            recordCredit(in, account, "ACCOUNT_BLOCKED", null, now);
            return new BankCreditOutcome.Declined("ACCOUNT_BLOCKED", "Tài khoản " + account.status());
        }

        BigDecimal newBalance =
                jdbc.queryForObject(CREDIT_BALANCE, BigDecimal.class, amount, Timestamp.from(now), account.id());
        String bankReference = "MCB-" + ids.newId();
        jdbc.update(INSERT_CREDIT_LEDGER, account.id(), amount, newBalance, in.externalRef(), Timestamp.from(now));
        recordCredit(in, account, "SUCCEEDED", bankReference, now);
        return new BankCreditOutcome.Credited(bankReference);
    }

    private void recordCredit(CreditInstruction in, Account account, String result, String bankReference, Instant now) {
        jdbc.update(
                INSERT_CREDIT,
                in.externalRef(),
                account.id(),
                in.amount().amount(),
                result,
                bankReference,
                Timestamp.from(now));
    }

    private static BankCreditOutcome replayCredit(String result, String bankReference) {
        return switch (result) {
            case "SUCCEEDED" -> new BankCreditOutcome.Credited(bankReference);
            case "ACCOUNT_BLOCKED" -> new BankCreditOutcome.Declined(result, "Tài khoản bị khóa");
            default -> new BankCreditOutcome.Unknown("Lệnh ghi có đang xử lý: " + result);
        };
    }

    private Optional<Account> lockAccount(String accountRef) {
        List<Account> accounts = jdbc.query(
                LOCK_ACCOUNT,
                (rs, i) -> new Account(
                        rs.getObject("id", UUID.class),
                        rs.getString("currency"),
                        rs.getBigDecimal("balance"),
                        rs.getString("status")),
                accountRef);
        return accounts.stream().findFirst();
    }

    private BankDebitOutcome debitInBankTransaction(DebitInstruction in) {
        Optional<Account> locked = lockAccount(in.accountRef());
        if (locked.isEmpty()) {
            return new BankDebitOutcome.Declined("ACCOUNT_NOT_FOUND", "Không tìm thấy tài khoản trích nợ", false);
        }
        Account account = locked.get();

        // Đã khóa tài khoản rồi mới kiểm tra external_ref: lệnh trùng chạy song song cũng thấy kết quả của nhau
        List<BankDebitOutcome> previous = jdbc.query(
                FIND_REQUEST, (rs, i) -> replay(rs.getString("result"), rs.getString("bank_reference")),
                in.externalRef());
        if (!previous.isEmpty()) {
            log.info("Mock bank: external_ref {} đã xử lý, trả lại kết quả cũ", in.externalRef());
            return previous.getFirst();
        }

        Instant now = clock.instant();
        // Lệnh đến sau hạn: từ chối, KHÔNG ghi debit_request. Lần tra cứu sau vẫn thấy NotFound, và job đối soát chỉ
        // chốt FAILED khi đã quá hạn, nên không có lệnh nào bị trừ tiền sau khi Payment đã coi là thất bại (ADR-0012)
        if (now.isAfter(in.expiresAt())) {
            log.warn("Mock bank: lệnh {} đến sau hạn {}, từ chối", in.externalRef(), in.expiresAt());
            return new BankDebitOutcome.Declined("INSTRUCTION_EXPIRED", "Lệnh trích nợ đã hết hiệu lực", true);
        }
        BigDecimal amount = in.amount().amount();
        if (!account.currency().equals(in.amount().currencyCode())) {
            return new BankDebitOutcome.Declined("CURRENCY_MISMATCH", "Tài khoản khác loại tiền", false);
        }
        if (!"ACTIVE".equals(account.status())) {
            record(in, account, "ACCOUNT_BLOCKED", null, now);
            return new BankDebitOutcome.Declined("ACCOUNT_BLOCKED", "Tài khoản " + account.status(), false);
        }

        List<BigDecimal> newBalance =
                jdbc.queryForList(DEBIT_BALANCE, BigDecimal.class, amount, Timestamp.from(now), account.id(), amount);
        if (newBalance.isEmpty()) {
            record(in, account, "INSUFFICIENT_FUNDS", null, now);
            return new BankDebitOutcome.Declined("INSUFFICIENT_FUNDS", "Số dư không đủ", true);
        }

        String bankReference = "MCB-" + ids.newId();
        jdbc.update(INSERT_LEDGER, account.id(), amount, newBalance.getFirst(), in.externalRef(), Timestamp.from(now));
        record(in, account, "SUCCEEDED", bankReference, now);
        return new BankDebitOutcome.Approved(bankReference);
    }

    private void record(DebitInstruction in, Account account, String result, String bankReference, Instant now) {
        jdbc.update(
                INSERT_REQUEST,
                in.externalRef(),
                account.id(),
                in.amount().amount(),
                result,
                bankReference,
                Timestamp.from(now));
    }

    private static BankDebitOutcome replay(String result, String bankReference) {
        return switch (result) {
            case "SUCCEEDED" -> new BankDebitOutcome.Approved(bankReference);
            case "INSUFFICIENT_FUNDS" -> new BankDebitOutcome.Declined(result, "Số dư không đủ", true);
            case "ACCOUNT_BLOCKED" -> new BankDebitOutcome.Declined(result, "Tài khoản bị khóa", false);
            default -> new BankDebitOutcome.Unknown("Lệnh trích nợ đang xử lý: " + result);
        };
    }

    private record Account(UUID id, String currency, BigDecimal balance, String status) {}
}
