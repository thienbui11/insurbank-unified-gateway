# ADR-0010: Fraud Score deterministic, LLM chỉ góp tối đa 10 điểm

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-01
- **Người quyết định:** Thien

## Bối cảnh

Điểm rủi ro gian lận ảnh hưởng trực tiếp tới việc chi tiền. Ngân hàng và bảo hiểm cần giải trình từng quyết định cho kiểm toán và khách hàng; cùng một hồ sơ chạy hai lần phải ra cùng một điểm.

## Quyết định

```text
FraudScore = min(100, Σ w_i (tín hiệu quy tắc) + min(10, s_LLM))
```

- Tín hiệu quy tắc (`DUP_INVOICE`, `SUM_MISMATCH`, `PLATE_MISMATCH`, `PROMPT_INJECTION`, `EINVOICE_MISMATCH`, ...) được tính bằng code Python trong `domain/fraud.py`, mỗi tín hiệu có `code`, `weight`, `evidence`.
- LLM chỉ **đề xuất** tín hiệu dạng tường thuật (`LLM_NARRATIVE`) và bị chặn tối đa 10 điểm.
- Ngưỡng: `< 30` xử lý tự động; `30-59` chuyển người duyệt (`MANUAL_REVIEW`); `≥ 60` chuyển bộ phận điều tra gian lận (`SIU_REFERRAL`), không chi tiền.
- Trọng số và ngưỡng là giả định để demo, sẽ hiệu chỉnh bằng dữ liệu (đánh dấu **[GĐ-8]** trong tài liệu mock data).
- `approved_amount` luôn bị kiểm tra cứng sau LLM: `≤ total_amount` và `≤ hạn mức còn lại`.

## Hệ quả

- Tích cực: tái lập được, giải trình được, kiểm thử bằng unit test không cần gọi LLM.
- Tiêu cực: quy tắc cần bảo trì; tín hiệu mới phải viết code.

## Câu trả lời phỏng vấn

> LLM đọc và đề xuất, code tính điểm và quyết định ngưỡng. Như vậy mỗi điểm số đều truy được về một tín hiệu có bằng chứng.
