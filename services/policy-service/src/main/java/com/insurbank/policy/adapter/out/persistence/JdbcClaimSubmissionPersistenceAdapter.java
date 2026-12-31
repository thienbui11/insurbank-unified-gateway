package com.insurbank.policy.adapter.out.persistence;

import com.insurbank.policy.adapter.out.ai.ClaimAssessmentJson;
import com.insurbank.policy.application.port.out.ClaimSubmissionPersistencePort;
import com.insurbank.policy.domain.model.Assessment;
import com.insurbank.policy.domain.model.BehaviorStatus;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.ClaimSubmission;
import com.insurbank.policy.domain.model.ClaimSubmissionStatus;
import com.insurbank.policy.domain.model.InvoiceCheck;
import com.insurbank.policy.domain.model.InvoiceFingerprint;
import com.insurbank.policy.domain.model.InvoiceIdentity;
import com.insurbank.policy.domain.model.InvoiceType;
import com.insurbank.policy.domain.model.RequestKey;
import com.insurbank.policy.domain.model.ReviewQueue;
import com.insurbank.policy.domain.model.SubmissionRejection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Hồ sơ nộp qua web ({@code policy.claim_submission}, V6) bằng JDBC, cùng lý do với {@link JdbcClaimPersistenceAdapter}:
 * câu lệnh có điều kiện ({@code lease_token}, {@code version}, {@code SKIP LOCKED}) viết thẳng SQL rõ hơn qua ORM.
 *
 * <p>Mỗi lần trạng thái đổi ghi thêm một dòng {@code claim_submission_history} ngay sau câu UPDATE, trong cùng
 * transaction của bên gọi. Hẹn lại trong cùng trạng thái (OCR chưa xong) không ghi lịch sử, tránh một dòng mỗi 5 giây.
 *
 * <p>{@code assessment} lưu JSONB: PostgreSQL chuẩn hóa khoảng trắng và thứ tự khóa, nội dung giữ nguyên.
 */
@Component
class JdbcClaimSubmissionPersistenceAdapter implements ClaimSubmissionPersistencePort {

    private static final Logger log = LoggerFactory.getLogger(JdbcClaimSubmissionPersistenceAdapter.class);

    private static final String COLUMNS = """
            id, claim_id, policy_id, benefit, event_date, invoice_type, incident::text AS incident, client_id,
            idempotency_key, request_hash, submitted_by, status, ocr_job_id, invoice_check, invoice_fingerprint,
            assessment::text AS assessment, behavior_status, failure_code, rejection_reason, attempts,
            next_attempt_at, review_client_id, review_idempotency_key, review_request_hash, reviewed_by, decided_at,
            version, created_at, updated_at
            """;

    private static final String SELECT = "SELECT " + COLUMNS + " FROM policy.claim_submission ";

    /**
     * Một câu lệnh cho cả danh sách lẫn hai con số, nên chúng luôn cùng một thời điểm ({@code count(*) OVER ()} đếm trước
     * {@code LIMIT}). Truy vấn con tra hóa đơn trùng chỉ chạy cho các dòng trả về, và trả tối đa một dòng nhờ
     * {@code uq_claim_approved_per_invoice}. Index một phần {@code ix_claim_submission_awaiting} phục vụ điều kiện trạng thái.
     */
    private static final String AWAITING_REVIEW = """
            SELECT claim_id, benefit, event_date, submitted_by, created_at, behavior_status, invoice_check,
                   assessment::text AS assessment,
                   (SELECT c.claim_id FROM policy.claim c
                    WHERE c.invoice_fingerprint = claim_submission.invoice_fingerprint
                      AND c.status = 'APPROVED' AND c.claim_id <> claim_submission.claim_id) AS duplicate_of,
                   count(*) OVER () AS total,
                   count(*) FILTER (WHERE submitted_by <> ?) OVER () AS decidable
            FROM policy.claim_submission
            WHERE status = 'AWAITING_REVIEW'
            ORDER BY (submitted_by = ?), created_at, id
            LIMIT ?
            """;

    private static final String INSERT = """
            INSERT INTO policy.claim_submission
                (id, claim_id, policy_id, benefit, event_date, invoice_type, incident, client_id, idempotency_key,
                 request_hash, submitted_by, status, ocr_job_id, attempts, next_attempt_at, version, created_at,
                 updated_at)
            VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
            ON CONFLICT ON CONSTRAINT uq_claim_submission_request_key DO NOTHING
            """;

    /**
     * Một câu lệnh: chọn hồ sơ đến hạn cũ nhất mà không pod nào đang giữ (hoặc hạn giữ đã hết), khóa bằng
     * {@code SKIP LOCKED} để pod khác chọn hồ sơ kế tiếp thay vì chờ, gắn hạn giữ. Index một phần
     * {@code ix_claim_submission_due} phục vụ điều kiện trạng thái + {@code next_attempt_at}.
     */
    private static final String LEASE = """
            UPDATE policy.claim_submission
            SET lease_token = ?, lease_until = ?
            WHERE id = (
                SELECT id FROM policy.claim_submission
                WHERE status IN ('OCR_PENDING', 'ASSESSING')
                  AND next_attempt_at <= ?
                  AND (lease_until IS NULL OR lease_until <= ?)
                ORDER BY next_attempt_at
                LIMIT 1
                FOR UPDATE SKIP LOCKED)
            RETURNING id
            """;

    private static final String UPDATE_SET = """
            UPDATE policy.claim_submission
            SET status = ?, invoice_check = ?, invoice_fingerprint = ?, assessment_id = ?,
                assessment = CAST(? AS jsonb), behavior_status = ?, failure_code = ?, rejection_reason = ?,
                attempts = ?, next_attempt_at = ?, review_client_id = ?, review_idempotency_key = ?,
                review_request_hash = ?, reviewed_by = ?, decided_at = ?, updated_at = ?,
                lease_token = NULL, lease_until = NULL, version = version + 1
            """;

    private static final String UPDATE_LEASED = UPDATE_SET + "WHERE id = ? AND lease_token = ? RETURNING version";

    private static final String UPDATE_VERSIONED = UPDATE_SET + "WHERE id = ? AND version = ? RETURNING version";

    private static final String INSERT_HISTORY = """
            INSERT INTO policy.claim_submission_history
                (submission_id, from_status, to_status, reason, amount, currency, changed_by, changed_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbc;
    private final ClaimAssessmentJson json;

    JdbcClaimSubmissionPersistenceAdapter(JdbcTemplate jdbc, ClaimAssessmentJson json) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.json = Objects.requireNonNull(json);
    }

    @Override
    public Optional<ClaimSubmission> findSubmissionByRequestKey(String clientId, String idempotencyKey) {
        return first(SELECT + "WHERE client_id = ? AND idempotency_key = ?", clientId, idempotencyKey);
    }

    @Override
    public Optional<ClaimSubmission> findSubmission(String claimId) {
        return first(SELECT + "WHERE claim_id = ?", claimId);
    }

    @Override
    public Optional<ClaimSubmission> findSubmissionByReviewKey(String clientId, String idempotencyKey) {
        return first(SELECT + "WHERE review_client_id = ? AND review_idempotency_key = ?", clientId, idempotencyKey);
    }

    @Override
    public Optional<ClaimSubmission> lockSubmission(String claimId) {
        return first(SELECT + "WHERE claim_id = ? FOR UPDATE", claimId);
    }

    @Override
    public Optional<ClaimSubmission> insertIfAbsent(ClaimSubmission s) {
        int inserted = jdbc.update(INSERT,
                s.id(), s.claimId(), s.policyId(), s.benefit().name(), s.eventDate(), s.invoiceType().name(),
                json.writeIncident(s.incident()), s.requestKey().clientId(), s.requestKey().idempotencyKey(),
                s.requestKey().requestHash(), s.submittedBy(), s.status().name(), s.ocrJobId(), s.attempts(),
                ts(s.nextAttemptAt()), ts(s.createdAt()), ts(s.updatedAt()));
        if (inserted == 0) {
            return Optional.empty();
        }
        history(s, null, new Change(s.submittedBy(), null, null));
        return Optional.of(s.withVersion(0L));
    }

    @Override
    public Optional<Leased> leaseNextDue(Instant now, UUID leaseToken, Instant leaseUntil) {
        List<UUID> ids = jdbc.query(LEASE, (rs, row) -> rs.getObject("id", UUID.class),
                leaseToken, ts(leaseUntil), ts(now), ts(now));
        if (ids.isEmpty()) {
            return Optional.empty();
        }
        ClaimSubmission leased = first(SELECT + "WHERE id = ?", ids.get(0)).orElseThrow();
        return Optional.of(new Leased(leased, leaseToken));
    }

    @Override
    public Optional<ClaimSubmission> saveLeased(
            ClaimSubmission updated, ClaimSubmissionStatus from, UUID leaseToken, Change change) {
        List<Long> versions = update(UPDATE_LEASED, updated, leaseToken);
        if (versions.isEmpty()) {
            return Optional.empty();
        }
        ClaimSubmission saved = updated.withVersion(versions.get(0));
        if (from != saved.status()) {
            history(saved, from, change);
        }
        return Optional.of(saved);
    }

    @Override
    public ClaimSubmission save(ClaimSubmission updated, ClaimSubmissionStatus from, Change change) {
        List<Long> versions = update(UPDATE_VERSIONED, updated, updated.version());
        if (versions.isEmpty()) {
            throw new OptimisticLockingFailureException(
                    "claim_submission " + updated.claimId() + " đã bị đổi (version " + updated.version() + ")");
        }
        ClaimSubmission saved = updated.withVersion(versions.get(0));
        if (from != saved.status()) {
            history(saved, from, change);
        }
        return saved;
    }

    private List<Long> update(String sql, ClaimSubmission s, Object guard) {
        InvoiceIdentity invoice = s.invoice();
        Assessment a = s.assessment();
        RequestKey review = s.reviewKey();
        return jdbc.query(sql, (rs, row) -> rs.getLong(1),
                s.status().name(),
                invoice == null ? null : invoice.check().name(),
                invoice == null || invoice.fingerprint() == null ? null : invoice.fingerprint().value(),
                a == null ? null : a.assessmentId(),
                a == null ? null : a.rawJson(),
                s.behaviorStatus() == null ? null : s.behaviorStatus().name(),
                s.failureCode(),
                s.rejection() == null ? null : s.rejection().name(),
                s.attempts(),
                ts(s.nextAttemptAt()),
                review == null ? null : review.clientId(),
                review == null ? null : review.idempotencyKey(),
                review == null ? null : review.requestHash(),
                s.reviewedBy(),
                ts(s.decidedAt()),
                ts(s.updatedAt()),
                s.id(),
                guard);
    }

    private void history(ClaimSubmission saved, ClaimSubmissionStatus from, Change change) {
        String reason = change.reason() != null ? change.reason()
                : saved.failureCode() != null ? saved.failureCode()
                : saved.rejection() != null ? saved.rejection().name()
                : null;
        jdbc.update(INSERT_HISTORY,
                saved.id(),
                from == null ? null : from.name(),
                saved.status().name(),
                reason,
                change.amount() == null ? null : change.amount().amount(),
                change.amount() == null ? null : change.amount().currencyCode(),
                change.changedBy(),
                ts(saved.updatedAt()));
    }

    @Override
    public ReviewQueue findAwaitingReview(String reviewer, int limit) {
        return jdbc.query(AWAITING_REVIEW, rs -> {
            List<ReviewQueue.Waiting> items = new ArrayList<>();
            int total = 0;
            int decidable = 0;
            while (rs.next()) {
                total = rs.getInt("total");
                decidable = rs.getInt("decidable");
                items.add(toWaiting(rs));
            }
            return new ReviewQueue(total, decidable, items);
        }, reviewer, reviewer, limit);
    }

    private ReviewQueue.Waiting toWaiting(ResultSet rs) throws SQLException {
        String claimId = rs.getString("claim_id");
        String behavior = rs.getString("behavior_status");
        String check = rs.getString("invoice_check");
        return new ReviewQueue.Waiting(
                claimId,
                Benefit.valueOf(rs.getString("benefit")),
                rs.getObject("event_date", LocalDate.class),
                rs.getString("submitted_by"),
                instant(rs, "created_at"),
                behavior == null ? null : BehaviorStatus.valueOf(behavior),
                check == null ? null : InvoiceCheck.valueOf(check),
                rs.getString("duplicate_of"),
                readableAssessment(claimId, rs.getString("assessment")));
    }

    /**
     * Một báo cáo hỏng không được che hồ sơ của mọi người khác: dòng đó vẫn có trong danh sách, thiếu báo cáo. Có thể gặp
     * sau khi quay lui (bản mới đã lưu một giá trị bản này chưa biết, ADR-0021) hay sửa dữ liệu bằng tay. Hồ sơ đó mở
     * riêng vẫn lỗi, nên log nêu mã để tìm.
     */
    private Assessment readableAssessment(String claimId, String raw) {
        try {
            return json.parseAssessment(raw);
        } catch (IllegalArgumentException e) {
            log.error("Hàng chờ duyệt: không đọc được báo cáo thẩm định của hồ sơ {}: {}", claimId, e.getMessage());
            return null;
        }
    }

    private Optional<ClaimSubmission> first(String sql, Object... args) {
        return jdbc.query(sql, this::toSubmission, args).stream().findFirst();
    }

    private ClaimSubmission toSubmission(ResultSet rs, int row) throws SQLException {
        String assessmentJson = rs.getString("assessment");
        String reviewClient = rs.getString("review_client_id");
        String behavior = rs.getString("behavior_status");
        String rejection = rs.getString("rejection_reason");
        return new ClaimSubmission(
                rs.getObject("id", UUID.class),
                rs.getString("claim_id"),
                rs.getObject("policy_id", UUID.class),
                Benefit.valueOf(rs.getString("benefit")),
                rs.getObject("event_date", LocalDate.class),
                InvoiceType.valueOf(rs.getString("invoice_type")),
                json.parseIncident(rs.getString("incident")),
                new RequestKey(rs.getString("client_id"), rs.getString("idempotency_key"),
                        rs.getString("request_hash")),
                rs.getString("submitted_by"),
                ClaimSubmissionStatus.valueOf(rs.getString("status")),
                rs.getObject("ocr_job_id", UUID.class),
                invoice(rs),
                assessmentJson == null ? null : json.parseAssessment(assessmentJson),
                behavior == null ? null : BehaviorStatus.valueOf(behavior),
                rs.getString("failure_code"),
                rejection == null ? null : SubmissionRejection.valueOf(rejection),
                rs.getInt("attempts"),
                instant(rs, "next_attempt_at"),
                reviewClient == null ? null : new RequestKey(reviewClient, rs.getString("review_idempotency_key"),
                        rs.getString("review_request_hash")),
                rs.getString("reviewed_by"),
                instant(rs, "decided_at"),
                rs.getLong("version"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    private static InvoiceIdentity invoice(ResultSet rs) throws SQLException {
        String check = rs.getString("invoice_check");
        String fingerprint = rs.getString("invoice_fingerprint");
        return check == null ? null : new InvoiceIdentity(InvoiceCheck.valueOf(check),
                fingerprint == null ? null : new InvoiceFingerprint(fingerprint));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }
}
