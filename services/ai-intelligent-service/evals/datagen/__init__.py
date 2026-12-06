"""Bộ sinh hóa đơn tổng hợp có đáp án theo cấu tạo (thiết kế OCR, mục 5.7).

Đặc tả JSON (đáp án) → HTML (Jinja2) → PNG (Playwright) → biến dạng (Pillow/numpy).

Quy tắc import: chỉ `render_png` được import `playwright`, chỉ `degrade` được import `PIL`/`numpy`.
Các module còn lại chỉ dùng thư viện chuẩn, `jinja2` và `insurbank_ai.domain`, để unit test mặc định
chạy được với nhóm `dev`.
"""
