package com.insurbank.payment.adapter.in.web;

import com.insurbank.payment.application.command.CreateManualPaymentCommand;
import com.insurbank.payment.application.port.in.CreateManualPaymentUseCase;
import com.insurbank.payment.application.port.in.GetPaymentQuery;
import com.insurbank.payment.application.port.in.ManualPaymentResult;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.infrastructure.error.InvalidRequestException;
import com.insurbank.payment.infrastructure.error.Problems;
import jakarta.validation.Valid;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST {@code /v1/payments} ({@code contracts/openapi/payment.yaml}). Chỉ chuyển HTTP ↔ use case, không logic nghiệp vụ.
 *
 * <ul>
 *   <li>{@code client_id} lấy từ JWT ({@code azp}, không có thì {@code sub}), KHÔNG từ header: client không thể dùng
 *       khóa idempotency của client khác.
 *   <li>{@code request_hash} = SHA-256(method + path + body chuẩn hóa từ DTO đã parse): {@code "1250000"} và
 *       {@code "1250000.00"}, khác thứ tự field hay khoảng trắng vẫn ra cùng hash.
 *   <li>Response trả lại từ idempotency có header {@code Idempotent-Replayed: true}.
 * </ul>
 */
@RestController
@RequestMapping("/v1/payments")
class PaymentController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String REPLAYED = "Idempotent-Replayed";
    private static final String PATH = "/v1/payments";

    private final CreateManualPaymentUseCase createPayment;
    private final GetPaymentQuery getPayment;

    PaymentController(CreateManualPaymentUseCase createPayment, GetPaymentQuery getPayment) {
        this.createPayment = createPayment;
        this.getPayment = getPayment;
    }

    @PostMapping
    ResponseEntity<Object> create(
            @RequestHeader(IDEMPOTENCY_KEY) String idempotencyKey,
            @Valid @RequestBody CreatePaymentRequest body,
            @AuthenticationPrincipal Jwt jwt) {
        if (idempotencyKey.length() < 8 || idempotencyKey.length() > 128) {
            throw new InvalidRequestException("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key phải có 8-128 ký tự");
        }
        Money amount = toMoney(body.amount());
        CreateManualPaymentCommand command = new CreateManualPaymentCommand(
                clientId(jwt), idempotencyKey, requestHash(body.premiumScheduleId(), amount), body.premiumScheduleId(),
                amount);

        return switch (createPayment.create(command)) {
            case ManualPaymentResult.Completed c -> ResponseEntity.status(c.responseStatus())
                    .location(URI.create(PATH + "/" + c.payment().id()))
                    .header(REPLAYED, String.valueOf(c.replayed()))
                    .body(PaymentResponse.of(c.payment()));
            case ManualPaymentResult.Rejected r -> ResponseEntity.status(r.rejection().responseStatus())
                    .header(REPLAYED, String.valueOf(r.replayed()))
                    .body(Problems.of(HttpStatusCode.valueOf(r.rejection().responseStatus()), r.rejection().name(),
                            "Không thu được kỳ phí", r.detail()));
            case ManualPaymentResult.Busy b -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .header("Retry-After", String.valueOf(Math.max(1, (b.retryAfter().toMillis() + 999) / 1000)))
                    .body(Problems.of(HttpStatus.CONFLICT, "REQUEST_IN_PROGRESS", "Đang xử lý",
                            "Request cùng Idempotency-Key hoặc lệnh tiền khác của hợp đồng đang chạy, thử lại sau"));
            case ManualPaymentResult.KeyReused k -> ResponseEntity.unprocessableEntity()
                    .body(Problems.of(HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED",
                            "Idempotency-Key đã dùng", "Idempotency-Key này đã dùng cho một request có nội dung khác"));
        };
    }

    @GetMapping("/{paymentId}")
    ResponseEntity<Object> get(@PathVariable UUID paymentId) {
        return getPayment
                .findById(paymentId)
                .<ResponseEntity<Object>>map(p -> ResponseEntity.ok(PaymentResponse.of(p)))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(Problems.of(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "Không tìm thấy",
                                "Không có payment " + paymentId)));
    }

    /** {@code azp} là client OAuth2 đã xin token (đúng nghĩa "client"); {@code sub} cho token không có azp. */
    static String clientId(Jwt jwt) {
        String azp = jwt.getClaimAsString("azp");
        String id = azp != null && !azp.isBlank() ? azp : jwt.getSubject();
        if (id == null || id.isBlank() || id.length() > 64) {
            throw new InvalidRequestException("INVALID_CLIENT", "Token không có azp/sub hợp lệ");
        }
        return id;
    }

    static String requestHash(UUID premiumScheduleId, Money amount) {
        String canonical = "POST\n" + PATH + "\n" + premiumScheduleId + "\n" + amount.amount().toPlainString() + "\n"
                + amount.currencyCode();
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM thiếu SHA-256", e);
        }
    }

    private static Money toMoney(CreatePaymentRequest.MoneyDto dto) {
        try {
            return Money.of(new BigDecimal(dto.amount()), dto.currency());
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new InvalidRequestException("INVALID_AMOUNT", "Số tiền hoặc mã tiền tệ không hợp lệ");
        }
    }
}
