# SPDX-License-Identifier: AGPL-3.0-or-later

import ast
import tomllib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def _imports_ui(node: ast.AST, depth: int) -> bool:
    if isinstance(node, ast.Import):
        names = [alias.name for alias in node.names]
    elif isinstance(node, ast.ImportFrom):
        if node.level and node.level != depth:
            return False
        prefix = f"{node.module}." if node.module else ""
        names = [prefix + alias.name for alias in node.names]
    else:
        return False
    return any(name.removeprefix("scribe.").split(".")[0] == "ui" for name in names)


def test_library_does_not_import_ui() -> None:
    config = tomllib.loads((ROOT / "pyproject.toml").read_text(encoding="utf-8"))
    sources = config["tool"]["hatch"]["build"]["targets"]["wheel"]["force-include"]
    violations = []
    for source in sources.keys() - {"cli.py", "__main__.py", "ui"}:
        path = ROOT / source
        files = [path] if path.is_file() else path.rglob("*.py")
        for file in files:
            relative = file.relative_to(ROOT)
            for node in ast.walk(ast.parse(file.read_bytes(), filename=str(file))):
                if _imports_ui(node, len(relative.parts)):
                    violations.append(f"{relative}:{node.lineno}: {ast.unparse(node)}")
    assert not violations, "Move UI imports to the CLI or UI package:\n" + "\n".join(
        sorted(violations)
    )
