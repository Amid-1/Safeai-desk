#!/usr/bin/env python3
"""Restore only exact, previously reviewed Semgrep rule bytes from local scratch.

No network, no rule changes, no lock updates, no publishing. Internal use only.
"""
from __future__ import annotations

import argparse
import hashlib
from pathlib import Path
import re
import sys

PACKS = frozenset({
    'default.yml', 'github-actions.yml', 'java.yml', 'javascript.yml', 'typescript.yml',
})
MAX_BYTES = 32 * 1024 * 1024
HOME_PATTERNS = (
    'SafeAI-SAST-Recovery-*/work/rules',
    'SafeAI-Final-Security-*/sast/work/*/rules',
    'SafeAI-SAST-Final-*/sast/work/*/rules',
)
ROOT = Path(__file__).resolve().parents[2]


def load_lock(path: Path) -> dict[str, str]:
    if not path.is_file() or path.is_symlink():
        raise ValueError('Missing or symlinked rule lock')
    locked = {}
    for line in path.read_text(encoding='ascii').splitlines():
        match = re.fullmatch(r'([0-9a-f]{64}) {2}([a-z-]+\.yml)', line)
        if match is None:
            raise ValueError('Malformed rule lock')
        digest, name = match.groups()
        if name not in PACKS or name in locked:
            raise ValueError('Unknown or duplicate rule lock entry')
        locked[name] = digest
    if set(locked) != PACKS:
        raise ValueError('Incomplete rule lock')
    return locked


def reviewed_bytes(path: Path, digest: str) -> bytes | None:
    if path.is_symlink() or not path.is_file():
        return None
    with path.open('rb') as stream:
        data = stream.read(MAX_BYTES + 1)
    if not 0 < len(data) <= MAX_BYTES or hashlib.sha256(data).hexdigest() != digest:
        return None
    return data


def restore(root: Path, sources: list[Path], *, verify_only: bool = False) -> int:
    security = root / '.github/security'
    lock = load_lock(security / 'semgrep-rules.sha256')
    destination = security / 'semgrep-rules'
    if destination.is_symlink() or not destination.is_dir():
        raise ValueError('Expected rule snapshot directory from the patch')
    found: dict[str, bytes] = {}
    missing: list[str] = []
    for name, digest in sorted(lock.items()):
        target = destination / name
        if target.exists() or target.is_symlink():
            if reviewed_bytes(target, digest) is None:
                raise ValueError(f'Existing rule does not match reviewed lock: {name}')
            continue
        if not verify_only:
            for source in sources:
                if source.is_symlink() or not source.is_dir():
                    continue
                try:
                    data = reviewed_bytes(source / name, digest)
                except OSError:
                    continue
                if data is not None:
                    found[name] = data
                    break
        if name not in found:
            missing.append(name)
    if missing:
        raise ValueError('No exact reviewed bytes for: ' + ', '.join(missing))
    # Do not write anything until a complete matching snapshot has been found;
    # then use exclusive creation, never overwrite a local file.
    for name, data in found.items():
        with (destination / name).open('xb') as stream:
            stream.write(data)
    for name, digest in sorted(lock.items()):
        if reviewed_bytes(destination / name, digest) is None:
            raise ValueError(f'Final snapshot verification failed: {name}')
    return len(lock)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--home', type=Path, help='Search only known SafeAI scan dirs')
    parser.add_argument('--source-dir', type=Path, action='append', default=[])
    parser.add_argument('--verify-only', action='store_true')
    args = parser.parse_args()
    sources = list(args.source_dir)
    if args.home is not None:
        for pattern in HOME_PATTERNS:
            sources.extend(sorted(args.home.glob(pattern)))
    try:
        count = restore(ROOT, sources, verify_only=args.verify_only)
    except (OSError, ValueError) as error:
        print(f'SEMGREP RULE SNAPSHOT BLOCKED: {error}', file=sys.stderr)
        return 1
    print(f'PASS: {count} exact reviewed Semgrep rule packs; lock unchanged')
    return 0


if __name__ == '__main__':
    sys.exit(main())
