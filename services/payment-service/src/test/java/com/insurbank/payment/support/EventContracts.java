package com.insurbank.payment.support;

import io.confluent.kafka.schemaregistry.avro.AvroSchema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.apache.avro.Schema;

/**
 * Hợp đồng sự kiện đọc thẳng từ {@code contracts/events}, đúng thứ production đăng ký lên Schema Registry. Không lấy từ
 * class sinh tự động: schema trong class có thêm {@code avro.java.string}, nên đăng ký bằng nó thì test vẫn xanh trong khi
 * service không tra được hợp đồng thật (ADR-0020).
 *
 * <p>Payment và Policy không chia sẻ code (ADR-0001) nên mỗi service giữ một bản của lớp này.
 */
public final class EventContracts {

    private static final Path EVENTS = Path.of("..", "..", "contracts", "events");

    private EventContracts() {}

    public static AvroSchema contract(String name) {
        try {
            return new AvroSchema(Files.readString(EVENTS.resolve(name + ".avsc")));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Bản kế tiếp hợp lệ của hợp đồng: thêm một field tùy chọn ở cuối. */
    public static AvroSchema withOptionalFieldAtEnd(AvroSchema contract) {
        List<Schema.Field> fields = copyFields(contract);
        Schema optionalString = Schema.createUnion(Schema.create(Schema.Type.NULL), Schema.create(Schema.Type.STRING));
        fields.add(new Schema.Field("addedLater", optionalString, null, Schema.Field.NULL_DEFAULT_VALUE));
        return withFields(contract, fields);
    }

    /** Đổi chỗ hai field cùng kiểu. Schema Registry cho qua, vì luật tương thích của Avro ghép field theo tên. */
    public static AvroSchema withSwappedFields(AvroSchema contract, String first, String second) {
        List<Schema.Field> fields = copyFields(contract);
        Collections.swap(
                fields, contract.rawSchema().getField(first).pos(), contract.rawSchema().getField(second).pos());
        return withFields(contract, fields);
    }

    private static List<Schema.Field> copyFields(AvroSchema contract) {
        List<Schema.Field> copies = new ArrayList<>();
        contract.rawSchema().getFields().forEach(f -> copies.add(new Schema.Field(f, f.schema())));
        return copies;
    }

    private static AvroSchema withFields(AvroSchema contract, List<Schema.Field> fields) {
        Schema schema = contract.rawSchema();
        return new AvroSchema(
                Schema.createRecord(schema.getName(), schema.getDoc(), schema.getNamespace(), false, fields));
    }
}
