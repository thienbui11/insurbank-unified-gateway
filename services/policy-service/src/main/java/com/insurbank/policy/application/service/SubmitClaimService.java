package com.insurbank.policy.application.service;

import com.insurbank.policy.application.command.SubmitClaimCommand;
import com.insurbank.policy.application.port.in.SubmitClaimResult;
import com.insurbank.policy.application.port.in.SubmitClaimUseCase;
import com.insurbank.policy.application.port.in.SubmitRefusal;
import com.insurbank.policy.application.port.out.ClaimSubmissionPersistencePort;
import com.insurbank.policy.application.port.out.ExternalServiceUnavailableException;
import com.insurbank.policy.application.port.out.IdGenerator;
import com.insurbank.policy.application.port.out.InvoiceOcrPort;
import com.insurbank.policy.application.port.out.PolicyPersistencePort;
import com.insurbank.policy.domain.model.ClaimIntake;
import com.insurbank.policy.domain.model.ClaimSubmission;
import com.insurbank.policy.domain.model.RequestKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Nhận hồ sơ bồi thường kèm ảnh.
 *
 * <pre>
 * tìm hồ sơ theo (client_id, Idempotency-Key)      → có: trả lại / KeyReused
 * kiểm hợp đồng (đọc thường)                         → sai: 4xx, chưa gọi AI, chưa ghi gì
 * POST /v1/ocr/invoices (NGOÀI transaction)          → AI sập: 503, chưa ghi gì
 * TX: INSERT ... ON CONFLICT (client_id, idempotency_key) DO NOTHING
 *     rỗng → request cùng khóa đã thắng: đọc lại, trả như gửi lại
 * </pre>
 *
 * <p>Gửi OCR trước khi ghi: pod chết giữa hai bước chỉ để lại một job OCR mồ côi bên AI (tự hết hạn), và lần gửi lại
 * cùng ảnh nhận lại đúng job đó (AI chống trùng theo SHA-256 ảnh). Ghi trước rồi mới gửi OCR thì phải có thêm trạng thái
 * "chưa gửi OCR" và một job nữa để gửi bù.
 */
public class SubmitClaimService implements SubmitClaimUseCase {

    private static final Logger log = LoggerFactory.getLogger(SubmitClaimService.class);
    private static final Duration DEFAULT_RETRY_AFTER = Duration.ofSeconds(10);

    private final PolicyPersistencePort policies;
    private final ClaimSubmissionPersistencePort submissions;
    private final InvoiceOcrPort ocr;
    private final IdGenerator ids;
    private final Clock clock;
    private final ZoneId businessZone;
    private final TransactionOperations tx;

    public SubmitClaimService(
            PolicyPersistencePort policies,
            ClaimSubmissionPersistencePort submissions,
            InvoiceOcrPort ocr,
            IdGenerator ids,
            Clock clock,
            ZoneId businessZone,
            TransactionOperations tx) {
        this.policies = Objects.requireNonNull(policies);
        this.submissions = Objects.requireNonNull(submissions);
        this.ocr = Objects.requireNonNull(ocr);
        this.ids = Objects.requireNonNull(ids);
        this.clock = Objects.requireNonNull(clock);
        this.businessZone = Objects.requireNonNull(businessZone);
        this.tx = Objects.requireNonNull(tx);
    }

    @Override
    public SubmitClaimResult submit(SubmitClaimCommand command) {
        RequestKey key = command.requestKey();
        Optional<ClaimSubmission> previous =
                submissions.findSubmissionByRequestKey(key.clientId(), key.idempotencyKey());
        if (previous.isPresent()) {
            return replay(previous.get(), key);
        }

        Optional<ClaimIntake> intake = policies.findClaimIntake(command.policyId());
        if (intake.isEmpty()) {
            return new SubmitClaimResult.Refused(SubmitRefusal.POLICY_NOT_FOUND);
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        LocalDate today = now.atZone(businessZone).toLocalDate();
        Optional<ClaimIntake.Problem> problem = intake.get().check(command.benefit(), command.eventDate(), today);
        if (problem.isPresent()) {
            return new SubmitClaimResult.Refused(SubmitRefusal.valueOf(problem.get().name()));
        }

        UUID ocrJobId;
        try {
            ocrJobId = ocr.submit(command.image(), intake.get().invoiceType());
        } catch (ExternalServiceUnavailableException e) {
            log.warn("AI Service không nhận ảnh hồ sơ của hợp đồng {}: {}", command.policyId(), e.getMessage());
            return new SubmitClaimResult.Unavailable(
                    e.retryAfter() != null ? e.retryAfter() : DEFAULT_RETRY_AFTER);
        } catch (InvoiceOcrPort.ImageRejectedException e) {
            return new SubmitClaimResult.ImageRejected(e.status(), e.code());
        }

        UUID id = ids.newId();
        ClaimSubmission fresh = ClaimSubmission.submit(id, ClaimSubmission.claimIdOf(id, today), command.policyId(),
                command.benefit(), command.eventDate(), intake.get().invoiceType(), command.incident(), key,
                command.submittedBy(), ocrJobId, now);
        Optional<ClaimSubmission> inserted = tx.execute(status -> submissions.insertIfAbsent(fresh));
        if (inserted != null && inserted.isPresent()) {
            log.info("Hồ sơ {} của hợp đồng {}: chờ OCR (job {})", fresh.claimId(), command.policyId(), ocrJobId);
            return new SubmitClaimResult.Accepted(inserted.get(), false);
        }
        // Request đồng thời cùng khóa đã commit trước: trả như một lần gửi lại
        ClaimSubmission winner = submissions.findSubmissionByRequestKey(key.clientId(), key.idempotencyKey())
                .orElseThrow(() -> new IllegalStateException("Mất hồ sơ vừa xung đột khóa idempotency"));
        return replay(winner, key);
    }

    private static SubmitClaimResult replay(ClaimSubmission stored, RequestKey key) {
        return stored.requestKey().requestHash().equals(key.requestHash())
                ? new SubmitClaimResult.Accepted(stored, true)
                : new SubmitClaimResult.KeyReused();
    }
}
