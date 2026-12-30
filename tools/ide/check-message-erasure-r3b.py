#!/usr/bin/env python3
"""Read-only, version-specific check of the IntelliJ R3b temporary DDL overlay.

Not a generic SQL parser, migration runner, database connection or security gate.
"""
from __future__ import annotations

import argparse
from pathlib import Path
import re
import sys
import textwrap

ROOT = Path(__file__).resolve().parents[2]
MIGRATIONS = Path("backend/src/main/resources/db/migration")
V112 = MIGRATIONS / "V112__message_erasure_journal.sql"
V113 = MIGRATIONS / "V113__message_erasure_signed_admission.sql"
ACL = Path("backend/src/main/resources/db/acl/runtime-v90.sql")
MODEL = Path("tools/ide/message-erasure-r3b.sql")
TABLES = ("message_admission_r3b", "message_journal_r3b")

HEADER = """-- GENERATED IDE-ONLY DDL overlay for V112 + V113 (PostgreSQL 16).
-- Verify: python3 -B tools/ide/check-message-erasure-r3b.py
-- Never execute, deploy, migrate or use as an ACL/security model.
-- public comes from the authoritative backend source; no duplicate public tables.
-- pg_temp here is a virtual IDE schema, not a persistent PostgreSQL schema.
-- PostgreSQL reserves pg_* schema names; this declaration is for IDE parsing only.
-- The real $shape113$ uses session-local TEMP tables with ON COMMIT DROP.
-- Columns, defaults and constraints mirror the reviewed reference only.

CREATE SCHEMA pg_temp;

"""


def exactly_one(pattern: str, source: str, label: str) -> str:
    matches = list(re.finditer(pattern, source, flags=re.MULTILINE | re.DOTALL))
    if len(matches) != 1:
        raise ValueError(f"{label}: expected exactly one reviewed definition")
    return matches[0].group(1)


def shape(source: str) -> str:
    return exactly_one(r"^DO \$shape113\$\n(.*?)^\$shape113\$;[ \t]*$",
                       source, "shape113")


def create_body(source: str, table: str, *, temporary: bool) -> str:
    prefix = "    CREATE TEMP TABLE pg_temp." if temporary else "CREATE TABLE public."
    ending = "    ) ON COMMIT DROP;" if temporary else ");"
    body = exactly_one(
        r"^" + re.escape(prefix + table + " (") + r"\n(.*?)\n^" +
        re.escape(ending) + r"[ \t]*$", source, f"CREATE {table}")
    return textwrap.dedent(body)


def additions(source: str, table: str, *, temporary: bool) -> str:
    indent = "    " if temporary else ""
    schema = "pg_temp" if temporary else "public"
    relation = re.escape(f"{schema}.{table}")
    pattern = rf"^{indent}ALTER TABLE {relation}\n(.*?);[ \t]*$"
    body = exactly_one(pattern, source, f"ALTER {table}")
    lines = textwrap.dedent(body).splitlines()
    result: list[str] = []
    # V113 consists only of ADD COLUMN and ADD CONSTRAINT actions. Refuse a
    # future unsupported action rather than attempt to model arbitrary SQL.
    for line in lines:
        if line.startswith("ADD COLUMN "):
            result.append(line.removeprefix("ADD COLUMN "))
        elif line.startswith("ADD CONSTRAINT "):
            result.append(line.removeprefix("ADD "))
        elif line.startswith(" ") and result:
            result.append(line)
        else:
            raise ValueError(f"ALTER {table}: unsupported reviewed action")
    if not result:
        raise ValueError(f"ALTER {table}: empty definition")
    return "\n".join(result)


def temp_references(body: str) -> str:
    # Only the qualified FK target is renamed. Do not normalize SQL literals,
    # expressions, column order, constraints, or defaults.
    return body.replace("REFERENCES public.message_admission_r3b",
                        "REFERENCES pg_temp.message_admission_r3b")


def render(v112: str, v113: str, acl: str) -> str:
    reference = shape(v113)
    if reference != shape(acl):
        raise ValueError("V113 and runtime ACL shape113 differ")
    definitions: list[str] = []
    for table in TABLES:
        base = temp_references(create_body(v112, table, temporary=False))
        extra = temp_references(additions(v113, table, temporary=False))
        expected_base = create_body(reference, table, temporary=True)
        expected_extra = additions(reference, table, temporary=True)
        if base != expected_base or extra != expected_extra:
            raise ValueError(f"{table}: migration and PostgreSQL reference differ")
        # A final, flat CREATE TABLE is easier for an offline IDE to resolve
        # than ALTER ADD NOT NULL on an existing relation. No invented defaults.
        body = textwrap.indent(base + ",\n" + extra, "    ")
        definitions.append(f"CREATE TABLE pg_temp.{table} (\n{body}\n);\n")
    return HEADER + "\n".join(definitions)


def render_from(root: Path) -> str:
    v112, v113, acl = ((root / path).read_text(encoding="utf-8")
                       for path in (V112, V113, ACL))
    return render(v112, v113, acl)


def verify(root: Path) -> None:
    expected = render_from(root)
    if (root / MODEL).read_text(encoding="utf-8") != expected:
        raise ValueError("IDE overlay differs from reviewed V112/V113/runtime ACL")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--print", action="store_true", dest="print_model",
                        help="print candidate DDL to stdout; never write files")
    args = parser.parse_args()
    try:
        if args.print_model:
            sys.stdout.write(render_from(ROOT))
        else:
            verify(ROOT)
            print("PASS: R3b IDE overlay matches V112, V113 and runtime ACL reference")
        return 0
    except (OSError, UnicodeError, ValueError) as error:
        print(f"R3B IDE MODEL BLOCKED: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
