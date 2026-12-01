# ADR-0004: Avro + Confluent Schema Registry cho sự kiện

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-01
- **Người quyết định:** Thien

## Bối cảnh

Sự kiện được produce bằng Java và consume bằng cả Java lẫn Python. Đổi schema mà không phối hợp sẽ làm vỡ consumer.

## Quyết định

- Định dạng **Avro**, file `.avsc` đặt ở `contracts/events/` là nguồn sự thật duy nhất. Namespace `com.insurbank.events.v1`.
- **Confluent Schema Registry**, subject theo `TopicNameStrategy`, compatibility **BACKWARD**.
- Java sinh class bằng `avro-maven-plugin`, serialize bằng `KafkaAvroSerializer`. Python dùng `confluent-kafka` + `AvroDeserializer`.
- Tiền dùng logical type `decimal(19,2)`, thời gian dùng `timestamp-millis` (UTC), ngày dùng `date`, id dùng `uuid`.
- Mọi field mới phải có `default` (giữ BACKWARD).

## Hệ quả

- Tích cực: Registry chặn schema không tương thích ngay khi producer đăng ký; payload nhị phân nhỏ hơn JSON.
- Tiêu cực: thêm một thành phần hạ tầng; debug message cần Kafka UI có hỗ trợ Avro.
- Việc kèm theo: CI kiểm tra compatibility của `.avsc` thay đổi với Registry (Tuần 11).

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| JSON không schema | Không có kiểm tra tương thích, lỗi chỉ lộ ra ở runtime phía consumer |
| JSON Schema | Hỗ trợ được nhưng logical type decimal/date kém rõ ràng hơn Avro |
| Protobuf | Tốt, nhưng Avro phổ biến hơn trong hệ sinh thái Kafka/Confluent |

## Câu trả lời phỏng vấn

> Hợp đồng sự kiện có kiểu chặt và được Registry kiểm tra BACKWARD trước khi producer ghi, nên đổi schema không làm vỡ consumer Python.
