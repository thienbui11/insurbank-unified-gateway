package com.insurbank.policy.application.port.out;

import java.util.UUID;

/** Sinh khóa chính UUIDv7 ở ứng dụng (ADR-0008, G2). Ở Policy dùng cho {@code outbox_event.id} = {@code eventId}. */
public interface IdGenerator {

    UUID newId();
}
