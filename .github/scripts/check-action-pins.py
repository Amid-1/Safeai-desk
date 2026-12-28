#!/usr/bin/env python3
"""Read-only pin inventory check; require reviewed SHA and release comment for every external action."""
from pathlib import Path
import json
import re
import sys

REFERENCE = re.compile(r'^\s*(?:-\s+)?uses:\s+(\S+)(?:\s+#\s+(.+?))?\s*$')
USES_KEY = re.compile(r'(?<![\w.-])(?:uses|"uses"|\'uses\')\s*:')
ACTION = re.compile(r'([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)@([0-9a-f]{40})')
VERSION = re.compile(r'[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+@v[0-9][A-Za-z0-9_.-]*')
SHA = re.compile(r'[0-9a-f]{40}')


def require(ok: bool, message: str) -> None:
    if not ok:
        raise ValueError(message)


def unique(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        require(key not in result, 'Duplicate action lock key')
        result[key] = value
    return result


def check(root: Path) -> int:
    lock_path = root / '.github/security/action-pins.json'
    require(lock_path.is_file() and not lock_path.is_symlink(), 'Missing action lock')
    lock = json.loads(lock_path.read_text(encoding='utf-8'), object_pairs_hook=unique)
    require(isinstance(lock, dict) and set(lock) == {'schema', 'actions'} and lock['schema'] == 1,
            'Invalid action lock schema')
    pins = lock['actions']
    require(isinstance(pins, dict) and bool(pins), 'Missing action pins')
    for version, sha in pins.items():
        require(VERSION.fullmatch(version) is not None and isinstance(sha, str)
                and SHA.fullmatch(sha) is not None, 'Invalid action pin')
    seen: set[str] = set()
    count = 0
    workflow_dir = root / '.github/workflows'
    workflows = sorted(p for p in workflow_dir.iterdir() if p.suffix in ('.yml', '.yaml'))
    require(bool(workflows), 'No workflows to check')
    for path in workflows:
        require(path.is_file() and not path.is_symlink(), 'Invalid workflow file')
        for number, line in enumerate(path.read_text(encoding='utf-8').splitlines(), 1):
            if line.lstrip().startswith('#') or not USES_KEY.search(line):
                continue
            location = f'{path.name}:{number}'
            match = REFERENCE.fullmatch(line)
            if match is None:
                raise ValueError('Noncanonical uses declaration at ' + location)
            reference, version = match.groups()
            if reference.startswith('./'):
                # Local reusable workflows are tied to the same committed tree.
                require('..' not in Path(reference).parts and '@' not in reference,
                        'Unsafe local use at ' + location)
                continue
            action = ACTION.fullmatch(reference)
            if action is None or version is None:
                raise ValueError('External action not SHA-pinned at ' + location)
            key = action[1] + '@' + version
            require(pins.get(key) == action[2], 'Action pin differs from reviewed lock at ' + location)
            seen.add(key)
            count += 1
    require(seen == set(pins), 'Unused or missing action pins in lock')
    return count


if __name__ == '__main__':
    try:
        total = check(Path(__file__).resolve().parents[2])
    except (OSError, ValueError, TypeError, KeyError) as error:
        print(f'ACTION PINS BLOCKED: {error}', file=sys.stderr)
        sys.exit(1)
    print(f'ACTION PINS OK: {total} external references')
