package com.insurbank.policy.adapter.in.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.insurbank.policy.application.command.ReviewClaimCommand;
import com.insurbank.policy.application.command.SubmitClaimCommand;
import com.insurbank.policy.application.port.in.GetClaimOcrQuery;
import com.insurbank.policy.application.port.in.GetClaimSubmissionQuery;
import com.insurbank.policy.application.port.in.GetReviewQueueQuery;
import com.insurbank.policy.application.port.in.ReviewClaimResult;
import com.insurbank.policy.application.port.in.ReviewClaimUseCase;
import com.insurbank.policy.application.port.in.SubmitClaimResult;
import com.insurbank.policy.application.port.in.SubmitClaimUseCase;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.ClaimSubmissionStatus;
import com.insurbank.policy.domain.model.IncidentFacts;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.RequestKey;
import com.insurbank.policy.domain.model.ReviewRefusal;
import com.insurbank.policy.infrastructure.error.InvalidRequestException;
import com.insurbank.policy.infrastructure.error.Problems;
import jakarta.validation.Valid;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Hồ sơ bồi thường nộp qua web (Tuần 10, thiết kế mục 5.2): nộp ảnh, xem hồ sơ, xem OCR, người duyệt quyết định. Chỉ
 * chuyển HTTP ↔ use case; quyền theo scope nằm ở {@code SecurityConfig}.
 *
 * <ul>
 *   <li>Định dạng ảnh xác định bằng magic bytes (PNG, JPEG), không tin {@code Content-Type} của phần {@code image}.
 *   <li>{@code request_hash} của nộp = SHA-256(trường chuẩn hóa + SHA-256 ảnh): gửi lại cùng ảnh, cùng trường thì
 *       trả lại hồ sơ cũ dù thứ tự phần multipart hay cách viết số khác.
 *   <li>{@code client_id} = {@code azp} của JWT, người nộp / người duyệt = {@code sub} (như 9a).
 * </ul>
 */
@RestController
@RequestMapping("/v1/claims")
class ClaimSubmissionController {

    static final long MAX_IMAGE_BYTES = 5L * 1024 * 1024;
    private static final int MAX_INCIDENT_CHARS = 2000;
    private static final Pattern CLAIM_ID = Pattern.compile("^[A-Z0-9][A-Z0-9-]{2,39}$");
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("^[\\x21-\\x7E]{8,128}$");
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final Map<ReviewRefusal, String> REVIEW_CODES = Map.of(
            ReviewRefusal.SIU_REFERRAL, "CLAIM_SIU_REFERRAL",
            ReviewRefusal.AMOUNT_REQUIRED, "CLAIM_AMOUNT_REQUIRED",
            ReviewRefusal.AMOUNT_NOT_POSITIVE, "CLAIM_AMOUNT_NOT_POSITIVE",
            ReviewRefusal.AMOUNT_ABOVE_CAP, "CLAIM_AMOUNT_ABOVE_CAP",
            ReviewRefusal.NOT_APPROVABLE, "CLAIM_NOT_APPROVABLE");

    private final SubmitClaimUseCase submitClaim;
    private final ReviewClaimUseCase reviewClaim;
    private final GetClaimSubmissionQuery submissions;
    private final GetReviewQueueQuery reviewQueue;
    private final GetClaimOcrQuery ocr;
    private final ObjectReader incidentReader;

    ClaimSubmissionController(
            SubmitClaimUseCase submitClaim,
            ReviewClaimUseCase reviewClaim,
            GetClaimSubmissionQuery submissions,
            GetReviewQueueQuery reviewQueue,
            GetClaimOcrQuery ocr,
            ObjectMapper json) {
        this.submitClaim = submitClaim;
        this.reviewClaim = reviewClaim;
        this.submissions = submissions;
        this.reviewQueue = reviewQueue;
        this.ocr = ocr;
        this.incidentReader = json.readerFor(IncidentDto.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /** Dữ kiện sự cố xe người nhập khai; trường lạ bị từ chối. */
    record IncidentDto(
            LocalDate declaredDate,
            LocalDate photoExifDate,
            BigDecimal alcoholMgPerL,
            Boolean driverLicenceValid,
            Boolean garageIsPartner,
            Boolean preRepairSurvey) {}

    // ------------------------------------------------------------------ nộp

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<Object> submit(
            @RequestHeader(ClaimController.IDEMPOTENCY_KEY) String idempotencyKey,
            @RequestPart("image") MultipartFile image,
            @RequestParam("policyId") String policyId,
            @RequestParam("benefit") String benefit,
            @RequestParam("eventDate") String eventDate,
            @RequestParam(name = "incident", required = false) String incident,
            JwtAuthenticationToken authentication) throws IOException {
        requireIdempotencyKey(idempotencyKey);
        if (image.getSize() > MAX_IMAGE_BYTES) {
            return problem(HttpStatus.PAYLOAD_TOO_LARGE, "IMAGE_TOO_LARGE", "Ảnh quá lớn", "Ảnh tối đa 5 MB");
        }
        byte[] bytes = image.getBytes();
        if (!startsWith(bytes, PNG) && !startsWith(bytes, JPEG)) {
            return problem(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_IMAGE_TYPE", "Định dạng ảnh không hỗ trợ",
                    "Chỉ nhận ảnh PNG hoặc JPEG");
        }
        UUID policy = parse(() -> UUID.fromString(policyId), "INVALID_POLICY_ID", "policyId phải là UUID");
        Benefit benefitValue = parse(() -> Benefit.valueOf(benefit), "INVALID_BENEFIT",
                "benefit phải là INPATIENT, OUTPATIENT hoặc MOTOR");
        LocalDate event = parse(() -> LocalDate.parse(eventDate), "INVALID_EVENT_DATE", "eventDate dạng yyyy-MM-dd");
        IncidentFacts facts = incident(incident);

        Jwt jwt = authentication.getToken();
        String hash = sha256(String.join("\n",
                "POST", "/v1/claims", policy.toString(), benefitValue.name(), event.toString(), canonical(facts),
                sha256(bytes)));
        SubmitClaimCommand command = new SubmitClaimCommand(policy, benefitValue, event, facts, bytes,
                ClaimController.subject(jwt), new RequestKey(ClaimController.clientId(jwt), idempotencyKey, hash));

        return switch (submitClaim.submit(command)) {
            case SubmitClaimResult.Accepted a -> ResponseEntity.accepted()
                    .location(URI.create("/v1/claims/" + a.submission().claimId()))
                    .header(ClaimController.REPLAYED, String.valueOf(a.replayed()))
                    .body(Map.of("claimId", a.submission().claimId(), "status", a.submission().status().name()));
            case SubmitClaimResult.KeyReused k -> keyReused();
            case SubmitClaimResult.Refused r -> problem(HttpStatusCode.valueOf(r.refusal().responseStatus()),
                    r.refusal().name(), "Không nộp được hồ sơ", refusalDetail(r.refusal().name()));
            case SubmitClaimResult.ImageRejected i -> problem(HttpStatusCode.valueOf(i.status()),
                    i.code().toUpperCase(Locale.ROOT).replace('-', '_').replace('.', '_'), "Ảnh bị từ chối",
                    "AI Service không nhận ảnh này");
            case SubmitClaimResult.Unavailable u -> unavailable(u.retryAfter());
        };
    }

    // ------------------------------------------------------------------ xem

    /**
     * {@code status} bắt buộc và chỉ nhận {@code AWAITING_REVIEW}: chưa ai cần danh sách theo trạng thái khác, mà thêm giá
     * trị sau này thì không phá bên gọi cũ.
     */
    @GetMapping
    ReviewQueueResponse awaitingReview(
            @RequestParam(name = "status", required = false) String status, JwtAuthenticationToken authentication) {
        if (status == null) {
            // Spring tự báo thiếu tham số thì chỉ có mã chung BAD_REQUEST
            throw new InvalidRequestException("MISSING_REQUIRED_INPUT", "Thiếu tham số status");
        }
        if (!ClaimSubmissionStatus.AWAITING_REVIEW.name().equals(status)) {
            throw new InvalidRequestException("INVALID_STATUS", "status chỉ nhận AWAITING_REVIEW");
        }
        return ReviewQueueResponse.of(reviewQueue.awaitingReview(ClaimController.subject(authentication.getToken())));
    }

    @GetMapping("/{claimId}")
    ResponseEntity<Object> get(@PathVariable String claimId) {
        requireClaimId(claimId);
        return submissions.findByClaimId(claimId)
                .<ResponseEntity<Object>>map(v -> ResponseEntity.ok(ClaimSubmissionResponse.of(v)))
                .orElseGet(ClaimSubmissionController::notFound);
    }

    @GetMapping("/{claimId}/ocr")
    ResponseEntity<Object> ocr(@PathVariable String claimId) {
        requireClaimId(claimId);
        return switch (ocr.ocr(claimId)) {
            case GetClaimOcrQuery.Result.Found f -> ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(f.json());
            case GetClaimOcrQuery.Result.ClaimNotFound n -> notFound();
            case GetClaimOcrQuery.Result.Purged p -> problem(HttpStatus.GONE, "OCR_RESULT_PURGED",
                    "Kết quả OCR đã bị dọn", "AI Service đã xóa kết quả OCR theo thời hạn lưu; báo cáo thẩm định vẫn còn");
            case GetClaimOcrQuery.Result.Missing m -> problem(HttpStatus.GONE, "OCR_RESULT_NOT_FOUND",
                    "Không tìm thấy kết quả OCR",
                    "AI Service không có job OCR này cho tài khoản dịch vụ hiện tại của Policy; báo cáo thẩm định vẫn còn");
            case GetClaimOcrQuery.Result.Unavailable u -> unavailable(u.retryAfter());
        };
    }

    // ------------------------------------------------------------------ duyệt

    @PostMapping("/{claimId}/review")
    ResponseEntity<Object> review(
            @PathVariable String claimId,
            @RequestHeader(ClaimController.IDEMPOTENCY_KEY) String idempotencyKey,
            @Valid @RequestBody ReviewClaimRequest body,
            JwtAuthenticationToken authentication) {
        requireClaimId(claimId);
        requireIdempotencyKey(idempotencyKey);
        ReviewClaimCommand.Decision decision = ReviewClaimCommand.Decision.valueOf(body.decision());
        Money amount = body.approvedAmount() == null ? null : toMoney(body.approvedAmount());
        if (decision == ReviewClaimCommand.Decision.REJECT && amount != null) {
            throw new InvalidRequestException("INVALID_AMOUNT", "Từ chối không kèm số tiền");
        }
        String note = body.note() == null || body.note().isBlank() ? null : body.note().strip();
        Jwt jwt = authentication.getToken();
        String hash = sha256(String.join("\n",
                "POST", "/v1/claims/" + claimId + "/review", decision.name(),
                amount == null ? "-" : amount.amount().toPlainString() + " " + amount.currencyCode(),
                note == null ? "-" : note));
        ReviewClaimCommand command = new ReviewClaimCommand(claimId, decision, amount, note,
                ClaimController.subject(jwt), new RequestKey(ClaimController.clientId(jwt), idempotencyKey, hash));

        return switch (reviewClaim.review(command)) {
            case ReviewClaimResult.Decided d -> ResponseEntity.ok()
                    .header(ClaimController.REPLAYED, String.valueOf(d.replayed()))
                    // Hồ sơ đã quyết định không đổi nữa: đọc lại để trả đúng nội dung của GET, gồm cả claim trùng hóa đơn
                    .body(submissions.findByClaimId(claimId).map(ClaimSubmissionResponse::of).orElseThrow());
            case ReviewClaimResult.NotFound n -> notFound();
            case ReviewClaimResult.NotAwaitingReview n -> {
                ProblemDetail problem = Problems.of(HttpStatus.CONFLICT, "CLAIM_NOT_AWAITING_REVIEW",
                        "Hồ sơ không chờ duyệt", "Chỉ duyệt được hồ sơ AWAITING_REVIEW");
                problem.setProperty("status", n.status().name());
                yield ResponseEntity.status(HttpStatus.CONFLICT).body(problem);
            }
            case ReviewClaimResult.SelfReview s -> problem(HttpStatus.FORBIDDEN, "CLAIM_SELF_REVIEW",
                    "Không tự duyệt hồ sơ của mình", "Bạn là người nộp hồ sơ này: phải có người khác duyệt hoặc từ chối");
            case ReviewClaimResult.KeyReused k -> keyReused();
            case ReviewClaimResult.Refused r -> problem(HttpStatus.UNPROCESSABLE_ENTITY,
                    REVIEW_CODES.get(r.refusal()), "Không duyệt được hồ sơ", reviewDetail(r.refusal()));
            case ReviewClaimResult.PolicyRefused r -> problem(HttpStatusCode.valueOf(r.refusal().responseStatus()),
                    r.refusal().name(), "Không duyệt được hồ sơ", r.detail());
        };
    }

    // ------------------------------------------------------------------ hỗ trợ

    private IncidentFacts incident(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        if (raw.length() > MAX_INCIDENT_CHARS) {
            throw new InvalidRequestException("INVALID_INCIDENT", "incident quá dài");
        }
        try {
            IncidentDto dto = incidentReader.readValue(raw);
            return new IncidentFacts(dto.declaredDate(), dto.photoExifDate(), dto.alcoholMgPerL(),
                    dto.driverLicenceValid(), dto.garageIsPartner(), dto.preRepairSurvey());
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new InvalidRequestException("INVALID_INCIDENT",
                    "incident phải là JSON gồm declaredDate, photoExifDate, alcoholMgPerL (0-10), driverLicenceValid,"
                            + " garageIsPartner, preRepairSurvey");
        }
    }

    /** Dạng chuẩn để băm: {@code 0.50} và {@code 0.5} là một. */
    static String canonical(IncidentFacts i) {
        if (i == null) {
            return "-";
        }
        return String.join(",", String.valueOf(i.declaredDate()), String.valueOf(i.photoExifDate()),
                i.alcoholMgPerL() == null ? "null" : i.alcoholMgPerL().stripTrailingZeros().toPlainString(),
                String.valueOf(i.driverLicenceValid()), String.valueOf(i.garageIsPartner()),
                String.valueOf(i.preRepairSurvey()));
    }

    private static String refusalDetail(String code) {
        return switch (code) {
            case "POLICY_NOT_FOUND" -> "Không có hợp đồng này";
            case "POLICY_NOT_IN_FORCE" -> "Hợp đồng không còn hiệu lực (chỉ nhận ACTIVE, GRACE)";
            case "EVENT_IN_FUTURE" -> "Ngày sự kiện ở tương lai";
            case "EVENT_OUTSIDE_COVERAGE" -> "Ngày sự kiện ngoài thời hạn hợp đồng";
            case "BENEFIT_NOT_COVERED" -> "Quyền lợi không thuộc nghiệp vụ của sản phẩm";
            default -> "Sản phẩm chưa có bộ điều khoản để thẩm định";
        };
    }

    private static String reviewDetail(ReviewRefusal refusal) {
        return switch (refusal) {
            case SIU_REFERRAL -> "Fraud Score từ 60 chuyển SIU, không duyệt chi được";
            case AMOUNT_REQUIRED -> "AI chưa đề xuất số tiền: người duyệt phải nhập approvedAmount";
            case AMOUNT_NOT_POSITIVE -> "Số duyệt phải lớn hơn 0";
            case AMOUNT_ABOVE_CAP -> "Số duyệt vượt phần thuộc phạm vi bảo hiểm (coveredAmount) của báo cáo thẩm định";
            case NOT_APPROVABLE -> "Báo cáo thẩm định không có phần thuộc phạm vi bảo hiểm để chi";
        };
    }

    private static void requireClaimId(String claimId) {
        if (!CLAIM_ID.matcher(claimId).matches()) {
            throw new InvalidRequestException("INVALID_CLAIM_ID", "Mã claim chỉ gồm chữ hoa, số, gạch nối, 3-40 ký tự");
        }
    }

    private static void requireIdempotencyKey(String key) {
        if (!IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw new InvalidRequestException("INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key phải có 8-128 ký tự ASCII in được, không khoảng trắng");
        }
    }

    private static <T> T parse(java.util.function.Supplier<T> parser, String code, String message) {
        try {
            return parser.get();
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw new InvalidRequestException(code, message);
        }
    }

    private static Money toMoney(ApproveClaimRequest.MoneyDto dto) {
        try {
            return Money.of(new BigDecimal(dto.amount()), dto.currency());
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new InvalidRequestException("INVALID_AMOUNT", "Số tiền hoặc mã tiền tệ không hợp lệ");
        }
    }

    private static boolean startsWith(byte[] bytes, byte[] prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (bytes[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static ResponseEntity<Object> problem(HttpStatusCode status, String code, String title, String detail) {
        return ResponseEntity.status(status).body(Problems.of(status, code, title, detail));
    }

    private static ResponseEntity<Object> notFound() {
        return problem(HttpStatus.NOT_FOUND, "CLAIM_NOT_FOUND", "Không có hồ sơ", "Không có hồ sơ bồi thường này");
    }

    private static ResponseEntity<Object> keyReused() {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED", "Idempotency-Key đã dùng",
                "Idempotency-Key này đã dùng cho một request có nội dung khác");
    }

    private static ResponseEntity<Object> unavailable(Duration retryAfter) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", String.valueOf(Math.max(1, retryAfter.toSeconds())))
                .body(Problems.of(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE", "AI Service không sẵn sàng",
                        "Chưa ghi gì; gửi lại cùng Idempotency-Key sau Retry-After giây"));
    }

    private static String sha256(String text) {
        return sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM thiếu SHA-256", e);
        }
    }
}
