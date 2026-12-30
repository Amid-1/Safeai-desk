#!/usr/bin/env python3
"""Check exactly the fresh Redis topology methods; export no arbitrary XML contents."""
import json
from pathlib import Path
import sys
from xml.etree import ElementTree

PREFIX = 'ru.safeai.gateway.ratelimit.external.'
EXPECTED = {
    PREFIX + 'RedisClusterRateLimitIT': {'luaScriptsExecuteWithoutCrossSlot'},
    PREFIX + 'RedisSentinelFailoverIT': {
        'rateLimiterRecoversAfterSentinelFailover',
        'rejectsTrustedCertificateWithWrongServerIdentity',
    },
}
BAD = {'skipped', 'error', 'failure', 'flakyFailure', 'flakyError', 'rerunFailure', 'rerunError'}


def verify_reports(directory: Path) -> list[str]:
    files = sorted(directory.glob('TEST-*.xml'))
    if {p.name for p in files} != {'TEST-' + name + '.xml' for name in EXPECTED}:
        raise ValueError('Missing or unexpected Redis topology test suites')
    observed = set()
    for path in files:
        suite = ElementTree.parse(path).getroot()
        cls = path.name[len('TEST-'):-len('.xml')]
        methods = EXPECTED[cls]
        if (suite.tag != 'testsuite' or suite.get('name') != cls
                or suite.get('tests') != str(len(methods))
                or any(suite.get(key) != '0' for key in ('failures', 'errors', 'skipped'))):
            raise ValueError('Redis topology suite counters differ')
        for case in suite.findall('testcase'):
            name = case.get('name')
            if (case.get('classname') != cls or name not in methods
                    or any(node.tag in BAD for node in case.iter())
                    or (cls, name) in observed):
                raise ValueError('Unexpected, duplicate, skipped or failed Redis topology method')
            observed.add((cls, name))
    if observed != {(cls, method) for cls, methods in EXPECTED.items() for method in methods}:
        raise ValueError('Redis topology method inventory differs')
    return sorted(cls + '.' + method for cls, method in observed)


def main(root: Path) -> int:
    try:
        cases = verify_reports(root / 'backend/target/failsafe-reports')
    except (OSError, ValueError, ElementTree.ParseError):
        print('FAIL: missing, malformed or failed Redis topology reports', file=sys.stderr)
        return 1
    print(json.dumps({'status': 'PASS', 'cases': cases}, ensure_ascii=True))
    return 0


if __name__ == '__main__':
    raise SystemExit(main(Path(sys.argv[1] if len(sys.argv) > 1 else '.').resolve()))
