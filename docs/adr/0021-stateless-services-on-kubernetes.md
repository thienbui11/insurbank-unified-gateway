# ADR-0021: Kubernetes chỉ chạy bốn service, và mỗi lần triển khai đi theo một thứ tự cố định

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-25
- **Người quyết định:** Thien

## Bối cảnh

Bốn service đã có image chạy được, nhưng chưa có gì chứng minh hệ thống chịu được việc hằng ngày của Kubernetes: thay pod, quay lui, mất pod giữa lúc trừ tiền. Ba điểm trong thiết kế cũ cản việc đó:

- Service tự chạy migration lúc khởi động. Migration hỏng chỉ lộ ra khi pod mới đã lên, migration lâu thì pod bị giết vì quá hạn khởi động.
- Producer không tự đăng ký schema (ADR-0020), nên phải có một bước làm việc đó trước khi pod bản mới chạy. Trước đây bước này chỉ nằm trong tài liệu.
- Bản nháp manifest có HPA và chạy cả PostgreSQL, Kafka trong cụm.

## Quyết định

1. **Cụm chỉ chạy bốn service không giữ dữ liệu.** PostgreSQL, Kafka, Redis, Schema Registry, Keycloak ở ngoài cụm; pod gọi chúng qua Service không selector kèm EndpointSlice. Ở máy và CI, phần ngoài đó là Docker Compose; ở production là dịch vụ có người vận hành riêng, và chỉ EndpointSlice thay đổi.
2. **Triển khai có thứ tự: schema → migration → thay pod**, dừng ở bước hỏng đầu tiên (`infra/k8s/deploy.py`).
   - Migration là Job chạy lớp `MigrateDatabase` từ **chính image sắp triển khai**, và không tự chạy lại khi hỏng. Pod đặt `spring.flyway.enabled=false`.
   - Migration phải chạy được với **bản code liền trước**: trong lúc thay pod, và sau khi `kubectl rollout undo`, code cũ dùng schema mới. Bỏ một cột cần hai lần phát hành: lần đầu code thôi dùng, lần sau mới xóa. Quay lui không bao giờ quay lui database.
   - Image được ghim theo nội dung, không có tag `latest`.
3. **Không dùng HPA.** Payment và Policy nhận việc từ Kafka với 3 partition, và mỗi pod đã mở sẵn 3 consumer cho mỗi topic (`concurrency: 3`). Từ pod thứ hai trở đi, thêm pod không xử lý được nhiều sự kiện song song hơn; chạy hai pod là để mất một pod vẫn còn pod kia. Mỗi pod giữ tối đa 20 kết nối, 5 pod là chạm giới hạn 100 mặc định của PostgreSQL. Tăng số pod theo CPU sẽ làm hỏng database trước khi tăng được tốc độ thu phí.
4. **Gateway chạy một pod.** Phiên đăng nhập nằm trong bộ nhớ, pod thứ hai sẽ làm người dùng bị đăng xuất ngẫu nhiên.

## Hệ quả

- Tích cực: migration hỏng thì pod đang chạy giữ nguyên. Quay lui chỉ là thay image, không đụng dữ liệu. Cụm nhẹ, chạy được trong CI ở mỗi lần đổi hạ tầng, nên ba việc ở phần Bối cảnh (thay pod, quay lui, mất pod giữa lúc trừ tiền) được thử lại bằng `infra/k8s/scenarios.py` thay vì chỉ được lập luận.
- Tiêu cực: cụm local không thử được việc vận hành Kafka hay PostgreSQL trên Kubernetes. Triển khai mất thêm thời gian cho Job migration kể cả khi không có gì để migrate.
- Thay Gateway là người dùng phải đăng nhập lại.
- Xem lại điều 3 khi số partition tăng và có số đo cho thấy CPU của service là chỗ nghẽn; khi đó co giãn theo độ trễ consumer, không theo CPU. Xem lại điều 4 khi phiên được chuyển sang Redis.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Chạy cả hạ tầng trong cụm (StatefulSet hoặc operator) | Tốn RAM gấp đôi ở máy và CI, để thử một thứ mà đa số ngân hàng giao cho đội khác hoặc dịch vụ quản lý sẵn |
| Migration bằng initContainer | Chạy lại ở mỗi pod và mỗi lần pod khởi động lại. Hỏng thì pod mới kẹt, lỗi nằm trong log của initContainer |
| Để service tự migrate lúc khởi động | Như bối cảnh. Vẫn giữ cho máy local và test, nơi tiện quan trọng hơn |
| Helm | Chưa cần đóng gói cho người khác cài. Kustomize có sẵn trong `kubectl` và đủ cho hai overlay |

## Câu trả lời phỏng vấn

> Mỗi lần triển khai đăng ký schema, rồi migrate, rồi mới thay pod, và migration luôn phải chạy được với bản code trước đó. Nhờ vậy quay lui chỉ là đổi image, không bao giờ phải quay lui database đang chứa tiền của khách.
