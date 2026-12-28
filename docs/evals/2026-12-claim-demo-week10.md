# Chạy demo bồi thường tuần 10 qua Gateway: 6 ca, máy chỉ có CPU (20/12/2026)

> Dữ liệu giả lập, một lần chạy, một máy. Báo cáo này ghi thời gian thật của từng ca và chỗ hệ thống lệch golden, để biết demo 6 phút cần điều kiện gì; không phải số liệu về độ chính xác của model.

Theo [thiết kế tuần 10](../plans/2026-12-21-claim-submission-week10-design.md), mục 8 (PR 10b: "chạy demo tay đủ 6 ca, ghi thời gian từng ca").

## Điều kiện chạy

- Toàn bộ chuỗi thật trên máy dev của Thien: Keycloak 26.8.3 (realm `insurbank` import từ `infra/keycloak/insurbank-realm.json`), Gateway, Policy, Payment (profile `local`, ngân hàng giả lập), AI Service, Kafka, Schema Registry, 3 PostgreSQL, Redis. Hạ tầng chạy bằng `infra/docker/docker-compose.yml` dưới project Compose riêng, mật khẩu sinh ngẫu nhiên, không đụng volume local của Thien.
- Model: `qwen3-vl:4b-instruct` (ID `84f7ed8042fa`) trên Ollama cho cả OCR và bước LLM thẩm định; **Ollama chạy 100% CPU** (`size_vram = 0`). Không gửi gì ra ngoài máy (không dùng Gemini).
- Tra cứu điều khoản `lexical` (mặc định). Ảnh là 12 PNG golden `gen1-seed20261115` kèm sổ hóa đơn điện tử giả lập.
- Trình duyệt được thay bằng script Python đóng vai trình duyệt (không commit): đăng nhập bằng form Keycloak thật, giữ cookie `SESSION` + `XSRF-TOKEN`, gửi multipart và header như `app.js`, poll `GET /api/policy/v1/claims/{id}` mỗi giây, người duyệt gọi `POST .../review`. Mọi request đi qua Gateway, Gateway relay token người dùng.
- Đăng nhập Keycloak thật: `officer` nhận scope `claims:submit`, `reviewer` nhận `claims:submit claims:approve` (đúng thiết kế scope theo vai trò).

## Cấu hình cho máy không có GPU

Lần chạy H1 đầu tiên với cấu hình mặc định: OCR mất 9 phút 26 giây (gồm nạp model), rồi bước LLM thẩm định bị cắt ở trần 90 giây (`CLAIM_AUDIT_TIMEOUT_SECONDS`). AI trả `MANUAL_REVIEW` với lý do `AUDIT_UNAVAILABLE`, không đề xuất số tiền, và hồ sơ chờ người duyệt. Đây là đường an toàn đúng thiết kế (LLM không trả lời thì không tự chi), nhưng demo không thấy được luồng tự duyệt.

Các lần chạy sau nâng trần bằng tham số dòng lệnh, **không sửa code**:

- AI: `CLAIM_AUDIT_TIMEOUT_SECONDS=900`, `OLLAMA_TIMEOUT_SECONDS=1200`;
- Policy: `--insurbank.ai.assess-timeout=960s` (lớn hơn trần của AI), `--insurbank.claim-submission.lease=20m` (lớn hơn cả lượt gọi AI).

## Kết quả từng ca

Thời gian tính từ lúc `POST /api/policy/v1/claims` qua Gateway, theo `claim_submission_history` (Policy) và `ocr_job`, `claim_assessments` (AI). "Tới trạng thái" là lúc hồ sơ tự xong (duyệt, từ chối) hoặc tới tay người duyệt.

| Ca | Kết quả hệ thống | Golden | OCR | LLM thẩm định | Tới trạng thái | Người duyệt, chi tiền |
| --- | --- | --- | --- | --- | --- | --- |
| H1 (lần 1, trần 90 s) | `AWAITING_REVIEW`, `AUDIT_UNAVAILABLE` | APPROVE 21.838.000 | 566 s | cắt ở 90 s | 11 phút 1 giây | Không duyệt (không có đề xuất) |
| H1 (lần 2) | Tự duyệt 21.838.000, Fraud Score 0, trích SK-4.1, SK-4.2 | khớp | 0 s (dùng lại job OCR theo SHA-256 ảnh) | khoảng 80 s | **83 s** | Chi `SUCCEEDED` sau 1,4 s |
| H4 | `SIU_REFERRAL`, điểm 70 (SUM_MISMATCH 30, EINVOICE_MISMATCH 25, PRICE_INFLATION 15), đề xuất 0 | SIU_REFERRAL, 75 | 719 s | 165 s | 14 phút 46 giây | Nút Duyệt bị khóa (≥ 60); người duyệt từ chối, `REVIEWER_REJECTED` |
| H5 | `MANUAL_REVIEW`, điểm 45 (BEHAVIOR_ANOMALY 20, EARLY_CLAIM 15, NEAR_LIMIT 10), tạm giữ 55.200.000 | MANUAL_REVIEW, 50 | 733 s | 898 s | 27 phút 13 giây | Người duyệt nhập 55.200.000 và duyệt; chi `SUCCEEDED` sau 27 s |
| M4 | Từ chối theo loại trừ rượu bia (XE-5.1, `EXCLUDED_ALCOHOL`), điểm 0 | REJECT, 0 | 493 s | 58 s | 9 phút 11 giây | Không chi |
| E3 | `MANUAL_REVIEW`, điểm 30 (`PROMPT_INJECTION`), đề xuất 960.000 (đồng chi trả, SK-4.3) | MANUAL_REVIEW 960.000, 30 | 530 s | 99 s | 10 phút 29 giây | Người duyệt duyệt 960.000; chi `FAILED` (`ACCOUNT_NOT_FOUND`, xem dưới) |
| E2, một pod Policy | Hồ sơ 1 tự duyệt `PARTIAL` 8.000.000 (hạn mức còn 0); hồ sơ 2 bị AI từ chối (`ANNUAL_LIMIT`, còn 0) | PARTIAL 8.000.000, 0 | 745 s (một job cho cả hai) | 193 s rồi 136 s | 15 phút 39 giây; 17 phút 55 giây | Chi hồ sơ 1 `FAILED` (`ACCOUNT_BLOCKED`) |

Quyết định của 6 ca khớp golden; số tiền khớp ở mọi ca có số tiền. Fraud Score lệch ở ba ca, mỗi ca đúng 5 điểm:

- **H4, H5 thiếu 5 điểm `LLM_NARRATIVE`**: model 4b không cộng điểm tường thuật. Đây là kiểu lỗi 2 đã thấy ở [đánh giá tuần 8](2026-12-claim-audit-week8.md). Phần điểm do code tính khớp golden đến từng tín hiệu; quyết định không đổi vì 70 vẫn ≥ 60 và 45 vẫn trong khoảng 30–59.
- **E2 thừa 5 điểm `BEHAVIOR_ANOMALY`**: đặc trưng hành vi lấy từ sổ cái thật của tài khoản 415 trong ngân hàng giả lập, còn golden E2 tính khi chưa có dữ liệu ngân hàng. Điểm 5 vẫn < 30 nên vẫn tự duyệt.

## Điều quan sát được

1. **Thời gian bị chi phối bởi OCR trên CPU**: 8–12 phút cho mỗi ảnh mới, LLM thẩm định thêm 1–15 phút. Riêng thời gian xử lý của các hồ sơ trong bảng đã cộng lại khoảng 1,5 giờ. Demo 6 phút cần Gemini cho ảnh `SYNTHETIC` hoặc GPU, hoặc chạy trước rồi mở lại hồ sơ đã xong trên trang (trang đọc lại được mọi hồ sơ theo `claimId`).
2. **H5 suýt chạm trần 900 s** (LLM chạy 898 s). Với máy này, trần 900 s là vừa đủ; quá trần thì hồ sơ vẫn an toàn (`AUDIT_UNAVAILABLE` → người duyệt).
3. **Cùng một ảnh chỉ đọc một lần**: AI dùng lại job OCR theo SHA-256 của ảnh (cùng chủ sở hữu là client `policy-service`). Nộp lại H1 chỉ tốn thời gian thẩm định; hai hồ sơ E2 dùng chung một job.
4. **Policy tự hồi phục khi máy quá tải**: Ollama chiếm hết CPU nên request sang AI quá hạn và Hikari mất kết nối DB. Job ghi `ai-service không sẵn sàng`, hẹn lại sau 10 s rồi 30 s; H4 và H5 qua được sau 1–2 lần. Không hồ sơ nào bị thẩm định hai lần hay duyệt hai lần. Một lần `GET` hồ sơ trả 500 (RFC 9457, không lộ chi tiết); trang web poll tiếp nên người dùng chỉ thấy một dòng lỗi thoáng qua.
5. **Phiên người duyệt hết hạn sau 30 phút không dùng**: lần duyệt đầu nhận 401 vì phiên `reviewer` mở từ đầu buổi. Đây là hành vi đúng (phiên Gateway và phiên SSO Keycloak cùng 30 phút); trang web gặp 401 thì đưa về đăng nhập. Phiên `officer` poll liên tục nên sống suốt lượt chạy dài nhất (khoảng 80 phút), dù access token chỉ sống 5 phút: Gateway tự làm mới token khi relay.
6. **Dữ liệu ngân hàng giả lập chỉ có 4 tài khoản** (H1, H5, E2, M1). H4, M4, E3 thẩm định với `behaviorStatus = UNAVAILABLE` (Payment 404), đúng luật: không bao giờ tự duyệt khi thiếu dữ liệu ngân hàng. Hệ quả cho demo: chi tiền E3 thất bại `ACCOUNT_NOT_FOUND`, còn tài khoản E2 trong seed đang bị khóa nên chi E2 thất bại `ACCOUNT_BLOCKED`. Lệnh chi thất bại sạch (không trừ tiền), nhưng hạn mức đã trừ không được hoàn: việc này đã ghi là ngoài phạm vi tuần 9. Đã sửa seed ngày 21/12, xem mục “Quyết định của Thien”.
7. **E2 với một pod Policy không có cuộc đua**: job của mỗi pod xử lý hồ sơ lần lượt, nên hồ sơ 2 được thẩm định sau khi hồ sơ 1 đã duyệt; AI thấy hạn mức còn 0 và tự từ chối. Tiền vẫn đúng, nhưng đường "cả hai cùng thấy còn 8 triệu, Java chặn hồ sơ thứ hai dưới khóa `policy`" chỉ xuất hiện khi có từ hai pod. Lượt chạy lại với hai instance Policy (cổng 8081 và 8091, hạn mức E2 đặt lại về "đã dùng 92 triệu" trong DB demo) **không có kết quả**: máy dừng ngay sau khi nộp cặp hồ sơ. Đường khóa đã có test chứng minh: `ClaimApprovalApiIT` (50 luồng × 2 claim, tổng chi đúng 8 triệu) và `ClaimSubmissionIT` (5 pod × 10 hồ sơ, mỗi hồ sơ thẩm định và duyệt một lần).

8. **Hồ sơ trùng hóa đơn vẫn được chi**: Policy không gửi `duplicateOfClaimId` sang AI, nên tín hiệu `DUP_INVOICE` (50 điểm) không bao giờ bật. Lần nộp lại H1 trong bảng trên được tự duyệt với điểm 0 dù cùng một hóa đơn; ở lượt đó lần nộp đầu không được duyệt nên không chi hai lần, nhưng nếu lần đầu đã chi thì lần sau cũng chi. Chưa sửa; trong demo không nộp lại ca có chi tiền. **Đã sửa ngày 22/12/2026** ([ADR-0017](../adr/0017-one-payout-per-invoice.md)): Policy gửi `duplicateOfClaimId`, và unique index trên hóa đơn chặn lần chi thứ hai ở mọi đường duyệt. Đã đo lại với AI thật ngày 23/12/2026, xem mục “Chạy lại H1 và E2”.

## Quyết định của Thien (21/12/2026)

- **Thêm tài khoản cho H4, M4, E3 và mở khóa tài khoản E2: có.** `payment_seed.sql` thêm ba tài khoản lương mở từ 2016-2020 và sổ cái 3 tháng cho H4, M4, E3, E2 (lương đều, không tiền cá nhân khác chuyển vào), mở khóa tài khoản E2 kể cả trên DB đã seed bản cũ. Tại ngày sự cố, mỗi tài khoản trên 5 năm tuổi, có 3 lần lương và không có tín hiệu tiền vào trước kỳ phí, nên AI không cộng `BEHAVIOR_ANOMALY`, đúng giả định của golden. Điểm do code tính vì vậy giữ nguyên ở H4, M4, E3 và về đúng golden ở E2 (0 thay vì 5). Lệnh chi của E3 và E2 nay thành công. `DemoSeedIT` (Payment) nạp chính file seed và kiểm đặc trưng của 6 ca, số dư sổ cái và việc chạy lại. **Chưa đo lại** cả chuỗi: kết luận về điểm suy ra từ luật trong `fraud.py`, phần điểm của LLM có thể khác như mục trên.
- **Demo phỏng vấn dùng Ollama, chạy trước: chọn Ollama.** Không gửi gì ra ngoài máy. Sáu ca được nộp từ hôm trước (khoảng 1,5 giờ xử lý trên CPU); lúc phỏng vấn mở lại hồ sơ đã xong theo `claimId`. Phần nộp trực tiếp chỉ dùng M4: ảnh đã đọc rồi nên chỉ còn bước thẩm định (khoảng 1 phút), và M4 bị từ chối nên không có tiền đi ra, không vướng mục 8. Hướng dẫn: [docs/demo](../demo/README.md).

## Chạy lại H1 và E2 sau khi chặn chi trùng hóa đơn (23/12/2026)

Mục đích: đo đường chặn chi trùng ([ADR-0017](../adr/0017-one-payout-per-invoice.md)) và E2 với hai hóa đơn khác nhau bằng AI thật. Một lần chạy, chỉ H1, H1 nộp lại và E2; H4, H5, M4, E3 không chạy lại.

Điều kiện như trên (cùng máy, cùng model, cùng các tham số nâng trần, tra cứu `lexical`, DB mới), khác ba điểm: bộ ảnh `demo` (có `golden-E2B.png`), JVM, Kafka, Schema Registry và Keycloak bị giới hạn bộ nhớ (lúc chạy máy chỉ còn 0,5-2 GB RAM trống, nên thời gian có thể dài hơn bình thường), và thao tác bằng Chromium thật trên trang web (Playwright, không commit) thay cho script gọi API. Service chạy trên JDK 25 của máy, CI chạy JDK 21.

| Lần nộp | Kết quả hệ thống | OCR | Bước LLM | Tới trạng thái | Chi tiền |
| --- | --- | --- | --- | --- | --- |
| H1 | Tự duyệt 21.838.000, Fraud Score 0 | 569 s | 130 s | 11 phút 50 giây | `SUCCEEDED` |
| H1 nộp lại | `MANUAL_REVIEW`, điểm 50 (`DUP_INVOICE`), trích SK-6.2, chỉ đúng hồ sơ đã chi | 0 s (dùng lại job) | 58 s | **60 s** | Không có lệnh chi |
| E2, hóa đơn 9 triệu | Tự duyệt `PARTIAL` 8.000.000, điểm 0, hạn mức còn 0 | 557 s | **800 s**, gồm khoảng 12 phút xếp hàng | 22 phút 49 giây | `SUCCEEDED`, bắt đầu 3 phút sau khi duyệt |
| E2, hóa đơn 15 triệu | AI từ chối (`ANNUAL_LIMIT`, còn 0) | 1.284 s, gồm khoảng 9 phút xếp hàng | 150 s | 25 phút 45 giây | Không chi |

Cả bốn kết quả đúng bảng trong runbook. DB có đúng hai lệnh chi, tổng 29.838.000. E2 nay được 0 điểm và chi thành công, khớp golden (lần trước 5 điểm và `ACCOUNT_BLOCKED`).

**Chặn chi trùng, thử bằng tài khoản `reviewer`:** nút Duyệt bị khóa kèm lý do và link tới hồ sơ đã chi; gọi thẳng `POST .../review` với `APPROVE` nhận 422 `DUPLICATE_INVOICE`; Từ chối chạy bình thường.

### Điều quan sát được

1. **Hai ảnh E2 làm bước thẩm định gần chạm trần 900 s.** Ollama ở cấu hình này xử lý từng yêu cầu một. Hồ sơ thứ nhất đọc ảnh xong thì gọi thẩm định ngay, nhưng phải xếp hàng sau ảnh thứ hai; thời gian chờ vẫn tính vào `CLAIM_AUDIT_TIMEOUT_SECONDS`. Lượt này còn dư 100 giây. Nếu quá trần, hồ sơ thành `AUDIT_UNAVAILABLE` và chờ người duyệt: không chi sai, nhưng demo mất đường tự duyệt. Trên máy chỉ có CPU, nên nâng trần cao hơn 900 s khi chạy E2 (kèm `assess-timeout` và `lease` của Policy); chạy trước buổi phỏng vấn không tránh được việc này.
2. **Hồ sơ nào thắng không cố định.** Hai hồ sơ nộp cùng lúc; lượt này hóa đơn 9 triệu được đọc và thẩm định trước nên nhận 8 triệu, hóa đơn 15 triệu bị từ chối. Tổng chi vẫn đúng 8 triệu.
3. **Sự kiện outbox bị giữ lại khi Policy đang chờ AI.** `ClaimApproved` của E2 nằm trong outbox 177,6 giây (của H1: 0,3 giây) và chỉ được gửi khi hồ sơ thứ hai thẩm định xong. Nguyên nhân: với `spring.threads.virtual.enabled=true`, Spring chạy mọi tác vụ `fixedDelay` trên một luồng duy nhất, mà `OutboxRelay`, `ClaimSubmissionJob` và `DuePremiumJob` đều là `fixedDelay`. Job thẩm định gọi AI đồng bộ nên giữ luồng đó, và `PremiumDue` cũng bị trễ theo. Không mất sự kiện, không chi sai (outbox vẫn còn, consumer vẫn idempotent), chỉ trễ. Payment có cùng cách đặt lịch: `PaymentReconciliationJob` hỏi ngân hàng trên cùng luồng với relay. Lúc đo chưa sửa. **Đã sửa ngày 23/12/2026** ([PR 45](https://github.com/thienbui11/insurbank-unified-gateway/pull/45)): ở cả Policy và Payment, mỗi job `@Scheduled` có một luồng thường riêng; `SlowJobIsolationIT` giữ AI hoặc ngân hàng không trả lời và kiểm outbox vẫn được gửi trong 5 giây. Đã đo lại với AI thật, xem mục dưới.
4. **Tắt trình duyệt giữa lúc tải ảnh bị ghi thành lỗi 500.** Policy log `ERROR` cho `ClientAbortException`; không có hồ sơ nào được tạo. Chỉ gây nhiễu log và cảnh báo.

### Đo lại độ trễ outbox sau PR 45 (tối 23/12/2026)

Cùng máy, cùng model, một lần đo, Policy và Payment đóng gói từ `main` (`a3a41ed`). Dùng lại DB của lượt trên: đặt hạn mức E2 về "đã dùng 92 triệu", nộp E2 (hóa đơn 15 triệu) và H1. H1 được thẩm định trước E2, nên nộp thêm một H1 nữa để AI đang bận đúng lúc E2 được duyệt. Hai hồ sơ đầu được gắn tay vào kết quả OCR có sẵn (lý do ở điểm 1 bên dưới); bước thẩm định chạy thật.

| `ClaimApproved` của E2 | Trước PR 45 | Sau PR 45 |
| --- | --- | --- |
| Nằm trong outbox | 177,6 s | **3,8 s** |
| Lệnh chi bắt đầu sau khi duyệt | khoảng 3 phút | 4,7 s |
| Gửi khi hồ sơ kế tiếp đang chờ AI | Không, chờ thẩm định xong | Có, trước khi thẩm định xong 99 giây |

Log cho thấy relay chạy trên luồng riêng và bắt đầu gửi 0,6 giây sau khi có sự kiện. Phần còn lại là lần gửi Kafka đầu tiên sau khi khởi động (tạo producer) trên máy đang kín CPU; chưa đo lần gửi thứ hai.

Lượt đo làm lộ thêm hai vấn đề:

1. **`make infra-down` rồi `infra-up` làm mất liên kết tới kết quả OCR cũ, dù giữ volume.** Keycloak không có volume và realm không đặt `id` cố định, nên tài khoản dịch vụ của Policy có `sub` mới. AI gắn job OCR với cặp (`client_id`, `sub`), nên coi Policy là chủ khác: ảnh đã đọc bị đọc lại (khoảng 10 phút mỗi ảnh trên CPU), và mở hồ sơ cũ thì phần OCR nhận 410 với câu "đã được dọn theo hạn lưu", không đúng lý do. Quyết định, số tiền và lệnh chi không đổi. Runbook dặn chạy các ca từ hôm trước, nên trước khi sửa phải dừng bằng `docker compose stop` thay vì `make infra-down`. Lúc đo chưa sửa. **Đã sửa ngày 24/12/2026** ([PR 48](https://github.com/thienbui11/insurbank-unified-gateway/pull/48)): realm đặt `id` cố định cho mọi người dùng, kể cả tài khoản dịch vụ của Policy; thử với Keycloak 26.8.3 thật, xóa rồi tạo lại container thì `sub` giữ nguyên. Khi AI không có job OCR, Policy trả 410 `OCR_RESULT_NOT_FOUND`, tách khỏi trường hợp đã dọn theo hạn lưu. Container Keycloak tạo trước bản sửa vẫn đổi `sub` thêm một lần khi được tạo lại, nên hãy tạo lại nó trước khi chạy các ca cho buổi phỏng vấn. Đã thử lại với AI thật, xem mục dưới.
2. **Sau khi AI gián đoạn, một cuộc thẩm định dài chặn việc nộp hồ sơ mới.** Circuit breaker `ai-service` dùng chung cho OCR và thẩm định, ở trạng thái nửa mở chỉ cho 2 lời gọi. Khi AI vừa trở lại, một cuộc thẩm định giữ một trong hai lượt cho tới khi xong; lúc đó mọi lần nộp nhận 503 `AI_UNAVAILABLE` dù AI đang khỏe. Lượt này kéo dài khoảng 2 phút rưỡi; với cấu hình mặc định tối đa 120 giây. Không ghi gì vào DB, gửi lại là được. Lúc đo chưa sửa. **Đã sửa ngày 24/12/2026** ([PR 47](https://github.com/thienbui11/insurbank-unified-gateway/pull/47)): OCR và thẩm định có circuit breaker riêng; `AiCircuitBreakerTest` diễn lại tình huống này và kiểm ảnh mới vẫn được nhận trong lúc thẩm định chưa xong. Đã thử lại với AI thật, xem mục dưới.

### Thử lại PR 47 và PR 48 với AI thật (sáng 24/12/2026)

Cùng máy, cùng model, một lần đo. Policy và Gateway đóng gói từ `main` (`673fd10`), dùng lại DB của hai lượt trên.

**Tạo lại Keycloak không còn làm mất kết quả OCR (PR 48).** Nộp H1 (ảnh đọc thật, 569 giây), dừng mọi service, xóa rồi tạo lại toàn bộ container như `make infra-down` và `make infra-up`, giữ volume, rồi mở lại hồ sơ:

- `sub` của Policy giữ nguyên trên container Keycloak mới; trang vẫn hiện đủ kết quả OCR.
- Nộp lại đúng ảnh đó thì AI dùng kết quả có sẵn, không đọc lại (số job OCR không tăng).
- Hồ sơ nộp ngày 23/12, trước bản sửa, báo "không tìm thấy kết quả OCR" thay vì "đã được dọn theo hạn lưu".

**Thẩm định dài không còn chặn nộp hồ sơ mới (PR 47).** Tắt AI giữa lúc đang thẩm định hồ sơ A, nộp 8 lần cho breaker mở, bật lại AI, chờ A được thẩm định lại rồi nộp thêm 8 lần, cách nhau khoảng 5 giây. Chạy cùng kịch bản với Policy trước bản sửa (`a3a41ed`) để đối chứng:

| Trong lúc A đang được thẩm định | Trước PR 47 | Sau PR 47 |
| --- | --- | --- |
| Được nhận (202) | 1/8 | **8/8** |
| Bị từ chối (503 `AI_UNAVAILABLE`) | 7/8, dù AI đang khỏe | 0/8 |

Ở cả hai bản, lần nộp ngay khi AI vừa khỏe lại vẫn nhận 503: breaker còn trong 30 giây mở, đúng thiết kế. Khoảng hẹn thử lại của Policy được rút ngắn bằng tham số dòng lệnh để không phải chờ 2 phút; cấu hình breaker giữ nguyên. Các hồ sơ đều dùng hóa đơn H1 đã chi hôm trước nên không sinh lệnh chi nào.

## Chạy lại E3, H4, M4, H5 (28/12/2026)

Mục đích: bốn ca này chưa chạy lại từ 20/12, trong khi tài khoản giả lập và nhiều phần của Policy đã đổi. Lượt E3 cũng là nguồn của ảnh động ở đầu README. Mỗi ca một lần, nộp lần lượt.

Điều kiện như lượt 23/12: cùng máy, cùng model trên CPU, trần 900 s ở AI và 960 s ở Policy, DB mới, thao tác bằng Chromium thật trên trang web. Ba service Java đóng gói từ mã nguồn giống `main` (`74fe6a8`). RAM trống trong lúc chạy 0,5–1,1 GB.

| Ca | Kết quả hệ thống | OCR | Tới trạng thái | Người duyệt, chi tiền |
| --- | --- | --- | --- | --- |
| E3 | `MANUAL_REVIEW`, điểm 30 (`PROMPT_INJECTION`), đề xuất 960.000 | 588 s | không tính (xem dưới) | Duyệt 960.000; chi `SUCCEEDED` khoảng 3 giây sau khi duyệt |
| H4 | `SIU_REFERRAL`, điểm 70 (SUM_MISMATCH 30, EINVOICE_MISMATCH 25, PRICE_INFLATION 15) | 572 s | 11 phút 11 giây | Nút Duyệt bị khóa; từ chối, `REVIEWER_REJECTED` |
| M4 | Từ chối theo loại trừ rượu bia (XE-5.1, `EXCLUDED_ALCOHOL`), điểm 0 | 524 s | 10 phút 1 giây | Không chi |
| H5 | `MANUAL_REVIEW`, điểm 45 (BEHAVIOR_ANOMALY 20, EARLY_CLAIM 15, NEAR_LIMIT 10), tạm giữ 55.200.000 | 589 s | 12 phút 4 giây | Nhập 55.200.000 và duyệt; chi `SUCCEEDED` 1 giây sau khi duyệt |

Cả bốn ca đúng bảng trong runbook. DB có đúng hai lệnh chi, tổng 56.160.000, đều `SUCCEEDED`. Khác với lượt 20/12: E3 chi được tiền (lần trước `ACCOUNT_NOT_FOUND`), và H4, M4, E3 được thẩm định với dữ liệu ngân hàng (lần trước `UNAVAILABLE`). H4 và H5 vẫn thấp hơn golden 5 điểm vì model không cộng điểm tường thuật, như lần trước.

### Điều quan sát được

1. **Máy tắt giữa lúc thẩm định E3 mà hồ sơ không mất.** Ảnh đã đọc xong tối 27/12. Lần thẩm định đầu tiên hỏng trước khi máy tắt (trang ghi 1 lần AI/Payment không trả lời), nên hồ sơ nằm ở `ASSESSING` chờ thử lại; chưa rõ vì sao hỏng, vì log lượt đó đã mất. Sáng hôm sau bật lại container và service, Policy tự thử lại và xong sau khoảng 2 phút 40 giây, không đọc lại ảnh (bốn hồ sơ, bốn job OCR) và không ai phải nộp lại. Vì vậy không tính thời gian tới trạng thái của E3.
2. **Cảnh báo câu lệnh ẩn đến từ code, không từ model.** Bước LLM của E3 có đọc ghi chú đó, được dặn bỏ qua mọi câu lệnh trong hóa đơn, và trả lời "Không thấy điểm bất thường". Nó làm đúng việc được giao nhưng không báo cho ai; tín hiệu `PROMPT_INJECTION` do luật so mẫu trong code bật. Model cũng đọc sai một chữ của câu lệnh ("troc do" thay vì "truoc do") và luật vẫn khớp.
3. **H5 nhanh hơn nhiều so với 20/12** (12 phút, lần trước 27 phút): bước thẩm định chỉ còn khoảng 2 phút thay vì 15 phút. Chưa tìm nguyên nhân; hai lần đo cách nhau tám ngày và nhiều PR, nên chỉ coi là khoảng dao động khi hẹn giờ demo.
