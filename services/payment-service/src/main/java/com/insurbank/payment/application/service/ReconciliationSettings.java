package com.insurbank.payment.application.service;

import java.time.Duration;
import java.util.Objects;

/**
 * Tham số job đối soát (ADR-0012).
 *
 * @param minAge chỉ xét payment không đổi trạng thái ít nhất chừng này: lớn hơn hẳn thời gian một lần thu bình
 *     thường (lock 2 s + TX + ngân hàng 5 s), để không giành việc với luồng thu phí đang chạy
 * @param notFoundGrace khoảng chờ thêm sau {@code expiresAt} của lệnh trước khi coi "ngân hàng không có lệnh" là
 *     thất bại chắc chắn; bù cho lệch đồng hồ giữa Payment Service và ngân hàng
 * @param batchSize số payment mỗi trang
 * @param maxPerRun trần số payment mỗi lượt, để một lượt không chạy quá lâu khi ngân hàng chậm
 */
public record ReconciliationSettings(Duration minAge, Duration notFoundGrace, int batchSize, int maxPerRun) {

    public ReconciliationSettings {
        Objects.requireNonNull(minAge, "minAge");
        Objects.requireNonNull(notFoundGrace, "notFoundGrace");
        if (minAge.isNegative() || notFoundGrace.isNegative()) {
            throw new IllegalArgumentException("minAge và notFoundGrace không được âm");
        }
        if (batchSize <= 0 || maxPerRun <= 0) {
            throw new IllegalArgumentException("batchSize và maxPerRun phải dương");
        }
    }
}
