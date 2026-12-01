package com.insurbank.payment.adapter.out.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface PaymentJpaRepository extends JpaRepository<PaymentJpaEntity, UUID> {

    Optional<PaymentJpaEntity> findFirstByIdempotencyKeyOrderByCreatedAtDesc(String idempotencyKey);

    /** Cùng điều kiện với partial unique index {@code uq_payment_active_per_installment}. */
    @Query("""
            select p from PaymentJpaEntity p
            where p.premiumScheduleId = :scheduleId
              and p.status in ('PENDING', 'PROCESSING', 'SUCCEEDED', 'UNKNOWN')
            """)
    Optional<PaymentJpaEntity> findActiveByPremiumScheduleId(@Param("scheduleId") UUID premiumScheduleId);
}
