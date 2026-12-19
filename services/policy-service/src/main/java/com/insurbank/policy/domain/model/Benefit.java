package com.insurbank.policy.domain.model;

/**
 * Quyền lợi bồi thường ({@code claim.benefit}, CHECK ở V5). Mỗi quyền lợi thuộc một nghiệp vụ: claim nội trú trên hợp
 * đồng xe là dữ liệu sai, bị từ chối trước khi chạm tới hạn mức.
 */
public enum Benefit {
    INPATIENT(LineOfBusiness.HEALTH),
    OUTPATIENT(LineOfBusiness.HEALTH),
    MOTOR(LineOfBusiness.MOTOR);

    private final LineOfBusiness lineOfBusiness;

    Benefit(LineOfBusiness lineOfBusiness) {
        this.lineOfBusiness = lineOfBusiness;
    }

    public LineOfBusiness lineOfBusiness() {
        return lineOfBusiness;
    }
}
