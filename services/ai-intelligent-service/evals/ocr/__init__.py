"""Bộ chấm điểm OCR hóa đơn (thiết kế OCR, mục 5.8; ADR-0015).

Đọc một bộ dữ liệu đã build bởi `evals.datagen`, cho từng tài liệu đi qua một `VisionExtractorPort`,
chạy bộ kiểm tra cứng `validate()` rồi đo độ chính xác và độ an toàn. Code thuần, không cần trình
duyệt; chỉ dùng thư viện chuẩn và `insurbank_ai`.
"""
