package com.insurbank.policy.application.port.in;

/** Quét kỳ phí đến hạn: chuyển sang {@code COLLECTING} và phát {@code PremiumDue} qua outbox. */
public interface ScanDuePremiumsUseCase {

    DueScanResult publishDuePremiums();

    /**
     * @param published số kỳ đã chuyển {@code COLLECTING} và ghi outbox
     * @param skipped số kỳ dữ liệu sai quy tắc domain, bỏ qua và ghi log lỗi (không chặn cả lô)
     */
    record DueScanResult(int published, int skipped) {}
}
