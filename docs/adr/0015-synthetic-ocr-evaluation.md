# ADR-0015: Đánh giá OCR hóa đơn bằng bộ dữ liệu tổng hợp có đáp án theo cấu tạo

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-06
- **Người quyết định:** Thien

## Bối cảnh

Module 1 (OCR hóa đơn, ADR-0009) dùng Vision LLM để đọc ảnh hóa đơn viện phí và sửa xe. Trước khi nối model thật, cần đo được model đọc đúng bao nhiêu và sai ở đâu. Vướng mắc:

- Không có hóa đơn thật. Dữ liệu thật chứa PII và dữ liệu sức khỏe nên không được đưa vào repo (GĐ-1, ADR-0009).
- Vision LLM có thể sai một cách tự tin. Ví dụ: trả cùng một con số cho tiền bằng số và tiền bằng chữ dù trên giấy hai số khác nhau (CARLAR, 2026).
- Độ tin cậy do model tự khai phân biệt đúng/sai kém (AUC khoảng 0,69). Tín hiệu đo từ bên ngoài model tốt hơn nhiều (AUC khoảng 0,9; ExtractConf).
- Hiện chỉ có 2 hóa đơn mẫu (H1, H4) dạng JSON, chưa có ảnh.

## Quyết định

Chúng ta sẽ xây bộ đánh giá **trước** khi nối model thật (tuần 5); adapter Gemini/Ollama làm ở tuần 6. Thiết kế chi tiết: `docs/plans/2026-12-05-ocr-eval-dataset-design.md`.

1. **Đáp án đúng theo cấu tạo.** Mỗi hóa đơn bắt đầu từ một đặc tả JSON, rồi được render ra HTML và PNG, sau đó làm biến dạng (phối cảnh, nền giấy, bóng đổ, mờ, nén JPEG).
   - Đáp án là chữ in trên ảnh, kể cả khi hóa đơn đã bị sửa.
   - LLM không bao giờ tạo hay sửa đáp án.
2. **Nhãn giả mạo ghi kẻ giả mạo đã sửa gì, kèm danh sách mã lỗi bộ kiểm tra phải báo.** Danh sách này lấy từ định nghĩa của từng loại giả mạo, không lấy bằng cách chạy bộ kiểm tra, để bộ kiểm tra không tự chấm điểm chính mình.
3. **Bộ kiểm tra cứng nằm trong `domain`**, viết bằng code thuần và `Decimal`. Nó kiểm số học từng dòng, tổng, thuế, tiền bằng chữ khớp tiền bằng số, và ngày.
   - Nó chỉ phát hiện và trả mã lý do, không bao giờ sửa giá trị đã đọc.
4. **Extractor giả có các kiểu lỗi đọc cố ý**, trong đó có lỗi kiểu CARLAR. Mục đích là chứng minh bộ chấm điểm nhìn thấy loại lỗi mà bộ kiểm tra bỏ lọt.
5. **Bộ dữ liệu chỉ dùng nội bộ trong repo.** Ảnh không commit; bộ sinh tất định theo seed.
6. **Mọi báo cáo chấm điểm phải in cảnh báo:** điểm đo trên ảnh tổng hợp có thể cao hơn thực tế.

## Hệ quả

- Tích cực:
  - Có số đo trước khi chọn model; tuần 6 chỉ thay extractor rồi đọc số.
  - Độ chính xác, tỷ lệ bắt giả mạo và tỷ lệ lọt qua đều tái lập được bằng một lệnh.
  - Bộ kiểm tra cứng dùng lại được khi chạy thật, không chỉ để đánh giá.
- Tiêu cực / chi phí:
  - **Điểm lạc quan.** Ảnh mô phỏng sạch hơn ảnh chụp thật về ánh sáng, nếp gấp, mực in và camera. Không có ảnh in rồi chụp lại để đối chứng (Thien chốt 05/12/2026).
  - Thêm công cụ ngoài runtime: Jinja2, Playwright Chromium, Pillow, numpy (nhóm `datagen`, không vào image Docker). CI cài thêm Chromium cho bài kiểm tra render.
  - Mẫu hóa đơn do mình tự vẽ, nên model có thể quen bố cục. Có 3 template, chưa đa dạng như hóa đơn thật.
- Việc phải làm kèm theo:
  - Tuần 6: adapter thật; đọc hai lần (tiền bằng chữ và bằng số tách riêng); điểm tin cậy do code tính và ECE; port tra cứu hóa đơn điện tử giả lập.
  - Tuần 6: cập nhật ADR-0009 để chặn ảnh không mang nhãn `SYNTHETIC` trước khi gửi lên Gemini.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Nối model thật và kiểm tra ba lớp ngay tuần 5 | Khoảng 1,5 tuần; đổi hợp đồng OpenAPI sớm; không có nền để so số đo |
| Một lần gọi model, dùng độ tin cậy tự khai, đánh giá trên H1/H4 | Mẫu quá nhỏ, và độ tin cậy tự khai là tín hiệu yếu nhất theo nghiên cứu |
| Dùng bộ dữ liệu công khai (hóa đơn tiếng Anh, biên lai bán lẻ) | Khác bố cục hóa đơn điện tử Việt Nam, không có nhãn giả mạo, không có tiền bằng chữ tiếng Việt |
| In hóa đơn rồi chụp bằng điện thoại | Tốn công, khó tái lập; Thien chọn mô phỏng và ghi rõ giới hạn |
| Để LLM sinh hóa đơn và đáp án | Đáp án có thể sai mà không ai biết; vi phạm nguyên tắc AI không tự chấm mình |

## Câu trả lời phỏng vấn (1-2 câu)

> Chưa có hóa đơn thật thì không đo được model, nên tôi sinh hóa đơn từ JSON để biết chắc đáp án đúng, và gắn nhãn giả mạo theo việc kẻ gian đã sửa gì. Báo cáo luôn ghi rằng điểm trên ảnh mô phỏng có thể cao hơn thực tế, và chỉ số tôi theo dõi sát nhất là tỷ lệ hồ sơ sai mà không bị kiểm tra nào bắt được.
