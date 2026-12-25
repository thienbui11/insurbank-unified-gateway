package com.insurbank.policy.application.service;

import com.insurbank.policy.application.command.ApproveClaimCommand;
import com.insurbank.policy.application.port.in.ApproveClaimResult;
import com.insurbank.policy.application.port.in.ProcessClaimSubmissionsUseCase;
import com.insurbank.policy.application.port.out.BehaviorFeaturesPort;
import com.insurbank.policy.application.port.out.BehaviorFeaturesPort.BehaviorFeatures;
import com.insurbank.policy.application.port.out.ClaimAssessmentPort;
import com.insurbank.policy.application.port.out.ClaimAssessmentPort.AssessOutcome;
import com.insurbank.policy.application.port.out.ClaimAssessmentPort.AssessRequest;
import com.insurbank.policy.application.port.out.ClaimLimitPersistencePort;
import com.insurbank.policy.application.port.out.ClaimPersistencePort;
import com.insurbank.policy.application.port.out.ClaimSubmissionPersistencePort;
import com.insurbank.policy.application.port.out.ClaimSubmissionPersistencePort.Change;
import com.insurbank.policy.application.port.out.ExternalServiceUnavailableException;
import com.insurbank.policy.application.port.out.IdGenerator;
import com.insurbank.policy.application.port.out.InvoiceOcrPort;
import com.insurbank.policy.application.port.out.InvoiceOcrPort.OcrJobState;
import com.insurbank.policy.application.port.out.PolicyPersistencePort;
import com.insurbank.policy.domain.model.ApprovalChannel;
import com.insurbank.policy.domain.model.Assessment;
import com.insurbank.policy.domain.model.BehaviorStatus;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.ClaimIntake;
import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.ClaimLimit;
import com.insurbank.policy.domain.model.ClaimSubmission;
import com.insurbank.policy.domain.model.ClaimSubmissionStatus;
import com.insurbank.policy.domain.model.InvoiceIdentity;
import com.insurbank.policy.domain.model.LineOfBusiness;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.PolicyCoverage;
import com.insurbank.policy.domain.model.SubmissionRejection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Một lượt của {@code ClaimSubmissionJob} (thiết kế Tuần 10, mục 5.3), cùng khuôn worker OCR bên AI và ADR-0007.
 *
 * <pre>
 * nhận hồ sơ: UPDATE ... lease_token WHERE id = (SELECT ... FOR UPDATE SKIP LOCKED)   (một câu lệnh, tự commit)
 * NGOÀI transaction:
 *   OCR_PENDING → hỏi job OCR: chưa xong → hẹn lại; thất bại → FAILED; xong → giữ định danh hóa đơn, thẩm định luôn
 *   ASSESSING   → (OCR đã xong) thẩm định luôn; hồ sơ có từ trước V7 thì hỏi OCR thêm một lần để lấy định danh hóa đơn
 *   thẩm định  = đặc trưng hành vi từ Payment (thử tối đa 3 lần trong lượt) + POST /v1/claims/assess
 * TX ghi: UPDATE ... WHERE lease_token = ?   → mất hạn giữ: bỏ kết quả, không ghi gì
 *         tự duyệt (ClaimDecisionCore, kênh AUTO) trong CÙNG transaction: khóa policy, hạn mức, claim, outbox
 * </pre>
 *
 * <p>Vì sao lưu báo cáo và duyệt chi cùng một transaction: pod chết giữa hai bước sẽ để hồ sơ "đã thẩm định nhưng chưa
 * ai duyệt" mà job không nhặt lại. Một transaction nghĩa là hoặc cả hai, hoặc chưa gì; lượt sau gọi lại {@code assess}
 * cùng khóa idempotency và AI trả lại báo cáo đã lưu.
 *
 * <p>Vì sao kiểm hạn giữ TRƯỚC khi duyệt: nếu pod khác đã nhận lại hồ sơ, pod này không được trừ hạn mức. Câu UPDATE có
 * điều kiện {@code lease_token} vừa kiểm vừa khóa dòng hồ sơ tới khi commit.
 */
public class ProcessClaimSubmissionsService implements ProcessClaimSubmissionsUseCase {

    private static final Logger log = LoggerFactory.getLogger(ProcessClaimSubmissionsService.class);
    private static final String CORRELATION_ID = "correlation_id";

    /** Mã lỗi duy nhất mà nguyên nhân là ảnh của người nộp ({@code failureReason} trong hợp đồng của AI Service). */
    private static final String UNREADABLE_INVOICE = "OCR_EXTRACTION_UNPARSEABLE";

    /** Chờ giữa các lần hỏi lại Payment; tách ra để unit test không ngủ thật. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    private final ClaimSubmissionPersistencePort submissions;
    private final PolicyPersistencePort policies;
    private final ClaimLimitPersistencePort limits;
    private final ClaimPersistencePort claims;
    private final InvoiceOcrPort ocr;
    private final ClaimAssessmentPort assessor;
    private final BehaviorFeaturesPort behavior;
    private final ClaimDecisionCore core;
    private final IdGenerator ids;
    private final Clock clock;
    private final TransactionOperations tx;
    private final ClaimSubmissionSettings settings;
    private final Sleeper sleeper;

    public ProcessClaimSubmissionsService(
            ClaimSubmissionPersistencePort submissions,
            PolicyPersistencePort policies,
            ClaimLimitPersistencePort limits,
            ClaimPersistencePort claims,
            InvoiceOcrPort ocr,
            ClaimAssessmentPort assessor,
            BehaviorFeaturesPort behavior,
            ClaimDecisionCore core,
            IdGenerator ids,
            Clock clock,
            TransactionOperations tx,
            ClaimSubmissionSettings settings,
            Sleeper sleeper) {
        this.submissions = Objects.requireNonNull(submissions);
        this.policies = Objects.requireNonNull(policies);
        this.limits = Objects.requireNonNull(limits);
        this.claims = Objects.requireNonNull(claims);
        this.ocr = Objects.requireNonNull(ocr);
        this.assessor = Objects.requireNonNull(assessor);
        this.behavior = Objects.requireNonNull(behavior);
        this.core = Objects.requireNonNull(core);
        this.ids = Objects.requireNonNull(ids);
        this.clock = Objects.requireNonNull(clock);
        this.tx = Objects.requireNonNull(tx);
        this.settings = Objects.requireNonNull(settings);
        this.sleeper = Objects.requireNonNull(sleeper);
    }

    @Override
    public Optional<Outcome> processNext() {
        Instant now = now();
        UUID leaseToken = ids.newId();
        Optional<ClaimSubmissionPersistencePort.Leased> leased =
                submissions.leaseNextDue(now, leaseToken, now.plus(settings.lease()));
        if (leased.isEmpty()) {
            return Optional.empty();
        }
        ClaimSubmission submission = leased.get().submission();
        // claimId làm correlation_id: log của lượt này và request sang AI/Payment lần theo được một hồ sơ
        MDC.put(CORRELATION_ID, submission.claimId());
        try {
            return Optional.of(process(submission, leaseToken));
        } finally {
            MDC.remove(CORRELATION_ID);
        }
    }

    private Outcome process(ClaimSubmission submission, UUID leaseToken) {
        // Giai đoạn đang làm: lỗi tạm thời ở OCR thì giữ OCR_PENDING, sau khi OCR xong thì ASSESSING
        ClaimSubmissionStatus stage = submission.status();
        // Hồ sơ kèm những gì lượt này đã biết. Khai báo ngoài try để lượt hẹn lại không làm mất định danh hóa đơn
        ClaimSubmission current = submission;
        try {
            // Vế sau: hồ sơ ASSESSING có từ trước V7 chưa có định danh hóa đơn
            if (stage == ClaimSubmissionStatus.OCR_PENDING || submission.invoice() == null) {
                OcrJobState state = ocr.state(submission.ocrJobId());
                switch (state) {
                    case OcrJobState.Pending pending -> {
                        Instant next = now().plus(pending.retryAfter());
                        ClaimSubmission waiting = stage == ClaimSubmissionStatus.OCR_PENDING
                                ? submission.waitForOcr(next, now())
                                : submission.retryAssessmentLater(next, now());
                        return saveLeased(waiting, submission, leaseToken, null, Outcome.WAITING_FOR_OCR);
                    }
                    case OcrJobState.Failed failed -> {
                        return fail(submission, leaseToken,
                                "OCR_" + (failed.reason() == null ? "FAILED" : failed.reason()));
                    }
                    case OcrJobState.Missing missing -> {
                        return fail(submission, leaseToken, "OCR_JOB_NOT_FOUND");
                    }
                    case OcrJobState.Succeeded succeeded -> {
                        current = submission.withInvoice(succeeded.invoice());
                        stage = ClaimSubmissionStatus.ASSESSING;
                    }
                }
            }
            return assess(current, leaseToken);
        } catch (ExternalServiceUnavailableException e) {
            ClaimSubmission retry = current.afterTransientFailure(stage, settings.retry(), now());
            log.warn("Hồ sơ {}: {} (lần {}), {}", submission.claimId(), e.getMessage(), retry.attempts(),
                    retry.status() == ClaimSubmissionStatus.FAILED ? "dừng thử lại" : "hẹn " + retry.nextAttemptAt());
            return saveLeased(retry, submission, leaseToken, retry.failureCode(),
                    retry.status() == ClaimSubmissionStatus.FAILED ? Outcome.FAILED_SYSTEM : Outcome.RETRY_SCHEDULED);
        }
    }

    private Outcome assess(ClaimSubmission submission, UUID leaseToken) {
        ClaimIntake intake = policies.findClaimIntake(submission.policyId())
                .orElseThrow(() -> new IllegalStateException("Hồ sơ " + submission.claimId() + " mất hợp đồng"));
        if (intake.rulesVersion() == null) {
            return fail(submission, leaseToken, "PRODUCT_RULES_UNKNOWN");
        }
        Optional<BehaviorFeatures> features = fetchBehavior(intake.debitAccountRef(), submission);
        BehaviorStatus behaviorStatus = features.isPresent() ? BehaviorStatus.PROVIDED : BehaviorStatus.UNAVAILABLE;

        AssessRequest draft = new AssessRequest(
                "pending",
                submission.claimId(),
                intake.rulesVersion(),
                submission.ocrJobId(),
                effectiveAt(intake.coverage()),
                inpatientUsed(intake.coverage(), submission),
                submission.incident(),
                features.orElse(null),
                claimThatUsed(submission.invoice()));
        AssessRequest request = new AssessRequest(assessKey(draft), draft.claimId(), draft.productVersion(),
                draft.ocrJobId(), draft.effectiveAt(), draft.inpatientUsed(), draft.incident(), draft.behavior(),
                draft.duplicateOfClaimId());

        return switch (assessor.assess(request)) {
            case AssessOutcome.NotReady notReady -> saveLeased(
                    submission.retryAssessmentLater(now().plus(notReady.retryAfter()), now()), submission,
                    leaseToken, null, Outcome.RETRY_SCHEDULED);
            case AssessOutcome.Rejected rejected -> fail(submission, leaseToken, rejected.code());
            case AssessOutcome.Assessed assessed -> decide(submission, assessed.assessment(), behaviorStatus,
                    leaseToken);
        };
    }

    /**
     * Mã claim đã được chi bằng hóa đơn này, để AI giải thích cho người duyệt. Tra ngoài transaction nên chỉ là ảnh chụp:
     * hóa đơn có thể bị chi mất ngay sau đó, khi ấy {@link ClaimDecisionCore} mới là chỗ chặn.
     */
    private String claimThatUsed(InvoiceIdentity invoice) {
        return invoice.fingerprint() == null
                ? null
                : claims.findApprovedByInvoice(invoice.fingerprint()).map(Claim::claimId).orElse(null);
    }

    /** TX ghi: lưu báo cáo (kiểm hạn giữ) rồi quyết định theo luật định tuyến, tất cả trong một transaction. */
    private Outcome decide(
            ClaimSubmission submission, Assessment assessment, BehaviorStatus behaviorStatus, UUID leaseToken) {
        Outcome outcome = tx.execute(status -> {
            Instant now = now();
            Optional<ClaimSubmission> held = submissions.saveLeased(submission.assessed(assessment, behaviorStatus,
                    now), submission.status(), leaseToken, Change.bySystem(null));
            if (held.isEmpty()) {
                return Outcome.LEASE_LOST;
            }
            ClaimSubmission awaiting = held.get();
            return switch (assessment.route(behaviorStatus, submission.invoice().check())) {
                case REVIEW -> Outcome.AWAITING_REVIEW;
                case REJECT -> {
                    submissions.save(awaiting.reject(SubmissionRejection.AI_REJECTED, ClaimSubmission.SYSTEM_ACTOR,
                            null, now), awaiting.status(), Change.bySystem(SubmissionRejection.AI_REJECTED.name()));
                    yield Outcome.AI_REJECTED;
                }
                case AUTO_APPROVE -> autoApprove(awaiting, assessment, now);
            };
        });
        if (outcome == Outcome.LEASE_LOST) {
            log.warn("Hồ sơ {}: pod khác đã nhận lại (hết hạn giữ), bỏ kết quả thẩm định của lượt này",
                    submission.claimId());
        } else {
            log.info("Hồ sơ {}: {} (quyết định đề xuất {}, Fraud Score {}, dữ liệu ngân hàng {})",
                    submission.claimId(), outcome, assessment.decision(), assessment.fraudScore(), behaviorStatus);
        }
        return outcome;
    }

    private Outcome autoApprove(ClaimSubmission awaiting, Assessment assessment, Instant now) {
        ApproveClaimCommand command = SubmissionClaimKeys.approveCommand(awaiting, assessment.approved(),
                assessment.autoDecision(), ApprovalChannel.AUTO, ClaimSubmission.SYSTEM_ACTOR);
        return switch (core.decide(command)) {
            case ApproveClaimResult.Decided decided -> {
                boolean approved = decided.claim().isApproved();
                ClaimSubmission done = approved
                        ? awaiting.approve(ApprovalChannel.AUTO_APPROVER, null, now)
                        : awaiting.reject(SubmissionRejection.LIMIT_EXHAUSTED, ApprovalChannel.AUTO_APPROVER, null,
                                now);
                submissions.save(done, awaiting.status(), new Change(ApprovalChannel.AUTO_APPROVER,
                        approved ? null : SubmissionRejection.LIMIT_EXHAUSTED.name(), null));
                yield approved ? Outcome.AUTO_APPROVED : Outcome.LIMIT_EXHAUSTED;
            }
            case ApproveClaimResult.Refused refused -> {
                // VD hợp đồng mất hiệu lực, hay hóa đơn vừa được chi ở hồ sơ khác, trong lúc chờ thẩm định: không tự chi,
                // để người duyệt xem và quyết định
                log.warn("Hồ sơ {}: không tự duyệt được ({}), chuyển người duyệt", awaiting.claimId(),
                        refused.refusal());
                yield Outcome.AWAITING_REVIEW;
            }
            // Dòng claim của hồ sơ chỉ được ghi cùng transaction đổi hồ sơ sang APPROVED/REJECTED; hồ sơ còn ở job
            // nghĩa là chưa có dòng claim. Gặp ở đây là dữ liệu bị sửa tay: dừng, rollback, để người xem.
            case ApproveClaimResult.AlreadyDecided already -> throw new IllegalStateException(
                    "Hồ sơ " + awaiting.claimId() + " đã có claim từ nguồn khác");
            case ApproveClaimResult.KeyReused reused -> throw new IllegalStateException(
                    "Hồ sơ " + awaiting.claimId() + " đã có claim với nội dung khác");
        };
    }

    /**
     * Đặc trưng hành vi từ Payment: thử tối đa {@code behaviorRetryDelays.size() + 1} lần trong lượt. Không có thì vẫn
     * thẩm định (AI coi {@code null} là không có tín hiệu) nhưng hồ sơ không được tự duyệt.
     */
    private Optional<BehaviorFeatures> fetchBehavior(String accountRef, ClaimSubmission submission) {
        int attempts = settings.behaviorRetryDelays().size() + 1;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                Optional<BehaviorFeatures> features = behavior.features(accountRef, submission.eventDate());
                if (features.isEmpty()) {
                    log.warn("Hồ sơ {}: Payment không có tài khoản của hợp đồng, thẩm định không có dữ liệu ngân hàng",
                            submission.claimId());
                }
                return features;
            } catch (ExternalServiceUnavailableException e) {
                if (attempt == attempts) {
                    log.warn("Hồ sơ {}: {} sau {} lần hỏi đặc trưng hành vi, thẩm định không có dữ liệu ngân hàng",
                            submission.claimId(), e.getMessage(), attempts);
                    return Optional.empty();
                }
                try {
                    sleeper.sleep(settings.behaviorRetryDelays().get(attempt - 1));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }

    /**
     * {@code claim:<claimId>:assess:<16 hex SHA-256 của đầu vào>}. Lượt lại với cùng đầu vào (AI sập, pod chết sau khi AI
     * đã lưu) nhận lại đúng bản đã lưu, không gọi LLM lần nữa. Đầu vào đổi giữa hai lượt (Payment lúc có lúc không, hạn
     * mức đã dùng tăng vì claim khác vừa duyệt) thì thẩm định lại theo dữ liệu mới, thay vì nhận 422
     * {@code idempotency-key-reused} làm hồ sơ kẹt {@code FAILED}. Khóa idempotency của request không nằm trong phần băm.
     *
     * <p>Mã claim trùng hóa đơn chỉ được nối vào khi có: hồ sơ không trùng giữ nguyên khóa của bản trước V7, nên lượt thử
     * lại sau khi nâng cấp vẫn nhận bản AI đã lưu.
     */
    static String assessKey(AssessRequest r) {
        StringBuilder text = new StringBuilder()
                .append(r.claimId()).append('|').append(r.productVersion()).append('|').append(r.ocrJobId())
                .append('|').append(r.effectiveAt().toInstant())
                .append('|').append(r.inpatientUsed() == null ? "-"
                        : r.inpatientUsed().amount().setScale(Money.SCALE).toPlainString()
                                + r.inpatientUsed().currencyCode());
        var i = r.incident();
        text.append('|').append(i == null ? "-" : String.join(",",
                String.valueOf(i.declaredDate()), String.valueOf(i.photoExifDate()),
                i.alcoholMgPerL() == null ? "null" : i.alcoholMgPerL().stripTrailingZeros().toPlainString(),
                String.valueOf(i.driverLicenceValid()), String.valueOf(i.garageIsPartner()),
                String.valueOf(i.preRepairSurvey())));
        BehaviorFeatures b = r.behavior();
        text.append('|').append(b == null ? "-"
                : b.accountAgeDays() + "," + b.salaryCredits3m() + "," + b.thirdPartyCreditBeforePremium());
        if (r.duplicateOfClaimId() != null) {
            text.append("|dup:").append(r.duplicateOfClaimId());
        }
        return "claim:" + r.claimId() + ":assess:" + SubmissionClaimKeys.sha256(text.toString()).substring(0, 16);
    }

    /** 00:00 ngày hiệu lực theo giờ nghiệp vụ, kèm múi giờ (AI bắt buộc có offset). */
    private OffsetDateTime effectiveAt(PolicyCoverage coverage) {
        return coverage.effectiveDate().atStartOfDay(settings.businessZone()).toOffsetDateTime();
    }

    /** Hạn mức nội trú đã dùng trong năm hợp đồng chứa ngày sự kiện (0 nếu chưa mở dòng); hợp đồng xe: không gửi. */
    private Money inpatientUsed(PolicyCoverage coverage, ClaimSubmission submission) {
        if (coverage.lineOfBusiness() != LineOfBusiness.HEALTH) {
            return null;
        }
        return limits.findLimit(submission.policyId(), Benefit.INPATIENT,
                        coverage.policyYearOf(submission.eventDate()).start())
                .map(ClaimLimit::used)
                .orElse(Money.zero(coverage.sumInsured().currencyCode()));
    }

    /**
     * Dừng hẳn, không thử lại. Mã chưa biết được coi là lỗi hệ thống: AI Service thêm mã mới thì cảnh báo bật thừa một
     * lần, thay vì hồ sơ của khách hỏng mà không ai hay.
     */
    private Outcome fail(ClaimSubmission submission, UUID leaseToken, String code) {
        return saveLeased(submission.fail(code, now()), submission, leaseToken, code,
                UNREADABLE_INVOICE.equals(code) ? Outcome.FAILED_UNREADABLE : Outcome.FAILED_SYSTEM);
    }

    private Outcome saveLeased(
            ClaimSubmission updated, ClaimSubmission previous, UUID leaseToken, String reason, Outcome outcome) {
        Optional<ClaimSubmission> saved = tx.execute(status ->
                submissions.saveLeased(updated, previous.status(), leaseToken, Change.bySystem(reason)));
        if (saved == null || saved.isEmpty()) {
            log.warn("Hồ sơ {}: pod khác đã nhận lại (hết hạn giữ), bỏ kết quả lượt này", previous.claimId());
            return Outcome.LEASE_LOST;
        }
        return outcome;
    }

    /** TIMESTAMPTZ lưu tới micro giây: cắt trước để giá trị đọc lại bằng giá trị đã ghi. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
