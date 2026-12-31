package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.insurbank.payment.application.command.ExecuteDisbursementCommand;
import com.insurbank.payment.application.command.RetryDisbursementCommand;
import com.insurbank.payment.application.port.in.DisbursementResult;
import com.insurbank.payment.application.port.in.ExecuteDisbursementUseCase;
import com.insurbank.payment.application.port.in.RetryDisbursementResult;
import com.insurbank.payment.application.port.in.RetryDisbursementResult.Processed;
import com.insurbank.payment.application.port.in.RetryDisbursementUseCase;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.support.AbstractPaymentIT;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.images.builder.Transferable;

/**
 * Chạy đúng các câu SQL trong mục {@code ClaimPayoutFailed} của {@code docs/runbook-alerts.md}. Người trực dán chúng vào
 * {@code psql} lúc có sự cố về tiền, nên câu SQL sai cột hay không chặn được chi trùng phải làm CI đỏ, không phải lúc đó
 * mới biết.
 *
 * <p>Khối ghi nhận chi tay chạy bằng chính {@code psql}, với {@code AUTOCOMMIT} tắt: người trực chuyển tiền ngay sau khi
 * thấy kết quả, nên kết quả đó phải có nghĩa là đã commit, kể cả khi máy họ cấu hình khác mặc định.
 */
class ManualPayoutRunbookIT extends AbstractPaymentIT {

    private static final Path RUNBOOK = Path.of("..", "..", "docs", "runbook-alerts.md");
    private static final Pattern SQL_BLOCK = Pattern.compile("```sql\\R(.*?)```", Pattern.DOTALL);

    @MockitoSpyBean
    private CoreBankPort coreBank;

    @Autowired
    private ExecuteDisbursementUseCase disburse;

    @Autowired
    private RetryDisbursementUseCase retry;

    @Autowired
    private MeterRegistry meters;

    @Test
    @DisplayName("Chi tay theo runbook: in ra đúng số tiền, cảnh báo tắt, và nút chi lại không chi thêm được nữa")
    void shouldRecordManualPayoutAndBlockLaterRetry() throws Exception {
        double before = unresolved();
        String claimId = claimId();
        DisbursementResult failed = approve(claimId, "ACCTKN-IT-CLOSED");
        assertThat(failed.failureCode()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(waitingClaims()).contains(claimId);

        String output = recordManualPayout(failed.disbursementId());

        assertThat(output.lines()).as("in ra số tiền phải chuyển, rồi báo đã commit")
                .contains(claimId + "|8000000.00|VND")
                .endsWith("COMMIT");
        assertThat(unresolved()).isEqualTo(before);
        assertThat(waitingClaims()).doesNotContain(claimId);

        Processed late = (Processed) retry(failed.disbursementId());
        assertThat(late.replayed()).isTrue();
        assertThat(late.disbursement().status()).isEqualTo(DisbursementStatus.SUCCEEDED);
        assertThat(late.disbursement().bankReference()).isEqualTo("PC-2026-0001");
        verify(coreBank, times(1)).credit(any()); // chỉ lần chi đầu, đã bị từ chối

        assertThat(jdbc.queryForMap(
                        "SELECT d.requested_by, h.detail ->> 'manualVoucher' AS voucher FROM payment.disbursement d"
                                + " JOIN payment.disbursement_status_history h ON h.disbursement_id = d.id WHERE d.id = ?",
                        late.disbursement().id()))
                .as("truy lại được ai chi, theo phiếu nào")
                .containsEntry("requested_by", "NV-0042")
                .containsEntry("voucher", "PC-2026-0001");
    }

    @Test
    @DisplayName("Người khác đã bấm chi lại trước: câu SQL báo trùng khóa, người trực biết là không được chuyển tiền")
    void shouldRefuseManualPayoutAfterSomeoneRetried() throws Exception {
        String account = openAccount("0", "FROZEN");
        DisbursementResult failed = approve(claimId(), account);
        jdbc.update("UPDATE mock_core_bank.account SET status = 'ACTIVE' WHERE account_ref = ?", account);
        retry(failed.disbursementId());

        String output = recordManualPayout(failed.disbursementId());

        assertThat(output).contains("uq_disbursement_idempotency").endsWith("ROLLBACK").doesNotContain("|VND");
        assertThat(balanceOf(account)).isEqualByComparingTo("8000000");
    }

    @Test
    @DisplayName("Lệnh đã chi thành công: câu SQL trả 0 dòng, không ghi gì")
    void shouldReturnNothingWhenPayoutDidNotFail() throws Exception {
        String claimId = claimId();
        DisbursementResult paid = approve(claimId, openAccount("0", "ACTIVE"));

        assertThat(recordManualPayout(paid.disbursementId())).contains("(0 rows)").doesNotContain("|VND");
        assertThat(count("SELECT count(*) FROM payment.disbursement WHERE claim_id = ?", claimId)).isEqualTo(1);
    }

    @Test
    @DisplayName("Bấm chi lại đúng lúc câu SQL chi tay chưa commit: người bấm chờ rồi nhận phiếu chi tay, ngân hàng không chi")
    void shouldMakeRetryWaitForManualPayoutInProgress() throws Exception {
        String account = openAccount("0", "FROZEN");
        DisbursementResult failed = approve(claimId(), account);
        jdbc.update("UPDATE mock_core_bank.account SET status = 'ACTIVE' WHERE account_ref = ?", account);
        String slow = manualPayoutBlock(failed.disbursementId()).replace("COMMIT;", "SELECT pg_sleep(2);\nCOMMIT;");

        try (ExecutorService accountant = Executors.newSingleThreadExecutor()) {
            Future<String> manual = accountant.submit(() -> psql(slow));
            await("câu SQL đã chèn, chưa commit").atMost(Duration.ofSeconds(20)).until(() -> count(
                            "SELECT count(*) FROM pg_stat_activity WHERE state = 'active' AND query LIKE 'SELECT pg_sleep(2)%'")
                    == 1);

            Processed retried = (Processed) retry(failed.disbursementId());

            assertThat(retried.replayed()).isTrue();
            assertThat(retried.disbursement().bankReference()).isEqualTo("PC-2026-0001");
            assertThat(manual.get(20, TimeUnit.SECONDS)).endsWith("COMMIT");
        }
        verify(coreBank, times(1)).credit(any()); // chỉ lần chi đầu, đã bị từ chối
        assertThat(balanceOf(account)).isEqualByComparingTo("0");
    }

    // ------------------------------------------------------------------ hỗ trợ

    private static String recordManualPayout(UUID failedId) throws IOException, InterruptedException {
        return psql(manualPayoutBlock(failedId));
    }

    /** Khối SQL trong runbook sau khi người trực điền ba dòng {@code \\set}. */
    private static String manualPayoutBlock(UUID failedId) throws IOException {
        String block = runbookSql("manualVoucher")
                .replace("<id của lần chi FAILED>", failedId.toString())
                .replace("<số phiếu chi>", "PC-2026-0001")
                .replace("<mã nhân viên>", "NV-0042");
        assertThat(block).as("còn chỗ phải điền mà runbook không nói tới").doesNotContain("'<");
        return block;
    }

    /** Mọi thứ người trực nhìn thấy khi dán {@code script}: kết quả, lỗi, và dòng COMMIT hay ROLLBACK. */
    private static String psql(String script) throws IOException, InterruptedException {
        String file = "/tmp/runbook-" + UUID.randomUUID() + ".sql";
        POSTGRES.copyFileToContainer(Transferable.of(script), file);
        ExecResult result = POSTGRES.execInContainer(
                "sh",
                "-c",
                "psql -X -A -v AUTOCOMMIT=off -U " + POSTGRES.getUsername() + " -d " + POSTGRES.getDatabaseName() + " -f "
                        + file + " 2>&1");
        return result.getStdout().strip();
    }

    /** Cột claim_id của câu "Xem ở đâu". */
    private List<Object> waitingClaims() throws IOException {
        return jdbc.queryForList(runbookSql("NOT EXISTS")).stream()
                .map(row -> row.get("claim_id"))
                .toList();
    }

    /** Khối {@code sql} duy nhất có chứa {@code marker} trong mục ClaimPayoutFailed. */
    private static String runbookSql(String marker) throws IOException {
        String section = Files.readString(RUNBOOK).split("(?m)^## ClaimPayoutFailed$")[1].split("(?m)^## ")[0];
        List<String> blocks = SQL_BLOCK.matcher(section)
                .results()
                .map((MatchResult m) -> m.group(1))
                .filter(block -> block.contains(marker))
                .toList();
        assertThat(blocks).as("khối SQL có %s", marker).hasSize(1);
        return blocks.getFirst();
    }

    private DisbursementResult approve(String claimId, String account) {
        return disburse.execute(ExecuteDisbursementCommand.ofApprovedClaim(
                UUID.randomUUID(), claimId, UUID.randomUUID(), account, Money.of("8000000", "VND"), "APPROVE", 8));
    }

    private RetryDisbursementResult retry(UUID failedId) {
        return retry.retry(new RetryDisbursementCommand(failedId, "reviewer-it"));
    }

    private double unresolved() {
        return meters.get("payment.disbursement.failed.unresolved").gauge().value();
    }

    private static String claimId() {
        return "CLM-IT-MP-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }
}
