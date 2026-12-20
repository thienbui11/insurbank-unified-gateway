package com.insurbank.policy.adapter.out.persistence;

import com.insurbank.policy.application.port.out.PolicyPersistencePort;
import com.insurbank.policy.domain.model.ClaimIntake;
import com.insurbank.policy.domain.model.LineOfBusiness;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.Policy;
import com.insurbank.policy.domain.model.PolicyCoverage;
import com.insurbank.policy.domain.model.PolicyStatus;
import com.insurbank.policy.domain.model.PolicyStatusChange;
import com.insurbank.policy.domain.model.PolicyTransition;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Component;

/**
 * Hợp đồng bằng Spring Data JPA; {@code policy_status_history} ghi bằng JDBC (chỉ INSERT, khóa IDENTITY, không cần
 * entity). Cả hai dùng chung transaction do use case mở.
 */
@Component
class PolicyPersistenceAdapter implements PolicyPersistencePort {

    private static final String INSERT_HISTORY = """
            INSERT INTO policy.policy_status_history (policy_id, from_status, to_status, reason, changed_by, changed_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """;

    private static final String SELECT_COVERAGE = """
            SELECT p.id, p.product_code, pr.line_of_business, p.sum_insured, p.currency, p.effective_date,
                   p.expiry_date
            FROM policy.policy p JOIN policy.product pr ON pr.code = p.product_code
            WHERE p.id = ?
            """;

    private static final String SELECT_CLAIM_INTAKE = """
            SELECT p.id, p.product_code, pr.line_of_business, p.sum_insured, p.currency, p.effective_date,
                   p.expiry_date, p.status, p.debit_account_ref, pr.rules_version
            FROM policy.policy p JOIN policy.product pr ON pr.code = p.product_code
            WHERE p.id = ?
            """;

    private final PolicyJpaRepository repository;
    private final JdbcTemplate jdbc;

    PolicyPersistenceAdapter(PolicyJpaRepository repository, JdbcTemplate jdbc) {
        this.repository = repository;
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Policy> lockById(UUID policyId) {
        return repository.lockById(policyId).map(PolicyPersistenceMapper::toDomain);
    }

    @Override
    public Optional<PolicyCoverage> findCoverage(UUID policyId) {
        return jdbc.query(SELECT_COVERAGE, (rs, row) -> new PolicyCoverage(
                                rs.getObject("id", UUID.class),
                                rs.getString("product_code"),
                                LineOfBusiness.valueOf(rs.getString("line_of_business")),
                                Money.of(rs.getBigDecimal("sum_insured"), rs.getString("currency")),
                                rs.getObject("effective_date", LocalDate.class),
                                rs.getObject("expiry_date", LocalDate.class)),
                        policyId)
                .stream()
                .findFirst();
    }

    @Override
    public Optional<ClaimIntake> findClaimIntake(UUID policyId) {
        return jdbc.query(SELECT_CLAIM_INTAKE, (rs, row) -> new ClaimIntake(
                                new PolicyCoverage(
                                        rs.getObject("id", UUID.class),
                                        rs.getString("product_code"),
                                        LineOfBusiness.valueOf(rs.getString("line_of_business")),
                                        Money.of(rs.getBigDecimal("sum_insured"), rs.getString("currency")),
                                        rs.getObject("effective_date", LocalDate.class),
                                        rs.getObject("expiry_date", LocalDate.class)),
                                PolicyStatus.valueOf(rs.getString("status")),
                                rs.getString("debit_account_ref"),
                                rs.getString("rules_version")),
                        policyId)
                .stream()
                .findFirst();
    }

    @Override
    public Policy apply(PolicyTransition transition) {
        Policy policy = transition.policy();
        PolicyJpaEntity entity = repository
                .findById(policy.id())
                .orElseThrow(() -> new IllegalStateException("Không tìm thấy hợp đồng " + policy.id()));
        // Domain dựng từ version cũ hơn DB → luồng khác đã đổi hợp đồng: không ghi đè
        if (!Objects.equals(entity.getVersion(), policy.version())) {
            throw new ObjectOptimisticLockingFailureException(PolicyJpaEntity.class, policy.id());
        }
        entity.setStatus(policy.status().name());
        entity.setUpdatedAt(policy.updatedAt());
        PolicyJpaEntity saved = repository.saveAndFlush(entity);
        insertHistory(transition.change());
        return PolicyPersistenceMapper.toDomain(saved);
    }

    @Override
    public List<UUID> findGracePoliciesPastGrace(LocalDate today, UUID after, int limit) {
        return repository.findGracePoliciesPastGrace(today, after, limit);
    }

    private void insertHistory(PolicyStatusChange change) {
        jdbc.update(
                INSERT_HISTORY,
                change.policyId(),
                change.from().name(),
                change.to().name(),
                change.reason(),
                change.changedBy(),
                Timestamp.from(change.changedAt()));
    }
}
