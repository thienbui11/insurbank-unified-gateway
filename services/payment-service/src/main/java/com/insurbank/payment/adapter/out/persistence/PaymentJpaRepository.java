package com.insurbank.payment.adapter.out.persistence;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface PaymentJpaRepository extends JpaRepository<PaymentJpaEntity, UUID> {

    Optional<PaymentJpaEntity> findFirstByIdempotencyKeyOrderByCreatedAtDesc(String idempotencyKey);

    /**
     * Dùng {@code ix_payment_schedule} (V7). Partial unique index {@code uq_payment_active_per_installment} không bao
     * payment {@code FAILED} nên không dùng được cho truy vấn này.
     */
    Optional<PaymentJpaEntity> findFirstByPremiumScheduleIdOrderByCreatedAtDesc(UUID premiumScheduleId);

    /** Cùng điều kiện với partial unique index {@code uq_payment_active_per_installment}. */
    @Query("""
            select p from PaymentJpaEntity p
            where p.premiumScheduleId = :scheduleId
              and p.status in ('PENDING', 'PROCESSING', 'SUCCEEDED', 'UNKNOWN')
            """)
    Optional<PaymentJpaEntity> findActiveByPremiumScheduleId(@Param("scheduleId") UUID premiumScheduleId);

    /**
     * Payment chờ đối soát, keyset paging theo {@code (updatedAt, id)}. Điều kiện status là tập con của partial index
     * {@code ix_payment_reconcile} (PENDING, PROCESSING, UNKNOWN) nên PostgreSQL dùng được index đó.
     */
    @Query("""
            select p from PaymentJpaEntity p
            where p.status in ('PROCESSING', 'UNKNOWN')
              and p.updatedAt < :updatedBefore
              and (p.updatedAt > :afterUpdatedAt or (p.updatedAt = :afterUpdatedAt and p.id > :afterId))
            order by p.updatedAt, p.id
            """)
    List<PaymentJpaEntity> findAwaitingReconciliation(
            @Param("updatedBefore") Instant updatedBefore,
            @Param("afterUpdatedAt") Instant afterUpdatedAt,
            @Param("afterId") UUID afterId,
            Limit limit);
}
