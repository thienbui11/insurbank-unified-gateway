# Policy Service

Java 21 + Spring Boot 3 + Maven. Owns policies and premium schedules. `DuePremiumJob` scans for due installments (`FOR UPDATE SKIP LOCKED`) and publishes `PremiumDue` through the outbox; `PaymentResultConsumer` receives `PaymentSucceeded` / `PaymentFailed` through the inbox and updates the installment and the policy status (ACTIVE / GRACE / LAPSED).

> Status: scaffolded (migrations, package layout, ArchUnit rules). Business code is next.

```bash
mvn -B verify
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

Migrations: `src/main/resources/db/migration` V1-V4. Packages follow Payment Service, plus `adapter.in.scheduler`.
