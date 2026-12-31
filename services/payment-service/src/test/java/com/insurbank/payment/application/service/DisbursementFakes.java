package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.DisbursementPersistencePort;
import com.insurbank.payment.application.port.out.InboxPort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort.UnresolvedCursor;
import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.DisbursementStatus;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

/** Port giả trong bộ nhớ cho unit test của hai luồng chi tiền: lần đầu và chi lại. */
final class DisbursementFakes {

    private DisbursementFakes() {}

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

    static final class FakeBank implements CoreBankPort {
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
        boolean failSavingResult;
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
                UnresolvedCursor after,
                int limit) {
            throw new UnsupportedOperationException("chi bồi thường không duyệt lệnh chờ đối soát");
        }

        /** Như DB: trùng khóa, hoặc claim còn lệnh chưa thất bại ({@code uq_disbursement_active_per_claim}) thì rỗng. */
        @Override
        public Optional<Disbursement> insertIfAbsent(Disbursement pending) {
            assertThat(tx.active).isTrue();
            if (concurrentWinner != null) {
                byKey.put(concurrentWinner.idempotencyKey(), concurrentWinner);
                concurrentWinner = null;
                return Optional.empty();
            }
            boolean active = byKey.values().stream()
                    .anyMatch(d -> d.claimId().equals(pending.claimId()) && d.status() != DisbursementStatus.FAILED);
            if (active || byKey.containsKey(pending.idempotencyKey())) {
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
            if (disbursement.status().isTerminal() && failSavingResult) {
                failSavingResult = false;
                throw new IllegalStateException("DB rớt sau khi ngân hàng đã trả lời");
            }
            Disbursement current = byKey.get(disbursement.idempotencyKey());
            assertThat(current.version()).as("optimistic lock").isEqualTo(disbursement.version());
            Disbursement saved = disbursement.withVersion(current.version() + 1);
            byKey.put(saved.idempotencyKey(), saved);
            history.add(fromStatus + ">" + saved.status());
            return saved;
        }
    }
}
