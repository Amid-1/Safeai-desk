#!/usr/bin/env python3
"""Verify the standalone JDBC lab DDL for IDE resolution. Never connects to a DB."""
from __future__ import annotations

import argparse
from pathlib import Path
import re
import runpy
import sys

ROOT = Path(__file__).resolve().parents[2]
MODEL = Path("tools/ide/message-unified-lab.sql")
LAB = Path("backend/src/test/resources/erasure-pending")
ROUTINES = {
    "step_up_lab.read_message_pair": "message-identity-source.sql",
    "public.observe_message_resource_lab": "message-resource-source.sql",
    "public.observe_message_review_lab": "message-review-source.sql",
    "public.message_candidate_lab": "message-unified-worker.sql",
}
HEADER = """-- Generated PostgreSQL 16 IDE model only. Never execute, deploy or add to Flyway.
-- Verify with python3 -B tools/ide/check-message-unified-lab.py
-- Standalone virtual catalog for the message JDBC readers and worker test.
-- The two schemas belong to separate disposable databases at runtime.
-- Only names and types needed for the worker's join and table lock are shown
-- for chat_messages (V1, V3) and chat_retention_holds_v86 (V86).
CREATE SCHEMA step_up_lab;

CREATE TABLE public.chat_messages (
    id uuid,
    session_id uuid,
    content text,
    organization_id uuid
);

CREATE TABLE public.chat_retention_holds_v86 (
    id uuid
);

-- Both complete R3b table definitions from V112 and V113, including the row type.
"""


def stub(source: str, name: str) -> str:
    """Copy the exact lab interface. Reject unfamiliar or ambiguous declarations."""
    declaration = rf"^[ \t]*CREATE\s+(?:OR\s+REPLACE\s+)?FUNCTION\s+{re.escape(name)}\s*\("
    if len(re.findall(declaration, source, re.MULTILINE | re.IGNORECASE)) != 1:
        raise ValueError(f"{name}: expected exactly one declaration")
    match = re.search(
        rf"^CREATE FUNCTION {re.escape(name)}\(([^()\n]+)\)\n"
        r"RETURNS (boolean|TABLE\([a-z_, \n]+\))\s+LANGUAGE plpgsql\b",
        source, re.MULTILINE,
    )
    if match is None:
        raise ValueError(f"{name}: unexpected signature")
    args, result = match.groups()
    names: list[str] = []
    for arg in args.split(","):
        param = re.fullmatch(r"(p_[a-z_]+) (?:uuid|text|boolean|public\.message_admission_r3b)", arg.strip())
        if param is None or param[1] in names:
            raise ValueError(f"{name}: unexpected parameter")
        names.append(param[1])
    if result.startswith("TABLE("):
        for column in result[6:-1].split(","):
            if not re.fullmatch(r"[a-z_]+ (?:uuid|text|boolean|bigint|timestamptz)", column.strip()):
                raise ValueError(f"{name}: unexpected result column")
    return (source[match.start():match.end()] + " AS $$\nBEGIN\n"
            + "    PERFORM " + ", ".join(names) + ";\n"
            + "    RAISE EXCEPTION 'IDE model only';\nEND;\n$$;\n")


def render(root: Path) -> str:
    # Reuse the V112/V113 and runtime ACL comparison, without reading the IDE overlay.
    gate = runpy.run_path(str(Path(__file__).with_name("check-message-erasure-r3b.py")))
    temp = gate["render_from"](root)
    tables = temp.removeprefix(gate["HEADER"])
    prefix = " ".join(("CREATE", "TABLE"))
    if tables == temp or tables.count(f"{prefix} pg_temp.") != 2:
        raise ValueError("Unexpected R3b table projection")
    tables = tables.replace(f"{prefix} pg_temp.", f"{prefix} public.").replace(
        "REFERENCES pg_temp.message_admission_r3b", "REFERENCES public.message_admission_r3b")
    routines = [stub((root / LAB / path).read_text(encoding="utf-8"), name)
                for name, path in ROUTINES.items()]
    comment = "\n-- Throwing stubs for JDBC resolution only. No runtime logic or grants.\n"
    return HEADER + tables + comment + "\n".join(routines)


def verify(root: Path) -> None:
    if render(root) != (root / MODEL).read_text(encoding="utf-8"):
        raise ValueError("Unified JDBC model differs from its sources")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--print", action="store_true", dest="print_model",
                        help="Print candidate DDL to stdout without changing the model")
    args = parser.parse_args()
    try:
        if args.print_model:
            sys.stdout.write(render(ROOT))
        else:
            verify(ROOT)
            print("PASS: R3b JDBC IDE model matches both R3b tables and four lab signatures")
        return 0
    except (OSError, ValueError) as error:
        print(f"R3B JDBC IDE MODEL BLOCKED: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
