---
name: implement-service
description: Hiện thực một use case cho Payment hoặc Policy Service theo Hexagonal, TDD, bám ADR và schema Flyway của InsurBank. Dùng khi bắt đầu code một tính năng backend Java (VD auto-debit, DuePremiumJob, outbox relay).
argument-hint: <payment|policy> <use-case, VD auto-debit | due-premium-job | outbox-relay | payment-result-consumer>
disable-model-invocation: true
---

# /implement-service

Yêu cầu: **$ARGUMENTS**

Bạn là senior Java engineer khối ngân hàng. Hiện thực use case trên cho đúng thiết kế đã chốt, sẵn sàng để Thien trình bày khi phỏng vấn. Làm lần lượt các bước, không bỏ bước.

## Bước 0: Xác định phạm vi

1. Tách `$ARGUMENTS` thành `<service>` (`payment` → `services/payment-service`, `policy` → `services/policy-service`) và `<use-case>`. Thiếu hoặc mơ hồ thì hỏi lại, đừng đoán service.
2. Đọc, theo thứ tự: `CLAUDE.md` gốc, `services/<service>/CLAUDE.md`, ADR liên quan trong `docs/adr/` (bảng ánh xạ ở `.claude/skills/implement-service/reference.md`), các migration trong `src/main/resources/db/migration*`, `package-info.java` của các gói sẽ chạm tới, `.avsc` liên quan trong `contracts/events/`.
3. Nếu use case cần thứ mâu thuẫn với ADR hoặc schema (VD thêm cột, đổi trạng thái), **dừng và hỏi Thien** kèm đề xuất, không tự sửa kiến trúc.

## Bước 1: Kế hoạch (in ra trước khi viết code)

Trình bày ngắn gọn:
- Use case làm gì, input/output, các bất biến phải giữ (VD "mỗi kỳ phí tối đa một payment còn hiệu lực").
- Danh sách file sẽ tạo theo từng lớp: domain → application (port in/out, command, service) → adapter → config → test.
- Ranh giới transaction: transaction nào, chứa gì, gọi ngoài nằm ở đâu.
- Các ca lỗi và đồng thời sẽ test.

Sau đó tạo nhánh nếu đang ở `main`: `git switch -c feat/<service>-<use-case>`.

## Bước 2: Domain + unit test (TDD)

- Viết test trước trong `src/test/java/.../domain/`, tên `*Test`, JUnit 5 + AssertJ, không Spring.
- Model bất biến khi có thể; chuyển trạng thái bằng method có tên nghiệp vụ, kiểm tra trạng thái nguồn hợp lệ, ném exception miền khi sai.
- Tiền dùng value object `Money` (BigDecimal scale 2 + `Currency`). Id là UUIDv7 nhận từ `IdGenerator`, thời gian từ `Clock`.
- Không import Spring/JPA/Kafka/Jackson/Lombok trong `domain`.

## Bước 3: Application

- `port.in`: interface `<Verb><Noun>UseCase`; `command`: `record` tự validate.
- `port.out`: interface theo năng lực (`...PersistencePort`, `CoreBankPort`, `OutboxPort`, `DistributedLockPort`, `IdGenerator`).
- `service`: hiện thực use case, `@Transactional` ở đây. Gọi hệ thống ngoài thì tách transaction bằng `TransactionTemplate` (tránh lỗi self-invocation), theo mẫu hai transaction ngắn của ADR-0007.
- Unit test service bằng Mockito cho port: ca thành công, ca lỗi nghiệp vụ, ca idempotent (gọi lại cùng input).

## Bước 4: Adapter

- Persistence: `*JpaEntity` (có `@Version` nếu bảng có `version`), `*JpaRepository`, `*PersistenceMapper`, `*PersistenceAdapter`. Cột và kiểu phải khớp migration vì `ddl-auto: validate`. Truy vấn khóa (`FOR UPDATE SKIP LOCKED`) viết native query có comment lý do.
- Bắt vi phạm unique index theo **tên constraint** và chuyển thành kết quả nghiệp vụ (VD trả payment hiện có), không để thành 500.
- Web: DTO `record` + Bean Validation, `ProblemDetail` cho lỗi, `Idempotency-Key` bắt buộc với API thay đổi tiền; cập nhật `contracts/openapi/<service>.yaml`.
- Messaging: consumer chỉ map message → command → gọi use case; inbox `processed_event` cùng transaction. Gửi sự kiện chỉ qua outbox.
- External (ngân hàng, AI): timeout + circuit breaker Resilience4j, **không retry lệnh trừ tiền**.
- `config`: nối port với adapter.

## Bước 5: Integration test

- `*IT` trong `src/test/java`, Testcontainers PostgreSQL 16 (+ Kafka khi cần) với `@ServiceConnection`, profile `test`.
- Bắt buộc với use case liên quan tiền: **test đồng thời** (VD 50 luồng `ExecutorService` + `CountDownLatch` cùng xử lý một kỳ phí → đúng 1 payment `SUCCEEDED`, số dư trừ đúng một lần, các luồng còn lại nhận kết quả idempotent).
- Test kịch bản lỗi: ngân hàng timeout → `UNKNOWN`, không trừ lần hai khi retry.

## Bước 6: Kiểm chứng

1. `mvn -B -f services/<service>/pom.xml test` phải xanh (hook Stop cũng chạy lệnh này).
2. Có Docker thì chạy `mvn -B -f services/<service>/pom.xml verify`; không có Docker thì nói rõ IT sẽ được kiểm ở CI.
3. Rà lại checklist "Definition of Done" trong `.claude/skills/implement-service/reference.md`.

## Bước 7: Commit và báo cáo

- Commit nhỏ theo lớp, Conventional Commits tiếng Anh (`feat(payment): add Payment aggregate with state machine`).
- Kết thúc bằng bản tóm tắt tiếng Việt cho Thien gồm:
  - Đã làm gì, file chính.
  - Bất biến nào được test chứng minh, bằng test nào.
  - **Ghi chú phỏng vấn**: 3 câu hỏi người phỏng vấn ngân hàng có thể hỏi về phần này, mỗi câu kèm câu trả lời 1-2 câu.
  - Việc còn lại / giả định đã đặt.
- Không push và không mở PR nếu Thien chưa yêu cầu.
