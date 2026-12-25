package com.insurbank.policy.application.service;

import static com.insurbank.policy.application.service.FakeClaimServices.assessment;
import static com.insurbank.policy.application.service.FakeClaimServices.down;
import static com.insurbank.policy.application.service.FakeClaimServices.invoice;
import static com.insurbank.policy.application.service.FakeClaimServices.vnd;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.insurbank.policy.application.port.in.ProcessClaimSubmissionsUseCase.Outcome;
import com.insurbank.policy.application.port.out.BehaviorFeaturesPort.BehaviorFeatures;
import com.insurbank.policy.application.port.out.ClaimAssessmentPort.AssessOutcome;
import com.insurbank.policy.application.port.out.ClaimAssessmentPort.AssessRequest;
import com.insurbank.policy.application.port.out.ExternalServiceUnavailableException;
import com.insurbank.policy.application.port.out.InvoiceOcrPort.OcrJobState;
import com.insurbank.policy.domain.model.AssessmentDecision;
import com.insurbank.policy.domain.model.BehaviorStatus;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.BenefitLimitRule;
import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.ClaimFixtures;
import com.insurbank.policy.domain.model.ClaimLimit;
import com.insurbank.policy.domain.model.ClaimStatus;
import com.insurbank.policy.domain.model.ClaimSubmission;
import com.insurbank.policy.domain.model.ClaimSubmissionStatus;
import com.insurbank.policy.domain.model.InvoiceCheck;
import com.insurbank.policy.domain.model.InvoiceType;
import com.insurbank.policy.domain.model.LimitBasis;
import com.insurbank.policy.domain.model.LineOfBusiness;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.PolicyCoverage;
import com.insurbank.policy.domain.model.PolicyFixtures;
import com.insurbank.policy.domain.model.PolicyPeriod;
import com.insurbank.policy.domain.model.PolicyStatus;
import com.insurbank.policy.domain.model.RequestKey;
import com.insurbank.policy.domain.model.SubmissionRejection;
import com.insurbank.policy.domain.model.SubmissionRetryPolicy;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

class ProcessClaimSubmissionsServiceTest {

    private static final UUID POLICY_ID = PolicyFixtures.POLICY_ID;
    private static final Instant NOW = PolicyFixtures.NOW;
    private static final LocalDate EFFECTIVE = LocalDate.of(2026, 9, 20);
    private static final LocalDate EVENT = LocalDate.of(2026, 10, 24);
    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final SubmissionRetryPolicy RETRY = new SubmissionRetryPolicy(
            List.of(Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(10)), 8);
    private static final ClaimSubmissionSettings SETTINGS = new ClaimSubmissionSettings(
            Duration.ofMinutes(3), RETRY, List.of(Duration.ofSeconds(1), Duration.ofSeconds(2)), VN);

    private final InMemoryPolicyStore store = new InMemoryPolicyStore();
    private final FakeClaimServices.Ocr ocr = new FakeClaimServices.Ocr();
    private final FakeClaimServices.Assessor assessor = new FakeClaimServices.Assessor()
            .answering(assessment(AssessmentDecision.APPROVE, "21838000", "21838000", "21838000", 0));
    private final FakeClaimServices.Behavior behavior = new FakeClaimServices.Behavior();
    private final FakeClaimServices.RecordingSleeper sleeper = new FakeClaimServices.RecordingSleeper();
    private final AtomicLong idSeq = new AtomicLong();
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private final ProcessClaimSubmissionsService service = new ProcessClaimSubmissionsService(
            store, store, store, store, ocr, assessor, behavior,
            new ClaimDecisionCore(store, store, store, store, this::nextId, clock),
            this::nextId, clock, store, SETTINGS, sleeper);

    private UUID nextId() {
        return new UUID(0x0193f00000007000L, 0x8000000000000000L | idSeq.incrementAndGet());
    }

    // ------------------------------------------------------------------ dữ liệu

    private ClaimSubmission submittedHealthClaim(PolicyStatus status) {
        store.with(PolicyFixtures.policy(status))
                .with(new PolicyCoverage(POLICY_ID, "HEALTH_GOLD", LineOfBusiness.HEALTH, vnd("200000000"), EFFECTIVE,
                        EFFECTIVE.plusYears(1)))
                .with("HEALTH_GOLD", new BenefitLimitRule(Benefit.INPATIENT, LimitBasis.FIXED, vnd("100000000")));
        store.rulesVersions.put(POLICY_ID, "SK-2026.1");
        UUID id = UUID.fromString("0193a9e2-0000-7000-8000-0000000c1a1d");
        ClaimSubmission submission = ClaimSubmission.submit(id, ClaimSubmission.claimIdOf(id, EVENT), POLICY_ID,
                Benefit.INPATIENT, EVENT, InvoiceType.HOSPITAL, null,
                new RequestKey("insurbank-web", "submit-key-0001", "a".repeat(64)), "officer", ocr.jobId, NOW);
        store.submissions.put(id, submission.withVersion(0L));
        return submission;
    }

    private ClaimSubmission stored() {
        return store.submissions.values().iterator().next();
    }

    // ------------------------------------------------------------------ test

    @Test
    void shouldDoNothingWhenNoSubmissionIsDue() {
        assertThat(service.processNext()).isEmpty();
    }

    @Test
    @DisplayName("H1: OCR xong → thẩm định → tự duyệt trong cùng transaction, claim + ClaimApproved, đúng một lần")
    void shouldAutoApproveCleanClaim() {
        ClaimSubmission submitted = submittedHealthClaim(PolicyStatus.ACTIVE);

        assertThat(service.processNext()).contains(Outcome.AUTO_APPROVED);

        ClaimSubmission s = stored();
        assertThat(s.status()).isEqualTo(ClaimSubmissionStatus.APPROVED);
        assertThat(s.behaviorStatus()).isEqualTo(BehaviorStatus.PROVIDED);
        assertThat(s.reviewedBy()).isEqualTo("system:auto");
        assertThat(store.claims).singleElement().satisfies(claim -> {
            assertThat(claim.claimId()).isEqualTo(submitted.claimId());
            assertThat(claim.status()).isEqualTo(ClaimStatus.APPROVED);
            assertThat(claim.approved()).isEqualTo(vnd("21838000"));
            assertThat(claim.approvedBy()).isEqualTo("system:auto");
            assertThat(claim.requestKey().clientId()).isEqualTo("policy:claim-submission");
            assertThat(claim.requestKey().idempotencyKey()).isEqualTo("submission:" + submitted.id());
        });
        assertThat(store.claimEvents).hasSize(1);
        assertThat(assessor.requests.getFirst().duplicateOfClaimId()).isNull();
        // Lưu báo cáo và duyệt chi nằm trong MỘT transaction
        assertThat(store.writes).allMatch(w -> w.startsWith(store.txCount + ":"));
        assertThat(store.submissionHistory).containsExactly(
                submitted.claimId() + " OCR_PENDING→AWAITING_REVIEW by system:claim-submission",
                submitted.claimId() + " AWAITING_REVIEW→APPROVED by system:auto");
        assertThat(service.processNext()).isEmpty();
    }

    @Test
    void shouldSendAssessRequestBuiltFromPolicyData() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        store.with(new ClaimLimit(POLICY_ID, Benefit.INPATIENT, new PolicyPeriod(EFFECTIVE, EFFECTIVE.plusYears(1)),
                vnd("100000000"), vnd("12000000"), 3L));
        behavior.answer = () -> Optional.of(new BehaviorFeatures(39, 0, true));

        service.processNext();

        AssessRequest request = assessor.requests.getFirst();
        assertThat(request.idempotencyKey()).matches("claim:" + stored().claimId() + ":assess:[0-9a-f]{16}");
        assertThat(request.productVersion()).isEqualTo("SK-2026.1");
        assertThat(request.ocrJobId()).isEqualTo(ocr.jobId);
        // 00:00 ngày hiệu lực giờ Việt Nam
        assertThat(request.effectiveAt()).isEqualTo(OffsetDateTime.parse("2026-09-20T00:00:00+07:00"));
        assertThat(request.inpatientUsed()).isEqualTo(vnd("12000000"));
        assertThat(request.behavior()).isEqualTo(new BehaviorFeatures(39, 0, true));
        assertThat(behavior.calls).containsExactly("ACCTKN-00187-01@2026-10-24");
    }

    @Test
    @DisplayName("Khóa assess theo nội dung: lượt lại cùng đầu vào thì AI trả bản cũ; đầu vào đổi thì thẩm định lại")
    void shouldDeriveAssessKeyFromInputs() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        assessor.script.add(() -> {
            throw down("ai");
        });
        service.processNext();
        store.submissions.put(stored().id(), new ClaimSubmissionTestCopy(stored()).dueAt(NOW));
        behavior.answer = Optional::empty;
        service.processNext();

        String first = assessor.requests.get(0).idempotencyKey();
        String second = assessor.requests.get(1).idempotencyKey();
        assertThat(second).isNotEqualTo(first);
        assertThat(ProcessClaimSubmissionsService.assessKey(assessor.requests.get(0)))
                .isEqualTo(first)
                .isEqualTo(ProcessClaimSubmissionsService.assessKey(assessor.requests.get(0)));
    }

    @Test
    void shouldSendZeroInpatientUsedBeforeAnyClaimThisYear() {
        submittedHealthClaim(PolicyStatus.ACTIVE);

        service.processNext();

        assertThat(assessor.requests.getFirst().inpatientUsed()).isEqualTo(vnd("0"));
    }

    @Test
    @DisplayName("Payment không trả đặc trưng sau 3 lần: vẫn thẩm định với behavior = null nhưng KHÔNG tự duyệt")
    void shouldNotAutoApproveWithoutBehaviorData() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        behavior.answer = () -> {
            throw down("payment");
        };

        assertThat(service.processNext()).contains(Outcome.AWAITING_REVIEW);

        assertThat(behavior.calls).hasSize(3);
        assertThat(sleeper.pauses).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2));
        assertThat(assessor.requests.getFirst().behavior()).isNull();
        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.AWAITING_REVIEW);
        assertThat(stored().behaviorStatus()).isEqualTo(BehaviorStatus.UNAVAILABLE);
        assertThat(store.claims).isEmpty();
    }

    @Test
    void shouldTreatUnknownBankAccountAsUnavailableWithoutRetrying() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        behavior.answer = Optional::empty;

        assertThat(service.processNext()).contains(Outcome.AWAITING_REVIEW);

        assertThat(behavior.calls).hasSize(1);
        assertThat(stored().behaviorStatus()).isEqualTo(BehaviorStatus.UNAVAILABLE);
    }

    @Test
    void shouldWaitForOcrWithoutCountingAttempt() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        ocr.state = () -> new OcrJobState.Pending(Duration.ofSeconds(5));

        assertThat(service.processNext()).contains(Outcome.WAITING_FOR_OCR);

        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.OCR_PENDING);
        assertThat(stored().attempts()).isZero();
        assertThat(stored().nextAttemptAt()).isEqualTo(NOW.plusSeconds(5));
        assertThat(assessor.requests).isEmpty();
        // Chưa đến hạn thì lượt sau không nhận lại
        assertThat(service.processNext()).isEmpty();
    }

    @Test
    @DisplayName("Ảnh không đọc được là việc của người nộp: không tính là lỗi hệ thống")
    void shouldBlameTheImageWhenInvoiceIsUnreadable() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        ocr.state = () -> new OcrJobState.Failed("EXTRACTION_UNPARSEABLE");

        assertThat(service.processNext()).contains(Outcome.FAILED_UNREADABLE);

        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.FAILED);
        assertThat(stored().failureCode()).isEqualTo("OCR_EXTRACTION_UNPARSEABLE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXTRACTORS_UNAVAILABLE", "ATTEMPTS_EXHAUSTED", "PROCESSING_ERROR", "MA_MOI_CUA_AI"})
    @DisplayName("OCR thất bại vì lý do khác, kể cả mã chưa biết: lỗi hệ thống, để cảnh báo thừa chứ không im lặng")
    void shouldBlameTheSystemForEveryOtherOcrFailure(String reason) {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        ocr.state = () -> new OcrJobState.Failed(reason);

        assertThat(service.processNext()).contains(Outcome.FAILED_SYSTEM);

        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.FAILED);
        assertThat(stored().failureCode()).isEqualTo("OCR_" + reason);
    }

    @Test
    void shouldBlameTheSystemWhenOcrFailedWithoutReason() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        ocr.state = () -> new OcrJobState.Failed(null);

        assertThat(service.processNext()).contains(Outcome.FAILED_SYSTEM);

        assertThat(stored().failureCode()).isEqualTo("OCR_FAILED");
    }

    @Test
    void shouldBlameTheSystemWhenOcrJobIsLost() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        ocr.state = OcrJobState.Missing::new;

        assertThat(service.processNext()).contains(Outcome.FAILED_SYSTEM);

        assertThat(stored().failureCode()).isEqualTo("OCR_JOB_NOT_FOUND");
    }

    @Test
    void shouldBlameTheSystemWhenProductHasNoRules() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        store.rulesVersions.remove(POLICY_ID);

        assertThat(service.processNext()).contains(Outcome.FAILED_SYSTEM);

        assertThat(stored().failureCode()).isEqualTo("PRODUCT_RULES_UNKNOWN");
    }

    @Test
    @DisplayName("Pod khác đã nhận lại hồ sơ thì lượt này không được đếm là thất bại")
    void shouldNotCountFailureWhenLeaseLost() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        ocr.state = () -> {
            store.leases.put(stored().id(), UUID.randomUUID());
            return new OcrJobState.Failed("EXTRACTORS_UNAVAILABLE");
        };

        assertThat(service.processNext()).contains(Outcome.LEASE_LOST);

        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.OCR_PENDING);
    }

    @Test
    @DisplayName("AI sập lúc thẩm định: ASSESSING, hẹn 10 s; lượt sau không hỏi lại OCR")
    void shouldRetryAssessmentWithBackoffAndSkipOcrNextTime() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        assessor.script.add(() -> {
            throw down("ai");
        });

        assertThat(service.processNext()).contains(Outcome.RETRY_SCHEDULED);
        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.ASSESSING);
        assertThat(stored().attempts()).isEqualTo(1);
        assertThat(stored().nextAttemptAt()).isEqualTo(NOW.plusSeconds(10));

        // Lượt sau (đã đến hạn): thẩm định luôn, OCR chỉ được hỏi một lần
        store.submissions.put(stored().id(), new ClaimSubmissionTestCopy(stored()).dueAt(NOW));
        assertThat(service.processNext()).contains(Outcome.AUTO_APPROVED);
        assertThat(ocr.stateCalls).isEqualTo(1);
        assertThat(assessor.requests).hasSize(2);
        assertThat(store.claims).hasSize(1);
    }

    @Test
    @DisplayName("Log ghi loại lỗi gốc (Keycloak hay AI) nhưng không ghi nội dung phản hồi")
    void shouldLogKindOfFailureWithoutItsMessage() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        behavior.answer = () -> {
            throw new ExternalServiceUnavailableException("payment", null, new ConnectException("du-lieu-khach"));
        };
        assessor.script.add(() -> {
            throw new ExternalServiceUnavailableException("ai", null, new SocketTimeoutException("du-lieu-khach"));
        });
        Logger logger = (Logger) LoggerFactory.getLogger(ProcessClaimSubmissionsService.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);

        try {
            service.processNext();
        } finally {
            logger.detachAppender(logs);
        }

        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("payment không sẵn sàng (ConnectException)"))
                .anyMatch(line -> line.contains("ai không sẵn sàng (SocketTimeoutException)"))
                .noneMatch(line -> line.contains("du-lieu-khach"));
    }

    @Test
    void shouldFailAfterMaxAttempts() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        assessor.fallback = () -> {
            throw down("ai");
        };

        for (int i = 1; i < 8; i++) {
            assertThat(service.processNext()).contains(Outcome.RETRY_SCHEDULED);
            store.submissions.put(stored().id(), new ClaimSubmissionTestCopy(stored()).dueAt(NOW));
        }
        assertThat(service.processNext()).contains(Outcome.FAILED_SYSTEM);

        assertThat(stored().failureCode()).isEqualTo(ClaimSubmission.AI_UNAVAILABLE);
        assertThat(stored().attempts()).isEqualTo(8);
    }

    @Test
    void shouldRescheduleWithoutCountingWhenAiSaysOcrNotReady() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        assessor.script.add(() -> new AssessOutcome.NotReady(Duration.ofSeconds(3)));

        assertThat(service.processNext()).contains(Outcome.RETRY_SCHEDULED);

        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.ASSESSING);
        assertThat(stored().attempts()).isZero();
        assertThat(stored().nextAttemptAt()).isEqualTo(NOW.plusSeconds(3));
    }

    @Test
    void shouldFailWithAiCodeOnPermanentRejection() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        assessor.script.add(() -> new AssessOutcome.Rejected("claim-ocr-result-purged"));

        assertThat(service.processNext()).contains(Outcome.FAILED_SYSTEM);

        assertThat(stored().failureCode()).isEqualTo("claim-ocr-result-purged");
    }

    @Test
    @DisplayName("AI đề xuất từ chối: REJECTED (AI_REJECTED), không trừ hạn mức, không có claim")
    void shouldRejectWhenAiRejects() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        assessor.answering(assessment(AssessmentDecision.REJECT, "15000000", "0", "0", 0));

        assertThat(service.processNext()).contains(Outcome.AI_REJECTED);

        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.REJECTED);
        assertThat(stored().rejection()).isEqualTo(SubmissionRejection.AI_REJECTED);
        assertThat(store.claims).isEmpty();
        assertThat(store.claimLimits).isEmpty();
    }

    @Test
    @DisplayName("E2: hạn mức đã hết lúc tự duyệt → claim REJECTED LIMIT_EXHAUSTED, hồ sơ REJECTED")
    void shouldRejectWhenLimitExhaustedAtApproval() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        store.with(new ClaimLimit(POLICY_ID, Benefit.INPATIENT, new PolicyPeriod(EFFECTIVE, EFFECTIVE.plusYears(1)),
                vnd("100000000"), vnd("100000000"), 9L));

        assertThat(service.processNext()).contains(Outcome.LIMIT_EXHAUSTED);

        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.REJECTED);
        assertThat(stored().rejection()).isEqualTo(SubmissionRejection.LIMIT_EXHAUSTED);
        assertThat(store.claims).singleElement().extracting(Claim::status).isEqualTo(ClaimStatus.REJECTED);
        assertThat(store.claimEvents).isEmpty();
    }

    @Test
    @DisplayName("Mất hạn giữ trong lúc chờ AI: bỏ kết quả, không ghi gì, không có claim")
    void shouldDiscardResultWhenLeaseLost() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        assessor.during = () -> store.leases.put(stored().id(), UUID.randomUUID());

        assertThat(service.processNext()).contains(Outcome.LEASE_LOST);

        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.OCR_PENDING);
        assertThat(store.claims).isEmpty();
        assertThat(store.claimEvents).isEmpty();
        assertThat(store.submissionHistory).isEmpty();
    }

    @Test
    @DisplayName("Hợp đồng mất hiệu lực trong lúc chờ thẩm định: không tự chi, để người duyệt xem")
    void shouldLeaveForReviewWhenCoreRefusesAutoApproval() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        assessor.during = () -> store.with(PolicyFixtures.policy(PolicyStatus.LAPSED));

        assertThat(service.processNext()).contains(Outcome.AWAITING_REVIEW);

        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.AWAITING_REVIEW);
        assertThat(store.claims).isEmpty();
    }

    @Test
    void shouldSendScoreThirtyToReview() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        assessor.answering(assessment(AssessmentDecision.PARTIAL, "1200000", "1200000", "960000", 30));

        assertThat(service.processNext()).contains(Outcome.AWAITING_REVIEW);
        assertThat(store.claims).isEmpty();
    }

    // ------------------------------------------------------------------ định danh hóa đơn

    @Test
    @DisplayName("Tra cứu hóa đơn không được → người duyệt, dù AI đề xuất duyệt với Fraud Score 0")
    void shouldSendUnverifiedInvoiceToReviewEvenWhenAiApproves() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        ocr.state = () -> new OcrJobState.Succeeded(invoice("UNAVAILABLE"));

        assertThat(service.processNext()).contains(Outcome.AWAITING_REVIEW);

        assertThat(stored().invoice()).isEqualTo(invoice("UNAVAILABLE"));
        assertThat(stored().invoice().check()).isEqualTo(InvoiceCheck.UNVERIFIED);
        assertThat(store.claims).isEmpty();
    }

    @Test
    @DisplayName("AI sập sau khi OCR xong: định danh hóa đơn được lưu cùng lượt hẹn lại, lượt sau dùng luôn")
    void shouldKeepInvoiceIdentityWhenAssessmentIsRetried() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        assessor.script.add(() -> {
            throw down("ai");
        });

        assertThat(service.processNext()).contains(Outcome.RETRY_SCHEDULED);
        assertThat(stored().invoice()).isEqualTo(invoice("VERIFIED"));

        store.submissions.put(stored().id(), new ClaimSubmissionTestCopy(stored()).dueAt(NOW));
        assertThat(service.processNext()).contains(Outcome.AUTO_APPROVED);
        assertThat(stored().invoice()).isEqualTo(invoice("VERIFIED"));
        assertThat(ocr.stateCalls).isEqualTo(1);
    }

    @Test
    void shouldKeepInvoiceIdentityWhenAiAsksToComeBackLater() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        assessor.script.add(() -> new AssessOutcome.NotReady(Duration.ofSeconds(3)));

        assertThat(service.processNext()).contains(Outcome.RETRY_SCHEDULED);

        assertThat(stored().invoice()).isEqualTo(invoice("VERIFIED"));
    }

    @Test
    @DisplayName("Hồ sơ ASSESSING có từ trước V7 chưa có định danh hóa đơn: hỏi lại OCR, chờ được, rồi đi tiếp")
    void shouldAskOcrAgainForAssessingSubmissionFromBeforeV7() {
        ClaimSubmission submitted = submittedHealthClaim(PolicyStatus.ACTIVE);
        store.submissions.put(submitted.id(), submitted.retryAssessmentLater(NOW, NOW).withVersion(1L));
        ocr.state = () -> new OcrJobState.Pending(Duration.ofSeconds(5));

        assertThat(service.processNext()).contains(Outcome.WAITING_FOR_OCR);
        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.ASSESSING);
        assertThat(stored().attempts()).isZero();
        assertThat(stored().nextAttemptAt()).isEqualTo(NOW.plusSeconds(5));

        store.submissions.put(stored().id(), new ClaimSubmissionTestCopy(stored()).dueAt(NOW));
        ocr.state = () -> new OcrJobState.Succeeded(invoice("VERIFIED"));
        assertThat(service.processNext()).contains(Outcome.AUTO_APPROVED);
        assertThat(ocr.stateCalls).isEqualTo(2);
    }

    // ------------------------------------------------------------------ hóa đơn trùng (ADR-0017)

    private static AssessRequest sampleRequest(String duplicateOfClaimId) {
        return new AssessRequest("pending", "CLM-2026-0000000AA55", "SK-2026.1",
                UUID.fromString("0193a9e2-0000-7000-8000-000000000a55"),
                OffsetDateTime.parse("2026-09-20T00:00:00+07:00"), vnd("12000000"), null,
                new BehaviorFeatures(400, 3, false), duplicateOfClaimId);
    }

    @Test
    @DisplayName("Khóa assess chỉ đổi khi hóa đơn trùng: hồ sơ đang thử lại lúc nâng cấp vẫn nhận bản AI đã lưu")
    void shouldKeepAssessKeyUnchangedUnlessInvoiceIsDuplicate() {
        // Hai giá trị tính độc lập với code; giá trị đầu là khóa của bản trước khi có kiểm trùng
        assertThat(ProcessClaimSubmissionsService.assessKey(sampleRequest(null)))
                .isEqualTo("claim:CLM-2026-0000000AA55:assess:0191292e9ec2f893");
        assertThat(ProcessClaimSubmissionsService.assessKey(sampleRequest("CLM-2026-0000000BB66")))
                .isEqualTo("claim:CLM-2026-0000000AA55:assess:ba1ae56d1951b660");
    }

    @ParameterizedTest
    @ValueSource(strings = {"VERIFIED", "NOT_FOUND"})
    @DisplayName("Hóa đơn đã được chi: AI nhận mã claim cũ, kể cả khi tra cứu hóa đơn không khớp")
    void shouldTellAiWhichClaimAlreadyUsedTheInvoice(String verification) {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        ocr.state = () -> new OcrJobState.Succeeded(invoice(verification));
        store.claims.add(ClaimFixtures.approvedOnOtherPolicy(invoice(verification).fingerprint()));

        service.processNext();

        assertThat(assessor.requests.getFirst().duplicateOfClaimId()).isEqualTo("CLM-2026-0000000BB66");
    }

    @Test
    @DisplayName("Hóa đơn bị chi mất trong lúc AI thẩm định: giữ báo cáo, chờ người duyệt, không trừ hạn mức")
    void shouldLeaveSubmissionToReviewerWhenInvoiceIsTakenDuringAssessment() {
        submittedHealthClaim(PolicyStatus.ACTIVE);
        assessor.during = () ->
                store.claims.add(ClaimFixtures.approvedOnOtherPolicy(invoice("VERIFIED").fingerprint()));

        assertThat(service.processNext()).contains(Outcome.AWAITING_REVIEW);

        assertThat(stored().status()).isEqualTo(ClaimSubmissionStatus.AWAITING_REVIEW);
        assertThat(stored().assessment()).isNotNull();
        assertThat(store.claimLimits.values()).allMatch(limit -> limit.used().equals(Money.zero("VND")));
        assertThat(store.claimEvents).isEmpty();
        assertThat(store.claims).extracting(Claim::claimId).containsExactly("CLM-2026-0000000BB66");
    }

    /** Dựng lại hồ sơ đã lưu với {@code nextAttemptAt} khác, để giả lập "đã tới hạn". */
    private record ClaimSubmissionTestCopy(ClaimSubmission s) {
        ClaimSubmission dueAt(Instant at) {
            return new ClaimSubmission(s.id(), s.claimId(), s.policyId(), s.benefit(), s.eventDate(), s.invoiceType(),
                    s.incident(), s.requestKey(), s.submittedBy(), s.status(), s.ocrJobId(), s.invoice(),
                    s.assessment(), s.behaviorStatus(), s.failureCode(), s.rejection(), s.attempts(), at, s.reviewKey(),
                    s.reviewedBy(), s.decidedAt(), s.version(), s.createdAt(), s.updatedAt());
        }
    }
}
