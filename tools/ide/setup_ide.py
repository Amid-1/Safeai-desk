#!/usr/bin/env python3
# SafeAI-Desk/tools/ide/setup_ide.py
"""Check the local Attestation IDE prerequisites without executing project code."""
import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import venv

ROOT = Path(__file__).resolve().parents[2]
IDE_DIR = Path("tools/ide")
MIGRATIONS = Path("attestation-service/src/main/resources/db/migration")
MODEL = IDE_DIR / "attestation-history.sql"
SCRIPTS = tuple(Path("attestation-service") / name for name in (
    "lab_migrations.py", "test_inventory_v111_e2e.py", "test_postgres.py",
    "stepup_live_lab.py", "test_permit_openbao.py", "verify_package.py",
)) + (Path(".github/scripts/test_attestation_ci.py"),)
SCHEMA = re.compile(r"^CREATE SCHEMA attestation_history;[ \t]*$", re.M)
TABLE = re.compile(
    r"^CREATE TABLE attestation_history\.flyway_schema_history\s*\(\s*\n"
    r".*?^\);[ \t]*$", re.M | re.S,
)


def history_definition(text: str) -> str:
    """Extract the exact unquoted pg_dump schema/table definitions; fail on ambiguity."""
    schemas = SCHEMA.findall(text)
    tables = TABLE.findall(text)
    if len(schemas) != 1 or len(tables) != 1:
        raise ValueError("Expected one attestation_history schema and one history table")
    return " ".join((schemas[0] + "\n" + tables[0]).split())


def verify_history_dump(model: str, dump: str) -> None:
    if history_definition(model) != history_definition(dump):
        raise ValueError("Flyway history DDL differs: review the IDE model; no files modified")


def check_sources(root: Path) -> str:
    if not (root / "attestation-service/pom.xml").is_file():
        raise ValueError("SafeAI-Desk Attestation module not found")
    if not (root / MIGRATIONS / "V8__committed_mfa_event_reader.sql").is_file():
        raise ValueError("Attestation V8 migration not found; use the V8 or later checkout")
    for path in SCRIPTS:
        source = (root / path).read_bytes()
        # Compile only; never import project code or create .pyc files.
        compile(source, str(path), "exec", dont_inherit=True)
    model = (root / MODEL).read_text(encoding="utf-8")
    history_definition(model)
    return model


def resolve_java_tool(tool: str, java_home: str | None) -> str:
    executable: str = f"{tool}.exe" if os.name == "nt" else tool

    candidate: str | None
    if java_home:
        candidate = str(Path(java_home) / "bin" / executable)
    else:
        # shutil.which receives a str, not a PathLike (including Python 3.10/Windows).
        # noinspection PyCompatibility
        candidate = shutil.which(str(executable))

    if not isinstance(candidate, str) or not Path(candidate).is_file():
        raise ValueError(
            f"{tool} missing: configure a complete JDK 21 (JAVA_HOME or PATH)"
        )

    return candidate


def check_java() -> None:
    java_home = os.environ.get("JAVA_HOME")
    for tool, pattern in (
        ("java", r'(?:^|\s)version\s+"(\d+)(?:[."]|-)'),
        ("javac", r"^javac\s+(\d+)(?:\.|\s|$|-)"),
    ):
        path = resolve_java_tool(tool, java_home)
        result = subprocess.run(
            [path, "-version"], capture_output=True, text=True, timeout=10,
        )
        match = re.search(pattern, result.stdout + "\n" + result.stderr, re.MULTILINE)
        if result.returncode or match is None or match.group(1) != "21":
            raise ValueError(f"{tool} must be version 21 (JAVA_HOME or PATH)")


def check_standard_library() -> None:
    import importlib
    from contextlib import ExitStack

    # Exercise the context manager used by the lab launchers as well as imports.
    with ExitStack():
        for module in (
            "argparse", "ast", "hashlib", "json", "pathlib", "re",
            "secrets", "select", "subprocess", "typing", "uuid",
        ):
            importlib.import_module(module)


def create_venv(root: Path) -> Path:
    """Create an ignored, fresh root .venv, without pip or network access."""
    destination = root / ".venv"
    if destination.exists() or destination.is_symlink():
        raise ValueError(".venv already exists; use its interpreter or choose an existing SDK")
    # Require Git ignore rules to cover the location; no .git edits.
    ignored = subprocess.run(
        ["git", "-C", str(root), "check-ignore", "-q", "--", ".venv/"],
        capture_output=True, timeout=10,
    )
    if ignored.returncode != 0:
        raise ValueError(".venv/ is not ignored by Git; refusing to create it")
    tracked = subprocess.run(
        ["git", "-C", str(root), "ls-files", "-z", "--", ".venv"],
        capture_output=True, timeout=10,
    )
    if tracked.returncode or tracked.stdout:
        raise ValueError(".venv has tracked files or Git check failed")
    # Exclusive directory creation also rejects an existing path at this point.
    destination.mkdir()
    venv.EnvBuilder(with_pip=False).create(str(destination))
    return destination / ("Scripts/python.exe" if os.name == "nt" else "bin/python")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="Read-only checks (default)")
    mode.add_argument(
        "--create-venv", action="store_true", help="Create a new ignored .venv, without pip",
    )
    parser.add_argument(
        "--verify-history-dump", type=Path,
        help="Compare the IDE model with a local, schema-only Attestation dump",
    )
    options = parser.parse_args()
    try:
        if sys.version_info < (3, 10):
            raise ValueError("Python 3.10+ required")
        check_standard_library()
        model = check_sources(ROOT)
        print(
            f"PASS: Python {sys.version.split()[0]}, standard library and "
            f"{len(SCRIPTS)} script syntax checks"
        )
        if options.verify_history_dump is not None:
            verify_history_dump(model, options.verify_history_dump.read_text(encoding="utf-8"))
            print("PASS: history schema/table definitions match the supplied dump")
        check_java()
        print("PASS: java and javac 21")
        interpreter = Path(sys.executable).absolute()
        if options.create_venv:
            interpreter = create_venv(ROOT)
            print("PASS: new local .venv created; no packages installed")
        print(f"Python interpreter: {interpreter}")
        print(f"DDL source 1: {ROOT / MIGRATIONS}")
        print(f"DDL source 2: {ROOT / MODEL}")
        print("SQL resolution: attestation-service and .github/scripts/test_attestation_ci.py")
        print("PASS: IDE prerequisites; no CI, DB or migration execution")
        return 0
    except (OSError, ValueError, ImportError, SyntaxError, subprocess.SubprocessError) as failure:
        print(f"STOP: {failure}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
