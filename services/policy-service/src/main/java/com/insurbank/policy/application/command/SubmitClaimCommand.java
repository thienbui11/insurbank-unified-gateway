package com.insurbank.policy.application.command;

import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.IncidentFacts;
import com.insurbank.policy.domain.model.RequestKey;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * Nộp hồ sơ bồi thường kèm ảnh chứng từ ({@code POST /v1/claims}).
 *
 * @param image ảnh PNG/JPEG đã kiểm kích thước và định dạng ở controller
 * @param incident {@code null} nếu người nhập không khai dữ kiện sự cố
 * @param submittedBy {@code sub} của người nhập
 */
public record SubmitClaimCommand(
        UUID policyId,
        Benefit benefit,
        LocalDate eventDate,
        IncidentFacts incident,
        byte[] image,
        String submittedBy,
        RequestKey requestKey) {

    public SubmitClaimCommand {
        Objects.requireNonNull(policyId, "policyId");
        Objects.requireNonNull(benefit, "benefit");
        Objects.requireNonNull(eventDate, "eventDate");
        Objects.requireNonNull(image, "image");
        Objects.requireNonNull(requestKey, "requestKey");
        if (image.length == 0) {
            throw new IllegalArgumentException("Ảnh rỗng");
        }
        if (submittedBy == null || submittedBy.isBlank() || submittedBy.length() > 64) {
            throw new IllegalArgumentException("submittedBy phải có 1-64 ký tự");
        }
    }
}
