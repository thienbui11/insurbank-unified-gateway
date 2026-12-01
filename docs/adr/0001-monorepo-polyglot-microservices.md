# ADR-0001: Monorepo cho polyglot microservices

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-01
- **Người quyết định:** Thien

## Bối cảnh

Hệ thống gồm 4 service viết bằng hai ngôn ngữ (Java cho thanh toán và hợp đồng, Python cho AI) cộng với hợp đồng sự kiện dùng chung. Dự án do một người phát triển trong 12 tuần và cần trình bày như portfolio.

## Quyết định

Dùng **một monorepo**. Mỗi service nằm trong `services/<tên>/`, có build file, Dockerfile và pipeline CI riêng (lọc theo `paths:`). Java và Python **không chia sẻ code**, chỉ chia sẻ hợp đồng trong `contracts/` (Avro, OpenAPI).

## Hệ quả

- Tích cực: một thay đổi hợp đồng (ví dụ thêm field Avro) đi cùng một PR với producer và consumer; người phỏng vấn xem toàn bộ hệ thống ở một chỗ.
- Tích cực: CI theo path nên sửa Python không build lại Java, giữ tính deploy độc lập.
- Tiêu cực: phải kỷ luật để không import chéo giữa các service; quyền truy cập không tách được theo team (không quan trọng với dự án một người).

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Polyrepo (mỗi service một repo) | Thay đổi hợp đồng phải phối hợp nhiều PR, khó trình bày portfolio |
| Gộp Java + Python trong một service | Vi phạm nguyên tắc đã chốt; vòng đời, tài nguyên (GPU/thời gian LLM) và yêu cầu ổn định của AI khác hẳn thanh toán |

## Câu trả lời phỏng vấn

> Monorepo nhưng deploy độc lập: các service chỉ chia sẻ hợp đồng, CI lọc theo path. Ranh giới microservice là ranh giới runtime và dữ liệu, không phải ranh giới repository.
