package com.insurbank.payment.infrastructure.inbox;

import com.insurbank.payment.application.port.out.InboxPort;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Inbox trên {@code payment.processed_event} (V4__processed_event.sql, ADR-0005), chạy trong transaction hiện tại.
 *
 * <p>{@code ON CONFLICT DO NOTHING} thay vì bắt lỗi trùng khóa: lỗi ràng buộc làm PostgreSQL hủy cả transaction,
 * còn {@code DO NOTHING} chỉ trả 0 dòng nên use case vẫn đọc tiếp được payment cũ trong cùng transaction. Hai
 * transaction cùng chèn một {@code event_id} thì transaction sau chờ transaction trước kết thúc rồi mới quyết định.
 *
 * <p>{@code consumer_group} = Kafka group của service: cùng một sự kiện có thể được nhiều group khác nhau xử lý độc
 * lập (VD sau này tách consumer chi bồi thường ra group riêng).
 */
@Component
public class JdbcInboxAdapter implements InboxPort {

    private static final String INSERT = """
            INSERT INTO payment.processed_event (consumer_group, event_id, processed_at)
            VALUES (?, ?, ?)
            ON CONFLICT (consumer_group, event_id) DO NOTHING
            """;

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final String consumerGroup;

    public JdbcInboxAdapter(
            JdbcTemplate jdbc, Clock clock, @Value("${spring.kafka.consumer.group-id}") String consumerGroup) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.consumerGroup = consumerGroup;
    }

    @Override
    public boolean markProcessed(UUID eventId) {
        return jdbc.update(INSERT, consumerGroup, eventId, Timestamp.from(clock.instant())) == 1;
    }
}
