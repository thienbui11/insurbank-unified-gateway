package com.insurbank.policy.application.port.out;

import com.insurbank.policy.domain.model.Policy;
import com.insurbank.policy.domain.model.PremiumSchedule;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PremiumSchedulePersistencePort {

    /**
     * Lấy và khóa tối đa {@code limit} kỳ đến hạn ({@link PremiumSchedule#isDue}) của hợp đồng còn thu phí, kèm hợp
     * đồng của từng kỳ. Kỳ đang bị transaction khác khóa thì bị bỏ qua (SKIP LOCKED): nhiều pod chạy job cùng lúc
     * chia nhau việc, không pod nào lấy trùng kỳ của pod khác.
     */
    List<DueInstallment> claimDue(Instant now, int limit);

    Optional<PremiumSchedule> findById(UUID scheduleId);

    /** Các kỳ đang nợ ({@link PremiumSchedule#isInArrears}) của một hợp đồng, kỳ đến hạn sớm nhất trước. */
    List<PremiumSchedule> findInArrears(UUID policyId);

    /**
     * Lưu trạng thái mới của kỳ (optimistic lock theo {@code version}).
     *
     * @return kỳ sau khi lưu (version mới)
     */
    PremiumSchedule update(PremiumSchedule schedule);

    /** Một kỳ đến hạn và hợp đồng của nó, đọc trong cùng câu truy vấn khóa. */
    record DueInstallment(PremiumSchedule schedule, Policy policy) {}
}
