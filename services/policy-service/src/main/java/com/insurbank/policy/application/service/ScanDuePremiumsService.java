package com.insurbank.policy.application.service;

import com.insurbank.policy.application.port.in.ScanDuePremiumsUseCase;
import com.insurbank.policy.application.port.out.IdGenerator;
import com.insurbank.policy.application.port.out.OutboxPort;
import com.insurbank.policy.application.port.out.PremiumSchedulePersistencePort;
import com.insurbank.policy.application.port.out.PremiumSchedulePersistencePort.DueInstallment;
import com.insurbank.policy.domain.event.PremiumDue;
import com.insurbank.policy.domain.model.PremiumSchedule;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * {@code DuePremiumJob}: phát {@code PremiumDue} cho các kỳ đến hạn.
 *
 * <pre>
 * mỗi lô, MỘT transaction:
 *   SELECT kỳ đến hạn ... FOR UPDATE OF kỳ SKIP LOCKED   (claimDue)
 *   với từng kỳ: COLLECTING, collect_attempts + 1  +  INSERT outbox PremiumDue
 * COMMIT
 * </pre>
 *
 * <p>Đổi trạng thái và ghi outbox cùng commit (ADR-0005): không có kỳ {@code COLLECTING} mà thiếu sự kiện, cũng không
 * có sự kiện cho kỳ chưa đổi trạng thái. Pod chết giữa lô thì transaction rollback, khóa dòng tự nhả, lần quét sau lấy
 * lại. Không gọi hệ thống ngoài nào trong transaction (Kafka do {@code OutboxRelay} gửi sau).
 */
public class ScanDuePremiumsService implements ScanDuePremiumsUseCase {

    private static final Logger log = LoggerFactory.getLogger(ScanDuePremiumsService.class);

    private final PremiumSchedulePersistencePort schedules;
    private final OutboxPort outbox;
    private final IdGenerator ids;
    private final Clock clock;
    private final TransactionOperations tx;
    private final int batchSize;
    private final int maxBatchesPerRun;

    public ScanDuePremiumsService(
            PremiumSchedulePersistencePort schedules,
            OutboxPort outbox,
            IdGenerator ids,
            Clock clock,
            TransactionOperations tx,
            int batchSize,
            int maxBatchesPerRun) {
        this.schedules = Objects.requireNonNull(schedules);
        this.outbox = Objects.requireNonNull(outbox);
        this.ids = Objects.requireNonNull(ids);
        this.clock = Objects.requireNonNull(clock);
        this.tx = Objects.requireNonNull(tx);
        if (batchSize < 1 || maxBatchesPerRun < 1) {
            throw new IllegalArgumentException("batchSize và maxBatchesPerRun phải >= 1");
        }
        this.batchSize = batchSize;
        this.maxBatchesPerRun = maxBatchesPerRun;
    }

    @Override
    public DueScanResult publishDuePremiums() {
        int published = 0;
        int skipped = 0;
        for (int i = 0; i < maxBatchesPerRun; i++) {
            DueScanResult batch = tx.execute(status -> publishBatch());
            if (batch == null) {
                break;
            }
            published += batch.published();
            skipped += batch.skipped();
            // Lô không đầy: hết việc. Lô đầy toàn kỳ bị bỏ qua: dừng, tránh quay vòng trên cùng các dòng hỏng
            if (batch.published() + batch.skipped() < batchSize || batch.published() == 0) {
                break;
            }
        }
        return new DueScanResult(published, skipped);
    }

    private DueScanResult publishBatch() {
        Instant now = clock.instant();
        List<DueInstallment> due = schedules.claimDue(now, batchSize);
        int published = 0;
        int skipped = 0;
        for (DueInstallment item : due) {
            PremiumSchedule collecting;
            PremiumDue event;
            try {
                collecting = item.schedule().startCollection(now);
                event = PremiumDue.of(ids.newId(), now, collecting, item.policy());
            } catch (RuntimeException e) {
                // Lỗi quy tắc domain xảy ra TRƯỚC mọi câu ghi của kỳ này: bỏ qua riêng kỳ đó, không làm hỏng cả lô
                log.error("Bỏ qua kỳ {} khi phát PremiumDue: {}", item.schedule().id(), e.getMessage());
                skipped++;
                continue;
            }
            schedules.update(collecting);
            outbox.append(event);
            published++;
            log.info("Kỳ {} (hợp đồng {}, kỳ số {}) → COLLECTING, lần thu {}, PremiumDue {}",
                    collecting.id(), collecting.policyId(), collecting.installmentNo(),
                    collecting.collectAttempts(), event.eventId());
        }
        return new DueScanResult(published, skipped);
    }
}
