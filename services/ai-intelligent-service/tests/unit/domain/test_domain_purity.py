"""Bản Python của ArchitectureTest bên Java: `domain` không phụ thuộc framework hay tầng ngoài."""

import ast
from pathlib import Path

import pytest

DOMAIN = Path(__file__).resolve().parents[3] / "src" / "insurbank_ai" / "domain"
FORBIDDEN = (
    "fastapi",
    "pydantic",
    "pydantic_settings",
    "langchain",
    "langchain_core",
    "sqlalchemy",
    "httpx",
    "structlog",
    "confluent_kafka",
    "insurbank_ai.application",
    "insurbank_ai.infrastructure",
    "insurbank_ai.api",
    "insurbank_ai.core",
)


def _imported_modules(path: Path) -> set[str]:
    tree = ast.parse(path.read_text(encoding="utf-8"))
    modules: set[str] = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            modules.update(alias.name for alias in node.names)
        elif isinstance(node, ast.ImportFrom) and node.module:
            modules.add(node.module)
    return modules


def _domain_files() -> list[Path]:
    return sorted(DOMAIN.rglob("*.py"))


def test_domain_package_exists() -> None:
    assert _domain_files(), f"Không tìm thấy file nào trong {DOMAIN}"


@pytest.mark.parametrize("path", _domain_files(), ids=lambda p: p.relative_to(DOMAIN).as_posix())
def test_domain_imports_only_standard_library_and_domain(path: Path) -> None:
    violations = {
        module
        for module in _imported_modules(path)
        for forbidden in FORBIDDEN
        if module == forbidden or module.startswith(f"{forbidden}.") or module.startswith(f"{forbidden}_")
    }

    assert not violations, f"{path.name} import {sorted(violations)}"
