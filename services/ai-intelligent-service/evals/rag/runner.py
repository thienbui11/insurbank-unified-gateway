"""Chạy bộ câu hỏi qua một `ClauseRetrieverPort` và chấm."""

import json
from dataclasses import dataclass
from pathlib import Path

from evals.rag.metrics import QuestionResult
from insurbank_ai.application.ports.clauses import ClauseRetrieverPort

DEFAULT_QUESTIONS = Path(__file__).with_name("questions.json")
TOP_K = 10
"""MRR@10 cần 10 kết quả; hit@1 và recall@3 lấy từ đầu cùng danh sách."""


@dataclass(frozen=True)
class Question:
    id: str
    category: str
    product_version: str
    question: str
    expected_clause_ids: tuple[str, ...]


def load_questions(path: Path = DEFAULT_QUESTIONS) -> list[Question]:
    data = json.loads(path.read_text(encoding="utf-8"))
    return [
        Question(
            id=q["id"],
            category=q["category"],
            product_version=q["product_version"],
            question=q["question"],
            expected_clause_ids=tuple(q["expected_clause_ids"]),
        )
        for q in data["questions"]
    ]


async def run(questions: list[Question], retriever: ClauseRetrieverPort) -> list[QuestionResult]:
    results: list[QuestionResult] = []
    for q in questions:
        found = await retriever.retrieve(q.product_version, q.question, limit=TOP_K)
        results.append(
            QuestionResult(
                question_id=q.id,
                category=q.category,
                expected=q.expected_clause_ids,
                ranked=tuple(r.clause.clause_id for r in found),
            )
        )
    return results
