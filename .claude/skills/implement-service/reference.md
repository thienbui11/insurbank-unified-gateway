# Tham chiếu cho /implement-service

## Use case → tài liệu phải đọc

| Use case | Service | ADR | Bảng / file chính |
| --- | --- | --- | --- |
| `auto-debit` (`ExecuteAutoDebitService`) | payment | 0006, 0007, 0008 | `payment`, `payment_status_history`, `idempotency_key`, `mock_core_bank.*` |
| `create-payment-api` (`POST /payments`) | payment | 0006 | `idempotency_key`, `contracts/openapi/payment.yaml` |
| `premium-due-consumer` | payment | 0005, 0006 | `processed_event`, `PremiumDue.avsc` |
| `outbox-relay` | payment, policy | 0004, 0005 | `outbox_event` |
| `reconciliation-job` (UNKNOWN/PROCESSING treo) | payment | 0007 | `ix_payment_reconcile`, `debit_request` |
| `transaction-summary` (3 tháng, cross-sell) | payment | 0008 | `ledger_entry` (partition) |
| `due-premium-job` | policy | 0005, 0006 | `premium_schedule`, `ix_schedule_collectable`, `outbox_event` |
| `payment-result-consumer` | policy | 0005 | `processed_event`, `premium_schedule`, `policy_status_history` |
| `approve-claim` (trừ hạn mức + `ClaimApproved`) | policy | 0003, 0010 | (bảng hạn mức: thiết kế Tuần 6), `ClaimApproved.avsc` |

## Lộ trình Tuần 1-4 (gợi ý thứ tự)

1. Payment: `Money`, `IdGenerator` (UUIDv7), `Payment` + máy trạng thái → `auto-debit` với `MockCoreBankAdapter` → IT 50 luồng.
2. Payment: `create-payment-api` với Idempotency-Key.
3. Policy: `Policy`, `PremiumSchedule` → `due-premium-job` + outbox.
4. Hai bên: `outbox-relay`, `premium-due-consumer`, `payment-result-consumer`, Redis lock, `reconciliation-job`.

## Mẫu hai transaction ngắn (ADR-0007)

```java
public PaymentResult execute(ExecuteAutoDebitCommand cmd) {
    // TX1: ghi ý định. Trùng partial unique index → trả payment đang hiệu lực.
    Payment payment = tx.execute(s -> startOrGetActive(cmd));
    if (!payment.isProcessing()) {
        return PaymentResult.from(payment);          // đã xử lý trước đó: idempotent
    }
    // Ngoài transaction: không giữ connection khi chờ mạng
    BankDebitOutcome outcome = coreBank.debit(payment.id(), payment.debitAccountRef(), payment.amount());
    // TX2: kết quả + outbox + idempotency COMPLETED trong một commit
    return tx.execute(s -> complete(payment.id(), outcome));
}
```

`tx` là `TransactionTemplate` được inject. Không dùng hai method `@Transactional` trong cùng class (self-invocation không qua proxy).

## Definition of Done

- [ ] Domain không phụ thuộc framework; ArchUnit xanh.
- [ ] Tiền là `BigDecimal`/`Money`, so sánh bằng `compareTo`; id UUIDv7 từ `IdGenerator`; thời gian từ `Clock`.
- [ ] Không có lời gọi mạng nào nằm trong transaction DB.
- [ ] Sự kiện chỉ phát qua outbox; consumer có inbox cùng transaction.
- [ ] Vi phạm unique index được chuyển thành kết quả nghiệp vụ, có test.
- [ ] Entity JPA khớp migration (`ddl-auto: validate` không lỗi trong IT).
- [ ] Lỗi HTTP là `ProblemDetail`, không lộ stack trace/SQL; API tiền yêu cầu `Idempotency-Key`.
- [ ] Không log PII (số tài khoản, CCCD); log có `correlation_id`.
- [ ] Unit test (`*Test`) + IT (`*IT`), có test đồng thời cho bất biến tiền.
- [ ] OpenAPI / Avro cập nhật cùng PR nếu đổi hợp đồng.
- [ ] Không sửa migration đã có trên `main`.
- [ ] Ghi chú phỏng vấn trong báo cáo cuối.
