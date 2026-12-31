package com.insurbank.policy.application.port.out;

import com.insurbank.policy.domain.model.ClaimSubmission;
import com.insurbank.policy.domain.model.ClaimSubmissionStatus;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.ReviewQueue;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Hồ sơ nộp qua web ({@code policy.claim_submission}, V6) và lịch sử trạng thái. Mỗi lần đổi trạng thái ghi một dòng
 * {@code claim_submission_history} trong cùng câu lệnh/transaction: adapter không thể lưu trạng thái mà quên lịch sử.
 */
public interface ClaimSubmissionPersistencePort {

    Optional<ClaimSubmission> findSubmissionByRequestKey(String clientId, String idempotencyKey);

    Optional<ClaimSubmission> findSubmission(String claimId);

    /** Hồ sơ đã được người duyệt quyết định bằng khóa idempotency này (của client này). */
    Optional<ClaimSubmission> findSubmissionByReviewKey(String clientId, String idempotencyKey);

    /**
     * Hồ sơ {@code AWAITING_REVIEW}: của người khác nộp trước, của {@code reviewer} tự nộp xuống cuối, trong mỗi nhóm nộp
     * sớm nhất trước. Trả tối đa {@code limit} hồ sơ, hai con số vẫn đếm đủ.
     */
    ReviewQueue findAwaitingReview(String reviewer, int limit);

    /** {@code SELECT ... FOR UPDATE} tới hết transaction hiện tại (đường người duyệt). */
    Optional<ClaimSubmission> lockSubmission(String claimId);

    /**
     * INSERT trừ khi đã có hồ sơ cùng ({@code client_id}, {@code idempotency_key}) ({@code ON CONFLICT DO NOTHING}).
     *
     * @return hồ sơ kèm version nếu đã chèn; rỗng nếu request khác cùng khóa đã thắng
     */
    Optional<ClaimSubmission> insertIfAbsent(ClaimSubmission submission);

    /**
     * Nhận một hồ sơ đến hạn cho job: {@code UPDATE ... WHERE id = (SELECT ... FOR UPDATE SKIP LOCKED LIMIT 1)},
     * gắn {@code leaseToken} tới {@code leaseUntil}. Hồ sơ đang được pod khác giữ (hạn giữ chưa hết) bị bỏ qua; hạn giữ
     * hết (pod chết) thì pod khác nhận lại. Một câu lệnh, tự commit: pod nhận xong mới gọi AI.
     */
    Optional<Leased> leaseNextDue(Instant now, UUID leaseToken, Instant leaseUntil);

    /**
     * Lưu kết quả một lượt xử lý, chỉ khi pod vẫn giữ hồ sơ ({@code WHERE id = ? AND lease_token = ?}), rồi bỏ hạn giữ.
     * Gọi trong transaction; câu UPDATE giữ khóa dòng tới khi commit.
     *
     * @return hồ sơ kèm version mới; rỗng nếu đã mất hạn giữ (pod khác đã nhận lại): bên gọi bỏ kết quả
     */
    Optional<ClaimSubmission> saveLeased(
            ClaimSubmission updated, ClaimSubmissionStatus from, UUID leaseToken, Change change);

    /**
     * Lưu theo optimistic lock ({@code WHERE id = ? AND version = ?}), gọi trong transaction đã khóa hoặc đã giữ dòng.
     *
     * @return hồ sơ kèm version mới
     * @throws org.springframework.dao.OptimisticLockingFailureException dòng đã bị đổi
     */
    ClaimSubmission save(ClaimSubmission updated, ClaimSubmissionStatus from, Change change);

    record Leased(ClaimSubmission submission, UUID leaseToken) {
        public Leased {
            Objects.requireNonNull(submission, "submission");
            Objects.requireNonNull(leaseToken, "leaseToken");
        }
    }

    /**
     * Thông tin ghi vào lịch sử khi trạng thái đổi.
     *
     * @param reason mã lỗi, lý do từ chối hoặc ghi chú người duyệt (tối đa 500 ký tự)
     * @param amount số người duyệt chốt, nếu có
     */
    record Change(String changedBy, String reason, Money amount) {
        public Change {
            Objects.requireNonNull(changedBy, "changedBy");
        }

        public static Change bySystem(String reason) {
            return new Change(ClaimSubmission.SYSTEM_ACTOR, reason, null);
        }
    }
}
