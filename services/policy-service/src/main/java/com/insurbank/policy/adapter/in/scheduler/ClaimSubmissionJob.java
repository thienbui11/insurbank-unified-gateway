package com.insurbank.policy.adapter.in.scheduler;

import com.insurbank.policy.application.port.in.ProcessClaimSubmissionsUseCase;
import com.insurbank.policy.application.port.in.ProcessClaimSubmissionsUseCase.Outcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Đẩy hồ sơ nộp qua web qua OCR → thẩm định → quyết định (thiết kế Tuần 10, mục 5.3), chạy trên mọi pod. Không cần
 * khóa phân tán: mỗi hồ sơ được nhận bằng {@code FOR UPDATE SKIP LOCKED} + hạn giữ, pod chết thì hết hạn giữ và pod
 * khác nhận lại.
 *
 * <p>Mỗi lượt xử lý tối đa {@code max-per-run} hồ sơ liên tiếp rồi nhường. Một hồ sơ có thể chờ AI tới 2 phút; job này
 * không chặn {@code DuePremiumJob} hay {@code OutboxRelay} vì mỗi job có luồng riêng ({@code PolicyConfig.taskScheduler},
 * kiểm bằng {@code SlowJobIsolationIT}).
 */
@Component
@ConditionalOnProperty(prefix = "insurbank.claim-submission", name = "enabled", havingValue = "true", matchIfMissing = true)
class ClaimSubmissionJob {

    private static final Logger log = LoggerFactory.getLogger(ClaimSubmissionJob.class);

    private final ProcessClaimSubmissionsUseCase useCase;
    private final Map<Outcome, Counter> processed = new EnumMap<>(Outcome.class);
    private final int maxPerRun;

    ClaimSubmissionJob(
            ProcessClaimSubmissionsUseCase useCase,
            MeterRegistry meters,
            @Value("${insurbank.claim-submission.max-per-run:20}") int maxPerRun) {
        this.useCase = useCase;
        this.maxPerRun = maxPerRun;
        // Tạo sẵn mọi kết quả: chuỗi xuất hiện muộn thì increase() bỏ sót lần tăng đầu tiên của nó
        for (Outcome outcome : Outcome.values()) {
            processed.put(outcome, meters.counter("policy.claim_submission.processed", "outcome", outcome.name()));
        }
    }

    @Scheduled(
            fixedDelayString = "${insurbank.claim-submission.poll-interval-ms:1000}",
            initialDelayString = "${insurbank.claim-submission.initial-delay-ms:5000}")
    void run() {
        try {
            for (int i = 0; i < maxPerRun; i++) {
                Optional<Outcome> outcome = useCase.processNext();
                if (outcome.isEmpty()) {
                    return;
                }
                // FAILED_SYSTEM làm bật cảnh báo ClaimSubmissionFailed: đổi tên giá trị thì sửa rule cùng PR
                processed.get(outcome.get()).increment();
            }
        } catch (RuntimeException e) {
            // Hồ sơ đang xử lý giữ nguyên (transaction đã rollback); hết hạn giữ thì lượt sau nhận lại
            log.warn("ClaimSubmissionJob lỗi, thử lại ở lượt sau: {}", e.toString());
        }
    }
}
