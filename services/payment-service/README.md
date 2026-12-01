# Payment Service

Java 21 + Spring Boot 3 + Maven. Thu phí tự động (auto-debit) với **Idempotency**, **Redis lock**, **Outbox + Kafka (Avro)**, và tổng hợp lịch sử giao dịch 3 tháng cho cross-sell.

```bash
mvn -B verify                                            # unit + ArchUnit + Testcontainers
mvn spring-boot:run -Dspring-boot.run.profiles=local     # cần `make infra-up`
```

| Hạng mục | Vị trí |
| --- | --- |
| Migration | `src/main/resources/db/migration` (V1-V4), `db/migration-local` (V5 ngân hàng giả lập, chỉ profile local/test) |
| Class Avro | sinh từ `../../contracts/events` vào `target/generated-sources/avro` |
| Quy tắc kiến trúc | `src/test/java/.../architecture/ArchitectureTest.java` |

Package (Hexagonal): `domain` → `application` (port.in, port.out, command, service) → `adapter` (in.web, in.messaging, out.persistence, out.bank, out.ai) + `infrastructure` (idempotency, lock, outbox, messaging, error, security, observability) + `config`. Mô tả từng package nằm trong `package-info.java`.

Luồng `ExecuteAutoDebitService`: xem [ADR-0007](../../docs/adr/0007-auto-debit-two-short-transactions.md).

> Lưu ý build: `kafka-avro-serializer` lấy từ `https://packages.confluent.io/maven/`; mạng nội bộ chặn host này thì cần mirror qua Nexus/Artifactory.
