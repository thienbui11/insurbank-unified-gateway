package com.insurbank.payment.adapter.out.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.payment.application.port.out.DisbursementPersistencePort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort.UnresolvedCursor;
import com.insurbank.payment.domain.model.ClaimPayout;
import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.domain.model.Money;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Hiện thực {@link DisbursementPersistencePort} bằng JDBC thuần trên {@code payment.disbursement} (V8, V11).
 *
 * <p>JDBC thay vì JPA như {@code payment}: bảng chỉ có INSERT và UPDATE theo version, viết thẳng SQL cho thấy rõ hai
 * điểm quyết định đúng đắn ({@code ON CONFLICT DO NOTHING} và {@code WHERE version = ?}) mà không phụ thuộc thời
 * điểm flush của Hibernate. Chạy trong transaction do use case mở.
 */
@Component
class JdbcDisbursementPersistenceAdapter implements DisbursementPersistencePort {

    private static final String COLUMNS = """
            id, claim_id, policy_id, source_event_id, retry_of, requested_by, payout_account_ref, amount, currency, status,
            bank_reference, failure_code, failure_message, version, created_at, updated_at, completed_at
            """;

    private static final String FIND_BY_KEY =
            "SELECT " + COLUMNS + " FROM payment.disbursement WHERE idempotency_key = ?";

    private static final String FIND_BY_ID = "SELECT " + COLUMNS + " FROM payment.disbursement WHERE id = ?";

    /** Dùng index {@code ix_disbursement_claim} (V11). */
    private static final String FIND_BY_CLAIM_ID =
            "SELECT " + COLUMNS + " FROM payment.disbursement WHERE claim_id = ? ORDER BY created_at DESC, id DESC";

    /**
     * Điều kiện khớp đúng index một phần {@code ix_disbursement_reconcile (updated_at, id) WHERE status IN (...)}: so
     * sánh hàng {@code (updated_at, id) > (?, ?)} cho phép PostgreSQL quét index từ vị trí con trỏ.
     */
    private static final String FIND_AWAITING_RECONCILIATION = "SELECT " + COLUMNS + """
            FROM payment.disbursement
            WHERE status IN ('PROCESSING', 'UNKNOWN')
              AND updated_at < ?
              AND (updated_at, id) > (?, ?)
            ORDER BY updated_at, id
            LIMIT ?
            """;

    /**
     * Không nêu cột sau {@code ON CONFLICT}: bảng có hai unique index (khóa idempotency, và một lệnh chưa thất bại cho mỗi
     * claim, V11). Nêu một index thì hai luồng cùng chèn có thể đụng nhau ở index kia: lỗi trùng khóa hoặc deadlock, hỏng
     * cả TX1. Xung đột lạ không bị nuốt: use case đọc lại theo khóa, không thấy thì ném lỗi.
     */
    private static final String INSERT_IF_ABSENT = """
            INSERT INTO payment.disbursement
                (id, claim_id, idempotency_key, policy_id, source_event_id, retry_of, requested_by, payout_account_ref,
                 amount, currency, status, version, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String UPDATE = """
            UPDATE payment.disbursement
            SET status = ?, bank_reference = ?, failure_code = ?, failure_message = ?, updated_at = ?,
                completed_at = ?, version = version + 1
            WHERE id = ? AND version = ?
            """;

    private static final String INSERT_HISTORY = """
            INSERT INTO payment.disbursement_status_history
                (disbursement_id, from_status, to_status, detail, changed_at)
            VALUES (?, ?, ?, ?::jsonb, ?)
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    JdbcDisbursementPersistenceAdapter(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public Optional<Disbursement> findByIdempotencyKey(String idempotencyKey) {
        List<Disbursement> found = jdbc.query(FIND_BY_KEY, (rs, i) -> toDomain(rs), idempotencyKey);
        return found.stream().findFirst();
    }

    @Override
    public Optional<Disbursement> findById(UUID id) {
        return jdbc.query(FIND_BY_ID, (rs, i) -> toDomain(rs), id).stream().findFirst();
    }

    @Override
    public List<Disbursement> findByClaimId(String claimId) {
        return jdbc.query(FIND_BY_CLAIM_ID, (rs, i) -> toDomain(rs), claimId);
    }

    @Override
    public List<Disbursement> findAwaitingReconciliation(Instant updatedBefore, UnresolvedCursor after, int limit) {
        return jdbc.query(
                FIND_AWAITING_RECONCILIATION,
                (rs, i) -> toDomain(rs),
                Timestamp.from(updatedBefore),
                Timestamp.from(after.updatedAt()),
                after.id(),
                limit);
    }

    @Override
    public Optional<Disbursement> insertIfAbsent(Disbursement pending) {
        if (pending.version() != null) {
            throw new IllegalArgumentException("Lệnh chi đã lưu rồi, dùng update(): " + pending.id());
        }
        int inserted = jdbc.update(
                INSERT_IF_ABSENT,
                pending.id(),
                pending.claimId(),
                pending.idempotencyKey(),
                pending.policyId(),
                pending.sourceEventId(),
                pending.retryOf(),
                pending.requestedBy(),
                pending.payoutAccountRef(),
                pending.amount().amount(),
                pending.amount().currencyCode(),
                pending.status().name(),
                Timestamp.from(pending.createdAt()),
                Timestamp.from(pending.updatedAt()));
        if (inserted == 0) {
            return Optional.empty();
        }
        insertHistory(pending, null);
        return Optional.of(pending.withVersion(0));
    }

    @Override
    public Disbursement update(Disbursement d, DisbursementStatus fromStatus) {
        if (d.version() == null) {
            throw new IllegalArgumentException("Lệnh chi chưa lưu, dùng insertIfAbsent(): " + d.id());
        }
        int updated = jdbc.update(
                UPDATE,
                d.status().name(),
                d.bankReference(),
                d.failureCode(),
                d.failureMessage(),
                Timestamp.from(d.updatedAt()),
                d.completedAt() == null ? null : Timestamp.from(d.completedAt()),
                d.id(),
                d.version());
        if (updated != 1) {
            // Luồng khác (VD đối soát) đã đổi lệnh chi sau khi ta đọc: không ghi đè
            throw new OptimisticLockingFailureException(
                    "Lệnh chi " + d.id() + " đã bị thay đổi (version " + d.version() + ")");
        }
        insertHistory(d, fromStatus);
        return d.withVersion(d.version() + 1);
    }

    private void insertHistory(Disbursement d, DisbursementStatus fromStatus) {
        jdbc.update(
                INSERT_HISTORY,
                d.id(),
                fromStatus == null ? null : fromStatus.name(),
                d.status().name(),
                historyDetail(d),
                Timestamp.from(d.updatedAt()));
    }

    private String historyDetail(Disbursement d) {
        Map<String, Object> detail = new LinkedHashMap<>();
        if (d.bankReference() != null) {
            detail.put("bankReference", d.bankReference());
        }
        if (d.failureCode() != null) {
            detail.put("failureCode", d.failureCode());
        }
        if (d.failureMessage() != null) {
            detail.put("failureMessage", d.failureMessage());
        }
        if (detail.isEmpty()) {
            return null;
        }
        try {
            return json.writeValueAsString(detail);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Không serialize được detail lịch sử", e);
        }
    }

    private static Disbursement toDomain(ResultSet rs) throws SQLException {
        ClaimPayout payout = new ClaimPayout(
                rs.getString("claim_id"),
                rs.getObject("policy_id", UUID.class),
                rs.getString("payout_account_ref"),
                Money.of(rs.getBigDecimal("amount"), rs.getString("currency")));
        return new Disbursement(
                rs.getObject("id", UUID.class),
                payout,
                rs.getObject("source_event_id", UUID.class),
                rs.getObject("retry_of", UUID.class),
                rs.getString("requested_by"),
                DisbursementStatus.valueOf(rs.getString("status")),
                rs.getString("bank_reference"),
                rs.getString("failure_code"),
                rs.getString("failure_message"),
                rs.getLong("version"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"),
                instant(rs, "completed_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
