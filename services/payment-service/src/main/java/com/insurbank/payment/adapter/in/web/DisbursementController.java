package com.insurbank.payment.adapter.in.web;

import com.insurbank.payment.application.command.RetryDisbursementCommand;
import com.insurbank.payment.application.port.in.DisbursementView;
import com.insurbank.payment.application.port.in.GetDisbursementQuery;
import com.insurbank.payment.application.port.in.RetryDisbursementResult;
import com.insurbank.payment.application.port.in.RetryDisbursementUseCase;
import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.infrastructure.error.InvalidRequestException;
import com.insurbank.payment.infrastructure.error.Problems;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST {@code /v1/disbursements} ({@code contracts/openapi/payment.yaml}): các lần chi của một hồ sơ bồi thường và chi
 * lại lần đã thất bại, cho trang web. Scope chặn ở {@code SecurityConfig}: xem cần {@code claims:submit} hoặc
 * {@code claims:approve}, chi lại chỉ {@code claims:approve}.
 *
 * <p>Trả danh sách ({@code items}) thay vì 404 khi chưa có lệnh chi: "chưa chi" là trạng thái bình thường (chưa duyệt,
 * hoặc {@code ClaimApproved} đang trên Kafka), trang web cứ hỏi lại.
 *
 * <p>Chi lại <b>không nhận {@code Idempotency-Key}</b>, ngoại lệ có chủ ý (ADR-0023): id của lệnh thất bại trong đường dẫn
 * đã là khóa. Khóa do client tự sinh lại yếu hơn, vì hai người bấm cùng lúc sẽ có hai khóa khác nhau.
 */
@RestController
@RequestMapping("/v1/disbursements")
class DisbursementController {

    /** Cùng định dạng mã claim với Policy ({@code ClaimController}). */
    private static final Pattern CLAIM_ID = Pattern.compile("^[A-Z0-9][A-Z0-9-]{2,39}$");

    private final GetDisbursementQuery getDisbursement;
    private final RetryDisbursementUseCase retryDisbursement;

    DisbursementController(GetDisbursementQuery getDisbursement, RetryDisbursementUseCase retryDisbursement) {
        this.getDisbursement = getDisbursement;
        this.retryDisbursement = retryDisbursement;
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

    @PostMapping("/{disbursementId}/retry")
    ResponseEntity<Object> retry(@PathVariable UUID disbursementId, @AuthenticationPrincipal Jwt jwt) {
        RetryDisbursementCommand command = new RetryDisbursementCommand(disbursementId, requestedBy(jwt));
        return switch (retryDisbursement.retry(command)) {
            case RetryDisbursementResult.Processed p -> ResponseEntity.status(p.responseStatus())
                    .header(PaymentController.REPLAYED, String.valueOf(p.replayed()))
                    .body(DisbursementResponse.of(p.disbursement()));
            case RetryDisbursementResult.NotFound n -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Problems.of(HttpStatus.NOT_FOUND, "DISBURSEMENT_NOT_FOUND", "Không tìm thấy",
                            "Không có lệnh chi " + disbursementId));
            case RetryDisbursementResult.Rejected r -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Problems.of(HttpStatus.CONFLICT, r.reason().name(), "Không chi lại được", detail(r.reason())));
        };
    }

    private static String detail(RetryDisbursementResult.Reason reason) {
        return switch (reason) {
            case CLAIM_ALREADY_PAID -> "Lệnh chi này đã thành công, tiền đã vào tài khoản khách";
            case PAYOUT_IN_PROGRESS -> "Lệnh chi này chưa có kết quả cuối, tiền có thể đã đi: chờ đối soát";
        };
    }

    /**
     * Người bấm là {@code sub}, không phải {@code azp} như {@link PaymentController#clientId}: cần biết ai đã chi lại,
     * không phải qua ứng dụng nào.
     */
    private static String requestedBy(Jwt jwt) {
        String sub = jwt.getSubject();
        if (sub == null || sub.isBlank() || sub.length() > Disbursement.MAX_REQUESTED_BY_LENGTH) {
            throw new InvalidRequestException("INVALID_CLIENT", "Token không có sub hợp lệ");
        }
        return sub;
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
            UUID retryOf,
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
                    d.retryOf(),
                    d.createdAt(),
                    d.completedAt());
        }
    }
}
