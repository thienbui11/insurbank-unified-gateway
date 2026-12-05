package com.insurbank.policy.adapter.out.persistence;

import com.insurbank.policy.application.port.out.PremiumSchedulePersistencePort;
import com.insurbank.policy.domain.model.Policy;
import com.insurbank.policy.domain.model.PremiumSchedule;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Component;

@Component
class PremiumSchedulePersistenceAdapter implements PremiumSchedulePersistencePort {

    private final PremiumScheduleJpaRepository schedules;
    private final PolicyJpaRepository policies;

    PremiumSchedulePersistenceAdapter(PremiumScheduleJpaRepository schedules, PolicyJpaRepository policies) {
        this.schedules = schedules;
        this.policies = policies;
    }

    @Override
    public List<DueInstallment> claimDue(Instant now, int limit) {
        List<PremiumScheduleJpaEntity> claimed = schedules.claimDue(now, limit);
        if (claimed.isEmpty()) {
            return List.of();
        }
        // Hợp đồng đã bị câu claimDue khóa FOR SHARE trong transaction này: đọc lại không thể thấy trạng thái khác
        Map<UUID, Policy> byId = policies
                .findAllById(claimed.stream().map(PremiumScheduleJpaEntity::getPolicyId).distinct().toList())
                .stream()
                .map(PolicyPersistenceMapper::toDomain)
                .collect(Collectors.toMap(Policy::id, Function.identity()));
        return claimed.stream()
                .map(e -> new DueInstallment(PolicyPersistenceMapper.toDomain(e), byId.get(e.getPolicyId())))
                .toList();
    }

    @Override
    public Optional<PremiumSchedule> findById(UUID scheduleId) {
        return schedules.findById(scheduleId).map(PolicyPersistenceMapper::toDomain);
    }

    @Override
    public List<PremiumSchedule> findInArrears(UUID policyId) {
        return schedules.findInArrears(policyId).stream().map(PolicyPersistenceMapper::toDomain).toList();
    }

    @Override
    public PremiumSchedule update(PremiumSchedule schedule) {
        PremiumScheduleJpaEntity entity = schedules
                .findById(schedule.id())
                .orElseThrow(() -> new IllegalStateException("Không tìm thấy kỳ phí " + schedule.id()));
        if (!Objects.equals(entity.getVersion(), schedule.version())) {
            throw new ObjectOptimisticLockingFailureException(PremiumScheduleJpaEntity.class, schedule.id());
        }
        PolicyPersistenceMapper.copyMutableState(schedule, entity);
        // @Version bảo vệ khoảng giữa SELECT và UPDATE: UPDATE ... WHERE id = ? AND version = ?
        return PolicyPersistenceMapper.toDomain(schedules.saveAndFlush(entity));
    }
}
