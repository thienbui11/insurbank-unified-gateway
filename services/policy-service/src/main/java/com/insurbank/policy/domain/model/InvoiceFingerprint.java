package com.insurbank.policy.domain.model;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Dấu vân tay của một hóa đơn: SHA-256 của {@code v1|<mã số thuế>|<ký hiệu>|<số>} sau chuẩn hóa (ADR-0017). Hai hồ sơ
 * cùng dấu vân tay là cùng một hóa đơn, dù nộp bằng ảnh khác hay ở hợp đồng khác.
 *
 * <p>Vì sao băm: mã số thuế của hộ kinh doanh là số định danh cá nhân của chủ hộ, Policy không lưu thô (ADR-0008, G7).
 * Băm không phải mã hóa: đoán đúng bộ ba thì dò ra được, nên {@link #toString()} giấu giá trị để nó không lọt ra log.
 *
 * <p>Tiền tố {@code v1} để đổi luật chuẩn hóa về sau mà không lẫn với giá trị cũ.
 */
public record InvoiceFingerprint(String value) {

    private static final String VERSION = "v1";
    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern NOT_DIGIT = Pattern.compile("[^0-9]");
    private static final Pattern NOT_ALPHANUMERIC = Pattern.compile("[^0-9A-Z]");
    private static final Pattern LEADING_ZEROS = Pattern.compile("^0+");

    public InvoiceFingerprint {
        Objects.requireNonNull(value, "value");
        if (!SHA256_HEX.matcher(value).matches()) {
            // Không in giá trị nhận được: có thể ai đó truyền nhầm số hóa đơn thô
            throw new IllegalArgumentException("Dấu vân tay hóa đơn phải là SHA-256 hex");
        }
    }

    /** Rỗng khi một phần của bộ ba thiếu hoặc không còn ký tự nào sau chuẩn hóa: không có gì để so trùng. */
    public static Optional<InvoiceFingerprint> of(String sellerTaxCode, String symbol, String number) {
        String taxCode = keep(sellerTaxCode, NOT_DIGIT);
        String series = keep(symbol, NOT_ALPHANUMERIC);
        // OCR và cổng tra cứu có thể ghi "00012345" hoặc "12345" cho cùng một hóa đơn
        String serial = LEADING_ZEROS.matcher(keep(number, NOT_ALPHANUMERIC)).replaceFirst("");
        if (taxCode.isEmpty() || series.isEmpty() || serial.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new InvoiceFingerprint(sha256(String.join("|", VERSION, taxCode, series, serial))));
    }

    private static String keep(String raw, Pattern unwanted) {
        return raw == null ? "" : unwanted.matcher(raw.toUpperCase(Locale.ROOT)).replaceAll("");
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM thiếu SHA-256", e);
        }
    }

    @Override
    public String toString() {
        return "InvoiceFingerprint[***]";
    }
}
