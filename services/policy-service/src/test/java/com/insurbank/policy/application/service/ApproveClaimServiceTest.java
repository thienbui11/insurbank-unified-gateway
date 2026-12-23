package com.insurbank.policy.application.service;

import static com.insurbank.policy.domain.model.ClaimFixtures.vnd;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.policy.application.command.ApproveClaimCommand;
import com.insurbank.policy.application.port.in.ApproveClaimResult;
import com.insurbank.policy.application.port.in.ApproveClaimResult.AlreadyDecided;
import com.insurbank.policy.application.port.in.ApproveClaimResult.Decided;
import com.insurbank.policy.application.port.in.ApproveClaimResult.KeyReused;
import com.insurbank.policy.application.port.in.ApproveClaimResult.Refused;
import com.insurbank.policy.application.port.in.ClaimRefusal;
import com.insurbank.policy.domain.event.ClaimApproved;
import com.insurbank.policy.domain.model.ApprovalChannel;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.BenefitLimitRule;
import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.ClaimDecision;
import com.insurbank.policy.domain.model.ClaimFixtures;
import com.insurbank.policy.domain.model.ClaimLimit;
import com.insurbank.policy.domain.model.ClaimRejectionReason;
import com.insurbank.policy.domain.model.ClaimStatus;
import com.insurbank.policy.domain.model.InvoiceFingerprint;
import com.insurbank.policy.domain.model.LimitBasis;
import com.insurbank.policy.domain.model.LineOfBusiness;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.PolicyCoverage;
import com.insurbank.policy.domain.model.PolicyFixtures;
import com.insurbank.policy.domain.model.PolicyPeriod;
import com.insurbank.policy.domain.model.PolicyStatus;
import com.insurbank.policy.domain.model.RequestKey;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ApproveClaimServiceTest {

    private static final UUID POLICY_ID = PolicyFixtures.POLICY_ID;
    private static final LocalDate EFFECTIVE = LocalDate.of(2026, 1, 5);
    private static final LocalDate EVENT = LocalDate.of(2026, 11, 2);
    private static final PolicyPeriod YEAR_1 = new PolicyPeriod(EFFECTIVE, EFFECTIVE.plusYears(1));
    private static final String HASH_A = "a".repeat(64);
    private static final String HASH_B = "b".repeat(64);
    private static final InvoiceFingerprint INVOICE = invoiceNo("60862399");

    private final InMemoryPolicyStore store = new InMemoryPolicyStore();
    private final AtomicLong idSeq = new AtomicLong();
    private final ApproveClaimService service = new ApproveClaimService(
            store, store, store, store,
            () -> new UUID(0x0193f00000007000L, 0x8000000000000000L | idSeq.incrementAndGet()),
            Clock.fixed(PolicyFixtures.NOW, ZoneOffset.UTC),
            store);

    // ------------------------------------------------------------------ dữ liệu

    private InMemoryPolicyStore healthPolicy(PolicyStatus status) {
        return store.with(PolicyFixtures.policy(status))
                .with(new PolicyCoverage(POLICY_ID, "HEALTH_GOLD", LineOfBusiness.HEALTH, vnd("200000000"), EFFECTIVE,
                        EFFECTIVE.plusYears(3)))
                .with("HEALTH_GOLD", new BenefitLimitRule(Benefit.INPATIENT, LimitBasis.FIXED, vnd("100000000")))
                .with("HEALTH_GOLD", new BenefitLimitRule(Benefit.OUTPATIENT, LimitBasis.NONE, null));
    }

    private InMemoryPolicyStore e2Policy() {
        return healthPolicy(PolicyStatus.ACTIVE)
                .with(new ClaimLimit(POLICY_ID, Benefit.INPATIENT, YEAR_1, vnd("100000000"), vnd("92000000"), 7L));
    }

    private static ApproveClaimCommand command(String claimId, String proposed, String key, String hash) {
        return command(claimId, Benefit.INPATIENT, EVENT, proposed, 0, ApprovalChannel.AUTO, key, hash);
    }

    private static ApproveClaimCommand command(
            String claimId, String proposed, String key, String hash, InvoiceFingerprint invoice) {
        return command(claimId, Benefit.INPATIENT, EVENT, proposed, 0, ApprovalChannel.AUTO, key, hash, invoice);
    }

    /** Mặc định mỗi claim một hóa đơn riêng (số hóa đơn = mã claim). */
    private static ApproveClaimCommand command(
            String claimId,
            Benefit benefit,
            LocalDate eventDate,
            String proposed,
            int fraudScore,
            ApprovalChannel channel,
            String key,
            String hash) {
        return command(claimId, benefit, eventDate, proposed, fraudScore, channel, key, hash, invoiceNo(claimId));
    }

    private static ApproveClaimCommand command(
            String claimId,
            Benefit benefit,
            LocalDate eventDate,
            String proposed,
            int fraudScore,
            ApprovalChannel channel,
            String key,
            String hash,
            InvoiceFingerprint invoice) {
        return new ApproveClaimCommand(claimId, POLICY_ID, benefit, eventDate, vnd(proposed), vnd(proposed),
                ClaimDecision.APPROVE, List.of("SK-4.1"), fraudScore, null, invoice, channel, "svc-claim-api",
                new RequestKey("claim-api", key, hash));
    }

    private static InvoiceFingerprint invoiceNo(String number) {
        return InvoiceFingerprint.of("0319000233", "1C26TSM", number).orElseThrow();
    }

    private static Claim decided(ApproveClaimResult result) {
        assertThat(result).isInstanceOf(Decided.class);
        return ((Decided) result).claim();
    }

    private static ClaimRefusal refusal(ApproveClaimResult result) {
        assertThat(result).isInstanceOf(Refused.class);
        return ((Refused) result).refusal();
    }

    private ClaimLimit inpatientYear1() {
        return store.claimLimits.get(POLICY_ID + "/INPATIENT/" + YEAR_1.start());
    }

    // ------------------------------------------------------------------ quyết định tiền

    @Test
    @DisplayName("E2: đề xuất 15 triệu khi còn 8 triệu → PARTIAL 8 triệu; claim, hạn mức, outbox cùng một transaction")
    void shouldCutToRemainingLimitAndWriteEverythingInOneTransaction() {
        e2Policy();

        Claim claim = decided(service.approve(command("CLM-2026-1302", "15000000", "key-e2-0001", HASH_A)));

        assertThat(claim.status()).isEqualTo(ClaimStatus.APPROVED);
        assertThat(claim.decision()).isEqualTo(ClaimDecision.PARTIAL);
        assertThat(claim.approved()).isEqualTo(vnd("8000000"));
        assertThat(claim.limitCharge().remainingAfter()).isEqualTo(Money.zero("VND"));
        assertThat(claim.limitCharge().periodStart()).isEqualTo(YEAR_1.start());
        assertThat(claim.approvedBy()).isEqualTo("system:auto");
        assertThat(claim.decidedAt()).isEqualTo(PolicyFixtures.NOW);
        assertThat(inpatientYear1().used()).isEqualTo(vnd("100000000"));

        ClaimApproved event = store.claimEvents.getFirst();
        assertThat(event.approved()).isEqualTo(vnd("8000000"));
        assertThat(event.claimed()).isEqualTo(vnd("15000000"));
        assertThat(event.payoutAccountRef()).isEqualTo(PolicyFixtures.policy(PolicyStatus.ACTIVE).debitAccountRef());
        assertThat(event.eventId()).isNotEqualTo(claim.id());
        assertThat(store.writes).as("một transaction").allMatch(w -> w.startsWith("1:"))
                .containsExactly("1:claim CLM-2026-1302 APPROVED", "1:claim_limit used 100000000.00",
                        "1:outbox ClaimApproved CLM-2026-1302");
    }

    @Test
    @DisplayName("Thời điểm quyết định cắt về micro giây như TIMESTAMPTZ: lần gửi lại trả đúng giá trị lần đầu")
    void shouldTruncateDecisionTimeToDatabasePrecision() {
        e2Policy();
        ApproveClaimService nanoClock = new ApproveClaimService(store, store, store, store, UUID::randomUUID,
                Clock.fixed(PolicyFixtures.NOW.plusNanos(111_133_900), ZoneOffset.UTC), store);

        Claim claim = decided(nanoClock.approve(command("CLM-2026-1302", "15000000", "key-e2-0001", HASH_A)));

        assertThat(claim.decidedAt()).isEqualTo(PolicyFixtures.NOW.plusNanos(111_133_000));
    }

    @Test
    @DisplayName("Claim đầu tiên của năm hợp đồng mở dòng hạn mức 100 triệu rồi trừ")
    void shouldOpenLimitForFirstClaimOfPolicyYear() {
        healthPolicy(PolicyStatus.ACTIVE);

        Claim claim = decided(service.approve(command("CLM-2026-1101", "21838000", "key-h1-0001", HASH_A)));

        assertThat(claim.decision()).isEqualTo(ClaimDecision.APPROVE);
        assertThat(claim.approved()).isEqualTo(vnd("21838000"));
        assertThat(inpatientYear1().limit()).isEqualTo(vnd("100000000"));
        assertThat(inpatientYear1().used()).isEqualTo(vnd("21838000"));
        assertThat(claim.limitCharge().remainingAfter()).isEqualTo(vnd("78162000"));
    }

    @Test
    @DisplayName("Mỗi năm hợp đồng một dòng hạn mức: năm thứ hai không bị trừ vào năm thứ nhất")
    void shouldChargeLimitOfPolicyYearContainingEventDate() {
        e2Policy();

        Claim claim = decided(service.approve(command("CLM-2027-0001", Benefit.INPATIENT, LocalDate.of(2027, 2, 1),
                "15000000", 0, ApprovalChannel.AUTO, "key-y2-0001", HASH_A)));

        assertThat(claim.decision()).isEqualTo(ClaimDecision.APPROVE);
        assertThat(claim.limitCharge().periodStart()).isEqualTo(LocalDate.of(2027, 1, 5));
        assertThat(inpatientYear1().used()).as("năm thứ nhất giữ nguyên").isEqualTo(vnd("92000000"));
    }

    @Test
    @DisplayName("Hết hạn mức: claim REJECTED được lưu, không có sự kiện chi tiền")
    void shouldRecordRejectionWithoutEventWhenLimitExhausted() {
        healthPolicy(PolicyStatus.ACTIVE)
                .with(new ClaimLimit(POLICY_ID, Benefit.INPATIENT, YEAR_1, vnd("100000000"), vnd("100000000"), 9L));

        Claim claim = decided(service.approve(command("CLM-2026-1303", "6000000", "key-ex-0001", HASH_A)));

        assertThat(claim.status()).isEqualTo(ClaimStatus.REJECTED);
        assertThat(claim.adjudication().rejectionReason()).isEqualTo(ClaimRejectionReason.LIMIT_EXHAUSTED);
        assertThat(claim.approved()).isEqualTo(Money.zero("VND"));
        assertThat(store.claimEvents).isEmpty();
        assertThat(inpatientYear1().version()).as("không ghi hạn mức").isEqualTo(9L);
    }

    @Test
    @DisplayName("Ngoại trú không có hạn mức năm: duyệt đúng đề xuất, không đụng bảng hạn mức")
    void shouldApproveProposalForBenefitWithoutAnnualLimit() {
        healthPolicy(PolicyStatus.ACTIVE);

        Claim claim = decided(service.approve(command("CLM-2026-1102", Benefit.OUTPATIENT, EVENT, "880000", 0,
                ApprovalChannel.AUTO, "key-h2-0001", HASH_A)));

        assertThat(claim.approved()).isEqualTo(vnd("880000"));
        assertThat(claim.limitCharge()).isNull();
        assertThat(store.claimLimits).isEmpty();
        assertThat(store.claimEvents).hasSize(1);
    }

    @Test
    @DisplayName("Xe: hạn mức năm bằng số tiền bảo hiểm của hợp đồng")
    void shouldUseSumInsuredAsMotorLimit() {
        store.with(PolicyFixtures.policy(PolicyStatus.ACTIVE))
                .with(new PolicyCoverage(POLICY_ID, "MOTOR_BASIC", LineOfBusiness.MOTOR, vnd("550000000"), EFFECTIVE,
                        EFFECTIVE.plusYears(1)))
                .with("MOTOR_BASIC", new BenefitLimitRule(Benefit.MOTOR, LimitBasis.SUM_INSURED, null));

        Claim claim = decided(service.approve(command("CLM-2026-1201", Benefit.MOTOR, EVENT, "15800000", 0,
                ApprovalChannel.AUTO, "key-m1-0001", HASH_A)));

        assertThat(claim.limitCharge().remainingAfter()).isEqualTo(vnd("534200000"));
    }

    @Test
    @DisplayName("Hợp đồng đang ân hạn vẫn được bồi thường")
    void shouldApproveClaimOnPolicyInGrace() {
        healthPolicy(PolicyStatus.GRACE);

        assertThat(decided(service.approve(command("CLM-2026-1101", "1000000", "key-gr-0001", HASH_A))).isApproved())
                .isTrue();
    }

    // ------------------------------------------------------------------ idempotency

    @Test
    @DisplayName("Gửi lại cùng khóa, cùng nội dung: trả lại kết quả đã lưu, không ghi gì thêm")
    void shouldReplaySameRequest() {
        e2Policy();
        Claim first = decided(service.approve(command("CLM-2026-1302", "15000000", "key-e2-0001", HASH_A)));
        int writes = store.writes.size();

        ApproveClaimResult again = service.approve(command("CLM-2026-1302", "15000000", "key-e2-0001", HASH_A));

        assertThat(again).isEqualTo(new Decided(first, true));
        assertThat(store.writes).hasSize(writes);
        assertThat(store.claimEvents).hasSize(1);
    }

    @Test
    void shouldRejectSameKeyWithDifferentContent() {
        e2Policy();
        service.approve(command("CLM-2026-1302", "15000000", "key-e2-0001", HASH_A));

        assertThat(service.approve(command("CLM-2026-1302", "14000000", "key-e2-0001", HASH_B)))
                .isInstanceOf(KeyReused.class);
    }

    @Test
    @DisplayName("Khóa khác nhưng cùng claimId: không quyết định lần hai, không trừ hạn mức lần hai")
    void shouldNotDecideSameClaimTwice() {
        healthPolicy(PolicyStatus.ACTIVE);
        Claim first = decided(service.approve(command("CLM-2026-1101", "21838000", "key-h1-0001", HASH_A)));

        ApproveClaimResult second = service.approve(command("CLM-2026-1101", "21838000", "key-h1-0002", HASH_A));

        assertThat(second).isEqualTo(new AlreadyDecided(first));
        assertThat(inpatientYear1().used()).isEqualTo(vnd("21838000"));
        assertThat(store.claimEvents).hasSize(1);
    }

    @Test
    @DisplayName("Hai claim khác nhau của cùng hợp đồng: claim sau chỉ được phần hạn mức còn lại")
    void shouldGiveSecondClaimOnlyWhatIsLeft() {
        e2Policy();

        Claim a = decided(service.approve(command("CLM-2026-1302", "6000000", "key-a-00001", HASH_A)));
        Claim b = decided(service.approve(command("CLM-2026-1304", "6000000", "key-b-00001", HASH_B)));

        assertThat(a.approved()).isEqualTo(vnd("6000000"));
        assertThat(b.approved()).isEqualTo(vnd("2000000"));
        assertThat(b.decision()).isEqualTo(ClaimDecision.PARTIAL);
        assertThat(inpatientYear1().used()).isEqualTo(vnd("100000000"));
    }

    // ------------------------------------------------------------------ từ chối không ghi gì

    @Test
    @DisplayName("Kênh tự động gặp Fraud Score 30: cần người duyệt (403), không mở transaction")
    void shouldRequireManualApprovalForAutoChannelFromThirty() {
        e2Policy();

        ApproveClaimResult result = service.approve(command("CLM-2026-1303", Benefit.INPATIENT, EVENT, "960000", 30,
                ApprovalChannel.AUTO, "key-e3-0001", HASH_A));

        assertThat(refusal(result)).isEqualTo(ClaimRefusal.MANUAL_APPROVAL_REQUIRED);
        assertThat(store.txCount).isZero();
    }

    @Test
    void shouldLetManualChannelApproveFraudScoreThirtyAndRecordApprover() {
        healthPolicy(PolicyStatus.ACTIVE);

        Claim claim = decided(service.approve(command("CLM-2026-1303", Benefit.OUTPATIENT, EVENT, "960000", 30,
                ApprovalChannel.MANUAL, "key-e3-0001", HASH_A)));

        assertThat(claim.approvedBy()).isEqualTo("svc-claim-api");
        assertThat(claim.fraudScore()).isEqualTo(30);
    }

    @Test
    @DisplayName("Fraud Score từ 60: chuyển SIU, kể cả người duyệt cũng không duyệt được")
    void shouldRefuseSiuCaseForEveryChannel() {
        e2Policy();

        assertThat(refusal(service.approve(command("CLM-2026-1103", Benefit.INPATIENT, EVENT, "1350000", 70,
                        ApprovalChannel.MANUAL, "key-h3-0001", HASH_A))))
                .isEqualTo(ClaimRefusal.SIU_REFERRAL_REQUIRED);
        assertThat(store.claims).isEmpty();
    }

    @Test
    void shouldRefuseUnknownPolicy() {
        assertThat(refusal(service.approve(command("CLM-2026-9999", "100000", "key-nf-0001", HASH_A))))
                .isEqualTo(ClaimRefusal.POLICY_NOT_FOUND);
    }

    @Test
    void shouldRefuseLapsedPolicy() {
        healthPolicy(PolicyStatus.LAPSED);

        assertThat(refusal(service.approve(command("CLM-2026-1101", "100000", "key-lp-0001", HASH_A))))
                .isEqualTo(ClaimRefusal.POLICY_NOT_IN_FORCE);
        assertThat(store.writes).isEmpty();
    }

    @Test
    void shouldRefuseEventOutsideCoverage() {
        healthPolicy(PolicyStatus.ACTIVE);

        assertThat(refusal(service.approve(command("CLM-2025-0001", Benefit.INPATIENT, LocalDate.of(2026, 1, 4),
                        "100000", 0, ApprovalChannel.AUTO, "key-oc-0001", HASH_A))))
                .isEqualTo(ClaimRefusal.EVENT_OUTSIDE_COVERAGE);
    }

    @Test
    @DisplayName("Claim xe trên hợp đồng sức khỏe, hoặc quyền lợi chưa cấu hình hạn mức: không duyệt")
    void shouldRefuseBenefitNotCoveredByProduct() {
        healthPolicy(PolicyStatus.ACTIVE);
        store.rules.remove("HEALTH_GOLD/OUTPATIENT");

        assertThat(refusal(service.approve(command("CLM-2026-0002", Benefit.MOTOR, EVENT, "100000", 0,
                        ApprovalChannel.AUTO, "key-bn-0001", HASH_A))))
                .isEqualTo(ClaimRefusal.BENEFIT_NOT_COVERED);
        assertThat(refusal(service.approve(command("CLM-2026-0003", Benefit.OUTPATIENT, EVENT, "100000", 0,
                        ApprovalChannel.AUTO, "key-bn-0002", HASH_A))))
                .isEqualTo(ClaimRefusal.BENEFIT_NOT_COVERED);
    }

    @Test
    void shouldRefuseCurrencyDifferentFromPolicy() {
        healthPolicy(PolicyStatus.ACTIVE);
        ApproveClaimCommand usd = new ApproveClaimCommand("CLM-2026-0004", POLICY_ID, Benefit.INPATIENT, EVENT,
                Money.of("100", "USD"), Money.of("100", "USD"), ClaimDecision.APPROVE, List.of("SK-4.1"), 0, null,
                INVOICE, ApprovalChannel.AUTO, "svc-claim-api", new RequestKey("claim-api", "key-cu-0001", HASH_A));

        assertThat(refusal(service.approve(usd))).isEqualTo(ClaimRefusal.CURRENCY_MISMATCH);
    }

    @Test
    @DisplayName("Lỗi giữa chừng: hạn mức, claim, outbox cùng rollback")
    void shouldRollBackEverythingWhenOutboxFails() {
        e2Policy();
        // Outbox ghi sau cùng: lúc này claim đã INSERT và hạn mức đã trừ
        store.claimEventFailure = new IllegalStateException("outbox");

        assertThatThrownBy(() -> service.approve(command("CLM-2026-1302", "15000000", "key-e2-0001", HASH_A)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(inpatientYear1().used()).isEqualTo(vnd("92000000"));
        assertThat(store.claims).isEmpty();
        assertThat(store.claimEvents).isEmpty();
    }

    // ------------------------------------------------------------------ một hóa đơn một claim (ADR-0017)

    @Test
    @DisplayName("Hóa đơn đã được chi ở hợp đồng khác: từ chối, nêu mã claim đã dùng, không ghi gì")
    void shouldRefuseInvoiceAlreadyApprovedOnAnotherPolicy() {
        e2Policy();
        store.claims.add(ClaimFixtures.approvedOnOtherPolicy(INVOICE));

        ApproveClaimResult result =
                service.approve(command("CLM-2026-1302", "5000000", "key-dup-0001", HASH_A, INVOICE));

        assertThat(refusal(result)).isEqualTo(ClaimRefusal.DUPLICATE_INVOICE);
        assertThat(((Refused) result).detail()).contains("CLM-2026-0000000BB66").doesNotContain(INVOICE.value());
        assertThat(store.writes).isEmpty();
    }

    @Test
    @DisplayName("Hợp đồng khác vừa chi cùng hóa đơn giữa lúc kiểm và lúc INSERT: thua, chưa trừ hạn mức đồng nào")
    void shouldLeaveLimitUntouchedWhenInsertLosesTheRace() {
        e2Policy();
        store.beforeClaimInsert = () -> store.claims.add(ClaimFixtures.approvedOnOtherPolicy(INVOICE));

        ApproveClaimResult result =
                service.approve(command("CLM-2026-1302", "5000000", "key-race-0001", HASH_A, INVOICE));

        assertThat(refusal(result)).isEqualTo(ClaimRefusal.DUPLICATE_INVOICE);
        assertThat(((Refused) result).detail()).contains("CLM-2026-0000000BB66");
        assertThat(inpatientYear1().used()).isEqualTo(vnd("92000000"));
        assertThat(store.claimEvents).isEmpty();
    }

    @Test
    @DisplayName("Gửi lại lệnh đã thành công: nhận lại kết quả cũ, không bị báo trùng với chính nó")
    void shouldReplayApprovedCommandInsteadOfReportingDuplicate() {
        e2Policy();
        ApproveClaimCommand command = command("CLM-2026-1302", "5000000", "key-self-0001", HASH_A, INVOICE);
        Claim first = decided(service.approve(command));

        assertThat(service.approve(command)).isEqualTo(new Decided(first, true));
    }

    @Test
    @DisplayName("Claim bị từ chối vì hết hạn mức không chiếm hóa đơn: chưa đồng nào được chi")
    void shouldNotReserveInvoiceWhenLimitIsExhausted() {
        healthPolicy(PolicyStatus.ACTIVE)
                .with(new ClaimLimit(POLICY_ID, Benefit.INPATIENT, YEAR_1, vnd("100000000"), vnd("100000000"), 9L));

        Claim rejected = decided(service.approve(command("CLM-2026-1303", "5000000", "key-exh-0001", HASH_A, INVOICE)));
        Claim outpatient = decided(service.approve(command("CLM-2026-1304", Benefit.OUTPATIENT, EVENT, "5000000", 0,
                ApprovalChannel.AUTO, "key-exh-0002", HASH_B, INVOICE)));

        assertThat(rejected.status()).isEqualTo(ClaimStatus.REJECTED);
        assertThat(outpatient.isApproved()).isTrue();
        assertThat(outpatient.invoice()).isEqualTo(INVOICE);
    }

    @Test
    @DisplayName("Kênh AUTO phải kèm định danh hóa đơn; người duyệt thì được duyệt hồ sơ không có hóa đơn điện tử")
    void shouldRequireInvoiceOnAutoChannelOnly() {
        healthPolicy(PolicyStatus.ACTIVE);

        assertThatThrownBy(() -> command("CLM-2026-1305", "880000", "key-noinv-001", HASH_A, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(decided(service.approve(command("CLM-2026-1305", Benefit.OUTPATIENT, EVENT, "880000", 0,
                ApprovalChannel.MANUAL, "key-noinv-002", HASH_A, null))).invoice()).isNull();
    }
}
