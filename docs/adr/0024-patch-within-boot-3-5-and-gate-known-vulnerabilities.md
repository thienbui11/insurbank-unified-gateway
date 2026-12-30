# ADR-0024: Vá lỗ hổng trong nhánh Spring Boot 3.5, và CI chặn mã lỗi chưa có người xem

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-29
- **Người quyết định:** Thien

## Bối cảnh

Rà soát ngày 29/12 tra các thư viện nằm trong ba jar và `uv.lock` với OSV.dev: 296 gói, 166 mã lỗ hổng đã công bố, 161 mã ở phía Java. Thư viện đứng yên từ lúc dựng dự án và không có bước nào trong CI báo điều đó.

Spring Boot 3.5 hết hỗ trợ miễn phí từ 30/06/2026; bản cuối là 3.5.16. Tomcat, Netty, Jackson và trình điều khiển PostgreSQL vẫn ra bản vá trong nhánh cũ, nhưng Boot 3.5 không cập nhật theo nữa. Spring Framework, Security và Cloud thì chỉ còn vá ở nhánh của Boot 4.

## Quyết định

1. **Nâng trong nhánh 3.5 trước, lên Boot 4 là việc riêng.** Boot 3.5.6 → 3.5.16, Spring Cloud 2025.0.0 → 2025.0.3, và ghim bản vá mới hơn bản Boot quản lý cho những thư viện còn được vá. Khối ghim trong `pom.xml` bị xóa khi lên Boot 4.
2. **Chỉ nâng thứ có mã lỗ hổng.** Avro, Confluent, Redisson, springdoc giữ nguyên vì không có mã nào. Avro 1.12.2 đã được thử: nó từ chối mọi class chưa khai báo tin cậy, nên `PremiumDue` không đọc được và mọi sự kiện sẽ vào DLT. Khi nâng Avro phải khai báo `com.insurbank.events.v1`, và đo lại ADR-0019, ADR-0020.
3. **Quét danh sách thư viện (SBOM) nằm trong jar,** không quét `pom.xml`: đó là thứ thật sự được triển khai, gồm cả thư viện kéo theo. `make security-scan` chạy giống nhau ở máy và CI.
4. **Mã nào còn lại phải có người xem.** `infra/security/osv-scanner.toml` ghi từng mã, lý do nó không chạm tới hệ thống (hoặc ghi rõ là chấp nhận rủi ro) và ngày hết hạn. Lý do phải tính cả thư viện: Spring Cloud Gateway tự bật WebSocket cho mọi route dù cấu hình không nhắc tới, nên nó bị tắt hẳn. Mã không có trong file thì CI đỏ. Hết hạn thì mã hiện lại.
5. **Quét khi thư viện đổi và mỗi tuần một lần.** PR không đụng thư viện không bị chặn vì một mã vừa công bố.

## Hệ quả

- Tích cực: 166 mã còn 17 (16 Java, 1 Python). Không mã nào trong số đó có bản vá phát hành trong nhánh đang dùng. Bốn mã `orjson` hết hẳn nhờ bỏ `langchain-core`, thư viện không còn chỗ nào dùng từ ADR-0016.
- Tiêu cực / chi phí:
  - Bốn thư viện kéo theo và bảy phiên bản Boot quản lý giờ do dự án tự theo dõi, và lặp lại giữa các `pom.xml`.
  - Bản ghim không phải tổ hợp Spring đã thử. Bộ test của ba service và end-to-end là bằng chứng duy nhất.
  - Lý do "không dùng tính năng này" đúng ở ngày viết. Không có gì tự phát hiện khi code bắt đầu dùng nó, ngoài ngày hết hạn 31/03/2027.
  - GitHub tự tắt lịch chạy của repo công khai sau 60 ngày không có hoạt động: lúc đó lần quét hằng tuần dừng, không ai báo.
- Không nằm trong phạm vi quét: gói hệ điều hành trong image nền, image hạ tầng (Kafka, Keycloak, PostgreSQL), plugin lúc build, và lỗi trong code của chính dự án.
- Việc phải làm kèm theo: thiết kế riêng cho Boot 4 trước ngày hết hạn nêu trên.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Lên Boot 4 ngay | Đổi cả Spring Framework 7, Security 7, Jackson 3 và Kafka client 4 trong một lần; phần lớn mã vá được ngay thì phải chờ theo |
| Bỏ qua cả gói thay vì từng mã | Lỗ hổng mới của gói đó cũng bị giấu luôn |
| Chỉ chặn mức CRITICAL và HIGH | Mức độ do người công bố chấm cho mọi cách dùng: 7 mã CRITICAL phía Java còn lại đều nằm ở phần code hệ thống không chạy tới |
| Chặn mọi PR | Một mã mới công bố làm đỏ cả PR sửa tài liệu, và mọi người quen dần với CI đỏ |
| Quét `pom.xml` | Công cụ phải tự suy ra thư viện kéo theo, kết quả có thể khác thứ Maven đóng vào jar |

## Câu trả lời phỏng vấn (1-2 câu)

> Con số lỗ hổng không nói hệ thống có nguy hiểm không, nên mỗi mã phải được vá hoặc có một câu giải thích kèm ngày hết hạn. CI chặn mã chưa ai xem, và quét lại hằng tuần vì lỗ hổng xuất hiện cả khi code đứng yên.
