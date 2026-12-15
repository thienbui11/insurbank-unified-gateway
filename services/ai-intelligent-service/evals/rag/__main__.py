"""CLI đo truy xuất điều khoản.

    uv run python -m evals.rag run

Cần PostgreSQL đã migrate và đã nạp điều khoản (`uv run python -m insurbank_ai.ingest_clauses
../../mock-data/policy-rules`), kết nối qua `DATABASE_URL`. Tuần 7 chỉ ghi mốc, không đặt ngưỡng;
tuần 8 so tìm kiếm lai với mốc này.
"""

import argparse
import asyncio
import os
import sys
from collections import defaultdict
from pathlib import Path

from evals._console import use_utf8_console
from evals.rag.metrics import QuestionResult, Summary, summarize
from evals.rag.runner import DEFAULT_QUESTIONS, load_questions, run
from insurbank_ai.core.config import get_settings
from insurbank_ai.infrastructure.persistence.db import create_db_engine
from insurbank_ai.infrastructure.vectorstore.lexical_retriever import PostgresLexicalClauseRetriever


def format_report(results: list[QuestionResult]) -> str:
    total = summarize(results)
    lines = [
        f"Câu hỏi: {len(results)} ({total.answerable} có đáp án, {total.trap_questions} bẫy phiên bản)",
        "",
        _metrics_line("TẤT CẢ (có đáp án)", total),
    ]
    by_category: dict[str, list[QuestionResult]] = defaultdict(list)
    for r in results:
        by_category[r.category].append(r)
    for category, group in by_category.items():
        if any(r.expected for r in group):
            lines.append(_metrics_line(category, summarize(group)))
    lines += [
        "",
        f"Bẫy phiên bản (kỳ vọng rỗng): {total.trap_returned_nothing}/{total.trap_questions} trả về rỗng, "
        f"{total.trap_returned_something}/{total.trap_questions} trả về điều khoản của phiên bản được hỏi",
        "",
        "Câu không có đáp án đúng ở hạng 1:",
    ]
    for r in results:
        if r.expected and (not r.ranked or r.ranked[0] not in r.expected):
            lines.append(
                f"  {r.question_id} [{r.category}] kỳ vọng {list(r.expected)} nhận {list(r.ranked[:3])}"
            )
    return "\n".join(lines)


def _metrics_line(label: str, s: Summary) -> str:
    return (
        f"{label:<22} n={s.answerable:<3} hit@1={s.hit_at_1:.3f}  recall@3={s.recall_at_3:.3f}  "
        f"MRR@10={s.mrr_at_10:.3f}"
    )


async def _run(questions_path: Path, database_url: str) -> list[QuestionResult]:
    engine = create_db_engine(database_url)
    try:
        return await run(load_questions(questions_path), PostgresLexicalClauseRetriever(engine))
    finally:
        await engine.dispose()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="evals.rag", description="Đo truy xuất điều khoản")
    sub = parser.add_subparsers(dest="command", required=True)
    run_parser = sub.add_parser("run", help="Chạy bộ câu hỏi trên PostgreSQL đã nạp điều khoản")
    run_parser.add_argument("--questions", type=Path, default=DEFAULT_QUESTIONS)
    args = parser.parse_args(argv)
    use_utf8_console()
    url = os.environ.get("DATABASE_URL") or get_settings().database_url
    results = asyncio.run(_run(args.questions, url))
    print(format_report(results))
    return 0


if __name__ == "__main__":
    sys.exit(main())
