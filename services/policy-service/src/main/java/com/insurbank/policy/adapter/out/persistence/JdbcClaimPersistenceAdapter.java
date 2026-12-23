package com.insurbank.policy.adapter.out.persistence;

import com.insurbank.policy.application.port.out.ClaimLimitPersistencePort;
import com.insurbank.policy.application.port.out.ClaimPersistencePort;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.BenefitLimitRule;
import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.ClaimAdjudication;
import com.insurbank.policy.domain.model.ClaimDecision;
import com.insurbank.policy.domain.model.ClaimLimit;
import com.insurbank.policy.domain.model.ClaimRejectionReason;
import com.insurbank.policy.domain.model.ClaimStatus;
import com.insurbank.policy.domain.model.InvoiceFingerprint;
import com.insurbank.policy.domain.model.LimitBasis;
import com.insurbank.policy.domain.model.LimitCharge;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.PolicyPeriod;
import com.insurbank.policy.domain.model.RequestKey;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Claim, hạn mức đã dùng và cấu hình hạn mức (V5) bằng JDBC trong transaction do use case mở.
 *
 * <p>JDBC thay vì JPA: claim chỉ INSERT một lần rồi đọc lại, hạn mức chỉ có một câu UPDATE có điều kiện version; không
 * có đồ thị đối tượng nào để ORM quản lý, và {@code TEXT[]} của {@code cited_clauses} map thẳng bằng
 * {@code createArrayOf}. Trùng unique thì JdbcTemplate ném {@code DuplicateKeyException} của Spring.
 */
@Component
class JdbcClaimPersistenceAdapter implements ClaimPersistencePort, ClaimLimitPersistencePort {

    private static final String CLAIM_COLUMNS = """
            id, claim_id, policy_id, benefit, event_date, client_id, idempotency_key, request_hash, status, decision,
            rejection_reason, claimed_amount, proposed_amount, approved_amount, currency, limit_period_start,
            remaining_limit_after, cited_clauses, fraud_score, assessment_id, invoice_fingerprint,
            approved_by, decided_at
            """;

    /**
     * {@code ON CONFLICT} chỉ rõ index một-hóa-đơn-một-claim (V7) nên trùng mã claim hay khóa idempotency vẫn ném lỗi.
     * {@code DO NOTHING} thay vì để lỗi trùng khóa: lỗi SQL làm hỏng cả transaction PostgreSQL, mà bên thua còn phải lưu
     * hồ sơ trong chính transaction đó.
     */
    private static final String INSERT_CLAIM = "INSERT INTO policy.claim (" + CLAIM_COLUMNS
            + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
            + " ON CONFLICT (invoice_fingerprint) WHERE status = 'APPROVED' DO NOTHING";

    private static final String SELECT_CLAIM = "SELECT " + CLAIM_COLUMNS + " FROM policy.claim ";

    private static final String SELECT_RULE = """
            SELECT benefit, limit_basis, annual_limit, currency FROM policy.product_benefit_limit
            WHERE product_code = ? AND benefit = ?
            """;

    private static final String OPEN_LIMIT = """
            INSERT INTO policy.claim_limit
                (policy_id, benefit, period_start, period_end, limit_amount, used_amount, currency)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (policy_id, benefit, period_start) DO NOTHING
            """;

    private static final String SELECT_LIMIT = """
            SELECT policy_id, benefit, period_start, period_end, limit_amount, used_amount, currency, version
            FROM policy.claim_limit
            WHERE policy_id = ? AND benefit = ? AND period_start = ?
            """;

    private static final String UPDATE_LIMIT = """
            UPDATE policy.claim_limit SET used_amount = ?, version = version + 1, updated_at = now()
            WHERE policy_id = ? AND benefit = ? AND period_start = ? AND version = ?
            """;

    private final JdbcTemplate jdbc;

    JdbcClaimPersistenceAdapter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ ClaimPersistencePort

    @Override
    public Optional<Claim> findByRequestKey(RequestKey requestKey) {
        String sql = SELECT_CLAIM + "WHERE client_id = ? AND idempotency_key = ?";
        return jdbc.query(sql, JdbcClaimPersistenceAdapter::toClaim, requestKey.clientId(), requestKey.idempotencyKey())
                .stream()
                .findFirst();
    }

    @Override
    public Optional<Claim> findByClaimId(String claimId) {
        return jdbc.query(SELECT_CLAIM + "WHERE claim_id = ?", JdbcClaimPersistenceAdapter::toClaim, claimId)
                .stream()
                .findFirst();
    }

    @Override
    public Optional<Claim> findApprovedByInvoice(InvoiceFingerprint invoice) {
        return jdbc.query(SELECT_CLAIM + "WHERE invoice_fingerprint = ? AND status = 'APPROVED'",
                        JdbcClaimPersistenceAdapter::toClaim, invoice.value())
                .stream()
                .findFirst();
    }

    @Override
    public boolean insert(Claim c) {
        int inserted = jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(INSERT_CLAIM);
            int i = 0;
            ps.setObject(++i, c.id());
            ps.setString(++i, c.claimId());
            ps.setObject(++i, c.policyId());
            ps.setString(++i, c.benefit().name());
            ps.setObject(++i, c.eventDate());
            ps.setString(++i, c.requestKey().clientId());
            ps.setString(++i, c.requestKey().idempotencyKey());
            ps.setString(++i, c.requestKey().requestHash());
            ps.setString(++i, c.status().name());
            ps.setString(++i, c.decision().name());
            ClaimRejectionReason reason = c.adjudication().rejectionReason();
            ps.setString(++i, reason == null ? null : reason.name());
            ps.setBigDecimal(++i, c.claimed().amount());
            ps.setBigDecimal(++i, c.proposed().amount());
            ps.setBigDecimal(++i, c.approved().amount());
            ps.setString(++i, c.claimed().currencyCode());
            LimitCharge charge = c.limitCharge();
            ps.setObject(++i, charge == null ? null : charge.periodStart());
            ps.setBigDecimal(++i, charge == null ? null : charge.remainingAfter().amount());
            ps.setArray(++i, con.createArrayOf("text", c.citedClauses().toArray()));
            ps.setInt(++i, c.fraudScore());
            ps.setObject(++i, c.assessmentId());
            ps.setString(++i, c.invoice() == null ? null : c.invoice().value());
            ps.setString(++i, c.approvedBy());
            ps.setTimestamp(++i, Timestamp.from(c.decidedAt()));
            return ps;
        });
        return inserted == 1;
    }

    private static Claim toClaim(ResultSet rs, int row) throws SQLException {
        String currency = rs.getString("currency");
        String reason = rs.getString("rejection_reason");
        LocalDate periodStart = rs.getObject("limit_period_start", LocalDate.class);
        BigDecimal remaining = rs.getBigDecimal("remaining_limit_after");
        String fingerprint = rs.getString("invoice_fingerprint");
        String[] clauses = (String[]) rs.getArray("cited_clauses").getArray();
        return new Claim(
                rs.getObject("id", UUID.class),
                rs.getString("claim_id"),
                rs.getObject("policy_id", UUID.class),
                Benefit.valueOf(rs.getString("benefit")),
                rs.getObject("event_date", LocalDate.class),
                new RequestKey(
                        rs.getString("client_id"), rs.getString("idempotency_key"), rs.getString("request_hash")),
                Money.of(rs.getBigDecimal("claimed_amount"), currency),
                Money.of(rs.getBigDecimal("proposed_amount"), currency),
                new ClaimAdjudication(
                        ClaimStatus.valueOf(rs.getString("status")),
                        ClaimDecision.valueOf(rs.getString("decision")),
                        Money.of(rs.getBigDecimal("approved_amount"), currency),
                        reason == null ? null : ClaimRejectionReason.valueOf(reason)),
                periodStart == null ? null : new LimitCharge(periodStart, Money.of(remaining, currency)),
                List.copyOf(Arrays.asList(clauses)),
                rs.getInt("fraud_score"),
                rs.getObject("assessment_id", UUID.class),
                fingerprint == null ? null : new InvoiceFingerprint(fingerprint),
                rs.getString("approved_by"),
                rs.getObject("decided_at", OffsetDateTime.class).toInstant());
    }

    // ------------------------------------------------------------------ ClaimLimitPersistencePort

    @Override
    public Optional<BenefitLimitRule> findRule(String productCode, Benefit benefit) {
        return jdbc.query(SELECT_RULE, (rs, row) -> {
                    BigDecimal annual = rs.getBigDecimal("annual_limit");
                    return new BenefitLimitRule(
                            Benefit.valueOf(rs.getString("benefit")),
                            LimitBasis.valueOf(rs.getString("limit_basis")),
                            annual == null ? null : Money.of(annual, rs.getString("currency")));
                }, productCode, benefit.name())
                .stream()
                .findFirst();
    }

    @Override
    public Optional<ClaimLimit> findLimit(UUID policyId, Benefit benefit, LocalDate periodStart) {
        return jdbc.query(SELECT_LIMIT, JdbcClaimPersistenceAdapter::toLimit, policyId, benefit.name(), periodStart)
                .stream()
                .findFirst();
    }

    @Override
    public ClaimLimit openIfAbsent(ClaimLimit fresh) {
        jdbc.update(
                OPEN_LIMIT,
                fresh.policyId(),
                fresh.benefit().name(),
                fresh.period().start(),
                fresh.period().end(),
                fresh.limit().amount(),
                fresh.used().amount(),
                fresh.limit().currencyCode());
        return jdbc.queryForObject(SELECT_LIMIT, JdbcClaimPersistenceAdapter::toLimit,
                fresh.policyId(), fresh.benefit().name(), fresh.period().start());
    }

    @Override
    public ClaimLimit update(ClaimLimit limit) {
        int updated = jdbc.update(UPDATE_LIMIT, limit.used().amount(), limit.policyId(), limit.benefit().name(),
                limit.period().start(), limit.version());
        if (updated != 1) {
            throw new OptimisticLockingFailureException("claim_limit đã đổi kể từ lúc đọc: hợp đồng "
                    + limit.policyId() + ", " + limit.benefit() + ", " + limit.period().start());
        }
        return new ClaimLimit(limit.policyId(), limit.benefit(), limit.period(), limit.limit(), limit.used(),
                limit.version() + 1);
    }

    private static ClaimLimit toLimit(ResultSet rs, int row) throws SQLException {
        String currency = rs.getString("currency");
        return new ClaimLimit(
                rs.getObject("policy_id", UUID.class),
                Benefit.valueOf(rs.getString("benefit")),
                new PolicyPeriod(rs.getObject("period_start", LocalDate.class),
                        rs.getObject("period_end", LocalDate.class)),
                Money.of(rs.getBigDecimal("limit_amount"), currency),
                Money.of(rs.getBigDecimal("used_amount"), currency),
                rs.getLong("version"));
    }
}
