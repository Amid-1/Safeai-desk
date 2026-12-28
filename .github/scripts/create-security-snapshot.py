#!/usr/bin/env python3
"""Materialize exactly the committed regular Git blobs, without checkout filters."""
from __future__ import annotations

import argparse
import hashlib
from pathlib import Path, PurePosixPath
import subprocess
import sys
from typing import IO


def git(repo: Path, *args: str) -> bytes:
    return subprocess.check_output(
        ['git', '--no-replace-objects', *args], cwd=repo, stderr=subprocess.DEVNULL,
    )


def tree_entries(repo: Path, commit: str, algorithm: str) -> list[tuple[PurePosixPath, bytes]]:
    entries: list[tuple[PurePosixPath, bytes]] = []
    seen: set[PurePosixPath] = set()
    digest_length = hashlib.new(algorithm).digest_size * 2
    for entry in git(repo, 'ls-tree', '-r', '-z', commit).split(b'\0'):
        if not entry:
            continue
        metadata, raw_name = entry.split(b'\t', 1)
        mode, kind, oid = metadata.split()
        name = raw_name.decode('utf-8')
        path = PurePosixPath(name)
        if (mode not in (b'100644', b'100755') or kind != b'blob'
                or len(oid) != digest_length or any(c not in b'0123456789abcdef' for c in oid)):
            raise ValueError('Non-regular or invalid Git tree entry')
        if (not path.parts or path.is_absolute() or path.as_posix() != name
                or '..' in path.parts or '.git' in path.parts or path in seen):
            raise ValueError('Unsafe or duplicate Git tree path')
        seen.add(path)
        entries.append((path, oid))
    if not entries:
        raise ValueError('Empty Git snapshot')
    return entries


def copy_blob(source: IO[bytes], requests: IO[bytes], oid: bytes, path: Path, algorithm: str) -> None:
    requests.write(oid + b'\n')
    requests.flush()
    header = source.readline().split()
    if len(header) != 3 or header[:2] != [oid, b'blob']:
        raise ValueError('Unexpected Git blob response')
    size = int(header[2])
    if size < 0:
        raise ValueError('Invalid Git blob size')
    digest = hashlib.new(algorithm)
    digest.update(b'blob ' + str(size).encode('ascii') + b'\0')
    path.parent.mkdir(parents=True, exist_ok=True)
    remaining = size
    # Exclusive creation catches path collisions and never overwrites a file.
    with path.open('xb') as output:
        while remaining:
            chunk = source.read(min(remaining, 1024 * 1024))
            if not chunk:
                raise ValueError('Truncated Git blob')
            output.write(chunk)
            digest.update(chunk)
            remaining -= len(chunk)
    if source.read(1) != b'\n' or digest.hexdigest().encode('ascii') != oid:
        raise ValueError('Git snapshot blob checksum or boundary mismatch')


def create_snapshot(repo: Path, destination: Path) -> tuple[str, int]:
    commit = git(repo, 'rev-parse', '--verify', 'HEAD^{commit}').decode('ascii').strip()
    algorithm = git(repo, 'rev-parse', '--show-object-format').decode('ascii').strip()
    if algorithm not in ('sha1', 'sha256'):
        raise ValueError('Unsupported Git object format')
    entries = tree_entries(repo, commit, algorithm)
    # No preexisting directory, symlinks, .git contents, or untracked files.
    destination.mkdir(mode=0o700)
    with subprocess.Popen(
        ['git', '--no-replace-objects', 'cat-file', '--batch'],
        cwd=repo, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
    ) as process:
        requests = process.stdin
        source = process.stdout
        if requests is None or source is None:
            raise ValueError('Git blob pipes unavailable')
        for relative, oid in entries:
            copy_blob(source, requests, oid, destination.joinpath(*relative.parts), algorithm)
        requests.close()
        if process.wait() != 0:
            raise ValueError('Git blob stream failed')
    return commit, len(entries)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('destination', type=Path)
    args = parser.parse_args()
    try:
        commit, count = create_snapshot(Path.cwd(), args.destination)
        print(f'PASS: exact Git snapshot of {commit}; {count} regular blobs verified')
        return 0
    except (OSError, ValueError, subprocess.SubprocessError):
        # Do not log paths or contents from a failed snapshot.
        print('FAIL: cannot create complete and exact Git snapshot', file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
