package com.insurbank.policy.infrastructure.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.events.v1.ClaimApproved;
import com.insurbank.events.v1.PremiumDue;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.avro.Conversions;
import org.apache.avro.LogicalType;
import org.apache.avro.LogicalTypes;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;

/**
 * Chuyển payload JSONB của {@code outbox_event} sang bản ghi Avro theo đúng schema hợp đồng ({@code contracts/events}).
 *
 * <p>{@link JdbcOutboxAdapter} ghi payload với đúng tên field Avro, nên việc chuyển đổi đi theo schema: duyệt từng field
 * của schema, đọc giá trị cùng tên trong JSON, đổi kiểu theo logical type. Thêm loại sự kiện mới chỉ cần thêm một dòng
 * vào {@link #SCHEMAS}, không viết mapper riêng. Field thiếu, sai kiểu, tiền không đúng scale 2 đều bị từ chối bằng
 * {@link OutboxPayloadException} thay vì gửi đi một sự kiện sai hợp đồng.
 *
 * <p>Kết quả là {@link GenericRecord} ở dạng biểu diễn gốc của Avro (uuid → chuỗi, decimal → bytes, timestamp-millis →
 * long), không phụ thuộc conversion của class sinh tự động; byte gửi đi giống hệt SpecificRecord cùng schema.
 */
final class OutboxAvroConverter {

    /** {@code outbox_event.event_type} → schema Avro của hợp đồng. */
    private static final Map<String, Schema> SCHEMAS = Map.of(
            "PremiumDue", PremiumDue.getClassSchema(),
            "ClaimApproved", ClaimApproved.getClassSchema());

    private static final Conversions.DecimalConversion DECIMAL = new Conversions.DecimalConversion();

    private final ObjectMapper json;

    OutboxAvroConverter(ObjectMapper json) {
        this.json = json;
    }

    GenericRecord toAvro(String eventType, String payload) {
        Schema schema = SCHEMAS.get(eventType);
        if (schema == null) {
            throw new OutboxPayloadException("Không có schema Avro cho event_type " + eventType);
        }
        JsonNode root;
        try {
            root = json.readTree(payload);
        } catch (JsonProcessingException e) {
            throw new OutboxPayloadException("Payload " + eventType + " không phải JSON hợp lệ", e);
        }
        GenericRecord record = record(schema, root);
        if (!GenericData.get().validate(schema, record)) {
            throw new OutboxPayloadException("Payload " + eventType + " không khớp schema Avro");
        }
        return record;
    }

    private static GenericRecord record(Schema schema, JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new OutboxPayloadException("Payload " + schema.getName() + " phải là JSON object");
        }
        GenericData.Record record = new GenericData.Record(schema);
        for (Schema.Field field : schema.getFields()) {
            JsonNode value = node.get(field.name());
            if (value == null) {
                if (!field.hasDefaultValue()) {
                    throw new OutboxPayloadException("Thiếu field bắt buộc " + field.name());
                }
                record.put(field.pos(), GenericData.get().getDefaultValue(field));
            } else {
                record.put(field.pos(), value(field.name(), field.schema(), value));
            }
        }
        return record;
    }

    private static Object value(String field, Schema schema, JsonNode node) {
        LogicalType logical = schema.getLogicalType();
        return switch (schema.getType()) {
            case UNION -> union(field, schema, node);
            case ARRAY -> array(field, schema, node);
            case NULL -> {
                require(node.isNull(), field, "null");
                yield null;
            }
            case BOOLEAN -> {
                require(node.isBoolean(), field, "boolean");
                yield node.booleanValue();
            }
            case INT -> {
                require(node.isIntegralNumber() && node.canConvertToInt(), field, "int");
                yield node.intValue();
            }
            case LONG -> {
                require(node.isIntegralNumber() && node.canConvertToLong(), field, "long");
                yield node.longValue();
            }
            case STRING -> {
                require(node.isTextual(), field, "string");
                if (logical != null && "uuid".equals(logical.getName())) {
                    uuid(field, node.textValue());
                }
                yield node.textValue();
            }
            case BYTES -> {
                if (logical instanceof LogicalTypes.Decimal decimal) {
                    yield decimal(field, schema, decimal, node);
                }
                throw new OutboxPayloadException("Field " + field + ": bytes không phải decimal chưa được hỗ trợ");
            }
            default -> throw new OutboxPayloadException(
                    "Field " + field + ": kiểu Avro " + schema.getType() + " chưa được hỗ trợ");
        };
    }

    /** Mảng JSON → {@link GenericData.Array}, từng phần tử đổi kiểu theo schema phần tử (VD {@code citedClauses}). */
    private static Object array(String field, Schema schema, JsonNode node) {
        require(node.isArray(), field, "mảng");
        GenericData.Array<Object> array = new GenericData.Array<>(node.size(), schema);
        for (JsonNode item : node) {
            array.add(value(field + "[]", schema.getElementType(), item));
        }
        return array;
    }

    /** Chỉ hỗ trợ union dạng {@code ["null", X]}: đủ cho field tùy chọn của hợp đồng. */
    private static Object union(String field, Schema union, JsonNode node) {
        List<Schema> nonNull = union.getTypes().stream()
                .filter(t -> t.getType() != Schema.Type.NULL)
                .toList();
        if (node.isNull()) {
            if (nonNull.size() == union.getTypes().size()) {
                throw new OutboxPayloadException("Field " + field + " không được null");
            }
            return null;
        }
        if (nonNull.size() != 1) {
            throw new OutboxPayloadException("Field " + field + ": union nhiều nhánh chưa được hỗ trợ");
        }
        return value(field, nonNull.getFirst(), node);
    }

    /**
     * Tiền lưu dạng chuỗi thập phân (không qua double). Phải đúng scale của schema (2), không làm tròn ngầm, và
     * không vượt precision (19).
     */
    private static Object decimal(String field, Schema schema, LogicalTypes.Decimal decimal, JsonNode node) {
        require(node.isTextual(), field, "chuỗi thập phân");
        BigDecimal value;
        try {
            value = new BigDecimal(node.textValue()).setScale(decimal.getScale(), RoundingMode.UNNECESSARY);
        } catch (NumberFormatException | ArithmeticException e) {
            throw new OutboxPayloadException(
                    "Field " + field + ": '" + node.textValue() + "' không phải số có tối đa "
                            + decimal.getScale() + " chữ số thập phân", e);
        }
        if (value.precision() > decimal.getPrecision()) {
            throw new OutboxPayloadException("Field " + field + " vượt precision " + decimal.getPrecision());
        }
        return DECIMAL.toBytes(value, schema, decimal);
    }

    private static void uuid(String field, String text) {
        try {
            UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw new OutboxPayloadException("Field " + field + ": '" + text + "' không phải UUID", e);
        }
    }

    private static void require(boolean ok, String field, String expected) {
        if (!ok) {
            throw new OutboxPayloadException("Field " + field + " phải là " + expected);
        }
    }
}
