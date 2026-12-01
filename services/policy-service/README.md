# Policy Service

Java 21 + Spring Boot 3 + Maven. Sở hữu hợp đồng và lịch kỳ phí. `DuePremiumJob` quét kỳ đến hạn (`FOR UPDATE SKIP LOCKED`), phát `PremiumDue` qua Outbox; `PaymentResultConsumer` nhận `PaymentSucceeded` / `PaymentFailed` qua Inbox và cập nhật kỳ phí, trạng thái hợp đồng (ACTIVE / GRACE / LAPSED).

```bash
mvn -B verify
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

Migration: `src/main/resources/db/migration` V1-V4. Package giống Payment, thêm `adapter.in.scheduler`.
