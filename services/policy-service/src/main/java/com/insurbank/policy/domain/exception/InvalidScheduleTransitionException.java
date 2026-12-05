package com.insurbank.policy.domain.exception;

import java.util.UUID;

/** Thao tác không hợp lệ với trạng thái hiện tại của kỳ phí (VD bắt đầu thu một kỳ chưa đến hạn). */
public class InvalidScheduleTransitionException extends RuntimeException {

    public InvalidScheduleTransitionException(UUID scheduleId, String message) {
        super("Kỳ phí " + scheduleId + ": " + message);
    }
}
