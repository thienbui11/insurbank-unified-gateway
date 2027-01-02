# Runbook cảnh báo

Mỗi cảnh báo trong [insurbank.yml](../infra/observability/prometheus/rules/insurbank.yml) có đúng một mục ở đây, tên mục trùng tên cảnh báo (CI kiểm). Quyết định thiết kế: [ADR-0018](adr/0018-tested-alert-rules-and-committed-lag.md).

- Cảnh báo đang bật: <http://localhost:9090/alerts>. Toàn cảnh: dashboard **Money flow** ở <http://localhost:3000>.
- Chưa có Alertmanager nên **không ai được nhắn tin**. Phải mở một trong hai trang trên mới thấy.

Quy tắc chung cho mọi sự cố liên quan tới tiền: **không gửi lại lệnh trừ tiền hay lệnh chi bằng tay khi chưa biết ngân hàng đã làm gì.** Hệ thống tự đối soát bằng cách *hỏi* ngân hàng, không bao giờ bằng cách gửi lại (ADR-0007, ADR-0012).

## ServiceDown

- **Nghĩa là gì:** Prometheus không lấy được số liệu của một service trong 1 phút. Service đã chết, hoặc còn sống nhưng trả lời quá 14 giây. DB hỏng thường **không** gây ra cảnh báo này mà gây `BusinessMetricUnreadable`.
- **Xem ở đâu:** ô *Services*; `/actuator/health` của service (Gateway: cổng 8084, không phải 8080; AI Service: `/health` ở cổng 8083); log của service.
- **Làm gì:** tiến trình còn chạy thì xem DB và thread dump trước khi khởi động lại. Service chết thì chạy lại, an toàn ở mọi thời điểm: lệnh dở dang nằm ở trạng thái `PROCESSING` và job đối soát sẽ chốt, sự kiện chưa gửi nằm trong outbox. `job="ai-service"`: người nộp hồ sơ nhận lỗi 503, hồ sơ đã nhận thì bị hẹn lại và thành `FAILED` sau 8 lần thử (`ClaimSubmissionWaiting`, rồi `ClaimSubmissionFailed`); thu phí và chi trả không bị ảnh hưởng. `job="kafka"` nghĩa là kafka-exporter hoặc Kafka chết; khi đó `KafkaPartitionStalled` và `DeadLetterReceived` không hoạt động.
- **Không được làm gì:** không xóa payment `PROCESSING` để "dọn" trước khi chạy lại.

## OutboxStuck

- **Nghĩa là gì:** có sự kiện nằm trong outbox quá 60 giây mà chưa tới Kafka, kéo dài 1 phút. Tiền không sai, nhưng service bên kia chưa biết: Policy chưa ghi nhận kỳ phí đã trả, hoặc Payment chưa nhận lệnh chi.
- **Xem ở đâu:** ô *Oldest unsent event* và *Outbox relay results*. `retry` tăng là Kafka hoặc Schema Registry từ chối; không có `retry` nào mà tuổi vẫn tăng là relay không chạy (luồng job bị chiếm, như sự cố tuần 10). Lỗi cụ thể ở cột `last_error`:

  ```sql
  SELECT id, event_type, attempts, last_error, created_at
  FROM payment.outbox_event WHERE status = 'NEW' ORDER BY created_at LIMIT 10;  -- Policy: policy.outbox_event
  ```

  Sự kiện đã đi rồi mà cần biết nó chờ bao lâu (và Jaeger đang bật): tìm vết theo thẻ `correlation_id` hoặc `installment_id`, xem độ dài của thanh `outbox …` và thẻ `attempts`. Sự kiện còn kẹt thì chưa có thanh đó. Một thanh `PremiumDue` đơn độc cũng có thể là của một transaction đã quay lui: xem trong `outbox_event` mới biết chắc.

- **Làm gì:**
  - Có `retry`: khôi phục Kafka hoặc Schema Registry. Relay tự gửi tiếp, sự kiện cũ trước, không cần thao tác nào khác.
  - `last_error` có `Error retrieving Avro schema`: Registry vẫn trả lời, nhưng schema của bản đang chạy chưa đăng ký (ADR-0020). Đăng ký file `.avsc` của đúng bản đó cho subject `<topic>-value`; relay tự gửi tiếp, không cần khởi động lại.
  - Không có `retry`: lấy thread dump (`jcmd <pid> Thread.print`), tìm các luồng `scheduling-` để biết job nào đang chiếm chỗ, rồi khởi động lại service. An toàn: sự kiện vẫn `NEW`, gửi trùng thì inbox bên nhận bỏ qua.
- **Không được làm gì:** không tự chép sự kiện sang Kafka rồi đánh dấu `SENT`: chỉ cần sai `eventId` là inbox bên nhận không nhận ra bản trùng.

## OutboxEventFailed

- **Nghĩa là gì:** trong 1 giờ qua có sự kiện chuyển `FAILED` vì payload không khớp schema Avro. Nó **sẽ không bao giờ tự được gửi lại** (ADR-0011).
- **Xem ở đâu:** log ERROR "đánh dấu FAILED" của service, và:

  ```sql
  SELECT id, event_type, aggregate_id, last_error, created_at
  FROM payment.outbox_event WHERE status = 'FAILED' ORDER BY created_at;  -- Policy: policy.outbox_event
  ```

- **Làm gì:** gần như chắc chắn là lỗi code hoặc hợp đồng Avro. Sửa nguyên nhân trước, rồi đưa dòng đó về `NEW` để relay gửi. Cảnh báo tự tắt sau 1 giờ **kể cả khi chưa sửa**, nên câu SQL trên mới là căn cứ để đóng sự cố. Prometheus vừa ngừng hơn 1 giờ thì cũng chạy câu SQL đó: sự kiện hỏng trong lúc ấy không được báo.
- **Không được làm gì:** không xóa dòng `FAILED`. Với `PaymentSucceeded`, đó là bằng chứng duy nhất cho Policy biết khách đã trả tiền; mất nó thì hợp đồng có thể bị cho mất hiệu lực.

## PaymentNeedsAttention

- **Nghĩa là gì:** trong 1 giờ qua đã thu tiền của khách mà không khớp nghĩa vụ phí. Hệ thống ghi nhận nhưng **không tự hoàn tiền** (ADR-0014, câu hỏi mở Q3): phải có người quyết định. Nhãn `outcome`:

  | `outcome` | Đã xảy ra gì | Việc phải làm |
  | --- | --- | --- |
  | `DOUBLE_PAYMENT_DETECTED` | Kỳ phí đã được một payment khác trả | Hoàn payment đứng sau chữ "nay thêm payment" trong log; payment kia là khoản đã ghi cho kỳ phí. Tìm nguyên nhân: ba lớp chống trừ trùng (ADR-0006) đã bị vượt qua |
  | `PAID_ON_CANCELLED_INSTALLMENT` | Thu tiền cho kỳ đã hủy | Hoàn tiền |
  | `PAID_ON_INACTIVE_POLICY` | Thu tiền của hợp đồng đã hết hiệu lực | Khôi phục hợp đồng, hoặc hoàn tiền |

- **Xem ở đâu:** log của Policy, dòng "cần vận hành xử lý" có `eventId`; dòng ngay trước đó có mã payment và mã kỳ phí. Từ `eventId` tìm ra payment và mọi lần thu của cùng kỳ:

  ```sql
  SELECT p.id, p.status, p.channel, p.amount, p.bank_reference, p.completed_at
  FROM payment.outbox_event e
  JOIN payment.payment p ON p.premium_schedule_id = (e.payload ->> 'premiumScheduleId')::uuid
  WHERE e.id = '<eventId>' ORDER BY p.created_at;
  ```

  Với `DOUBLE_PAYMENT_DETECTED` phải thấy hai dòng `SUCCEEDED`. Chỉ có một nghĩa là Payment không có khoản thu thứ hai: tìm mã payment ghi trong log ở sổ cái ngân hàng trước khi hoàn bất cứ đồng nào. Với hai `outcome` còn lại, một dòng là bình thường và vẫn phải xử lý. Payment dọn sự kiện đã gửi sau 7 ngày; quá hạn đó thì tìm thẳng bằng mã payment trong log.
- **Làm gì:** đối chiếu `bank_reference` với sổ cái ngân hàng để chắc tiền đã đi thật, rồi mới hoàn tiền hoặc khôi phục hợp đồng. Ghi lại quyết định: cảnh báo tự tắt sau 1 giờ **kể cả khi chưa ai xử lý**.
- **Không được làm gì:** không hoàn tiền khi chưa đối chiếu sổ cái. Không sửa kỳ phí về trạng thái chưa trả: job thu phí sẽ trừ tiền khách thêm lần nữa.
- **Giới hạn:** Policy chết sau khi ghi DB mà chưa kịp đếm, hoặc đã đếm mà chưa tới lần đo kế tiếp (tối đa 15 giây), hoặc Prometheus ngừng hơn 1 giờ, thì cảnh báo không bật. Dòng log vẫn có.

## PaymentReconciliationLate

- **Nghĩa là gì:** một payment (`kind="payment"`) hoặc một lệnh chi bồi thường (`kind="disbursement"`) đã chờ quá 30 phút mà chưa biết kết quả ở ngân hàng. Bình thường job đối soát chốt trong vài phút.
- **Xem ở đâu:** ô *Oldest money movement awaiting reconciliation*; log của job đối soát; và:

  ```sql
  SELECT id, status, updated_at FROM payment.payment
  WHERE status IN ('PROCESSING', 'UNKNOWN') ORDER BY updated_at LIMIT 10;  -- lệnh chi: payment.disbursement
  ```

- **Làm gì:** kiểm tra API tra cứu của ngân hàng và Redis (Redis chết thì job cố ý không chốt gì). Khi ngân hàng trả lời lại, job tự chốt. Nếu ngân hàng xác nhận bằng kênh khác, ghi lại và chờ job, đừng sửa trạng thái tay.
- **Không được làm gì:** **không gửi lại lệnh trừ tiền hay lệnh chi**, và không tự đổi `UNKNOWN` thành `FAILED`. Ngân hàng có thể đã thực hiện lệnh đó rồi; đổi thành `FAILED` sẽ mở đường cho lần thu thứ hai.

## ClaimPayoutFailed

- **Nghĩa là gì:** có khoản bồi thường đã duyệt nhưng ngân hàng không chi được, và chưa ai xử lý trong 1 phút. Khách **chưa nhận được tiền**, hệ thống không tự chi lại (ADR-0023). Số trong cảnh báo là số hồ sơ còn dở. Khác với các cảnh báo đếm sự kiện, cảnh báo này đo trong DB nên chỉ tắt khi mọi khoản đã được chi lại hoặc chi tay.
- **Xem ở đâu:** ô *Failed payouts to handle* của dashboard Money flow, và:

  ```sql
  SELECT f.id, f.claim_id, f.failure_code, f.failure_message, f.amount, f.currency, f.completed_at
  FROM payment.disbursement f
  WHERE f.status = 'FAILED'
    AND NOT EXISTS (SELECT 1 FROM payment.disbursement r WHERE r.idempotency_key = 'retry:' || f.id)
  ORDER BY f.completed_at;
  ```

- **Làm gì:** theo `failure_code`:

  | `failure_code` | Đã xảy ra gì | Việc phải làm |
  | --- | --- | --- |
  | `ACCOUNT_BLOCKED` | Tài khoản nhận bị khóa hoặc đã đóng, xem `failure_message` | Liên hệ khách. Bị khóa: chi lại khi khách xác nhận đã mở; chi lại sớm hơn chỉ thất bại thêm một lần, không mất tiền. Đã đóng: **chi tay** |
  | `ACCOUNT_NOT_FOUND`, `CURRENCY_MISMATCH` | Tài khoản trên hồ sơ không nhận được tiền | Chi lại sẽ lại thất bại vì tài khoản không đổi được. Xác minh tài khoản khác với khách rồi **chi tay** |
  | `BANK_NOT_RECEIVED`, `INSTRUCTION_EXPIRED` | Ngân hàng không nhận được lệnh, hoặc nhận khi lệnh đã hết hạn 2 phút. Tiền chưa đi | Chi lại ngay |

  **Chi lại:** cần vai trò duyệt hồ sơ. Trang web chưa có nút, nên đăng nhập trang web qua Gateway, mở Console của trình duyệt (F12) ngay trên trang đó, điền `id` lấy từ câu SQL trên rồi chạy:

  ```js
  await (async (id) => {
    const token = document.cookie.match(/XSRF-TOKEN=([^;]+)/)[1];
    const response = await fetch(`/api/payment/v1/disbursements/${id}/retry`, { method: 'POST', headers: { 'X-XSRF-TOKEN': token } });
    return [response.status, await response.text()];
  })('<id của lần chi FAILED>');
  ```

  | Trả về | Nghĩa là |
  | --- | --- |
  | 201, `status` là `SUCCEEDED` | Đã chi xong |
  | 201, `status` là `FAILED` | Lại bị từ chối. Xem `failureCode`; lần sau dùng `id` mới trong câu trả lời |
  | 202 | Chưa biết kết quả. Chờ job đối soát, đừng làm gì thêm |
  | 409 | Lần chi này đã thành công hoặc đang chạy, không phải làm gì |
  | 403 | Tài khoản không có vai trò duyệt hồ sơ, hoặc phiên đăng nhập cũ: tải lại trang rồi thử lại một lần |

  Nhiều người cùng chạy vẫn chỉ chi một lần.

  **Chi tay:** ghi vào DB **trước**, chuyển tiền **sau**. Mở `psql` vào `payment_db`, điền ba dòng đầu rồi dán cả khối:

  ```sql
  \set failed_id '<id của lần chi FAILED>'
  \set voucher '<số phiếu chi>'
  \set operator '<mã nhân viên>'
  BEGIN;
  WITH paid AS (
    INSERT INTO payment.disbursement
        (id, claim_id, idempotency_key, policy_id, source_event_id, payout_account_ref, amount, currency,
         status, bank_reference, retry_of, requested_by, created_at, updated_at, completed_at)
    SELECT gen_random_uuid(), claim_id, 'retry:' || id, policy_id, source_event_id, payout_account_ref, amount, currency,
           'SUCCEEDED', :'voucher', id, :'operator', now(), now(), now()
    FROM payment.disbursement WHERE id = :'failed_id'::uuid AND status = 'FAILED'
    RETURNING id, claim_id, amount, currency
  ), logged AS (
    INSERT INTO payment.disbursement_status_history (disbursement_id, from_status, to_status, detail, changed_at)
    SELECT id, NULL, 'SUCCEEDED', jsonb_build_object('manualVoucher', :'voucher'), now() FROM paid
  )
  SELECT claim_id, amount, currency FROM paid;
  COMMIT;
  ```

  **Chỉ chuyển tiền khi thấy đúng một dòng kết quả và dòng cuối cùng là `COMMIT`. Chuyển đúng số tiền in ra.** Các trường hợp khác thì chưa được chuyển:

  - **`ROLLBACK`, báo trùng khóa:** lần chi thất bại này đã có người xử lý. Xem đó là ai:

    ```sql
    SELECT id, status, failure_code, bank_reference, requested_by, created_at
    FROM payment.disbursement WHERE retry_of = '<id của lần chi FAILED>';
    ```

    `bank_reference` là số phiếu chi của chính mình (đã ghi được nhưng mất kết nối trước khi thấy kết quả): chuyển tiền theo phiếu đó, một lần. `status` là `FAILED`: người khác đã chi lại mà không được, làm tiếp với `id` mới. Còn lại: dừng, đã có người chi.
  - **`(0 rows)`:** `id` sai, hoặc lệnh đó không phải `FAILED`. Xem lại câu SQL đầu tiên.
  - **Mất kết nối, không thấy gì:** chạy câu SQL ngay trên đây để biết đã ghi được chưa.

  Chuyển tiền tay bị lỗi thì giữ nguyên dòng vừa ghi và chuyển tay lại: hồ sơ đã được đánh dấu là chi tay, không chi lại qua API được nữa.
- **Không được làm gì:** không chuyển tiền trước rồi mới ghi: trong lúc đó người khác vẫn bấm chi lại được, khách nhận hai lần. Không đổi `FAILED` thành trạng thái khác, không xóa dòng nào: chúng là bằng chứng từng lần chi. Lệnh đang `UNKNOWN` hoặc `PROCESSING` thì không chi tay, tiền có thể đã đi (`PaymentReconciliationLate`).

## KafkaPartitionStalled

- **Nghĩa là gì:** còn message chờ nhưng offset đã commit đứng yên. Hoặc một message bị thử lại mãi, hoặc không còn consumer nào. Mọi message phía sau trong partition đó cũng phải chờ. Báo sau khoảng 5 phút kể từ lúc partition đứng lại.
- **Xem ở đâu:** ô *Consumer lag*; nhãn `topic`, `partition`, `consumergroup` của cảnh báo; log của service consumer (lặp lại cùng một offset); Kafka UI ở <http://localhost:8090> để đọc message tại offset đó.
- **Làm gì:** đọc lỗi trong log trước. Phụ thuộc chết (DB, Redis) thì khôi phục, consumer tự chạy tiếp. Topic `.DLT` không tồn tại thì tạo topic: message hỏng sẽ tự chuyển sang đó. Lỗi code thì sửa và triển khai lại; offset chưa commit nên không mất message.
- **Không được làm gì:** không nhảy offset bằng tay khi chưa biết message đó là lệnh tiền nào: nhảy qua một `ClaimApproved` là khách không được chi, nhảy qua một `PaymentSucceeded` là hợp đồng có thể mất hiệu lực dù khách đã trả.

## DeadLetterReceived

- **Nghĩa là gì:** một message không xử lý được đã chuyển sang topic `.DLT` trong 1 giờ qua. Partition vẫn chạy tiếp, nhưng việc của message đó **chưa được làm**. Prometheus vừa chạy lần đầu mà topic đã có message cũ thì cũng báo trong 1 giờ.
- **Xem ở đâu:** ô *Dead-letter messages* (đếm cả message cũ, nên vẫn thấy sau khi cảnh báo tắt); Kafka UI, đọc header `kafka_dlt-exception-message` và topic, partition, offset gốc.
- **Làm gì:** header lỗi cho biết message thuộc loại nào. Hai loại xử lý ngược nhau:
  - **Hệ thống cố ý từ chối.** `ClaimApproved` có quyết định không được chi hoặc Fraud Score từ 60 trở lên; `PaymentSucceeded`, `PaymentFailed` không khớp kỳ phí (hợp đồng, số kỳ, số tiền). Đây là chốt chặn cuối đang làm đúng việc: **không phát lại**. Chuyển cho người duyệt hồ sơ hoặc SIU; với `PaymentSucceeded` thì đối chiếu với `payment.payment`, vì tiền của khách có thể đã bị trừ sai và phải hoàn.
  - **Lỗi kỹ thuật** (không giải mã được, thiếu field, hoặc consumer có lỗi mà nội dung message vẫn đúng). Sửa code trước, rồi phát lại từ chính dòng outbox của bên gửi để giữ nguyên `eventId`, key và nội dung. Payment dọn dòng `SENT` sau 7 ngày.

    ```sql
    UPDATE payment.outbox_event SET status = 'NEW' WHERE id = '<eventId>' AND status = 'SENT';  -- Policy: policy.outbox_event
    ```

    An toàn: consumer có inbox (`processed_event`), sự kiện đã xử lý rồi thì bị bỏ qua.
- **Không được làm gì:**
  - Không sửa tay số tiền, quyết định, Fraud Score hay tài khoản để message "qua được". Làm vậy là chi một hồ sơ mà quy tắc SIU đã chặn, hoặc che một lần trừ tiền sai.
  - Không sinh `eventId` mới khi phát lại: inbox sẽ không nhận ra sự kiện cũ.
  - Không xóa topic `.DLT` khi chưa đối chiếu hết message.

## ClaimSubmissionWaiting

- **Nghĩa là gì:** có hồ sơ bồi thường nộp đã hơn 30 phút mà hệ thống chưa đọc xong hóa đơn hoặc chưa thẩm định xong. Hồ sơ đang chờ người duyệt không được tính.
- **Xem ở đâu:** ô *Oldest open claim* và *Model calls by result* ở dashboard Claims & AI; và:

  ```sql
  SELECT claim_id, status, attempts, next_attempt_at, lease_until, created_at
  FROM policy.claim_submission
  WHERE status IN ('OCR_PENDING', 'ASSESSING') ORDER BY created_at LIMIT 10;
  ```

- **Làm gì:**
  - `attempts` tăng dần: Policy không gọi được AI Service, **hoặc không lấy được token từ Keycloak**. Log WARN "không sẵn sàng" ghi loại lỗi trong ngoặc: có chữ `Authorization` là Keycloak (chết, hoặc sai secret của `policy-service`), còn lại là AI. Khôi phục đúng hệ thống đó; job tự thử lại lúc `next_attempt_at`. Payment chết không làm `attempts` tăng: hồ sơ vẫn được thẩm định, chỉ thiếu dữ liệu giao dịch.
  - `attempts` đứng yên mà vẫn `OCR_PENDING`: AI đang đọc hóa đơn hoặc hàng đợi OCR dài. Ô *Model calls by result* chỉ đếm lời gọi đã xong, nên một ảnh đang đọc 10 phút chưa hiện ở đó. Xem log và tải máy của AI Service.
  - `next_attempt_at` đã qua lâu mà không có gì đổi: job không chạy. Xem log `ClaimSubmissionJob`, rồi thread dump như ở `OutboxStuck`.
- **Cảnh báo tắt không có nghĩa là hồ sơ đã xong.** Sau 8 lần thử (khoảng 43 phút) hồ sơ thành `FAILED` với `failure_code = 'AI_UNAVAILABLE'`. Lúc đó cảnh báo này tắt và `ClaimSubmissionFailed` bật: chuyển sang mục đó.
- **Không được làm gì:** không sửa `status` hay `lease_token` bằng tay. Hai pod có thể cùng xử lý một hồ sơ, hoặc hồ sơ có trạng thái mà không có quyết định đi kèm.

## ClaimSubmissionFailed

- **Nghĩa là gì:** trong 1 giờ qua có hồ sơ dừng hẳn ở `FAILED` vì hệ thống không đọc được hóa đơn hoặc không thẩm định được. Người nộp không làm gì sai, nhưng hồ sơ **không tự chạy lại**: phải nộp lại. Chưa có tiền nào được chi cho hồ sơ đó. Ảnh không đọc được (`OCR_EXTRACTION_UNPARSEABLE`) là việc của người nộp và không làm bật cảnh báo này.
- **Xem ở đâu:** ô *Claim processing results*, đường `FAILED_SYSTEM`; và:

  ```sql
  SELECT claim_id, failure_code, updated_at FROM policy.claim_submission
  WHERE status = 'FAILED' AND failure_code <> 'OCR_EXTRACTION_UNPARSEABLE'
    AND updated_at > now() - interval '1 day' ORDER BY updated_at;
  ```

  | `failure_code` | Đã xảy ra gì | Tìm nguyên nhân ở đâu |
  | --- | --- | --- |
  | `OCR_EXTRACTORS_UNAVAILABLE` | Không model nào trả lời sau 3 lần thử, cách nhau 30 giây và 2 phút | Ollama chưa chạy, hoặc máy chậm hơn `OLLAMA_TIMEOUT_SECONDS`. Ô *Switched to the local model* cho biết vì sao không dùng được Gemini |
  | `AI_UNAVAILABLE` | Policy thử 8 lần trong khoảng 43 phút mà không gọi được AI Service, hoặc không lấy được token từ Keycloak | `ServiceDown`; log WARN "không sẵn sàng" của Policy, loại lỗi trong ngoặc có chữ `Authorization` là Keycloak |
  | `OCR_ATTEMPTS_EXHAUSTED`, `OCR_PROCESSING_ERROR` | AI Service chết giữa chừng, hoặc gặp lỗi không lường trước, ở lần đọc cuối | Log ERROR của AI Service |
  | `OCR_JOB_NOT_FOUND`, `CLAIM_OCR_JOB_NOT_FOUND`, `CLAIM_OCR_RESULT_PURGED` | AI Service không còn kết quả đọc hóa đơn của hồ sơ | `ai_db` bị xóa, hồ sơ chờ quá hạn lưu, hoặc `sub` của `policy-service` ở Keycloak đã đổi nên AI Service coi Policy là chủ khác |
  | `PRODUCT_RULES_UNKNOWN`, `CLAIM_UNKNOWN_PRODUCT_VERSION` | Sản phẩm của hợp đồng chưa có quy tắc ở Policy, hoặc có mà AI Service không biết phiên bản đó | `product.rules_version` và bảng quyền lợi của AI Service |
  | Mã khác | AI Service từ chối yêu cầu của Policy | `contracts/openapi/ai-service.yaml` |

- **Làm gì:** sửa nguyên nhân trước, rồi báo người nộp gửi lại các hồ sơ trong câu SQL trên. Gửi lại đúng ảnh cũ vẫn được. Cảnh báo tự tắt sau 1 giờ **kể cả khi chưa sửa**, nên câu SQL mới là căn cứ để đóng sự cố.
- **Không được làm gì:** không đổi `status` về `OCR_PENDING` bằng tay để "chạy lại". Job đọc hóa đơn bên AI đã đóng nên hồ sơ hỏng lại ngay, còn lịch sử hồ sơ thì thiếu mất bước đó.
- **Model hỏng mà không làm bật cảnh báo này.** Xem ô *Model calls by result* và *Switched to the local model*:
  - `unavailable` tăng và `ok` cũng tăng: chỉ Gemini hỏng, Ollama vẫn làm thay. Hồ sơ vẫn chạy, chỉ chậm hơn.
  - `vision unparseable` tăng ở nhiều hồ sơ mà `vision ok` đứng yên: model trả lời nhưng toàn thứ không dùng được. Từng hồ sơ trông như ảnh hỏng nên **không có cảnh báo**. Kiểm model đang chạy và log ERROR "từ chối request" của AI Service trước khi bảo người nộp chụp lại.
  - `chat unavailable` tăng mà `chat ok` đứng yên, hoặc `chat cancelled` tăng: bước thẩm định không có LLM (chết, hoặc chậm hơn `CLAIM_AUDIT_TIMEOUT_SECONDS`). Hồ sơ không mất, chỉ sang người duyệt, nên **không có cảnh báo**. Dấu hiệu là số hồ sơ `AWAITING_REVIEW` nhiều bất thường.
- **Giới hạn:** Policy chết sau khi ghi `FAILED` mà chưa kịp đếm, hoặc đã đếm mà chưa tới lần đo kế tiếp, hoặc Prometheus ngừng hơn 1 giờ, thì cảnh báo không bật. Câu SQL vẫn thấy.

## CircuitBreakerRejecting

- **Nghĩa là gì:** trong 5 phút qua Policy đã từ chối gọi một hệ thống khác, vì ít nhất 5 trong 10 lời gọi gần nhất tới đó lỗi tạm thời. Nhãn `name` cho biết hệ thống nào và ai bị ảnh hưởng:

  | `name` | Ảnh hưởng |
  | --- | --- |
  | `ai-service-ocr` | Người đang nộp nhận lỗi 503, hồ sơ chưa được tạo. Hồ sơ đã nhận mà chưa đọc xong hóa đơn thì bị hẹn lại, hết 8 lần thử là `FAILED` |
  | `ai-service-assess` | Hồ sơ đã đọc xong hóa đơn bị hẹn lại, hết 8 lần thử là `FAILED` |
  | `payment-service` | Hồ sơ vẫn được thẩm định nhưng thiếu dữ liệu hành vi giao dịch |

- **Xem ở đâu:** ô *Calls rejected by a circuit breaker* và *Circuit breaker state* ở dashboard Claims & AI; log của AI Service hoặc Payment; log WARN "không sẵn sàng" của Policy (có mã hồ sơ, lần thử, và loại lỗi trong ngoặc).
- **Kiểm Keycloak trước.** Policy cần token của Keycloak cho cả ba breaker. Keycloak chết hoặc sai secret của `policy-service` thì breaker mở dù AI và Payment vẫn khỏe. Dấu hiệu: loại lỗi có chữ `Authorization`. `CallNotPermittedException` chỉ nói breaker đã mở; xem các dòng ngay trước đó để thấy lỗi gốc.
- **Với AI, tìm lỗi ở AI Service, không phải ở model.** `ServiceDown` cũng bật thì AI Service chết. Còn sống thì xem lỗi 5xx và lỗi DB trong log của nó. Model chậm hay chết không làm mở breaker: OCR chạy nền, còn bước thẩm định thiếu LLM vẫn trả kết quả và chuyển hồ sơ cho người duyệt. Khi nghi model, xem `ClaimSubmissionFailed`.
- **Làm gì:** khôi phục hệ thống gây lỗi. Không cần thao tác gì ở Policy: sau 30 giây breaker cho đi thử 2 lời gọi, thành công thì tự đóng. Hồ sơ đang chờ được job xử lý tiếp.
- **Không được làm gì:** không khởi động lại Policy để "đóng" breaker khi hệ thống kia chưa sống: hồ sơ lại lần lượt chờ hết timeout. Không sửa trạng thái hồ sơ bằng tay.
- **Giới hạn:** breaker cần 5 lời gọi mới mở. Ít hồ sơ thì hệ thống kia chết mà cảnh báo này không bật. Cảnh báo cũng **tự tắt dù hệ thống kia vẫn chết** khi 5 phút liền không có ai gọi: từ lần thử thứ tư, hồ sơ chờ 10 phút mới thử lại. Cả hai trường hợp thì `ClaimSubmissionWaiting` là dấu hiệu, rồi tới `ClaimSubmissionFailed` khi hồ sơ hết lượt thử.

## BusinessMetricUnreadable

- **Nghĩa là gì:** nơi cung cấp số liệu còn sống nhưng không đọc được số liệu nghiệp vụ trong 2 phút. Không có cảnh báo nào khác lúc này **không có nghĩa là mọi thứ ổn**:
  - `job` là một service: gần như luôn do DB của nó tắt hoặc treo. `OutboxStuck`, `PaymentReconciliationLate`, `ClaimPayoutFailed` và `ClaimSubmissionWaiting` của service đó không thể bật.
  - `job="kafka"`: kafka-exporter trả lời nhưng không có số liệu lag của group nào. `KafkaPartitionStalled` không thể bật. Kafka vừa tạo mới mà chưa service nào chạy thì cũng báo.
- **Xem ở đâu:** nhãn `job`; `/actuator/health`; log có lỗi lấy kết nối từ pool.
- **Làm gì:** khôi phục DB (hoặc Kafka). Sau đó xem lại các ô *Oldest...* trên dashboard Money flow và Claims & AI, cùng ô *Failed payouts to handle*, vì số thật có thể đã vượt ngưỡng trong lúc không đo được.
- **Không được làm gì:** không coi đây là lỗi của phần giám sát rồi bỏ qua.
