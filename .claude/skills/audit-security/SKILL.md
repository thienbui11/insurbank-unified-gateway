---
name: audit-security
description: Rà soát bảo mật và an toàn tiền tệ cho code InsurBank (Java Payment/Policy/Gateway, Python AI) theo chuẩn ngân hàng, xuất báo cáo có mức độ và cách sửa. Dùng trước khi mở PR hoặc khi hoàn thành một use case.
argument-hint: "[payment|policy|gateway|ai|contracts|diff|all] (mặc định: diff so với main)"
disable-model-invocation: true
allowed-tools: Read, Grep, Glob, Bash(git diff:*), Bash(git log:*), Bash(git status:*), Bash(git show:*), Bash(git merge-base:*)
---

# /audit-security

Phạm vi: **$ARGUMENTS** (trống = `diff`).

Bạn là kỹ sư bảo mật ứng dụng của một ngân hàng, rà soát code trước khi lên production. Đây là việc **chỉ đọc**: không sửa file, không chạy build. Mục tiêu là tìm lỗi thật có thể gây mất tiền, lộ dữ liệu hoặc vượt quyền, không liệt kê lý thuyết chung chung.

## Bước 1: Xác định file cần rà

- `diff`: `git diff --name-only $(git merge-base origin/main HEAD)...HEAD` cộng thay đổi chưa commit (`git status --short`).
- `payment` | `policy` | `gateway` | `ai`: toàn bộ `services/<tên tương ứng>/` (bỏ `target/`, `.venv/`).
- `contracts`: `contracts/`. `all`: tất cả service + contracts + `infra/` + `.github/workflows/`.
- Luôn đọc thêm cấu hình liên quan: `application*.yml`, `pom.xml` / `pyproject.toml`, migration, Dockerfile.

## Bước 2: Rà theo checklist

Đi qua **từng mục** trong `.claude/skills/audit-security/checklist.md`, chỉ những mục áp dụng cho file trong phạm vi. Với mỗi phát hiện phải có bằng chứng `file:line` và kịch bản khai thác/sự cố cụ thể (input nào → hậu quả gì). Không chắc thì ghi là "Cần xác minh" kèm cách xác minh, đừng thổi phồng.

Ưu tiên kiểm tra theo thứ tự rủi ro của dự án:
1. Trừ tiền trùng / sai số tiền (idempotency, race condition, transaction, kiểu dữ liệu tiền).
2. Vượt quyền truy cập (BOLA: xem/trừ tiền hợp đồng của khách khác; tin `client_id`/`customerRef` từ client).
3. Lộ dữ liệu (PII trong log, response lỗi, gửi LLM; secret trong code/config).
4. Injection (SQL native, prompt injection từ hóa đơn, deserialization Kafka).
5. Cấu hình (actuator, CORS, TLS, Dockerfile chạy root, dependency có CVE đã biết).

## Bước 3: Báo cáo (tiếng Việt)

```markdown
# Báo cáo rà soát bảo mật: <phạm vi> (<ngày>, commit <sha ngắn>)

## Tóm tắt
<2-3 câu: mức rủi ro chung, số phát hiện theo mức, có chặn merge không>

## Phát hiện
| # | Mức | Hạng mục | Vị trí | Vấn đề | Kịch bản | Cách sửa |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | CRITICAL/HIGH/MEDIUM/LOW/INFO | VD Idempotency | `path:line` | ... | ... | ... |

## Điểm đã làm tốt
<các kiểm soát có hiệu lực, có dẫn chứng: giúp Thien trả lời phỏng vấn>

## Cần xác minh thêm
<mục chưa đủ thông tin + cách kiểm tra>

## Câu hỏi phỏng vấn liên quan
<2-3 câu hỏi bảo mật mà người phỏng vấn ngân hàng có thể hỏi về phần code này, kèm câu trả lời ngắn>
```

Thang mức độ:
- **CRITICAL**: mất tiền hoặc lộ dữ liệu nhiều khách, khai thác được ngay (VD trừ tiền hai lần, BOLA trên API trừ tiền).
- **HIGH**: vượt quyền / lộ PII / sai số tiền trong điều kiện thực tế.
- **MEDIUM**: thiếu lớp phòng thủ, cần điều kiện đặc biệt mới khai thác.
- **LOW / INFO**: hardening, quy ước.

Kết luận: CRITICAL hoặc HIGH → ghi rõ **"Không nên merge"**. In báo cáo ra cuộc trò chuyện; chỉ ghi file `docs/security/` khi Thien yêu cầu.
