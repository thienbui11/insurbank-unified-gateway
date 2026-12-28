# Portfolio tuần 12: README kể được dự án trong một phút

- **Ngày:** 27/12/2026
- **Trạng thái:** Thien chọn phương án A ngày 27/12/2026. Thien duyệt thiết kế và cho làm PR 1 cùng ngày.

## 1. Vấn đề

Dự án có bằng chứng tốt nhưng README giấu nó đi. README hiện dài 4.114 từ, mở đầu bằng một đoạn trạng thái 516 từ còn ghi "Week 10 of 12". Kết quả mạnh nhất (giết pod khi ngân hàng vừa trừ tiền) nằm sau khoảng 3.500 từ, trong một ô của bảng quyết định. Không có ảnh nào của trang nộp và duyệt hồ sơ. Khoảng 76 câu hỏi phỏng vấn nằm rải rác trong gần 30 PR.

Ba người dùng, ba nhu cầu:

| Ai | Có bao lâu | Cần gì |
| --- | --- | --- |
| Nhà tuyển dụng | 1 phút | Dự án làm gì, dùng công nghệ gì, có thật không |
| Người phỏng vấn kỹ thuật | 10 phút | Bài toán khó ở đâu, giải thế nào, bằng chứng nằm ở file nào |
| Thien | Trước buổi phỏng vấn | Luyện kể, và mở đúng bằng chứng khi bị hỏi xoáy |

## 2. Mục tiêu và giới hạn

1. Màn hình đầu của README trả lời được câu hỏi của nhà tuyển dụng, không cần cuộn.
2. Mỗi lời khẳng định có cách đã thử và link tới bằng chứng. Không dùng số chưa đo.
3. README còn tối đa 1.200 từ. Phần bị cắt được chuyển chỗ, không mất.
4. Thien có một trang luyện khoảng 10 câu chuyện.

Không làm: trang web giới thiệu riêng, demo trên mạng, tính năng mới, dịch ADR sang tiếng Anh.

## 3. Các phương án

- **A. README gọn, có hình, kèm bộ luyện riêng (đã chọn).** Đủ cho cả ba người dùng, chỉ phải giữ một nơi công khai. Đổi lại phải chạy demo có AI một lần để quay hình.
- **B. A cộng trang GitHub Pages.** Đẹp hơn khi gửi CV, nhưng thêm một nơi phải cập nhật và ít giá trị cho vị trí backend.
- **C. Chỉ rút gọn README.** Nhanh nhất, nhưng không ai thấy sản phẩm chạy và Thien vẫn phải tự gom câu hỏi.

## 4. README mới (tiếng Anh)

| Phần | Nội dung |
| --- | --- |
| Mở đầu | Một câu nói dự án làm gì, một dòng công nghệ, huy hiệu trạng thái CI của `e2e` và `k8s-ci` |
| Ảnh động | Một hồ sơ đi từ lúc nộp tới lúc chi tiền (mục 5) |
| What is proven | Bảng bốn lời hứa dưới đây |
| How it works | Sơ đồ hiện có và năm dòng kể một lần thu phí |
| Decisions worth a question | Sáu quyết định: chống trừ trùng (0006), hai transaction ngắn (0007), một hóa đơn một lần chi (0017), Fraud Score bằng code (0010), đổi hợp đồng sự kiện (0019, 0020), triển khai có thứ tự (0021). Link tới danh sách 21 ADR |
| What this is not | Ngân hàng giả lập, dữ liệu tổng hợp, Kafka một broker, AI chạy CPU nên chậm, điểm đánh giá AI không phải độ chính xác trên hóa đơn thật |
| Run it | Vài lệnh ngắn, link tới hướng dẫn đầy đủ |
| Repository | Bản đồ thư mục rút gọn, link tới README từng phần |

**Bảng "What is proven".** Mọi số đã có trong báo cáo của repo:

| Lời hứa | Đã thử thế nào | Bằng chứng |
| --- | --- | --- |
| Không trừ tiền hai lần | Giết mọi tiến trình Payment ngay sau khi ngân hàng trừ tiền, 5 lượt: 15 kỳ đã bị trừ, không kỳ nào bị trừ lại | `infra/k8s/README.md` |
| Không chi quá hạn mức | 50 luồng tranh nhau duyệt hai hồ sơ khi hạn mức còn 8.000.000 đồng: tổng chi đúng 8.000.000 | `ClaimApprovalApiIT` |
| Không mất sự kiện | Tắt Kafka khi có hai kỳ phí đang chờ thu: cảnh báo sau 2 phút 25 giây, Kafka lên lại thì mỗi kỳ được thu đúng một lần | `docs/evals/2026-12-observability-week11.md` |
| AI không quyết định tiền | Hóa đơn có câu lệnh ẩn gửi cho AI: bị đánh dấu, số tiền vẫn do code tính, người duyệt quyết định | `docs/evals/2026-12-claim-demo-week10.md`, ca E3 |

**Phần chuyển đi:**

| Phần của README cũ | Số từ | Về đâu |
| --- | --- | --- |
| Đoạn trạng thái | 516 | Bỏ. README từng service đã có; câu nào chưa có thì chuyển vào đó |
| Claim demo runbook | 1.417 | `docs/demo/README.md` |
| Running locally | 388 | `infra/README.md`, README gốc giữ vài lệnh chính |
| Monitoring, hai ảnh dashboard | 297 | `infra/observability/README.md` |
| Key decisions | 558 | Bảng ở `docs/adr/README.md` đã đủ 21 ADR. Hai dòng không có ADR (image, đăng nhập) về README của phần đó |
| Payment Service highlights | 204 | `services/payment-service/README.md` |

Các file mới tên `README.md` nên viết tiếng Anh, đúng quy ước. Sửa mọi link đang trỏ tới phần đã chuyển (`CLAUDE.md`, README của Gateway và Kubernetes, báo cáo demo).

## 5. Ảnh động

**Dùng ca E3** (hóa đơn có câu lệnh ẩn gửi cho AI). Một ca cho thấy đủ cả luồng: AI đọc ảnh, phát hiện câu lệnh, code vẫn tính ra 960.000 đồng, người duyệt đồng ý, tiền được chi. H1 tự duyệt nên không thấy vai trò của con người; H5 mất 27 phút trên máy này.

- Năm khung hình chụp từ trang thật, chạy với AI thật trên máy, chú thích tiếng Anh vì giao diện là tiếng Việt: nộp hóa đơn → AI đọc → tín hiệu gian lận và số tiền → người duyệt → chi xong.
- Chú thích nói rõ đã cắt thời gian chờ (lần đo trước: khoảng 10 phút trên CPU). Không dựng khung hình giả.
- Rộng khoảng 1.000 px, dưới 2 MB, có chữ mô tả thay thế. Đặt ở `docs/images/`.
- Công cụ có sẵn trong dự án (Playwright, Pillow), không tải thêm.

**Cần từ Thien:** mở Docker và đóng bớt ứng dụng khoảng 40 phút. Lúc viết bản này máy còn trống 1,5 trong 15,7 GB RAM.

**Rủi ro:** lần chạy tuần 10, E3 duyệt xong nhưng chi thất bại vì thiếu tài khoản giả lập. Dữ liệu mẫu đã sửa ngày 21/12 và có test, nhưng chưa chạy lại E3 với AI thật. Nếu vẫn hỏng thì đó là lỗi phải sửa trước khi quay.

## 6. Bộ luyện phỏng vấn (tiếng Việt, ngoài repo)

Để ngoài repo vì repo công khai: nhà tuyển dụng đọc trước câu trả lời soạn sẵn thì buổi phỏng vấn mất hay. Đề xuất một trang riêng trên claude.ai, chỉ Thien xem được, mở được trên điện thoại, câu trả lời ẩn cho tới khi bấm. Nếu Thien không muốn đưa lên claude.ai thì làm một file ở máy.

Mỗi câu chuyện gồm: câu hỏi mở đầu, trả lời trong 30 giây, kể trong 2 phút, ba câu hỏi xoáy, bằng chứng để mở trên màn hình, và giới hạn phải nói thật.

1. Không trừ tiền hai lần: ba lớp, lớp nào giữ tính đúng (PR 2)
2. Pod chết khi ngân hàng đã trừ tiền (PR 59)
3. Không mất sự kiện giữa DB và Kafka, kể cả khi Kafka chết (PR 3, 51)
4. Hai hồ sơ cùng lúc, và một hóa đơn nộp ở hai hợp đồng (PR 33, 42)
5. Điều tra lỗi: sự kiện chi tiền kẹt gần 3 phút vì luồng ảo (PR 44, 45, 46)
6. Dùng AI mà vẫn kiểm toán được: Fraud Score bằng code, câu lệnh ẩn trong hóa đơn (ADR-0010)
7. Đánh giá AI khi không có dữ liệu thật, và khi nào chuyển sang model dự phòng (ADR-0015, 0016)
8. Đổi hợp đồng sự kiện mà Schema Registry vẫn cho qua (PR 55, 56)
9. Cảnh báo báo lag bằng 0 trong khi message đang kẹt (PR 51)
10. Quay lui một bản lỗi khi database đã migrate (PR 58)

Kèm lời giới thiệu dự án trong 1 phút và kịch bản demo 6 phút dùng các hồ sơ đã chạy sẵn.

## 7. Trang GitHub của repo

Hiện chưa có mô tả và chủ đề. Đề xuất, chỉ đặt khi Thien đồng ý:

- **Mô tả:** `Bancassurance payment gateway: collects insurance premiums from bank accounts, built and tested so nobody is charged twice, and pays AI-assessed claims.`
- **Chủ đề:** `java`, `spring-boot`, `kafka`, `postgresql`, `redis`, `outbox-pattern`, `idempotency`, `microservices`, `hexagonal-architecture`, `testcontainers`, `kubernetes`, `keycloak`, `python`, `fastapi`, `rag`, `fintech`, `insurtech`

README không ghi email hay số điện thoại.

## 8. Kiểm chứng

- Mỗi đoạn của README cũ có nơi mới, hoặc đã có sẵn ở nơi khác. Đối chiếu từng đoạn trước khi xóa.
- Mọi link và neo trong các file Markdown đã sửa đều mở được.
- Mọi lệnh trong phần "Run it" và hai file hướng dẫn mới đã được chạy thử hoặc giữ nguyên từ bản cũ.
- Xem README trên GitHub ở khổ máy tính và điện thoại, nền sáng và nền tối.
- Mọi con số khớp với báo cáo nguồn.

## 9. Chia việc

1. **PR 1:** README mới, chuyển các phần, sửa link. Không cần chạy gì trên máy Thien. Chưa có ảnh ở đầu trang cho tới PR 2 (mục 10).
2. **PR 2:** ảnh động E3, sau một lần chạy demo thật.
3. **Bộ luyện phỏng vấn:** ngoài repo, làm sau PR 1.
4. **Mô tả và chủ đề GitHub:** đặt sau khi PR 1 vào `main`.

## 10. Điểm lệch khi hiện thực PR 1

- **Không dùng tạm ảnh dashboard ở đầu README.** Ảnh chụp lúc cố tình gây lỗi nên có ô đỏ to "charged twice: 1", nằm ngay dưới câu "không ai bị trừ tiền hai lần". Ảnh vẫn ở `infra/observability/README.md`, nơi có lời giải thích.
- **README cũ quảng cáo hai thứ chưa có trong code:** chào bán chéo, và AI Service nhận `PaymentSucceeded` từ Kafka. Mới có hợp đồng API, prompt nháp và gói rỗng. README mới ghi ở "What this is not"; README của AI, Payment, `contracts/` và `docs/architecture.md` cũng đã sửa.
- **Bằng chứng "15 kỳ"** trước đây chỉ có trong thiết kế Kubernetes, nay ghi thêm vào `infra/k8s/README.md` để người đọc tiếng Anh kiểm được.
- **Reviewer độc lập không thấy con số nào sai nhưng chỉ ra chỗ nói quá.** Đã sửa: số tiền do code của AI Service tính, Java cắt theo hạn mức và quyết định (trước ghi "Java quyết định tiền"); lời hứa thứ tư đổi thành "The model never sets the amount"; thêm giới hạn quan trọng nhất là hệ thống cần ngân hàng trả lời được "đã nhận lệnh chưa" và từ chối lệnh hết hạn (ADR-0012); ghi rõ lần đo 12 ca bỏ qua bước đọc ảnh.
- **Các phần chưa có code được ghi là chưa có** ở `docs/architecture.md`, `contracts/README.md`, `mock-data/README.md`: tracing OpenTelemetry, API tra cứu hợp đồng, bước dựng PDF điều khoản.
- **Lỗi có sẵn trong hướng dẫn demo:** lệnh PowerShell nạp `.env` giữ cả chú thích cuối dòng, nên AI Service không khởi động (`CLAUSE_RETRIEVAL` thành `hybrid   # lexical | hybrid`). Đã tái hiện và sửa.
- **Lỗi có sẵn:** sơ đồ luồng bồi thường ở `docs/architecture.md` không vẽ được trên GitHub, vì Mermaid coi dấu `;` là hết câu lệnh. Đã sửa; mọi sơ đồ trong repo đều đọc được.
- **Sơ đồ ở README xếp dọc.** Xem trên GitHub thật mới thấy cụm nút phóng to của GitHub che mất ô "Bank, simulated" khi sơ đồ nằm ngang.

## 11. Điểm lệch khi hiện thực PR 2 (ảnh động)

- **Khung hình form nộp được chụp lại sau.** Máy bị tắt giữa lượt chạy rồi thư mục tạm bị dọn, mất ảnh form gốc. Ảnh trong README là cùng trang, cùng hóa đơn, điền lại ngày 28/12 nhưng không nộp. Bốn bước sau lấy từ chính hồ sơ đã được chi tiền.
- **Mỗi khung là các mảnh cắt từ ảnh chụp, không phải nguyên trang.** Trang thật rộng 1.360 và dài khoảng 2.100 px, thu về bề rộng README thì không đọc được. Chỉ thêm tiêu đề, nhãn tiếng Anh và ô viền cam; không vẽ lại nội dung trang.
- **Ảnh rộng 1.600 px, hiển thị khoảng 1.000 px** để chữ nét trên màn hình mật độ cao; 451 KB.
- **Reviewer độc lập bắt được một chú thích sai.** Khung cuối ghi "Java kiểm hạn mức năm", nhưng E3 là quyền lợi ngoại trú, không có hạn mức năm trong dữ liệu mẫu. Đã đổi thành "Java có tiếng nói cuối cùng về số tiền". Chữ "order" cũng đổi thành "instruction", vì cạnh hóa đơn dễ hiểu thành đơn đặt hàng.
- **Chạy kèm H4, M4, H5** vì ba ca này cũng chưa chạy lại từ 20/12; kết quả ở [báo cáo tuần 10](../evals/2026-12-claim-demo-week10.md).
