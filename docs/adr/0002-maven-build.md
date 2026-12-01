# ADR-0002: Maven làm build tool cho Java

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-01
- **Người quyết định:** Thien

## Bối cảnh

Cần chọn build tool cho ba service Java (api-gateway, payment-service, policy-service). Mục tiêu tuyển dụng là khối ngân hàng Việt Nam.

## Quyết định

Dùng **Maven 3.9+**, mỗi service một `pom.xml` độc lập kế thừa `spring-boot-starter-parent`. **Không** dùng multi-module cha chung. Class Avro được sinh bằng `avro-maven-plugin` từ `../../contracts/events` vào `target/generated-sources`.

## Hệ quả

- Tích cực: phổ biến ở ngân hàng, build khai báo, tái lập được; Maven Enforcer khóa phiên bản Java và Maven.
- Tích cực: service độc lập nên Dockerfile chỉ cần thư mục service và `contracts/`.
- Tiêu cực: lặp lại một số khai báo phiên bản giữa các `pom.xml`; chấp nhận được với 3 service. Nếu tăng lên, cân nhắc một BOM nội bộ.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Gradle (Kotlin DSL) | Nhanh hơn nhưng ít gặp ở hệ thống ngân hàng; script linh hoạt khó review hơn |
| Maven multi-module có parent | Gắn vòng đời các service với nhau, đi ngược ADR-0001 |

## Câu trả lời phỏng vấn

> Maven vì chuẩn phổ biến ở ngân hàng và build mang tính khai báo; mỗi service một pom để giữ deploy độc lập, class Avro sinh tự động từ hợp đồng dùng chung.
