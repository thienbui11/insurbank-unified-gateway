# ADR-0020: Producer ghi sự kiện bằng schema của chính nó, không phải bản mới nhất trên Registry

- **Trạng thái:** Accepted (bổ sung ADR-0004; giải quyết phần "Chưa giải quyết" của ADR-0019)
- **Ngày:** 2026-12-25
- **Người quyết định:** Thien

## Bối cảnh

Payment và Policy không tự đăng ký schema ở production (`auto.register.schemas: false`), và trước đây đặt `use.latest.version: true`. Với cấu hình đó, `KafkaAvroSerializer` 7.9.1 bỏ schema của bản ghi, lấy schema mới nhất của subject để ghi; Avro Java thì lấy giá trị theo **vị trí** field. Pod bản cũ khởi động sau khi schema mới đã đăng ký (tăng số pod, rollback) ghi dữ liệu của mình theo một schema nó không biết. Thử với Schema Registry 7.9.1 thật:

| Schema mới đã đăng ký | Pod bản cũ |
| --- | --- |
| Thêm field tùy chọn ở cuối | Không gửi được. `OutboxRelay` dừng lô ở dòng lỗi nên mọi sự kiện xếp sau cũng chờ |
| Như trên, ở subject `.DLT` | Message hỏng không vào được DLT, bị thử lại mãi, partition đứng |
| Đổi chỗ `claimedAmount` và `approvedAmount` | Gửi được, **chi 15.000.000 thay vì 8.000.000, không có lỗi** |

## Quyết định

1. **Producer ghi bằng schema trong chính bản code đang chạy**: `use.latest.version: false`. Serializer tra id của schema đó trên Registry rồi ghi.
2. **`avro.remove.java.properties: true`**, bắt buộc đi kèm. Class do `avro-maven-plugin` sinh ra có thêm thuộc tính `avro.java.string`, nên schema trong class khác file `.avsc` đã đăng ký và Registry trả 404. `normalize.schemas` không bỏ thuộc tính này.
3. **Bước deploy đăng ký `contracts/events/*.avsc` (cả subject `.DLT`) trước khi chạy pod bản mới**, và không xóa version cũ của subject: rollback cần tới chúng.
4. Profile `local` vẫn tự đăng ký. Nhờ điều 2, thứ được đăng ký đúng là nội dung file `.avsc`.

## Hệ quả

- Tích cực: schema mới trên Registry không ảnh hưởng pod đang chạy bản cũ, kể cả khi pod đó vừa khởi động. Class sinh tự động lệch khỏi hợp đồng thì service không gửi được, thay vì gửi sai.
- Tiêu cực: quên đăng ký schema trước khi deploy thì pod bản mới không gửi được loại sự kiện đó. `OutboxRelay` gửi từ cũ tới mới và dừng lô ở dòng lỗi, nên mọi sự kiện xếp sau của service đó cũng chờ. Sự kiện giữ `NEW`, cảnh báo `OutboxStuck` bật, đăng ký xong thì relay tự gửi, không cần khởi động lại pod (`ProducerSchemaIT`).
- Sửa `doc` trong `.avsc` cũng tạo schema khác, nên cũng phải đăng ký trước khi deploy.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Giữ `use.latest.version: true`, chỉ cấm đổi thứ tự field trong CI | Thêm field ở cuối là thay đổi hợp lệ mà pod bản cũ vẫn không gửi được |
| Chỉ đặt `use.latest.version: false` | Đã thử: cả bốn hợp đồng đều bị 404 vì `avro.java.string` |
| Converter đọc thẳng file `.avsc` thay vì class sinh tự động | Phải đóng gói thêm file vào jar, và không sửa được đường DLT (ghi `SpecificRecord`) |
| Ghim `use.schema.id` cho từng topic | Id do Registry cấp, mỗi môi trường một khác |

## Câu trả lời phỏng vấn

> Avro Java ghi theo vị trí field, nên producer phải ghi bằng đúng schema nó được build cùng. Lấy bản mới nhất trên Registry thì rollback có thể chi sai tiền mà không báo lỗi.
