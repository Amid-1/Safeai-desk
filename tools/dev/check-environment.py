#!/usr/bin/env python3
"""CLI entry point for the SafeAI-Desk developer environment report."""
import sys


def run() -> int:
    if sys.version_info < (3, 10):
        print("FAIL: Python 3.10 or later is required to run this checker", file=sys.stderr)
        return 1
    from check_environment import main

    return main()


if __name__ == "__main__":
    sys.exit(run())
