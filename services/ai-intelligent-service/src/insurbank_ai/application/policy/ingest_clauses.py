"""Use case nạp điều khoản từ các file quy tắc Markdown (thiết kế tuần 7, mục 5.3).

Đọc và kiểm tra **mọi** file trước khi ghi: một file sai định dạng thì không có gì được ghi. Việc ghi
là một transaction (xem `ClauseStorePort.save_all`).
"""

from collections.abc import Mapping

from insurbank_ai.application.ports.clauses import ClauseStorePort, SaveResult
from insurbank_ai.domain.policy.clause import Clause, ClauseParseError, parse_clauses


class IngestClauses:
    def __init__(self, store: ClauseStorePort) -> None:
        self._store = store

    async def execute(self, documents: Mapping[str, str]) -> SaveResult:
        """`documents`: tên file → nội dung Markdown. Lỗi định dạng báo kèm tên file."""
        clauses: list[Clause] = []
        for name, markdown in documents.items():
            try:
                clauses.extend(parse_clauses(markdown))
            except ClauseParseError as exc:
                raise ClauseParseError(f"{name}: {exc}") from exc
        return await self._store.save_all(clauses)
