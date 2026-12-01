# Cấu hình Claude Code cho InsurBank

Thư mục này được commit để mọi phiên Claude Code (VS Code, terminal, claude.ai/code) dùng chung một bộ quy tắc. Quy tắc dự án nằm ở `CLAUDE.md` gốc và `services/*/CLAUDE.md`.

| File | Vai trò |
| --- | --- |
| `settings.json` | Quyền (allow/ask/deny) và đăng ký hooks |
| `hooks/guard.py` | PreToolUse: chặn sửa migration đã merge, file bí mật, `target/`, push thẳng/force `main`, `flyway clean`, xóa volume |
| `hooks/post_edit.py` | PostToolUse: ruff cho Python; quét quy ước Java, Flyway SQL, Avro (BACKWARD so với `main`), JSON/YAML |
| `hooks/stop_verify.py` | Stop: `mvn test` hoặc ruff + mypy + pytest cho service vừa sửa; lỗi thì Claude phải sửa (tối đa 3 vòng) |
| `skills/implement-service/` | `/implement-service <payment\|policy> <use-case>` |
| `skills/audit-security/` | `/audit-security [payment\|policy\|gateway\|ai\|contracts\|diff\|all]` |
| `../.mcp.json` | MCP: `context7` (tài liệu thư viện), `payment-db`, `policy-db` (Postgres local, chỉ đọc) |

## Cài đặt trên máy Windows

1. Cài **Git for Windows** (Claude Code trên Windows chạy hook qua Git Bash), **JDK 21**, **Maven 3.9+**, **uv** (`powershell -c "irm https://astral.sh/uv/install.ps1 | iex"`). Kiểm tra: `java -version`, `mvn -v`, `uv --version`.
2. Mở thư mục repo trong VS Code, mở Claude Code. Lần đầu Claude Code hỏi có tin cậy các MCP server trong `.mcp.json` không: chọn bật `context7`; bật `payment-db`, `policy-db` khi đã chạy `make infra-up`.
3. MCP Postgres đọc mật khẩu từ biến môi trường `PAYMENT_DB_PASSWORD`, `POLICY_DB_PASSWORD` (mặc định là giá trị trong `.env.example`). Nếu bạn đổi mật khẩu trong `.env`, đặt biến môi trường trước khi mở VS Code, VD PowerShell: `$env:PAYMENT_DB_PASSWORD="..."`.
4. Thử: gõ `/implement-service payment auto-debit` hoặc `/audit-security diff`.

## Tùy chỉnh cá nhân

- Cấu hình riêng không commit: `.claude/settings.local.json`, `CLAUDE.local.md` (đã có trong `.gitignore`).
- Tắt tạm hook Stop khi chỉ sửa tài liệu dài: đặt biến môi trường `INSURBANK_SKIP_VERIFY=1`.
- Trạng thái của hook (service cần build lại) nằm ở `.claude/state/`, không commit.
