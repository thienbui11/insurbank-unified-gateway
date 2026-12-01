# ADR-0008: Quy ước dữ liệu PostgreSQL (giả định G1 đến G7)

- **Trạng thái:** Accepted (Thien chốt theo đề xuất ngày 2026-12-01)
- **Ngày:** 2026-12-01
- **Người quyết định:** Thien

## Quyết định

| Mã | Quy ước | Lý do |
| --- | --- | --- |
| G1 | PostgreSQL 16, migration bằng **Flyway** (`ddl-auto: validate`), mỗi service một schema riêng (`policy`, `payment`) trong DB riêng | Thay đổi schema có version, review được; production không để Hibernate tự sửa bảng |
| G2 | Khóa chính **UUIDv7 sinh ở ứng dụng** | Không lộ số thứ tự ra API; tăng theo thời gian nên B-tree không phân mảnh như UUIDv4; biết id trước khi INSERT (dùng làm `external_ref` gửi ngân hàng) |
| G3 | Tiền `NUMERIC(19,2)` + `currency CHAR(3)`; Java `BigDecimal`, Avro `decimal(19,2)` | `float/double` sai số làm tròn |
| G4 | Thời điểm `TIMESTAMPTZ` (UTC); ngày nghiệp vụ (đến hạn, hiệu lực) `DATE` | Tránh lỗi múi giờ; ngày đến hạn là khái niệm lịch, không phải thời điểm |
| G5 | Trạng thái `VARCHAR + CHECK`, không dùng PostgreSQL `ENUM` | Thêm giá trị chỉ cần đổi constraint trong migration, không cần `ALTER TYPE` |
| G6 | Ngân hàng giả lập là schema `mock_core_bank` trong `payment_db`, **chỉ ở profile `local`/`test`** (Flyway location riêng) | Có số dư và lịch sử giao dịch thật để demo race condition và cross-sell; production thay bằng API ngân hàng |
| G7 | Không lưu PII thô: khách hàng là `customer_ref` (CIF), tài khoản là `debit_account_ref` (token) | Giảm phạm vi dữ liệu nhạy cảm, phù hợp yêu cầu bảo vệ dữ liệu cá nhân |

Bổ sung:

- Cột `version BIGINT` cho optimistic lock trên các bảng có chuyển trạng thái.
- Ràng buộc nghiệp vụ đặt ở DB khi có thể (`CHECK ((status = 'PAID') = (paid_at IS NOT NULL))`): không code hay script tay nào tạo được dữ liệu sai.
- Isolation mặc định `READ COMMITTED`; bất biến quan trọng được giữ bằng unique index, `CHECK` và `FOR UPDATE`.

## Câu trả lời phỏng vấn

> Tiền là NUMERIC, id là UUIDv7 sinh ở app, trạng thái là VARCHAR có CHECK, mọi bất biến quan trọng nằm trong database chứ không chỉ trong code.
