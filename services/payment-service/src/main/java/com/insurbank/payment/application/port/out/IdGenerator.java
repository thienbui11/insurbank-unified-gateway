package com.insurbank.payment.application.port.out;

import java.util.UUID;

/**
 * Sinh khóa chính UUIDv7 ở ứng dụng (ADR-0008, G2).
 *
 * <p>Biết id trước khi INSERT nên {@code payment.id} dùng luôn làm {@code external_ref} gửi ngân hàng; UUIDv7 tăng
 * theo thời gian nên B-tree không phân mảnh như UUIDv4 và không lộ số thứ tự như SERIAL.
 */
public interface IdGenerator {

    UUID newId();
}
