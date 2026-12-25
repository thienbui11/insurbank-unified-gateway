# Cảnh báo khi hồ sơ bồi thường hỏng vì hệ thống

- **Ngày:** 25/12/2026
- **Trạng thái:** Thien chọn cách 1 ngày 25/12/2026.
- **Bổ sung cho:** [thiết kế giám sát tuần 11](2026-12-24-observability-week11-design.md) mục 4.4, [ADR-0018](../adr/0018-tested-alert-rules-and-committed-lag.md).

## Vấn đề

Thiết kế tuần 11 không cảnh báo theo tỉ lệ lỗi LLM vì cho rằng hậu quả đã lộ ở `CircuitBreakerRejecting` và `ClaimSubmissionWaiting`. Có hai trường hợp điều đó sai:

| Tình huống | Hồ sơ | Vì sao không ai biết |
| --- | --- | --- |
| Mọi model chết, AI Service còn sống | `FAILED` / `OCR_EXTRACTORS_UNAVAILABLE` sau khoảng 3 phút | Chưa tới mốc 30 phút; breaker không mở vì AI Service vẫn trả lời |
| AI Service chết hẳn | `FAILED` / `AI_UNAVAILABLE` ở khoảng phút 43 | `ClaimSubmissionWaiting` tắt đúng lúc hồ sơ hỏng |

`policy_claim_submission_processed_total{outcome="FAILED"}` không dùng để báo được: nó gộp cả ảnh không đọc được, là việc của người nộp.

## Các cách đã cân nhắc

| | **1. Tách giá trị `outcome`** (Thien chọn) | 2. Thêm nhãn `reason` | 3. Gauge đếm từ DB |
| --- | --- | --- | --- |
| Được | Sửa ít nhất, dashboard tự hiện hai đường | Cảnh báo nói luôn nguyên nhân | Không mất khi Policy chết giữa lúc ghi DB và lúc đếm |
| Mất | Muốn biết nguyên nhân phải chạy câu SQL trong runbook | Phải giữ bảng ánh xạ mã lỗi của AI sang nhóm | Cần index mới (V8); thêm khoảng 3 giây mỗi lần scrape khi DB treo |

Chọn cách 1 vì việc đầu tiên của người trực giống nhau với mọi nguyên nhân: chạy câu SQL để biết `failure_code` và những hồ sơ phải nộp lại.

## Thiết kế

- `Outcome.FAILED` được thay bằng hai giá trị:
  - `FAILED_UNREADABLE`: chỉ `OCR_EXTRACTION_UNPARSEABLE`.
  - `FAILED_SYSTEM`: mọi mã khác, **kể cả mã chưa biết**. AI Service thêm mã mới thì cảnh báo bật thừa chứ không im lặng.
- `failure_code` trong DB, API và trang web không đổi.
- Cảnh báo `ClaimSubmissionFailed`, mức `warning`: `FAILED_SYSTEM` tăng trong 1 giờ, có thêm vế "tiến trình khởi động chưa tới 1 giờ" như `OutboxEventFailed` (ADR-0018, quyết định 6).

Giới hạn chấp nhận:

- Policy chết sau khi ghi DB mà chưa kịp đếm thì không báo, giống `PaymentNeedsAttention`. Câu SQL trong runbook vẫn thấy.
- AI Service ghi `EXTRACTION_UNPARSEABLE` cả khi model trả rác hoặc trả một số lỗi HTTP 4xx (VD 400). Model hỏng kiểu đó bị coi là ảnh hỏng. Runbook ghi cách nhận ra trên dashboard.
- Model thẩm định chết thì hồ sơ sang người duyệt, không `FAILED`, nên không có cảnh báo riêng.

## Kế hoạch

1. **Policy** (`ProcessClaimSubmissionsUseCase.Outcome`, `ProcessClaimSubmissionsService`). Test trước, trong `ProcessClaimSubmissionsServiceTest`: `EXTRACTION_UNPARSEABLE` ra `FAILED_UNREADABLE`; `EXTRACTORS_UNAVAILABLE`, `ATTEMPTS_EXHAUSTED`, `PROCESSING_ERROR`, mã lạ, không có mã, job OCR mất, AI từ chối, thiếu bảng quy tắc, hết 8 lần thử ra `FAILED_SYSTEM`; mất hạn giữ lúc ghi `FAILED` thì vẫn là `LEASE_LOST`.
2. **Rule và test Prometheus.** Ca bật: model chết; Policy vừa khởi động lại; AI Service chết hẳn, bật lúc `ClaimSubmissionWaiting` tắt. Ca không bật: ảnh hỏng, kể cả ngay sau khi khởi động; hồ sơ hỏng từ hơn 1 giờ trước; thêm pod mới.
3. **Tài liệu:** runbook, ADR-0018, README gốc, README và CLAUDE.md của Policy, mô tả ô dashboard, hai chỗ ghi "chưa có cảnh báo" ở thiết kế và báo cáo tuần 11.
4. **Kiểm chứng:** `make observability-test`, `mvn verify` của Policy (có `MonitoringContractIT`), phá thử rule, chạy Policy thật với Prometheus thật.
