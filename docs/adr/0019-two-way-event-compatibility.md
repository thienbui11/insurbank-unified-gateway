# ADR-0019: Hợp đồng sự kiện phải tương thích hai chiều, và chặt hơn mức FULL của Registry

- **Trạng thái:** Supersedes ADR-0004 (chỉ mức tương thích; Avro, Schema Registry và cách đặt tên subject giữ nguyên)
- **Ngày:** 2026-12-25
- **Người quyết định:** Thien

## Bối cảnh

ADR-0004 chọn mức BACKWARD: schema mới đọc được dữ liệu cũ. Mức này chỉ an toàn khi mọi consumer nâng cấp trước producer. Ở đây không làm được:

- Payment và Policy vừa gửi vừa nhận sự kiện của nhau, nên không có thứ tự nâng cấp nào mà bên nhận luôn đi trước.
- Lúc rolling deploy, pod cũ và pod mới của cùng một service chạy cùng lúc.

Kiểu gốc của Avro cũng không nói hết ý nghĩa của dữ liệu. Tiền là `bytes` kèm `scale`, và luật tương thích của Avro không nhìn `scale`. Đã thử bằng Avro Java 1.12.0: bên gửi đổi sang `decimal(19,0)` và gửi 500.000 đồng, consumer cũ đọc thành 5.000 đồng, không có lỗi nào.

## Quyết định

1. **Schema Registry đặt mức `FULL`**: bản mới và bản cũ phải đọc được của nhau.
2. **`contracts/check.py` so từng `.avsc` với bản trên `main`**, chạy trong CI của mọi PR đụng tới `contracts/`. Chặt hơn FULL: không đổi kiểu của field đang có, kể cả `logicalType`, `precision`, `scale`; không bỏ `default`; không đổi `namespace`; không xóa hợp đồng.
3. **Hook của Claude Code dùng chung bộ luật đó**, để trên máy và trên CI không lệch nhau.
4. **Không so được với `main` thì đỏ.** Coi như hợp đồng mới thì mọi thay đổi đều được báo sạch.
5. Cần phá vỡ thật thì tạo schema ở namespace `com.insurbank.events.v2` và topic `.v2`, chạy song song như ADR-0004.

Đối chiếu 16 kiểu thay đổi trên `PaymentFailed` với Avro Java và với Schema Registry 7.9.1 ở mức FULL (25/12/2026): không có thay đổi nào hai bên kia chặn mà `check.py` cho qua. Năm thay đổi Registry cho qua mà `check.py` chặn: đổi `scale`, đổi `precision`, bỏ `logicalType`, bỏ `default`, đổi `namespace`.

## Hệ quả

- Tích cực: Payment và Policy deploy theo thứ tự nào cũng được; không đọc sai số tiền mà không ai biết.
- Tiêu cực: chặt hơn mức cần thiết với vài thay đổi vô hại, VD `int` viết thành `{"type": "int"}`. Field bắt buộc đã phát hành thì phải giữ cho tới `.v2`.
- Giới hạn: chỉ so với bản mới nhất trên `main`. Xóa một field tùy chọn rồi về sau thêm lại cùng tên với kiểu khác thì không bị bắt.
- Ngừng hẳn một topic: xóa `.avsc` và thêm tên file vào `RETIRED` trong `contracts/check.py` ở cùng PR.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Giữ BACKWARD, quy định thứ tự deploy | Không có thứ tự nào đúng cho hai service gửi nhận chéo |
| Chỉ dùng Registry thật trong CI, mức FULL | Không thấy lỗi `scale`; phải bật Kafka và Registry chỉ để so hai file |
| Thư viện `avro` của Python | Cũng không thấy lỗi `scale`; hook chỉ chạy bằng thư viện chuẩn nên sẽ có hai bộ luật |

## Câu trả lời phỏng vấn

> Hai service vừa gửi vừa nhận sự kiện của nhau nên BACKWARD không đủ, tôi dùng FULL. CI còn chặt hơn Registry, vì Registry cho qua việc đổi số chữ số thập phân của số tiền, và consumer cũ sẽ đọc 500.000 thành 5.000 mà không báo lỗi.
