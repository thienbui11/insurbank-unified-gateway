package com.insurbank.payment.infrastructure.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.insurbank.payment.application.port.in.PaymentView;
import com.insurbank.payment.application.port.in.Rejection;
import com.insurbank.payment.application.port.out.IdempotencyPort;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.domain.model.PaymentStatus;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * {@link IdempotencyPort} trên {@code payment.idempotency_key} (V2, ADR-0006).
 *
 * <ul>
 *   <li><b>{@code INSERT ... ON CONFLICT DO NOTHING}</b>: request đầu chèn được; request trùng không làm hỏng
 *       transaction (khác bắt lỗi trùng khóa), đọc tiếp bản ghi để quyết định.
 *   <li><b>Đọc bản ghi trùng bằng {@code FOR UPDATE}</b>: hai request cùng thấy lease hết hạn thì chỉ một tiếp quản
 *       được; {@code UPDATE} có điều kiện {@code locked_until < now} là chốt cuối.
 *   <li><b>{@code response_body} ghi bằng mapping viết tay</b>, không serialize record bằng Jackson: đây là dữ liệu
 *       lưu 24 giờ, đổi tên field trong code không được làm hỏng lần trả lại của response đã lưu.
 * </ul>
 */
@Component
class JdbcIdempotencyAdapter implements IdempotencyPort {

    private static final String INSERT = """
            INSERT INTO payment.idempotency_key
                (client_id, idem_key, request_hash, status, locked_until, created_at, expires_at)
            VALUES (?, ?, ?, 'IN_PROGRESS', ?, ?, ?)
            ON CONFLICT (client_id, idem_key) DO NOTHING
            """;
    private static final String SELECT_FOR_UPDATE = """
            SELECT request_hash, status, locked_until, response_status, response_body::text AS response_body
            FROM payment.idempotency_key
            WHERE client_id = ? AND idem_key = ?
            FOR UPDATE
            """;
    private static final String TAKE_OVER = """
            UPDATE payment.idempotency_key SET locked_until = ?
            WHERE client_id = ? AND idem_key = ? AND status = 'IN_PROGRESS' AND locked_until <= ?
            """;
    private static final String COMPLETE = """
            UPDATE payment.idempotency_key
            SET status = 'COMPLETED', response_status = ?, response_body = ?::jsonb, resource_id = ?, locked_until = ?
            WHERE client_id = ? AND idem_key = ? AND status = 'IN_PROGRESS'
            """;
    private static final String RELEASE = """
            DELETE FROM payment.idempotency_key WHERE client_id = ? AND idem_key = ? AND status = 'IN_PROGRESS'
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    JdbcIdempotencyAdapter(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public Claim claim(IdempotencyKey key, String requestHash, Instant now) {
        // Hai vòng: bản ghi trùng có thể vừa bị request kia release (DELETE) giữa INSERT và SELECT
        for (int attempt = 0; attempt < 2; attempt++) {
            int inserted = jdbc.update(
                    INSERT,
                    key.clientId(),
                    key.key(),
                    requestHash,
                    Timestamp.from(now.plus(LEASE)),
                    Timestamp.from(now),
                    Timestamp.from(now.plus(RETENTION)));
            if (inserted == 1) {
                return new Claim.Acquired(false);
            }
            List<Existing> rows = jdbc.query(
                    SELECT_FOR_UPDATE,
                    (rs, i) -> new Existing(
                            rs.getString("request_hash"),
                            rs.getString("status"),
                            rs.getTimestamp("locked_until").toInstant(),
                            rs.getInt("response_status"),
                            rs.getString("response_body")),
                    key.clientId(),
                    key.key());
            if (rows.isEmpty()) {
                continue;
            }
            return decide(key, requestHash, now, rows.getFirst());
        }
        return new Claim.InProgress(now.plusSeconds(1));
    }

    private Claim decide(IdempotencyKey key, String requestHash, Instant now, Existing row) {
        if (!row.requestHash().equals(requestHash)) {
            return new Claim.RequestMismatch();
        }
        if ("COMPLETED".equals(row.status())) {
            return new Claim.Replay(fromJson(row.responseStatus(), row.responseBody()));
        }
        if (row.lockedUntil().isAfter(now)) {
            return new Claim.InProgress(row.lockedUntil());
        }
        int taken = jdbc.update(
                TAKE_OVER, Timestamp.from(now.plus(LEASE)), key.clientId(), key.key(), Timestamp.from(now));
        return taken == 1 ? new Claim.Acquired(true) : new Claim.InProgress(now.plus(LEASE));
    }

    @Override
    public boolean complete(IdempotencyKey key, StoredResponse response, Instant now) {
        return jdbc.update(
                        COMPLETE,
                        response.status(),
                        toJson(response),
                        response.payment() != null ? response.payment().id() : null,
                        Timestamp.from(now),
                        key.clientId(),
                        key.key())
                == 1;
    }

    @Override
    public void release(IdempotencyKey key) {
        jdbc.update(RELEASE, key.clientId(), key.key());
    }

    // ------------------------------------------------------------------ JSON lưu trữ

    private String toJson(StoredResponse response) {
        ObjectNode root = json.createObjectNode();
        if (response.payment() != null) {
            PaymentView p = response.payment();
            ObjectNode node = root.putObject("payment");
            node.put("id", p.id().toString());
            node.put("policyId", p.policyId().toString());
            node.put("premiumScheduleId", p.premiumScheduleId().toString());
            node.put("installmentNo", p.installmentNo());
            node.put("status", p.status().name());
            node.put("channel", p.channel().name());
            node.put("amount", p.amount().amount().toPlainString());
            node.put("currency", p.amount().currencyCode());
            node.put("bankReference", p.bankReference());
            node.put("failureCode", p.failureCode());
            node.put("createdAt", p.createdAt().toString());
            node.put("completedAt", p.completedAt() == null ? null : p.completedAt().toString());
        } else {
            root.put("rejection", response.rejection().name());
            root.put("detail", response.detail());
        }
        try {
            return json.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Không serialize được response idempotency", e);
        }
    }

    private StoredResponse fromJson(int status, String body) {
        try {
            JsonNode root = json.readTree(body);
            JsonNode p = root.get("payment");
            if (p == null) {
                return new StoredResponse(
                        status, null, Rejection.valueOf(root.get("rejection").asText()), text(root, "detail"));
            }
            PaymentView view = new PaymentView(
                    UUID.fromString(p.get("id").asText()),
                    UUID.fromString(p.get("policyId").asText()),
                    UUID.fromString(p.get("premiumScheduleId").asText()),
                    p.get("installmentNo").asInt(),
                    PaymentStatus.valueOf(p.get("status").asText()),
                    PaymentChannel.valueOf(p.get("channel").asText()),
                    Money.of(p.get("amount").asText(), p.get("currency").asText()),
                    text(p, "bankReference"),
                    text(p, "failureCode"),
                    Instant.parse(p.get("createdAt").asText()),
                    text(p, "completedAt") == null ? null : Instant.parse(p.get("completedAt").asText()));
            return new StoredResponse(status, view, null, null);
        } catch (JsonProcessingException | RuntimeException e) {
            throw new IllegalStateException("Response idempotency đã lưu không đọc được", e);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private record Existing(
            String requestHash, String status, Instant lockedUntil, int responseStatus, String responseBody) {}
}
