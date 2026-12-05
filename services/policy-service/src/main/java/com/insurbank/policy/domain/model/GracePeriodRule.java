package com.insurbank.policy.domain.model;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Objects;
import java.util.Optional;

/**
 * Quy tắc thu lại và ân hạn (ADR-0014).
 *
 * <ul>
 *   <li><b>Ân hạn</b> tính theo kỳ nợ cũ nhất: hợp đồng mất hiệu lực khi ngày nghiệp vụ hôm nay đã qua
 *       {@code dueDate + gracePeriodDays} của kỳ đó.
 *   <li><b>Thu lại tự động</b> sau {@code retryInterval}, chỉ khi ngân hàng báo lỗi có thể thử lại, chưa vượt
 *       {@code maxCollectAttempts} lần, và lần thu lại vẫn nằm trong ân hạn của chính kỳ đó. Ngoài các điều kiện này
 *       kỳ vẫn {@code OVERDUE} nhưng chỉ thu được qua kênh thủ công.
 * </ul>
 *
 * <p>Ngày nghiệp vụ tính theo múi giờ {@code businessZone} (Asia/Ho_Chi_Minh), không theo UTC: 00:30 giờ Việt Nam
 * vẫn là "hôm qua" theo UTC.
 */
public record GracePeriodRule(Duration retryInterval, int maxCollectAttempts, ZoneId businessZone) {

    public GracePeriodRule {
        Objects.requireNonNull(retryInterval, "retryInterval");
        Objects.requireNonNull(businessZone, "businessZone");
        if (retryInterval.isNegative() || retryInterval.isZero()) {
            throw new IllegalArgumentException("retryInterval phải dương: " + retryInterval);
        }
        if (maxCollectAttempts < 1) {
            throw new IllegalArgumentException("maxCollectAttempts phải >= 1: " + maxCollectAttempts);
        }
    }

    public LocalDate businessDate(Instant at) {
        return LocalDate.ofInstant(at, businessZone);
    }

    /** Ngày cuối cùng còn được ân hạn của một kỳ: qua hết ngày này mà chưa trả thì hợp đồng mất hiệu lực. */
    public static LocalDate lastGraceDay(LocalDate dueDate, int gracePeriodDays) {
        return dueDate.plusDays(gracePeriodDays);
    }

    /** {@code true} nếu kỳ nợ cũ nhất đã quá ân hạn tại thời điểm {@code now}. */
    public boolean graceExpired(LocalDate oldestUnpaidDueDate, int gracePeriodDays, Instant now) {
        return businessDate(now).isAfter(lastGraceDay(oldestUnpaidDueDate, gracePeriodDays));
    }

    /**
     * Lúc thu lại kỳ vừa thất bại, hoặc rỗng nếu không tự thu lại nữa.
     *
     * @param failed kỳ đang {@code COLLECTING} (số lần thu đã gồm lần vừa thất bại)
     */
    public Optional<Instant> nextAttemptAfterFailure(
            PremiumSchedule failed, boolean retryable, int gracePeriodDays, Instant now) {
        if (!retryable || failed.collectAttempts() >= maxCollectAttempts) {
            return Optional.empty();
        }
        Instant next = now.plus(retryInterval);
        if (businessDate(next).isAfter(lastGraceDay(failed.dueDate(), gracePeriodDays))) {
            return Optional.empty();
        }
        return Optional.of(next);
    }
}
