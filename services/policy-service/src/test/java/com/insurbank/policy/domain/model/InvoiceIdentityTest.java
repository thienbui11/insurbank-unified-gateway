package com.insurbank.policy.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Định danh hóa đơn (ADR-0017): hai lần đọc cùng một hóa đơn phải ra một dấu vân tay, đọc thiếu thì không có. */
class InvoiceIdentityTest {

    private static final String TAX_CODE = "0319000233";
    private static final String SYMBOL = "1C26TSM";
    private static final String NUMBER = "60862399";
    /** SHA-256 của {@code v1|0319000233|1C26TSM|60862399}, tính bằng công cụ ngoài. */
    private static final String SHA256 = "cb2b7e5e69440931797ca13f7250140283273d9b9f4d38d9807801fc8ff7ba81";

    private static InvoiceFingerprint fingerprint(String taxCode, String symbol, String number) {
        return InvoiceFingerprint.of(taxCode, symbol, number).orElseThrow();
    }

    @Test
    void shouldHashNormalizedTripleWithVersionPrefix() {
        assertThat(fingerprint(TAX_CODE, SYMBOL, NUMBER).value()).isEqualTo(SHA256);
    }

    @Test
    @DisplayName("Khoảng trắng, chữ thường, gạch nối và số 0 đầu không làm một hóa đơn thành hai")
    void shouldIgnoreSpacingCaseDashesAndLeadingZeros() {
        assertThat(InvoiceFingerprint.of("0319000233-001", " 1c26-tsm ", "00012345"))
                .isPresent()
                .isEqualTo(InvoiceFingerprint.of("0319000233001", "1C26TSM", "12345"));
    }

    @Test
    void shouldKeepDifferentInvoicesApart() {
        assertThat(Stream.of(
                        fingerprint(TAX_CODE, SYMBOL, NUMBER),
                        fingerprint("0319000234", SYMBOL, NUMBER),
                        fingerprint(TAX_CODE, "1C26TSN", NUMBER),
                        fingerprint(TAX_CODE, SYMBOL, "60862398"),
                        // Số 0 ở giữa hoặc cuối là chữ số thật, không được bỏ
                        fingerprint(TAX_CODE, SYMBOL, "608623990"))
                .distinct())
                .hasSize(5);
    }

    static Stream<Arguments> incompleteTriples() {
        return Stream.of(null, "", "  ", "---").flatMap(empty -> Stream.of(
                Arguments.of(empty, SYMBOL, NUMBER),
                Arguments.of(TAX_CODE, empty, NUMBER),
                Arguments.of(TAX_CODE, SYMBOL, empty)));
    }

    @ParameterizedTest
    @MethodSource("incompleteTriples")
    void shouldHaveNoFingerprintWhenAnyPartIsEmpty(String taxCode, String symbol, String number) {
        assertThat(InvoiceFingerprint.of(taxCode, symbol, number)).isEmpty();
    }

    @Test
    void shouldHaveNoFingerprintWhenNumberIsAllZeros() {
        assertThat(InvoiceFingerprint.of(TAX_CODE, SYMBOL, "0000")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "cb2b", "CB2B7E5E69440931797CA13F7250140283273D9B9F4D38D9807801FC8FF7BA81"})
    void shouldRejectValueThatIsNotLowercaseSha256Hex(String value) {
        assertThatThrownBy(() -> new InvoiceFingerprint(value)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Dấu vân tay dò ngược được nếu đoán đúng bộ ba: in record ra log không được lộ giá trị")
    void shouldNotExposeValueInToString() {
        InvoiceFingerprint fingerprint = fingerprint(TAX_CODE, SYMBOL, NUMBER);

        assertThat(fingerprint.toString()).doesNotContain("cb2b7e5e");
        assertThat(new InvoiceIdentity(InvoiceCheck.VERIFIED, fingerprint).toString()).doesNotContain("cb2b7e5e");
    }

    @ParameterizedTest
    @CsvSource({
        "VERIFIED, VERIFIED",
        "MISMATCH, UNVERIFIED",
        "NOT_FOUND, UNVERIFIED",
        "UNAVAILABLE, UNVERIFIED",
        "NOT_ELIGIBLE, UNVERIFIED",
        "LA_LAM, UNVERIFIED"
    })
    void shouldMapLookupStatus(String lookupStatus, InvoiceCheck expected) {
        InvoiceIdentity identity = InvoiceIdentity.from(TAX_CODE, SYMBOL, NUMBER, lookupStatus);

        assertThat(identity.check()).isEqualTo(expected);
        assertThat(identity.fingerprint().value()).isEqualTo(SHA256);
    }

    @Test
    void shouldNotTreatAbsentLookupResultAsVerified() {
        assertThat(InvoiceIdentity.from(TAX_CODE, SYMBOL, NUMBER, null).check())
                .isEqualTo(InvoiceCheck.UNVERIFIED);
    }

    @Test
    void shouldBeMissingWithoutNumberEvenWhenLookupSaysVerified() {
        assertThat(InvoiceIdentity.from(TAX_CODE, SYMBOL, null, "VERIFIED"))
                .isEqualTo(new InvoiceIdentity(InvoiceCheck.MISSING, null));
    }

    @Test
    void shouldRejectInconsistentIdentity() {
        InvoiceFingerprint fingerprint = fingerprint(TAX_CODE, SYMBOL, NUMBER);

        assertThatThrownBy(() -> new InvoiceIdentity(InvoiceCheck.MISSING, fingerprint))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new InvoiceIdentity(InvoiceCheck.VERIFIED, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new InvoiceIdentity(InvoiceCheck.UNVERIFIED, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
