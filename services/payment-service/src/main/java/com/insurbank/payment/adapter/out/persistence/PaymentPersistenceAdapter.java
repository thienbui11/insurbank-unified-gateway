package com.insurbank.payment.adapter.out.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.domain.exception.ActivePaymentAlreadyExistsException;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentStatus;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.data.domain.Limit;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Component;

/**
 * Hiện thực {@link PaymentPersistencePort} bằng Spring Data JPA; lịch sử trạng thái ghi bằng JDBC (cột JSONB, chỉ
 * INSERT, không cần entity). Cả hai dùng chung transaction do use case mở.
 */
@Component
class PaymentPersistenceAdapter implements PaymentPersistencePort {

    static final String ACTIVE_PAYMENT_CONSTRAINT = "uq_payment_active_per_installment";

    private static final String INSERT_HISTORY = """
            INSERT INTO payment.payment_status_history (payment_id, from_status, to_status, detail, changed_at)
            VALUES (?, ?, ?, ?::jsonb, ?)
            """;

    private final PaymentJpaRepository repository;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    PaymentPersistenceAdapter(PaymentJpaRepository repository, JdbcTemplate jdbc, ObjectMapper json) {
        this.repository = repository;
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public Optional<Payment> findById(UUID paymentId) {
        return repository.findById(paymentId).map(PaymentPersistenceMapper::toDomain);
    }

    @Override
    public Optional<Payment> findByIdempotencyKey(String idempotencyKey) {
        return repository
                .findFirstByIdempotencyKeyOrderByCreatedAtDesc(idempotencyKey)
                .map(PaymentPersistenceMapper::toDomain);
    }

    @Override
    public Optional<Payment> findLatestByPremiumScheduleId(UUID premiumScheduleId) {
        return repository
                .findFirstByPremiumScheduleIdOrderByCreatedAtDesc(premiumScheduleId)
                .map(PaymentPersistenceMapper::toDomain);
    }

    @Override
    public Optional<Payment> findActiveByPremiumScheduleId(UUID premiumScheduleId) {
        return repository.findActiveByPremiumScheduleId(premiumScheduleId).map(PaymentPersistenceMapper::toDomain);
    }

    @Override
    public List<Payment> findAwaitingReconciliation(Instant updatedBefore, UnresolvedCursor after, int limit) {
        return repository
                .findAwaitingReconciliation(updatedBefore, after.updatedAt(), after.id(), Limit.of(limit))
                .stream()
                .map(PaymentPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public Payment insert(Payment payment) {
        if (payment.version() != null) {
            throw new IllegalArgumentException("Payment đã lưu rồi, dùng update(): " + payment.id());
        }
        PaymentJpaEntity saved;
        try {
            // flush ngay: vi phạm partial unique index phải lộ ra ở đây, không phải lúc commit
            saved = repository.saveAndFlush(PaymentPersistenceMapper.toNewEntity(payment));
        } catch (DataIntegrityViolationException e) {
            if (violates(e, ACTIVE_PAYMENT_CONSTRAINT)) {
                throw new ActivePaymentAlreadyExistsException(payment.premiumScheduleId(), e);
            }
            throw e;
        }
        insertHistory(payment, null);
        return PaymentPersistenceMapper.toDomain(saved);
    }

    @Override
    public Payment update(Payment payment, PaymentStatus fromStatus) {
        PaymentJpaEntity entity = repository
                .findById(payment.id())
                .orElseThrow(() -> new IllegalStateException("Không tìm thấy payment " + payment.id()));
        // Domain được dựng từ version cũ hơn trong DB → luồng khác đã đổi trạng thái: không ghi đè
        if (!Objects.equals(entity.getVersion(), payment.version())) {
            throw new ObjectOptimisticLockingFailureException(PaymentJpaEntity.class, payment.id());
        }
        PaymentPersistenceMapper.copyMutableState(payment, entity);
        // @Version bảo vệ khoảng giữa SELECT và UPDATE: UPDATE ... WHERE id = ? AND version = ?
        PaymentJpaEntity saved = repository.saveAndFlush(entity);
        insertHistory(payment, fromStatus);
        return PaymentPersistenceMapper.toDomain(saved);
    }

    private void insertHistory(Payment payment, PaymentStatus fromStatus) {
        jdbc.update(
                INSERT_HISTORY,
                payment.id(),
                fromStatus == null ? null : fromStatus.name(),
                payment.status().name(),
                historyDetail(payment),
                Timestamp.from(payment.updatedAt()));
    }

    private String historyDetail(Payment payment) {
        Map<String, Object> detail = new LinkedHashMap<>();
        if (payment.bankReference() != null) {
            detail.put("bankReference", payment.bankReference());
        }
        if (payment.failureCode() != null) {
            detail.put("failureCode", payment.failureCode());
        }
        if (payment.failureMessage() != null) {
            detail.put("failureMessage", payment.failureMessage());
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

    /** Nhận diện đúng ràng buộc bị vi phạm theo tên, thay vì coi mọi lỗi toàn vẹn dữ liệu là "trùng". */
    static boolean violates(Throwable error, String constraintName) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof ConstraintViolationException cve
                    && constraintName.equalsIgnoreCase(cve.getConstraintName())) {
                return true;
            }
            if (t.getMessage() != null && t.getMessage().contains(constraintName)) {
                return true;
            }
        }
        return false;
    }
}
