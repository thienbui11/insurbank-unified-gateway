package com.insurbank.policy.adapter.out.persistence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface PremiumScheduleJpaRepository extends JpaRepository<PremiumScheduleJpaEntity, UUID> {

    /**
     * Hàng đợi của {@code DuePremiumJob} (V2, {@code ix_schedule_collectable}).
     *
     * <ul>
     *   <li>{@code FOR UPDATE OF s SKIP LOCKED}: mỗi pod lấy các kỳ khác nhau, không pod nào đợi pod nào.
     *   <li>{@code FOR SHARE OF p SKIP LOCKED}: giữ hợp đồng không đổi trạng thái tới khi lô commit, nên không phát
     *       {@code PremiumDue} cho hợp đồng vừa bị {@code LAPSED} ở transaction khác. Hợp đồng đang bị khóa ghi (consumer
     *       hay job mất hiệu lực đang xử lý) thì bỏ qua kỳ đó ở lượt này, lượt sau lấy lại. Không bao giờ chờ khóa nên
     *       không deadlock với consumer (khóa hợp đồng trước, kỳ phí sau).
     * </ul>
     */
    @Query(
            value = """
                    SELECT s.* FROM policy.premium_schedule s
                    JOIN policy.policy p ON p.id = s.policy_id
                    WHERE s.status IN ('SCHEDULED', 'OVERDUE')
                      AND s.next_attempt_at <= :now
                      AND p.status IN ('ACTIVE', 'GRACE')
                    ORDER BY s.next_attempt_at
                    LIMIT :limit
                    FOR UPDATE OF s SKIP LOCKED
                    FOR SHARE OF p SKIP LOCKED
                    """,
            nativeQuery = true)
    List<PremiumScheduleJpaEntity> claimDue(@Param("now") Instant now, @Param("limit") int limit);

    /** Kỳ nợ của một hợp đồng; cùng điều kiện với {@code PremiumSchedule.isInArrears()}. */
    @Query("""
            select s from PremiumScheduleJpaEntity s
            where s.policyId = :policyId
              and (s.status = 'OVERDUE' or (s.status = 'COLLECTING' and s.collectAttempts > 1))
            order by s.dueDate, s.installmentNo
            """)
    List<PremiumScheduleJpaEntity> findInArrears(@Param("policyId") UUID policyId);
}
