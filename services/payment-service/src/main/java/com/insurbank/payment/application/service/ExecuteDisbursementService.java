package com.insurbank.payment.application.service;

import com.insurbank.payment.application.command.ExecuteDisbursementCommand;
import com.insurbank.payment.application.port.in.DisbursementResult;
import com.insurbank.payment.application.port.in.ExecuteDisbursementUseCase;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.BankCreditOutcome;
import com.insurbank.payment.application.port.out.CoreBankPort.CreditInstruction;
import com.insurbank.payment.application.port.out.DisbursementPersistencePort;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.InboxPort;
import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.DisbursementStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Chi tiền bồi thường bằng <b>hai transaction ngắn kẹp lời gọi ngân hàng</b>, cùng khuôn auto-debit (ADR-0007).
 *
 * <pre>
 * 0. (đọc)  Claim đã có lệnh chi (claim:{claimId})? → trả lại, không gọi ngân hàng.
 * 1. TX1    Inbox(eventId) + INSERT disbursement PENDING → PROCESSING trong một commit.
 *           Trùng claim:{claimId} → trả lệnh chi đã có.
 * 2. ---    Gọi ngân hàng NGOÀI transaction, external_ref = disbursement.id. Không retry.
 * 3. TX2    SUCCEEDED / FAILED; timeout → UNKNOWN, chờ đối soát (PR 9c).
 * </pre>
 *
 * <p><b>Không dùng Redis lock</b> như auto-debit: ghi có không chạm dòng nóng nào phía Payment (không có số dư phải
 * kiểm tra trước khi trừ), nên lock không giảm được tranh chấp đáng kể. Ba lớp chống chi trùng vẫn đủ (ADR-0006):
 *
 * <ol>
 *   <li>inbox theo {@code eventId}: cùng một message giao lặp;
 *   <li>unique {@code claim:{claimId}}: sự kiện khác cho cùng claim, hoặc nhiều luồng cùng vượt qua bước 0;
 *   <li>ngân hàng idempotent theo {@code external_ref}: lớp cuối nếu cùng một lệnh bị gửi lặp.
 * </ol>
 *
 * <p>Lệnh chi đã có ở {@code PROCESSING} (pod chết giữa TX1 và TX2) cũng được trả lại, không gửi lại ngân hàng: chỉ
 * đối soát được hỏi ngân hàng rồi chốt. {@code PENDING} không bao giờ được commit một mình vì TX1 chuyển luôn sang
 * {@code PROCESSING}.
 *
 * <p>Thời điểm lấy từ {@link Clock} được cắt về micro giây (độ chính xác của {@code TIMESTAMPTZ}), để hạn lệnh gửi
 * ngân hàng trùng khớp với giá trị đối soát tính lại từ DB.
 */
public class ExecuteDisbursementService implements ExecuteDisbursementUseCase {

    private static final Logger log = LoggerFactory.getLogger(ExecuteDisbursementService.class);

    private final DisbursementPersistencePort disbursements;
    private final InboxPort inbox;
    private final CoreBankPort coreBank;
    private final IdGenerator ids;
    private final Clock clock;
    private final TransactionOperations tx;
    private final TransactionOperations readTx;

    public ExecuteDisbursementService(
            DisbursementPersistencePort disbursements,
            InboxPort inbox,
            CoreBankPort coreBank,
            IdGenerator ids,
            Clock clock,
            TransactionOperations tx,
            TransactionOperations readTx) {
        this.disbursements = disbursements;
        this.inbox = inbox;
        this.coreBank = coreBank;
        this.ids = ids;
        this.clock = clock;
        this.tx = tx;
        this.readTx = readTx;
    }

    @Override
    public DisbursementResult execute(ExecuteDisbursementCommand command) {
        // Bước 0: claim đã có lệnh chi (kể cả FAILED, UNKNOWN) thì không bao giờ chi lại
        Optional<Disbursement> existing =
                readTx.execute(s -> disbursements.findByIdempotencyKey(command.idempotencyKey()));
        if (existing != null && existing.isPresent()) {
            return replay(command, existing.get());
        }

        // Bước 1 (TX1): ghi nhận sự kiện + ý định trước khi chạm vào tiền
        Started started = tx.execute(s -> start(command));
        if (started.alreadyHandled()) {
            return replay(command, started.disbursement());
        }
        Disbursement processing = started.disbursement();

        // Bước 2: gọi ngân hàng, không giữ connection DB
        BankCreditOutcome outcome = callBank(processing);

        // Bước 3 (TX2): chốt kết quả
        Disbursement completed = tx.execute(s -> complete(processing, outcome));
        log.info("Chi bồi thường xong: disbursementId={}, claimId={}, status={}, amount={}",
                completed.id(), completed.claimId(), completed.status(), completed.amount());
        return DisbursementResult.processed(completed);
    }

    private Started start(ExecuteDisbursementCommand command) {
        boolean firstDelivery = inbox.markProcessed(command.eventId());
        // Kiểm tra lại trong TX1: luồng khác có thể đã tạo lệnh chi sau bước 0
        Optional<Disbursement> earlier = disbursements.findByIdempotencyKey(command.idempotencyKey());
        if (earlier.isPresent()) {
            return new Started(earlier.get(), true);
        }
        if (!firstDelivery) {
            // Inbox và lệnh chi được ghi trong cùng TX1, nên có inbox mà không có lệnh chi là dữ liệu hỏng
            throw new IllegalStateException("Sự kiện " + command.eventId()
                    + " đã có trong inbox nhưng không có lệnh chi " + command.idempotencyKey());
        }
        Instant now = now();
        Disbursement pending = Disbursement.initiate(ids.newId(), command.payout(), command.eventId(), now);
        Optional<Disbursement> inserted = disbursements.insertIfAbsent(pending);
        if (inserted.isEmpty()) {
            // Luồng khác vừa commit lệnh chi cho cùng claim trong lúc câu INSERT chờ
            Disbursement winner = disbursements
                    .findByIdempotencyKey(command.idempotencyKey())
                    .orElseThrow(() -> new IllegalStateException(
                            "INSERT trùng " + command.idempotencyKey() + " nhưng không đọc được lệnh chi"));
            return new Started(winner, true);
        }
        Disbursement processing = disbursements.update(inserted.get().markProcessing(now), DisbursementStatus.PENDING);
        return new Started(processing, false);
    }

    /**
     * Gọi ngân hàng đúng một lần, {@code external_ref = disbursement.id}. Mọi lỗi đều thành
     * {@link BankCreditOutcome.Unknown}: không biết tiền đã vào tài khoản khách hay chưa thì tuyệt đối không gửi lại.
     */
    private BankCreditOutcome callBank(Disbursement processing) {
        CreditInstruction instruction = new CreditInstruction(
                processing.id(),
                processing.payoutAccountRef(),
                processing.amount(),
                processing.creditInstructionExpiresAt());
        try {
            BankCreditOutcome outcome = coreBank.credit(instruction);
            return outcome != null ? outcome : new BankCreditOutcome.Unknown("Ngân hàng không trả kết quả");
        } catch (RuntimeException e) {
            log.warn("Gọi ngân hàng ghi có lỗi, đánh dấu UNKNOWN: disbursementId={}, error={}",
                    processing.id(), e.toString());
            return new BankCreditOutcome.Unknown(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private Disbursement complete(Disbursement processing, BankCreditOutcome outcome) {
        Instant now = now();
        Disbursement next = switch (outcome) {
            case BankCreditOutcome.Credited credited -> processing.markSucceeded(credited.bankReference(), now);
            case BankCreditOutcome.Declined declined -> processing.markFailed(declined.code(), declined.message(), now);
            case BankCreditOutcome.Unknown unknown -> processing.markUnknown(unknown.reason(), now);
        };
        return disbursements.update(next, DisbursementStatus.PROCESSING);
    }

    private DisbursementResult replay(ExecuteDisbursementCommand command, Disbursement existing) {
        if (!existing.payout().equals(command.payout())) {
            // Policy chỉ phát một ClaimApproved cho mỗi claim; khác dữ liệu là dấu hiệu cần điều tra, không chi thêm
            log.error("ClaimApproved {} cho claim {} khác lệnh chi đã có {}: không chi thêm, cần kiểm tra",
                    command.eventId(), existing.claimId(), existing.id());
        } else {
            log.info("Claim {} đã có lệnh chi {} ({}), không chi lại",
                    existing.claimId(), existing.id(), existing.status());
        }
        return DisbursementResult.replayed(existing);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * Kết quả TX1.
     *
     * @param alreadyHandled {@code true}: claim đã có lệnh chi, {@code disbursement} là lệnh cũ và KHÔNG được gọi
     *     ngân hàng
     */
    private record Started(Disbursement disbursement, boolean alreadyHandled) {}
}
