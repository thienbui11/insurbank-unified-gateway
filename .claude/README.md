# Claude Code configuration for InsurBank

This folder is committed so that every Claude Code session (VS Code, terminal, claude.ai/code) works with the same rules. Project rules live in the root `CLAUDE.md` and in `services/*/CLAUDE.md`.

| File | Role |
| --- | --- |
| `settings.json` | Permissions (allow/ask/deny) and hook registration |
| `hooks/guard.py` | PreToolUse: blocks edits to merged migrations, secret files and `target/`, direct or force pushes to `main`, `flyway clean`, and volume deletion |
| `hooks/post_edit.py` | PostToolUse: ruff for Python; checks Java, Flyway SQL and Avro conventions (two-way compatibility against `main`, same rules as CI: `contracts/check.py`), and JSON/YAML syntax |
| `hooks/stop_verify.py` | Stop: runs `mvn test`, or ruff + mypy + pytest, for the services just edited; on failure Claude must fix it (up to 3 rounds) |
| `skills/implement-service/` | `/implement-service <payment\|policy> <use-case>` |
| `skills/audit-security/` | `/audit-security [payment\|policy\|gateway\|ai\|contracts\|diff\|all]` |
| `../.mcp.json` | MCP: `context7` (library docs), `payment-db`, `policy-db` (local Postgres, read-only) |

## Setup on Windows

1. Install **Git for Windows** (Claude Code on Windows runs hooks through Git Bash), **JDK 21**, **Maven 3.9+** and **uv** (`powershell -c "irm https://astral.sh/uv/install.ps1 | iex"`). Check with `java -version`, `mvn -v`, `uv --version`.
2. Open the repository folder in VS Code and open Claude Code. On first start, Claude Code asks whether to trust the MCP servers in `.mcp.json`: enable `context7`; enable `payment-db` and `policy-db` once `make infra-up` is running.
3. The Postgres MCP servers read their passwords from the `PAYMENT_DB_PASSWORD` and `POLICY_DB_PASSWORD` environment variables (defaults match `.env.example`). If you change the passwords in `.env`, set the variables before opening VS Code, e.g. in PowerShell: `$env:PAYMENT_DB_PASSWORD="..."`.
4. Try it: type `/implement-service payment auto-debit` or `/audit-security diff`.

## Personal overrides

- Uncommitted personal config: `.claude/settings.local.json` and `CLAUDE.local.md` (both in `.gitignore`).
- To skip the Stop hook temporarily while editing long documents, set the environment variable `INSURBANK_SKIP_VERIFY=1`.
- Hook state (services waiting to be rebuilt) lives in `.claude/state/` and is not committed.
