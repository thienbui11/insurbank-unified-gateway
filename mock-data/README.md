# Mock data

**Toàn bộ dữ liệu ở đây là giả lập.** Tên người, mã số thuế, số hợp đồng, biển số, tài khoản đều hư cấu. Đây là dữ liệu duy nhất được phép gửi lên Gemini free tier (ADR-0009).

Giải thích nghiệp vụ đầy đủ: [docs/claim-mock-data.md](../docs/claim-mock-data.md).

```text
mock-data/
├── policy-rules/
│   ├── SK-2026.1.md            # Quy tắc "An Tâm Sức Khỏe" (nguồn để render PDF, nạp pgvector)
│   └── XE-2026.1.md            # Quy tắc "An Tâm Xe"
├── price_reference.csv          # Bảng giá tham chiếu (phát hiện thổi phồng chi phí)
├── claims/
│   ├── golden_cases.json        # 12 ca có kết quả kỳ vọng: nguồn cho test + evals
│   ├── invoices/                # Kết quả OCR kỳ vọng (InvoiceExtraction) cho các ca chi tiết
│   ├── transactions/            # Lịch sử giao dịch 3 tháng Java gửi sang (ca H5)
│   └── images/                  # Ảnh hóa đơn render bằng Playwright (không commit, xem .gitignore)
└── seed/
    ├── policy_seed.sql          # policy_db: sản phẩm, 12 hợp đồng, lịch kỳ phí
    └── payment_seed.sql         # payment_db: tài khoản + sổ cái ngân hàng giả lập, payment đã thu
```

## Cách dùng

1. Khởi động hạ tầng: `make infra-up`.
2. Chạy Policy Service và Payment Service (profile `local`) một lần để Flyway tạo bảng.
3. `make seed-local` để nạp `seed/*.sql`.
4. AI Service: script ingest (Tuần 6) render `policy-rules/*.md` thành PDF, chunk theo mã điều khoản, nạp vào pgvector với metadata `{product, clause_id, version, effective_from}`.

## Quy ước

- Ngày "hôm nay" của kịch bản demo cố định là **2026-11-15** để kết quả lặp lại được.
- Tiền là số nguyên VND, không có phần lẻ.
- Id là UUIDv7 viết tay theo mẫu `0193f000-0000-7000-8000-000000000NNN` để dễ đọc khi debug.
- Trọng số Fraud Score và ngưỡng là giả định để demo (**[GĐ-8]**), sẽ hiệu chỉnh bằng dữ liệu.
