package com.insurbank.policy.application.port.in;

/** Vì sao không nhận hồ sơ (chưa gọi AI, chưa ghi gì), kèm mã HTTP. */
public enum SubmitRefusal {
    POLICY_NOT_FOUND(404),
    POLICY_NOT_IN_FORCE(422),
    EVENT_IN_FUTURE(422),
    EVENT_OUTSIDE_COVERAGE(422),
    BENEFIT_NOT_COVERED(422),
    PRODUCT_RULES_UNKNOWN(422);

    private final int responseStatus;

    SubmitRefusal(int responseStatus) {
        this.responseStatus = responseStatus;
    }

    public int responseStatus() {
        return responseStatus;
    }
}
