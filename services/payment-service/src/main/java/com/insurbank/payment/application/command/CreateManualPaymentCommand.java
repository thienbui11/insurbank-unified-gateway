package com.insurbank.payment.application.command;

import com.insurbank.payment.domain.model.Money;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Yêu cầu thu một kỳ phí qua API (ADR-0013).
 *
 * @param clientId client gọi API, lấy từ JWT ({@code azp}/{@code sub}), KHÔNG từ header client tự gửi
 * @param idempotencyKey header {@code Idempotency-Key}
 * @param requestHash SHA-256 hex của method + path + body chuẩn hóa, do adapter web tính (ADR-0006)
 * @param amount số tiền client thấy; chỉ dùng để đối chiếu với phí của kỳ, không bao giờ dùng để trừ tiền
 */
public record CreateManualPaymentCommand(
        String clientId, String idempotencyKey, String requestHash, UUID premiumScheduleId, Money amount) {

    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");

    public CreateManualPaymentCommand {
        if (clientId == null || clientId.isBlank() || clientId.length() > 64) {
            throw new IllegalArgumentException("clientId phải có 1-64 ký tự");
        }
        if (idempotencyKey == null || idempotencyKey.length() < 8 || idempotencyKey.length() > 128) {
            throw new IllegalArgumentException("Idempotency-Key phải có 8-128 ký tự");
        }
        if (requestHash == null || !SHA256_HEX.matcher(requestHash).matches()) {
            throw new IllegalArgumentException("requestHash phải là SHA-256 hex");
        }
        Objects.requireNonNull(premiumScheduleId, "premiumScheduleId");
        Objects.requireNonNull(amount, "amount");
        if (!amount.isPositive()) {
            throw new IllegalArgumentException("amount phải dương");
        }
    }

    /**
     * Giá trị cột {@code payment.idempotency_key} cho kênh MANUAL_API: {@code manual:} + SHA-256(clientId, key, hash).
     *
     * <p>Băm vì {@code clientId} (64) + key (128) vượt độ dài cột (128). Có {@code requestHash} để client dùng lại một
     * khóa sau khi bản ghi idempotency hết hạn (24 h) cho kỳ phí khác thì không bị nhận nhầm payment cũ. Giá trị cố
     * định theo request nên lần gửi lại sau lỗi 5xx tìm thấy đúng payment đã tạo (nếu có) thay vì trừ tiền lần nữa.
     */
    public String paymentIdempotencyKey() {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] digest = sha.digest(
                    (clientId + "\n" + idempotencyKey + "\n" + requestHash).getBytes(StandardCharsets.UTF_8));
            return "manual:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM thiếu SHA-256", e);
        }
    }

    /** Không in khóa của client ra log. */
    @Override
    public String toString() {
        return "CreateManualPaymentCommand[clientId=" + clientId + ", premiumScheduleId=" + premiumScheduleId
                + ", amount=" + amount + "]";
    }
}
