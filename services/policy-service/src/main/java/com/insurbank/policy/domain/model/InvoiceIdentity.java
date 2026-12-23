package com.insurbank.policy.domain.model;

import java.util.Objects;

/**
 * Hóa đơn của một hồ sơ, theo những gì OCR đọc được: mức kiểm tra và dấu vân tay để so trùng.
 *
 * @param fingerprint {@code null} khi và chỉ khi {@code check} là {@link InvoiceCheck#MISSING}
 */
public record InvoiceIdentity(InvoiceCheck check, InvoiceFingerprint fingerprint) {

    private static final String LOOKUP_VERIFIED = "VERIFIED";

    public InvoiceIdentity {
        Objects.requireNonNull(check, "check");
        if ((check == InvoiceCheck.MISSING) != (fingerprint == null)) {
            throw new IllegalArgumentException("Mức kiểm tra " + check + " không khớp với việc có dấu vân tay");
        }
    }

    /**
     * @param verificationStatus kết quả tra cứu hóa đơn điện tử của AI; {@code null} hoặc giá trị lạ không bao giờ được
     *     coi là đã xác minh
     */
    public static InvoiceIdentity from(
            String sellerTaxCode, String symbol, String number, String verificationStatus) {
        return InvoiceFingerprint.of(sellerTaxCode, symbol, number)
                .map(fingerprint -> new InvoiceIdentity(
                        LOOKUP_VERIFIED.equals(verificationStatus) ? InvoiceCheck.VERIFIED : InvoiceCheck.UNVERIFIED,
                        fingerprint))
                .orElseGet(() -> new InvoiceIdentity(InvoiceCheck.MISSING, null));
    }
}
