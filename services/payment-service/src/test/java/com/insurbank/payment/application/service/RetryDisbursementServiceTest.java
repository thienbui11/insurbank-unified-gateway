package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.payment.application.command.RetryDisbursementCommand;
import com.insurbank.payment.application.port.in.DisbursementView;
import com.insurbank.payment.application.port.in.RetryDisbursementResult;
import com.insurbank.payment.application.port.in.RetryDisbursementResult.NotFound;
import com.insurbank.payment.application.port.in.RetryDisbursementResult.Processed;
import com.insurbank.payment.application.port.in.RetryDisbursementResult.Reason;
import com.insurbank.payment.application.port.in.RetryDisbursementResult.Rejected;
import com.insurbank.payment.application.port.out.CoreBankPort.BankCreditOutcome;
import com.insurbank.payment.application.port.out.CoreBankPort.CreditInstruction;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.service.DisbursementFakes.FakeBank;
import com.insurbank.payment.application.service.DisbursementFakes.FakeDisbursements;
import com.insurbank.payment.application.service.DisbursementFakes.FakeTx;
import com.insurbank.payment.domain.model.ClaimPayout;
import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.domain.model.Money;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.MDC;

/** Unit test luồng chi lại (ADR-0023) với port giả trong bộ nhớ: không Spring, không DB. */
class RetryDisbursementServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-30T02:00:00.123456789Z");
    private static final Instant THREE_DAYS_AGO = NOW.minus(Duration.ofDays(3));
    private static final UUID FIRST = UUID.fromString("0193f000-0000-7000-8000-000000000401");
    private static final ClaimPayout PAYOUT = new ClaimPayout(
            "CLM-2026-1102",
            UUID.fromString("0193f000-0000-7000-8000-000000000101"),
            "ACCTKN-PAYOUT-0001",
            Money.of("8000000", "VND"));

    private final FakeTx tx = new FakeTx();
    private final FakeDisbursements store = new FakeDisbursements(tx);
    private final FakeBank bank = new FakeBank(tx);
    private final AtomicLong idSeq = new AtomicLong(0x501);
    private final IdGenerator ids = () -> new UUID(0x0193f00000007000L, 0x8000000000000000L | idSeq.getAndIncrement());

    private final RetryDisbursementService service =
            new RetryDisbursementService(store, bank, ids, Clock.fixed(NOW, ZoneOffset.UTC), tx, tx);

    @Test
    @DisplayName("Chi lại bằng lệnh mới: gọi ngân hàng một lần, ngoài transaction, mã mới, cùng tài khoản và số tiền")
    void shouldCreditOnceWithNewInstructionOutsideTransaction() {
        given(DisbursementStatus.FAILED);
        bank.respond = in -> new BankCreditOutcome.Credited("MCB-2");

        Processed result = processed(retry(FIRST));

        DisbursementView retry = result.disbursement();
        assertThat(result.replayed()).isFalse();
        assertThat(result.responseStatus()).isEqualTo(201);
        assertThat(retry.status()).isEqualTo(DisbursementStatus.SUCCEEDED);
        assertThat(retry.bankReference()).isEqualTo("MCB-2");
        assertThat(retry.id()).isNotEqualTo(FIRST);
        assertThat(retry.retryOf()).isEqualTo(FIRST);
        assertThat(bank.calls).hasSize(1);
        CreditInstruction sent = bank.calls.getFirst();
        assertThat(sent.externalRef()).as("gửi lại mã cũ chỉ nhận lại lời từ chối cũ").isEqualTo(retry.id());
        assertThat(sent.accountRef()).isEqualTo("ACCTKN-PAYOUT-0001");
        assertThat(sent.amount()).isEqualTo(Money.of("8000000", "VND"));
        assertThat(sent.expiresAt())
                .as("hạn mới, cắt về micro giây; không phải hạn của lệnh ba ngày trước")
                .isEqualTo(Instant.parse("2026-12-30T02:02:00.123456Z"));
        assertThat(bank.calledInsideTransaction).as("không gọi ngân hàng trong transaction DB").isFalse();
        assertThat(store.findById(retry.id())).hasValueSatisfying(
                d -> assertThat(d.requestedBy()).isEqualTo("reviewer-sub"));
        assertThat(store.findById(FIRST)).hasValueSatisfying(
                d -> assertThat(d.status()).as("lệnh cũ giữ nguyên làm bằng chứng").isEqualTo(DisbursementStatus.FAILED));
        assertThat(store.history).containsExactly("null>PENDING", "PENDING>PROCESSING", "PROCESSING>SUCCEEDED");
    }

    @Test
    @DisplayName("Log của lượt chi lại, kể cả lúc gọi ngân hàng, mang mã hồ sơ; xong thì trả luồng về như cũ")
    void shouldRetryUnderClaimId() {
        given(DisbursementStatus.FAILED);
        AtomicReference<String> duringBankCall = new AtomicReference<>();
        bank.respond = in -> {
            duringBankCall.set(MDC.get("correlation_id"));
            return new BankCreditOutcome.Credited("MCB-2");
        };

        processed(retry(FIRST));

        assertThat(duringBankCall).hasValue("CLM-2026-1102");
        assertThat(MDC.get("correlation_id")).isNull();
    }

    @Test
    @DisplayName("Bấm lần hai → trả lại lệnh đã có, không gọi ngân hàng")
    void shouldReturnExistingRetryWithoutCallingBank() {
        given(DisbursementStatus.FAILED);
        Processed first = processed(retry(FIRST));

        Processed second = processed(retry(FIRST));

        assertThat(second.replayed()).isTrue();
        assertThat(second.disbursement()).isEqualTo(first.disbursement());
        assertThat(bank.calls).hasSize(1);
    }

    @Test
    @DisplayName("Người khác vừa bấm trước, lệnh của họ còn đang chạy → trả lệnh đó với 202, không gọi ngân hàng")
    void shouldReturnWinnerWhenAnotherRetryCommitsFirst() {
        Disbursement failed = given(DisbursementStatus.FAILED);
        UUID winnerId = UUID.fromString("0193f000-0000-7000-8000-000000000999");
        store.concurrentWinner =
                failed.retry(winnerId, "other-reviewer", NOW).withVersion(0).markProcessing(NOW).withVersion(1);

        Processed result = processed(retry(FIRST));

        assertThat(result.replayed()).isTrue();
        assertThat(result.disbursement().id()).isEqualTo(winnerId);
        assertThat(result.responseStatus()).isEqualTo(202);
        assertThat(bank.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = DisbursementStatus.class, names = "FAILED", mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("Chưa thất bại thì không chi lại: tiền đã đi, hoặc có thể đã đi")
    void shouldRejectUnlessFailed(DisbursementStatus status) {
        given(status);

        assertThat(retry(FIRST))
                .isEqualTo(new Rejected(
                        status == DisbursementStatus.SUCCEEDED ? Reason.CLAIM_ALREADY_PAID : Reason.PAYOUT_IN_PROGRESS));
        assertThat(bank.calls).isEmpty();
        assertThat(store.byKey).hasSize(1);
    }

    @Test
    void shouldReturnNotFoundForUnknownId() {
        assertThat(retry(FIRST)).isEqualTo(new NotFound());
        assertThat(bank.calls).isEmpty();
    }

    @Test
    @DisplayName("Ngân hàng không trả lời → UNKNOWN (202); chi lại chính lệnh đó bị từ chối, chờ đối soát")
    void shouldLeaveRetryUnknownWhenBankThrows() {
        given(DisbursementStatus.FAILED);
        bank.respond = in -> {
            throw new IllegalStateException("read timed out");
        };

        Processed result = processed(retry(FIRST));

        assertThat(result.disbursement().status()).isEqualTo(DisbursementStatus.UNKNOWN);
        assertThat(result.responseStatus()).isEqualTo(202);
        assertThat(retry(result.disbursement().id())).isEqualTo(new Rejected(Reason.PAYOUT_IN_PROGRESS));
        assertThat(bank.calls).hasSize(1);
    }

    @Test
    @DisplayName("Chi lại vẫn thất bại thì chi lại tiếp từ lệnh mới; bấm trên trang cũ của lệnh đầu không tạo lệnh nào")
    void shouldRetryFailedRetryAndKeepOldPageHarmless() {
        given(DisbursementStatus.FAILED);
        bank.respond = in -> new BankCreditOutcome.Declined("ACCOUNT_BLOCKED", "Tài khoản FROZEN");
        DisbursementView second = processed(retry(FIRST)).disbursement();
        assertThat(second.status()).isEqualTo(DisbursementStatus.FAILED);
        bank.respond = in -> new BankCreditOutcome.Credited("MCB-3");

        DisbursementView third = processed(retry(second.id())).disbursement();
        Processed fromOldPage = processed(retry(FIRST));

        assertThat(third.status()).isEqualTo(DisbursementStatus.SUCCEEDED);
        assertThat(third.retryOf()).isEqualTo(second.id());
        assertThat(fromOldPage.replayed()).isTrue();
        assertThat(fromOldPage.disbursement().id()).isEqualTo(second.id());
        assertThat(bank.calls).hasSize(2);
        assertThat(store.byKey).hasSize(3);
    }

    @Test
    @DisplayName("Ngân hàng đã ghi có nhưng DB rớt lúc lưu kết quả: bấm lại nhận lệnh đang PROCESSING, không chi thêm")
    void shouldNotCreditAgainWhenSavingResultFailed() {
        given(DisbursementStatus.FAILED);
        store.failSavingResult = true;
        assertThatThrownBy(() -> retry(FIRST)).hasMessageContaining("DB rớt");

        Processed again = processed(retry(FIRST));

        assertThat(again.replayed()).isTrue();
        assertThat(again.disbursement().status()).isEqualTo(DisbursementStatus.PROCESSING);
        assertThat(again.responseStatus()).isEqualTo(202);
        assertThat(bank.calls).hasSize(1);
    }

    @Test
    @DisplayName("INSERT bị chặn mà không có lệnh chi lại nào: claim còn lệnh khác đang sống → ném lỗi, không chi")
    void shouldFailLoudlyWhenClaimHasAnotherActivePayout() {
        Disbursement failed = given(DisbursementStatus.FAILED);
        Disbursement stray = Disbursement.initiate(UUID.randomUUID(), PAYOUT, failed.sourceEventId(), NOW).withVersion(0);
        store.byKey.put("dữ liệu sai", stray);

        assertThatThrownBy(() -> retry(FIRST)).isInstanceOf(IllegalStateException.class);
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void commandShouldRequireWhoAsked() {
        assertThatThrownBy(() -> new RetryDisbursementCommand(null, "reviewer")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new RetryDisbursementCommand(FIRST, " ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryDisbursementCommand(FIRST, "r".repeat(65)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ hỗ trợ

    private RetryDisbursementResult retry(UUID id) {
        return service.retry(new RetryDisbursementCommand(id, "reviewer-sub"));
    }

    private static Processed processed(RetryDisbursementResult result) {
        assertThat(result).isInstanceOf(Processed.class);
        return (Processed) result;
    }

    /** Lần chi đầu của hồ sơ, đang ở {@code status}, tạo ba ngày trước. */
    private Disbursement given(DisbursementStatus status) {
        Disbursement pending = Disbursement.initiate(
                FIRST, PAYOUT, UUID.fromString("0193f000-0000-7000-8000-000000000901"), THREE_DAYS_AGO);
        Disbursement d = switch (status) {
            case PENDING -> pending;
            case PROCESSING -> pending.markProcessing(THREE_DAYS_AGO);
            case UNKNOWN -> pending.markProcessing(THREE_DAYS_AGO).markUnknown("timeout", THREE_DAYS_AGO);
            case SUCCEEDED -> pending.markProcessing(THREE_DAYS_AGO).markSucceeded("MCB-1", THREE_DAYS_AGO);
            case FAILED ->
                    pending.markProcessing(THREE_DAYS_AGO).markFailed("ACCOUNT_BLOCKED", "FROZEN", THREE_DAYS_AGO);
        };
        Disbursement saved = d.withVersion(2);
        store.byKey.put(saved.idempotencyKey(), saved);
        return saved;
    }
}
