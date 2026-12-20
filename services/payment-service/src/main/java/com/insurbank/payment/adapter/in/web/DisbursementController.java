package com.insurbank.payment.adapter.in.web;

import com.insurbank.payment.application.port.in.DisbursementView;
import com.insurbank.payment.application.port.in.GetDisbursementQuery;
import com.insurbank.payment.infrastructure.error.InvalidRequestException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST {@code /v1/disbursements} ({@code contracts/openapi/payment.yaml}): trạng thái chi theo hồ sơ bồi thường, cho
 * trang web. Scope {@code claims:submit} hoặc {@code claims:approve}, chặn ở {@code SecurityConfig}.
 *
 * <p>Trả danh sách ({@code items}) thay vì 404 khi chưa có lệnh chi: "chưa chi" là trạng thái bình thường (chưa duyệt,
 * hoặc {@code ClaimApproved} đang trên Kafka), trang web cứ hỏi lại. Mỗi claim có tối đa một lệnh chi.
 */
@RestController
@RequestMapping("/v1/disbursements")
class DisbursementController {

    /** Cùng định dạng mã claim với Policy ({@code ClaimController}). */
    private static final Pattern CLAIM_ID = Pattern.compile("^[A-Z0-9][A-Z0-9-]{2,39}$");

    private final GetDisbursementQuery getDisbursement;

    DisbursementController(GetDisbursementQuery getDisbursement) {
        this.getDisbursement = getDisbursement;
    }

    @GetMapping
    DisbursementList list(@RequestParam String claimId) {
        if (!CLAIM_ID.matcher(claimId).matches()) {
            throw new InvalidRequestException("INVALID_CLAIM_ID", "Mã claim chỉ gồm chữ hoa, số, gạch nối, 3-40 ký tự");
        }
        return new DisbursementList(getDisbursement.findByClaimId(claimId).stream()
                .map(DisbursementResponse::of)
                .toList());
    }

    record DisbursementList(List<DisbursementResponse> items) {}

    /** Schema {@code Disbursement}. Tiền là chuỗi {@code "21838000.00"} như {@link PaymentResponse}. */
    record DisbursementResponse(
            UUID id,
            String claimId,
            UUID policyId,
            String status,
            PaymentResponse.Amount amount,
            String bankReference,
            String failureCode,
            Instant createdAt,
            Instant completedAt) {

        static DisbursementResponse of(DisbursementView d) {
            return new DisbursementResponse(
                    d.id(),
                    d.claimId(),
                    d.policyId(),
                    d.status().name(),
                    new PaymentResponse.Amount(d.amount().amount().toPlainString(), d.amount().currencyCode()),
                    d.bankReference(),
                    d.failureCode(),
                    d.createdAt(),
                    d.completedAt());
        }
    }
}
