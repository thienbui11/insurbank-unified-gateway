package com.insurbank.policy.adapter.out.persistence;

import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface PolicyJpaRepository extends JpaRepository<PolicyJpaEntity, UUID> {

    /** {@code SELECT ... FOR NO KEY UPDATE} (Hibernate/PostgreSQL): khóa dòng hợp đồng tới hết transaction. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from PolicyJpaEntity p where p.id = :id")
    Optional<PolicyJpaEntity> lockById(@Param("id") UUID id);

    /**
     * Ứng viên cho job mất hiệu lực. Điều kiện kỳ nợ lặp lại {@code PremiumSchedule.isInArrears()}; điều kiện ngày lặp
     * lại {@code GracePeriodRule.graceExpired}: {@code today > due_date + grace_period_days}.
     *
     * <p>Quét {@code policy} theo PK (không có index theo status): số hợp đồng GRACE nhỏ và job chạy mỗi ngày một lần.
     * Kỳ phí của từng hợp đồng tra bằng {@code uq_schedule_installment (policy_id, ...)}.
     */
    @Query(
            value = """
                    SELECT p.id FROM policy.policy p
                    WHERE p.status = 'GRACE'
                      AND p.id > :after
                      AND EXISTS (
                          SELECT 1 FROM policy.premium_schedule s
                          WHERE s.policy_id = p.id
                            AND (s.status = 'OVERDUE' OR (s.status = 'COLLECTING' AND s.collect_attempts > 1))
                            AND s.due_date + p.grace_period_days < :today)
                    ORDER BY p.id
                    LIMIT :limit
                    """,
            nativeQuery = true)
    List<UUID> findGracePoliciesPastGrace(
            @Param("today") LocalDate today, @Param("after") UUID after, @Param("limit") int limit);
}
