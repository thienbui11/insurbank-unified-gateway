package com.insurbank.policy.domain.model;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Dữ kiện sự cố người nhập khai cùng hồ sơ (chủ yếu cho xe), chuyển nguyên cho AI ở {@code incident} của yêu cầu thẩm
 * định. Mọi trường có thể {@code null} = không biết. Không có PII.
 *
 * @param alcoholMgPerL nồng độ cồn trong khí thở (mg/lít), 0-10 như schema của AI
 */
public record IncidentFacts(
        LocalDate declaredDate,
        LocalDate photoExifDate,
        BigDecimal alcoholMgPerL,
        Boolean driverLicenceValid,
        Boolean garageIsPartner,
        Boolean preRepairSurvey) {

    private static final BigDecimal MAX_ALCOHOL = BigDecimal.TEN;

    public IncidentFacts {
        if (alcoholMgPerL != null && (alcoholMgPerL.signum() < 0 || alcoholMgPerL.compareTo(MAX_ALCOHOL) > 0)) {
            throw new IllegalArgumentException("alcoholMgPerL phải trong 0-10");
        }
    }
}
