package com.insurbank.policy.application.service;

import com.insurbank.policy.application.command.ApproveClaimCommand;
import com.insurbank.policy.application.port.in.ApproveClaimResult;
import com.insurbank.policy.application.port.in.ApproveClaimUseCase;
import com.insurbank.policy.application.port.out.ClaimLimitPersistencePort;
import com.insurbank.policy.application.port.out.ClaimPersistencePort;
import com.insurbank.policy.application.port.out.IdGenerator;
import com.insurbank.policy.application.port.out.OutboxPort;
import com.insurbank.policy.application.port.out.PolicyPersistencePort;
import com.insurbank.policy.domain.model.Claim;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Duyệt chi claim: MỘT transaction, khóa theo {@code policyId} (ca E2, bất biến 7).
 *
 * <pre>
 * tìm claim theo (client_id, Idempotency-Key)   → có: trả lại kết quả cũ / KeyReused, không mở transaction
 * kiểm quyền theo Fraud Score                    → không đủ quyền: Refused, không mở transaction
 * BEGIN
 * SELECT policy ... FOR NO KEY UPDATE           → mọi claim của một hợp đồng xếp hàng tại đây
 * tìm lại theo claimId và khóa idempotency      → đã quyết định: trả kết quả cũ / AlreadyDecided
 * kiểm hợp đồng còn hiệu lực, ngày sự kiện, quyền lợi, đơn vị tiền
 * lấy hoặc mở claim_limit của năm hợp đồng chứa ngày sự kiện
 * approved = min(đề xuất, hạn mức còn lại); UPDATE claim_limit (CHECK used <= limit là lưới cuối)
 * INSERT claim; INSERT outbox_event ClaimApproved nếu APPROVED
 * COMMIT
 * </pre>
 *
 * <p>Vì sao khóa dòng {@code policy} mà không dùng Redis hay optimistic lock trên {@code claim_limit}: đúng đắn phải
 * nằm ở DB (ADR-0006); claim của một hợp đồng ít nên hàng đợi ngắn; optimistic lock sẽ bắt claim thứ hai thất bại rồi
 * bên gọi phải retry. Khóa {@code policy} trước cũng là thứ tự khóa của consumer kết quả thu phí, nên không deadlock.
 *
 * <p>Không gọi hệ thống ngoài trong transaction (bất biến 4): đề xuất AI do bên gọi mang tới, Policy không gọi AI.
 *
 * <p>Phần trong transaction nằm ở {@link ClaimDecisionCore}, dùng chung với luồng hồ sơ nộp qua web (Tuần 10).
 */
public class ApproveClaimService implements ApproveClaimUseCase {

    private final ClaimPersistencePort claims;
    private final ClaimDecisionCore core;
    private final TransactionOperations tx;

    public ApproveClaimService(
            PolicyPersistencePort policies,
            ClaimPersistencePort claims,
            ClaimLimitPersistencePort limits,
            OutboxPort outbox,
            IdGenerator ids,
            Clock clock,
            TransactionOperations tx) {
        this(claims, new ClaimDecisionCore(policies, claims, limits, outbox, ids, clock), tx);
    }

    public ApproveClaimService(ClaimPersistencePort claims, ClaimDecisionCore core, TransactionOperations tx) {
        this.claims = Objects.requireNonNull(claims);
        this.core = Objects.requireNonNull(core);
        this.tx = Objects.requireNonNull(tx);
    }

    @Override
    public ApproveClaimResult approve(ApproveClaimCommand command) {
        // Đường nhanh cho client gửi lại: không cần khóa hợp đồng. Lần kiểm tra quyết định nằm sau khóa.
        Optional<Claim> previous = claims.findByRequestKey(command.requestKey());
        if (previous.isPresent()) {
            return ClaimDecisionCore.replay(previous.get(), command);
        }
        // Không đủ quyền thì trả lời ngay, không mở transaction (lõi vẫn kiểm lại)
        Optional<ApproveClaimResult.Refused> notPermitted = ClaimDecisionCore.checkChannel(command);
        if (notPermitted.isPresent()) {
            return notPermitted.get();
        }
        return tx.execute(status -> core.decide(command));
    }
}
