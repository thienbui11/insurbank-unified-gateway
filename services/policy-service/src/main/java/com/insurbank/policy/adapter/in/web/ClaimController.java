package com.insurbank.policy.adapter.in.web;

import com.insurbank.policy.application.command.ApproveClaimCommand;
import com.insurbank.policy.application.port.in.ApproveClaimResult;
import com.insurbank.policy.application.port.in.ApproveClaimUseCase;
import com.insurbank.policy.domain.model.ApprovalChannel;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.ClaimDecision;
import com.insurbank.policy.domain.model.InvoiceFingerprint;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.RequestKey;
import com.insurbank.policy.infrastructure.error.InvalidRequestException;
import com.insurbank.policy.infrastructure.error.Problems;
import jakarta.validation.Valid;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST {@code /v1/claims} ({@code contracts/openapi/policy.yaml}). Chỉ chuyển HTTP ↔ use case, không logic nghiệp vụ.
 *
 * <ul>
 *   <li>Kênh duyệt lấy từ scope của JWT: {@code claims:approve} (người duyệt) hoặc {@code claims:approve:auto} (tài
 *       khoản dịch vụ). Có cả hai thì tính là người duyệt. {@code SecurityConfig} đã chặn token không có scope nào.
 *   <li>{@code client_id} = {@code azp} (không có thì {@code sub}), KHÔNG từ header: client không dùng được khóa
 *       idempotency của client khác. Người duyệt ghi vào claim là {@code sub}.
 *   <li>{@code request_hash} = SHA-256(method + path + body chuẩn hóa từ DTO đã parse): {@code "8000000"} và
 *       {@code "8000000.00"}, khác thứ tự field hay khoảng trắng vẫn ra cùng hash.
 *   <li>Kết quả trả lại từ lần gửi trước có header {@code Idempotent-Replayed: true}.
 * </ul>
 */
@RestController
@RequestMapping("/v1/claims")
class ClaimController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String REPLAYED = "Idempotent-Replayed";
    static final String SCOPE_APPROVE = "SCOPE_claims:approve";
    static final String SCOPE_APPROVE_AUTO = "SCOPE_claims:approve:auto";

    private static final Pattern CLAIM_ID = Pattern.compile("^[A-Z0-9][A-Z0-9-]{2,39}$");
    private static final Set<String> APPROVABLE = Set.of("APPROVE", "PARTIAL");

    private final ApproveClaimUseCase approveClaim;

    ClaimController(ApproveClaimUseCase approveClaim) {
        this.approveClaim = approveClaim;
    }

    @PostMapping("/{claimId}/approval")
    ResponseEntity<Object> approve(
            @PathVariable String claimId,
            @RequestHeader(IDEMPOTENCY_KEY) String idempotencyKey,
            @Valid @RequestBody ApproveClaimRequest body,
            JwtAuthenticationToken authentication) {
        if (!CLAIM_ID.matcher(claimId).matches()) {
            throw new InvalidRequestException("INVALID_CLAIM_ID", "Mã claim chỉ gồm chữ hoa, số, gạch nối, 3-40 ký tự");
        }
        if (idempotencyKey.length() < 8 || idempotencyKey.length() > 128) {
            throw new InvalidRequestException("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key phải có 8-128 ký tự");
        }
        if (!APPROVABLE.contains(body.aiDecision())) {
            return ResponseEntity.unprocessableEntity()
                    .body(Problems.of(HttpStatus.UNPROCESSABLE_ENTITY, "AI_DECISION_NOT_APPROVABLE",
                            "Đề xuất không thuộc đường duyệt chi",
                            "Chỉ duyệt chi đề xuất APPROVE hoặc PARTIAL; hồ sơ khác đi luồng người duyệt hoặc SIU"));
        }
        Money claimed = toMoney(body.claimedAmount());
        Money proposed = toMoney(body.proposedAmount());
        if (!claimed.sameCurrencyAs(proposed) || !proposed.isPositive() || proposed.isGreaterThan(claimed)) {
            throw new InvalidRequestException("INVALID_AMOUNT",
                    "Số đề xuất phải dương, cùng đơn vị tiền và không vượt số yêu cầu");
        }
        InvoiceFingerprint invoice = InvoiceFingerprint.of(
                        body.invoice().sellerTaxCode(), body.invoice().symbol(), body.invoice().number())
                .orElseThrow(() -> new InvalidRequestException("INVALID_INVOICE",
                        "Mã số thuế, ký hiệu và số hóa đơn phải có ít nhất một chữ hoặc số"));
        Jwt jwt = authentication.getToken();
        ApproveClaimCommand command = new ApproveClaimCommand(
                claimId,
                body.policyId(),
                Benefit.valueOf(body.benefit()),
                body.eventDate(),
                claimed,
                proposed,
                ClaimDecision.valueOf(body.aiDecision()),
                body.citedClauses(),
                body.fraudScore(),
                body.assessmentId(),
                invoice,
                channel(authentication),
                subject(jwt),
                new RequestKey(clientId(jwt), idempotencyKey, requestHash(claimId, body, claimed, proposed, invoice)));

        return switch (approveClaim.approve(command)) {
            case ApproveClaimResult.Decided d -> ResponseEntity.status(HttpStatus.CREATED)
                    .header(REPLAYED, String.valueOf(d.replayed()))
                    .body(ClaimDecisionResponse.of(d.claim()));
            case ApproveClaimResult.AlreadyDecided a -> {
                ProblemDetail problem = Problems.of(HttpStatus.CONFLICT, "CLAIM_ALREADY_DECIDED",
                        "Claim đã được quyết định", "Claim này đã được quyết định bởi một request khác");
                problem.setProperty("decision", ClaimDecisionResponse.of(a.claim()));
                yield ResponseEntity.status(HttpStatus.CONFLICT).body(problem);
            }
            case ApproveClaimResult.KeyReused k -> ResponseEntity.unprocessableEntity()
                    .body(Problems.of(HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED",
                            "Idempotency-Key đã dùng", "Idempotency-Key này đã dùng cho một request có nội dung khác"));
            case ApproveClaimResult.Refused r -> ResponseEntity.status(r.refusal().responseStatus())
                    .body(Problems.of(HttpStatusCode.valueOf(r.refusal().responseStatus()), r.refusal().name(),
                            "Không duyệt được claim", r.detail()));
        };
    }

    /** Có scope người duyệt thì tính là người duyệt: quyền rộng hơn, và ghi đúng người chịu trách nhiệm. */
    static ApprovalChannel channel(JwtAuthenticationToken authentication) {
        Set<String> authorities = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.toSet());
        if (authorities.contains(SCOPE_APPROVE)) {
            return ApprovalChannel.MANUAL;
        }
        if (authorities.contains(SCOPE_APPROVE_AUTO)) {
            return ApprovalChannel.AUTO;
        }
        // SecurityConfig đã chặn trước; tới đây là cấu hình bảo mật bị sửa sai
        throw new IllegalStateException("Token không có scope duyệt claim");
    }

    /** {@code azp} là client OAuth2 đã xin token (đúng nghĩa "client"); {@code sub} cho token không có azp. */
    static String clientId(Jwt jwt) {
        String azp = jwt.getClaimAsString("azp");
        return requireId(azp != null && !azp.isBlank() ? azp : jwt.getSubject(), "INVALID_CLIENT");
    }

    static String subject(Jwt jwt) {
        return requireId(jwt.getSubject(), "INVALID_SUBJECT");
    }

    private static String requireId(String id, String code) {
        if (id == null || id.isBlank() || id.length() > 64) {
            throw new InvalidRequestException(code, "Token không có azp/sub hợp lệ");
        }
        return id;
    }

    static String requestHash(
            String claimId, ApproveClaimRequest body, Money claimed, Money proposed, InvoiceFingerprint invoice) {
        String canonical = String.join("\n",
                "POST",
                "/v1/claims/" + claimId + "/approval",
                body.policyId().toString(),
                body.benefit(),
                body.eventDate().toString(),
                claimed.amount().toPlainString(),
                proposed.amount().toPlainString(),
                claimed.currencyCode(),
                body.aiDecision(),
                String.join(",", body.citedClauses()),
                body.fraudScore().toString(),
                String.valueOf(body.assessmentId()),
                invoice.value());
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM thiếu SHA-256", e);
        }
    }

    private static Money toMoney(ApproveClaimRequest.MoneyDto dto) {
        try {
            return Money.of(new BigDecimal(dto.amount()), dto.currency());
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new InvalidRequestException("INVALID_AMOUNT", "Số tiền hoặc mã tiền tệ không hợp lệ");
        }
    }
}
