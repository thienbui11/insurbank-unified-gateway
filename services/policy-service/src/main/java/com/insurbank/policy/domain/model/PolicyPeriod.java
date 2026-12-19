package com.insurbank.policy.domain.model;

import java.time.LocalDate;
import java.util.Objects;

/** Khoảng ngày nghiệp vụ nửa mở {@code [start, end)}, dùng cho năm hợp đồng của hạn mức bồi thường. */
public record PolicyPeriod(LocalDate start, LocalDate end) {

    public PolicyPeriod {
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(end, "end");
        if (!end.isAfter(start)) {
            throw new IllegalArgumentException("Khoảng ngày rỗng: " + start + " .. " + end);
        }
    }

    public boolean contains(LocalDate date) {
        return !date.isBefore(start) && date.isBefore(end);
    }
}
