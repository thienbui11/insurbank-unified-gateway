package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.payment.application.command.ExecuteDisbursementCommand;
import com.insurbank.payment.application.port.in.DisbursementResult;
import com.insurbank.payment.application.port.out.CoreBankPort.BankCreditOutcome;
import com.insurbank.payment.application.port.out.CoreBankPort.CreditInstruction;
import com.insurbank.payment.application.port.out.DisbursementPersistencePort;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.InboxPort;
import com.insurbank.payment.domain.model.ClaimPayout;
import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.domain.model.Money;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

/** Unit test luồng chi bồi thường TX1 → ngân hàng → TX2 với port giả trong bộ nhớ: không Spring, không DB. */
class ExecuteDisbursementServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-19T02:00:00.123456789Z");
    private static final UUID EVENT_ID = UUID.fromString("0193f000-0000-7000-8000-000000000901");
    private static final UUID POLICY_ID = UUID.fromString("0193f000-0000-7000-8000-000000000101");
    private static final String ACCOUNT = "ACCTKN-PAYOUT-0001";

    private final FakeTx tx = new FakeTx();
    private final FakeDisbursements store = new FakeDisbursements(tx);
    private final FakeInbox inbox = new FakeInbox(tx);
    private final FakeBank bank = new FakeBank(tx);
    private final AtomicLong idSeq = new AtomicLong(0x501);
    private final IdGenerator ids = () -> new UUID(0x0193f00000007000L, 0x8000000000000000L | idSeq.getAndIncrement());

    private final ExecuteDisbursementService service = new ExecuteDisbursementService(
            store, inbox, bank, ids, Clock.fixed(NOW, ZoneOffset.UTC), tx, tx);

    private static ExecuteDisbursementCommand command(UUID eventId) {
        return ExecuteDisbursementCommand.ofApprovedClaim(
                eventId, "CLM-2026-1102", POLICY_ID, ACCOUNT, Money.of("8000000", "VND"), "PARTIAL", 12);
    }

    @Test
    @DisplayName("Ngân hàng ghi có → SUCCEEDED; gọi đúng một lần, ngoài transaction, external_ref = id lệnh chi")
    void shouldCreditOnceOutsideTransaction() {
        bank.respond = in -> new BankCreditOutcome.Credited("MCB-1");

        DisbursementResult result = service.execute(command(EVENT_ID));

        assertThat(result.status()).isEqualTo(DisbursementStatus.SUCCEEDED);
        assertThat(result.bankReference()).isEqualTo("MCB-1");
        assertThat(result.replayed()).isFalse();
        assertThat(bank.calls).hasSize(1);
        CreditInstruction sent = bank.calls.getFirst();
        assertThat(sent.externalRef()).isEqualTo(result.disbursementId());
        assertThat(sent.accountRef()).isEqualTo(ACCOUNT);
        assertThat(sent.amount()).isEqualTo(Money.of("8000000", "VND"));
        assertThat(bank.calledInsideTransaction).as("không gọi ngân hàng trong transaction DB").isFalse();

        Disbursement saved = store.byKey.get("claim:CLM-2026-1102");
        assertThat(saved.status()).isEqualTo(DisbursementStatus.SUCCEEDED);
        assertThat(saved.sourceEventId()).isEqualTo(EVENT_ID);
        assertThat(store.history).containsExactly("null>PENDING", "PENDING>PROCESSING", "PROCESSING>SUCCEEDED");
        assertThat(inbox.seen).containsExactly(EVENT_ID);
    }

    @Test
    @DisplayName("Lệnh ghi có hết hạn 2 phút sau createdAt; thời điểm được cắt về micro giây như TIMESTAMPTZ")
    void shouldSendExpiryDerivedFromStoredCreatedAt() {
        bank.respond = in -> new BankCreditOutcome.Credited("MCB-1");

        service.execute(command(EVENT_ID));

        Disbursement saved = store.byKey.get("claim:CLM-2026-1102");
        assertThat(saved.createdAt()).isEqualTo(Instant.parse("2026-12-19T02:00:00.123456Z"));
        assertThat(bank.calls.getFirst().expiresAt()).isEqualTo(saved.creditInstructionExpiresAt());
    }

    @Test
    @DisplayName("Ngân hàng từ chối (tài khoản khóa) → FAILED với mã lỗi")
    void shouldFailWhenBankDeclines() {
        bank.respond = in -> new BankCreditOutcome.Declined("ACCOUNT_BLOCKED", "Tài khoản FROZEN");

        DisbursementResult result = service.execute(command(EVENT_ID));

        assertThat(result.status()).isEqualTo(DisbursementStatus.FAILED);
        assertThat(result.failureCode()).isEqualTo("ACCOUNT_BLOCKED");
    }

    @Test
    @DisplayName("Ngân hàng ném lỗi (timeout) → UNKNOWN, không gửi lại lệnh")
    void shouldMarkUnknownOnBankErrorWithoutRetry() {
        bank.respond = in -> {
            throw new IllegalStateException("read timed out");
        };

        DisbursementResult result = service.execute(command(EVENT_ID));

        assertThat(result.status()).isEqualTo(DisbursementStatus.UNKNOWN);
        assertThat(bank.calls).hasSize(1);
        assertThat(store.byKey.get("claim:CLM-2026-1102").failureMessage()).contains("read timed out");
    }

    @Test
    @DisplayName("Ngân hàng trả null hoặc Unknown → UNKNOWN")
    void shouldMarkUnknownWhenBankGivesNoAnswer() {
        bank.respond = in -> null;
        assertThat(service.execute(command(EVENT_ID)).status()).isEqualTo(DisbursementStatus.UNKNOWN);

        bank.respond = in -> new BankCreditOutcome.Unknown("gateway 504");
        ExecuteDisbursementCommand other = ExecuteDisbursementCommand.ofApprovedClaim(
                UUID.randomUUID(), "CLM-2026-9999", POLICY_ID, ACCOUNT, Money.of("1", "VND"), "APPROVE", 0);
        assertThat(service.execute(other).status()).isEqualTo(DisbursementStatus.UNKNOWN);
    }

    @Test
    @DisplayName("Sự kiện giao lại khi lệnh chi đã có (kể cả UNKNOWN) → trả lại lệnh cũ, không gọi ngân hàng")
    void shouldReplayExistingDisbursementWithoutCallingBank() {
        bank.respond = in -> new BankCreditOutcome.Unknown("timeout");
        DisbursementResult first = service.execute(command(EVENT_ID));
        int transactions = tx.count;

        DisbursementResult replay = service.execute(command(EVENT_ID));

        assertThat(replay.replayed()).isTrue();
        assertThat(replay.disbursementId()).isEqualTo(first.disbursementId());
        assertThat(replay.status()).isEqualTo(DisbursementStatus.UNKNOWN);
        assertThat(bank.calls).hasSize(1);
        assertThat(tx.count - transactions).as("đường nhanh chỉ đọc, không mở TX1").isEqualTo(1);
    }

    @Test
    @DisplayName("Sự kiện khác (eventId mới) cho cùng claim → không chi lần hai")
    void shouldNotPaySameClaimTwiceForDifferentEvents() {
        bank.respond = in -> new BankCreditOutcome.Credited("MCB-1");
        DisbursementResult first = service.execute(command(EVENT_ID));
        store.hideFromFastPath = true; // như hai luồng cùng vượt qua bước đọc nhanh

        DisbursementResult second = service.execute(command(UUID.randomUUID()));

        assertThat(second.replayed()).isTrue();
        assertThat(second.disbursementId()).isEqualTo(first.disbursementId());
        assertThat(bank.calls).hasSize(1);
    }

    @Test
    @DisplayName("INSERT trùng claim:{claimId} (luồng khác vừa commit) → đọc lại lệnh kia, không gọi ngân hàng")
    void shouldReplayWhenConcurrentInsertWins() {
        bank.respond = in -> new BankCreditOutcome.Credited("MCB-1");
        Disbursement winner = Disbursement.initiate(
                        UUID.randomUUID(), command(UUID.randomUUID()).payout(), UUID.randomUUID(), NOW)
                .withVersion(0)
                .markProcessing(NOW)
                .withVersion(1);
        store.concurrentWinner = winner;

        DisbursementResult result = service.execute(command(EVENT_ID));

        assertThat(result.replayed()).isTrue();
        assertThat(result.disbursementId()).isEqualTo(winner.id());
        assertThat(bank.calls).isEmpty();
    }

    @Test
    @DisplayName("Inbox đã có sự kiện mà không có lệnh chi → dữ liệu hỏng, ném lỗi thay vì chi tiền")
    void shouldRefuseWhenInboxHasEventButNoDisbursement() {
        inbox.seen.add(EVENT_ID);

        assertThatThrownBy(() -> service.execute(command(EVENT_ID))).isInstanceOf(IllegalStateException.class);
        assertThat(bank.calls).isEmpty();
    }

    @Test
    @DisplayName("Chỉ nhận claim APPROVE/PARTIAL có Fraud Score < 60: không chi hồ sơ SIU dù Policy gửi nhầm")
    void commandShouldRejectNonPayableClaims() {
        Money amount = Money.of("1000", "VND");
        assertThatThrownBy(() -> ExecuteDisbursementCommand.ofApprovedClaim(
                        EVENT_ID, "CLM-1", POLICY_ID, ACCOUNT, amount, "APPROVE", 60))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExecuteDisbursementCommand.ofApprovedClaim(
                        EVENT_ID, "CLM-1", POLICY_ID, ACCOUNT, amount, "APPROVE", -1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExecuteDisbursementCommand.ofApprovedClaim(
                        EVENT_ID, "CLM-1", POLICY_ID, ACCOUNT, amount, "REJECT", 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExecuteDisbursementCommand.ofApprovedClaim(
                        null, "CLM-1", POLICY_ID, ACCOUNT, amount, "APPROVE", 10))
                .isInstanceOf(NullPointerException.class);
        assertThat(ExecuteDisbursementCommand.ofApprovedClaim(
                                EVENT_ID, "CLM-1", POLICY_ID, ACCOUNT, amount, "APPROVE", 59)
                        .idempotencyKey())
                .isEqualTo("claim:CLM-1");
    }

    // ------------------------------------------------------------------ port giả

    /** Transaction giả: đếm số transaction và cho biết code đang chạy trong transaction hay không. */
    static final class FakeTx implements TransactionOperations {
        int count;
        boolean active;

        @Override
        public <T> T execute(TransactionCallback<T> action) {
            count++;
            active = true;
            try {
                return action.doInTransaction(new SimpleTransactionStatus());
            } finally {
                active = false;
            }
        }
    }

    static final class FakeInbox implements InboxPort {
        final Set<UUID> seen = new HashSet<>();
        private final FakeTx tx;

        FakeInbox(FakeTx tx) {
            this.tx = tx;
        }

        @Override
        public boolean markProcessed(UUID eventId) {
            assertThat(tx.active).as("inbox phải ghi trong TX1").isTrue();
            return seen.add(eventId);
        }
    }

    static final class FakeBank implements com.insurbank.payment.application.port.out.CoreBankPort {
        final List<CreditInstruction> calls = new ArrayList<>();
        Function<CreditInstruction, BankCreditOutcome> respond = in -> new BankCreditOutcome.Credited("MCB");
        boolean calledInsideTransaction;
        private final FakeTx tx;

        FakeBank(FakeTx tx) {
            this.tx = tx;
        }

        @Override
        public BankCreditOutcome credit(CreditInstruction instruction) {
            calls.add(instruction);
            calledInsideTransaction |= tx.active;
            return respond.apply(instruction);
        }

        @Override
        public CreditInquiry inquireCredit(UUID externalRef) {
            throw new UnsupportedOperationException();
        }

        @Override
        public BankDebitOutcome debit(DebitInstruction instruction) {
            throw new AssertionError("chi bồi thường không bao giờ được gọi debit");
        }

        @Override
        public DebitInquiry inquire(UUID externalRef) {
            throw new UnsupportedOperationException();
        }
    }

    static final class FakeDisbursements implements DisbursementPersistencePort {
        final Map<String, Disbursement> byKey = new HashMap<>();
        final List<String> history = new ArrayList<>();
        boolean hideFromFastPath;
        Disbursement concurrentWinner;
        private final FakeTx tx;

        FakeDisbursements(FakeTx tx) {
            this.tx = tx;
        }

        @Override
        public Optional<Disbursement> findByIdempotencyKey(String idempotencyKey) {
            if (hideFromFastPath) {
                hideFromFastPath = false;
                return Optional.empty();
            }
            return Optional.ofNullable(byKey.get(idempotencyKey));
        }

        @Override
        public Optional<Disbursement> findById(UUID id) {
            return byKey.values().stream().filter(d -> d.id().equals(id)).findFirst();
        }

        @Override
        public List<Disbursement> findByClaimId(String claimId) {
            throw new UnsupportedOperationException("chi bồi thường không liệt kê các lần chi");
        }

        @Override
        public List<Disbursement> findAwaitingReconciliation(
                Instant updatedBefore,
                com.insurbank.payment.application.port.out.PaymentPersistencePort.UnresolvedCursor after,
                int limit) {
            throw new UnsupportedOperationException("chi bồi thường không duyệt lệnh chờ đối soát");
        }

        @Override
        public Optional<Disbursement> insertIfAbsent(Disbursement pending) {
            assertThat(tx.active).isTrue();
            if (concurrentWinner != null) {
                byKey.put(concurrentWinner.idempotencyKey(), concurrentWinner);
                concurrentWinner = null;
                return Optional.empty();
            }
            if (byKey.containsKey(pending.idempotencyKey())) {
                return Optional.empty();
            }
            Disbursement saved = pending.withVersion(0);
            byKey.put(saved.idempotencyKey(), saved);
            history.add("null>" + saved.status());
            return Optional.of(saved);
        }

        @Override
        public Disbursement update(Disbursement disbursement, DisbursementStatus fromStatus) {
            assertThat(tx.active).isTrue();
            Disbursement current = byKey.get(disbursement.idempotencyKey());
            assertThat(current.version()).as("optimistic lock").isEqualTo(disbursement.version());
            Disbursement saved = disbursement.withVersion(current.version() + 1);
            byKey.put(saved.idempotencyKey(), saved);
            history.add(fromStatus + ">" + saved.status());
            return saved;
        }
    }
}
