package com.insurbank.payment.infrastructure.id;

import com.insurbank.payment.application.port.out.IdGenerator;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.UUID;

/**
 * UUIDv7 theo RFC 9562, mục 5.7.
 *
 * <pre>
 *  0                   1                   2                   3
 *  | unix_ts_ms (48 bit)                           | ver=7 | rand_a (12 bit) |
 *  | var=0b10 | rand_b (62 bit)                                              |
 * </pre>
 *
 * <p>48 bit đầu là mili giây Unix nên id tạo sau lớn hơn id tạo trước (khác mili giây), giữ B-tree chèn cuối.
 * Phần ngẫu nhiên lấy từ {@link SecureRandom}: id không đoán được dù lộ ra API. Không cài thêm thư viện vì thuật
 * toán ngắn và dễ giải thích; trong cùng mili giây thứ tự là ngẫu nhiên, chấp nhận được với khóa chính.
 */
public final class UuidV7Generator implements IdGenerator {

    private final Clock clock;
    private final SecureRandom random;

    public UuidV7Generator(Clock clock) {
        this(clock, new SecureRandom());
    }

    UuidV7Generator(Clock clock, SecureRandom random) {
        this.clock = clock;
        this.random = random;
    }

    @Override
    public UUID newId() {
        long millis = clock.millis();
        long randA = random.nextLong() & 0x0FFFL;
        long randB = random.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL;

        long msb = (millis & 0xFFFF_FFFF_FFFFL) << 16 // 48 bit timestamp
                | 0x7000L // version 7
                | randA;
        long lsb = 0x8000_0000_0000_0000L | randB; // variant 0b10
        return new UUID(msb, lsb);
    }

    /** Thời điểm (mili giây Unix) nhúng trong một UUIDv7. */
    public static long timestampOf(UUID uuidV7) {
        return uuidV7.getMostSignificantBits() >>> 16;
    }
}
