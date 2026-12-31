package com.insurbank.payment.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.payment.domain.exception.DisbursementNotRetryableException;
import com.insurbank.payment.domain.exception.InvalidDisbursementTransitionException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class DisbursementTest {

    private static final Instant NOW = Instant.parse("2026-12-19T02:00:00Z");
    private static final UUID ID = UUID.fromString("0193f000-0000-7000-8000-000000000501");
    private static final UUID EVENT_ID = UUID.fromString("0193f000-0000-7000-8000-000000000901");
    private static final UUID POLICY_ID = UUID.fromString("0193f000-0000-7000-8000-000000000101");

    static ClaimPayout payout() {
        return new ClaimPayout("CLM-2026-1102", POLICY_ID, "ACCTKN-SECRET-0001", Money.of("8000000", "VND"));
    }

    private static Disbursement pending() {
        return Disbursement.initiate(ID, payout(), EVENT_ID, NOW);
    }

    private static Disbursement processing() {
        return pending().withVersion(0).markProcessing(NOW.plusSeconds(1));
    }

    @Test
    @DisplayName("Lệnh chi mới ở PENDING, khóa idempotency = claim:{claimId}")
    void shouldStartPendingWithClaimIdempotencyKey() {
        Disbursement d = pending();

        assertThat(d.status()).isEqualTo(DisbursementStatus.PENDING);
        assertThat(d.idempotencyKey()).isEqualTo("claim:CLM-2026-1102");
        assertThat(Disbursement.idempotencyKeyOf("CLM-2026-1102")).isEqualTo(d.idempotencyKey());
        assertThat(d.version()).isNull();
        assertThat(d.completedAt()).isNull();
    }

    @Test
    @DisplayName("PENDING → PROCESSING → SUCCEEDED, có bankReference và completedAt")
    void shouldSucceedWithBankReference() {
        Instant done = NOW.plusSeconds(2);

        Disbursement succeeded = processing().markSucceeded("MCB-1", done);

        assertThat(succeeded.status()).isEqualTo(DisbursementStatus.SUCCEEDED);
        assertThat(succeeded.bankReference()).isEqualTo("MCB-1");
        assertThat(succeeded.completedAt()).isEqualTo(done);
        assertThat(succeeded.updatedAt()).isEqualTo(done);
    }

    @Test
    @DisplayName("Ngân hàng từ chối → FAILED có failureCode")
    void shouldFailWithCode() {
        Disbursement failed = processing().markFailed("ACCOUNT_BLOCKED", "Tài khoản FROZEN", NOW.plusSeconds(2));

        assertThat(failed.status()).isEqualTo(DisbursementStatus.FAILED);
        assertThat(failed.failureCode()).isEqualTo("ACCOUNT_BLOCKED");
        assertThat(failed.completedAt()).isNotNull();
    }

    @Test
    @DisplayName("Timeout → UNKNOWN, chưa phải trạng thái cuối; đối soát chốt được sau đó")
    void shouldGoUnknownThenAllowReconciliation() {
        Disbursement unknown = processing().markUnknown("timeout", NOW.plusSeconds(2));

        assertThat(unknown.status()).isEqualTo(DisbursementStatus.UNKNOWN);
        assertThat(unknown.completedAt()).isNull();
        assertThat(unknown.status().awaitsReconciliation()).isTrue();
        assertThat(unknown.markSucceeded("MCB-2", NOW.plusSeconds(60)).status())
                .isEqualTo(DisbursementStatus.SUCCEEDED);
    }

    @Test
    @DisplayName("Không chi lại lệnh đã chốt: SUCCEEDED → bất kỳ trạng thái nào đều bị từ chối")
    void shouldRejectTransitionFromTerminalState() {
        Disbursement succeeded = processing().markSucceeded("MCB-1", NOW.plusSeconds(2));

        assertThatThrownBy(() -> succeeded.markFailed("X", "x", NOW.plusSeconds(3)))
                .isInstanceOf(InvalidDisbursementTransitionException.class);
        assertThatThrownBy(() -> succeeded.markProcessing(NOW.plusSeconds(3)))
                .isInstanceOf(InvalidDisbursementTransitionException.class);
    }

    @Test
    @DisplayName("PENDING không được nhảy thẳng sang SUCCEEDED: phải qua PROCESSING trước khi gọi ngân hàng")
    void shouldRejectSucceededDirectlyFromPending() {
        assertThatThrownBy(() -> pending().markSucceeded("MCB-1", NOW))
                .isInstanceOf(InvalidDisbursementTransitionException.class);
    }

    @Test
    @DisplayName("Bất biến giống CHECK ở DB: SUCCEEDED phải có bankReference, FAILED phải có failureCode")
    void shouldEnforceDatabaseInvariants() {
        assertThatThrownBy(() -> processing().markSucceeded(" ", NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> processing().markFailed(null, "x", NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Disbursement(
                        ID, payout(), EVENT_ID, null, null, DisbursementStatus.SUCCEEDED, null, null, null, 1L, NOW,
                        NOW, NOW))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new Disbursement(
                        ID, payout(), EVENT_ID, null, null, DisbursementStatus.PROCESSING, null, null, null, 1L, NOW,
                        NOW, NOW))
                .as("completedAt chỉ có ở trạng thái cuối")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Lệnh ghi có hết hiệu lực sau 2 phút kể từ createdAt (để đối soát chốt được ở 9c)")
    void creditInstructionExpiresTwoMinutesAfterCreation() {
        assertThat(processing().creditInstructionExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(2)));
    }

    @Test
    @DisplayName("Chi lại là một lệnh mới: id và hạn mới, cùng hồ sơ, tài khoản, số tiền; khóa trỏ về lệnh thất bại")
    void shouldStartRetryAsNewPendingInstructionWithSamePayout() {
        Disbursement failed = processing().markFailed("ACCOUNT_BLOCKED", "blocked", NOW.plusSeconds(2));
        UUID newId = UUID.fromString("0193f000-0000-7000-8000-000000000502");
        Instant later = NOW.plus(Duration.ofDays(3));

        Disbursement retry = failed.retry(newId, "reviewer-sub", later);

        assertThat(retry.id()).isEqualTo(newId);
        assertThat(retry.payout()).isEqualTo(failed.payout());
        assertThat(retry.sourceEventId()).isEqualTo(failed.sourceEventId());
        assertThat(retry.status()).isEqualTo(DisbursementStatus.PENDING);
        assertThat(retry.retryOf()).isEqualTo(ID);
        assertThat(retry.requestedBy()).isEqualTo("reviewer-sub");
        assertThat(retry.idempotencyKey()).isEqualTo("retry:" + ID).isEqualTo(Disbursement.retryKeyOf(ID));
        assertThat(retry.version()).as("chưa lưu").isNull();
        assertThat(retry.failureCode()).isNull();
        assertThat(retry.creditInstructionExpiresAt()).isEqualTo(later.plus(Duration.ofMinutes(2)));
    }

    @Test
    void shouldKeepRetryOriginThroughItsWholeLife() {
        Disbursement retry = processing()
                .markFailed("ACCOUNT_BLOCKED", "blocked", NOW)
                .retry(UUID.fromString("0193f000-0000-7000-8000-000000000502"), "reviewer-sub", NOW)
                .withVersion(0)
                .markProcessing(NOW)
                .markSucceeded("MCB-1", NOW);

        assertThat(retry.retryOf()).isEqualTo(ID);
        assertThat(retry.requestedBy()).isEqualTo("reviewer-sub");
    }

    @ParameterizedTest
    @EnumSource(value = DisbursementStatus.class, names = "FAILED", mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("Chỉ FAILED được chi lại: mọi trạng thái khác nghĩa là tiền đã đi, hoặc có thể đã đi")
    void shouldRefuseToRetryAnythingButFailed(DisbursementStatus status) {
        Disbursement d = switch (status) {
            case PENDING -> pending();
            case PROCESSING -> processing();
            case UNKNOWN -> processing().markUnknown("timeout", NOW);
            case SUCCEEDED -> processing().markSucceeded("MCB-1", NOW);
            case FAILED -> throw new IllegalArgumentException("FAILED chi lại được");
        };

        assertThatThrownBy(() -> d.retry(UUID.fromString("0193f000-0000-7000-8000-000000000502"), "reviewer", NOW))
                .isInstanceOf(DisbursementNotRetryableException.class)
                .hasMessageContaining(status.name());
    }

    @Test
    void shouldRequireWhoAskedForTheRetry() {
        Disbursement failed = processing().markFailed("ACCOUNT_BLOCKED", "blocked", NOW);
        UUID newId = UUID.fromString("0193f000-0000-7000-8000-000000000502");

        assertThatThrownBy(() -> failed.retry(newId, " ", NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> failed.retry(newId, null, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> failed.retry(newId, "r".repeat(65), NOW))
                .as("requested_by VARCHAR(64)")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Disbursement(
                        newId, payout(), EVENT_ID, ID, null, DisbursementStatus.PENDING, null, null, null, null, NOW,
                        NOW, null))
                .as("ck_disbursement_requested_by")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("toString không in token tài khoản nhận tiền")
    void toStringHidesPayoutAccount() {
        assertThat(pending().toString()).doesNotContain("ACCTKN-SECRET");
        assertThat(payout().toString()).doesNotContain("ACCTKN-SECRET");
        assertThat(processing().markFailed("X", "x", NOW).retry(EVENT_ID, "reviewer-sub", NOW).toString())
                .doesNotContain("reviewer-sub");
    }

    @Test
    @DisplayName("Claim chi trả phải có số tiền dương và mã claim hợp lệ")
    void shouldValidatePayout() {
        assertThatThrownBy(() -> new ClaimPayout("CLM-1", POLICY_ID, "ACC", Money.of("0", "VND")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClaimPayout(" ", POLICY_ID, "ACC", Money.of("1", "VND")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClaimPayout("C".repeat(41), POLICY_ID, "ACC", Money.of("1", "VND")))
                .as("claim_id VARCHAR(40)")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClaimPayout("CLM-1", POLICY_ID, "A".repeat(65), Money.of("1", "VND")))
                .as("payout_account_ref VARCHAR(64)")
                .isInstanceOf(IllegalArgumentException.class);
    }
}
