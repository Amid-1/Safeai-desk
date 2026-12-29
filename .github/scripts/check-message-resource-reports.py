#!/usr/bin/env python3
"""Require real V114 message source acceptance with no skipped or duplicate cases."""
from pathlib import Path
import sys
from xml.etree import ElementTree

CLASS = 'ru.safeai.gateway.erasure.MessageIndependentResourceIT'
METHOD = 'independentMessageSourceRejectsScopeDriftAclAndCommittedHolds'
MARKER = ('MESSAGE RESOURCE JDBC LIVE PASS: actual V114; tenant and scope; dependency drift; '
          'committed policy and hold; ACL; no PERMIT')


def verify_reports(directory: Path) -> None:
    report = directory / f'TEST-{CLASS}.xml'
    if report.is_symlink() or not report.is_file() or report.stat().st_size > 16 * 1024 * 1024:
        raise ValueError('Missing or invalid message resource report')
    root = ElementTree.parse(report).getroot()
    if (root.tag != 'testsuite' or root.get('name') != CLASS
            or root.get('tests') != '1' or any(root.get(key) != '0' for key in ('failures','errors','skipped'))):
        raise ValueError('Incomplete message resource suite')
    cases = root.findall('testcase')
    if len(cases) != 1 or cases[0].get('name') != METHOD or cases[0].get('classname') != CLASS:
        raise ValueError('Missing or duplicate message resource case')
    if any(cases[0].find(tag) is not None for tag in
           ('failure','error','skipped','flakyFailure','flakyError','rerunFailure','rerunError')):
        raise ValueError('Message resource case not clean')
    lines = '\n'.join(node.text or '' for node in root.iter('system-out')).splitlines()
    if lines.count(MARKER) != 1:
        raise ValueError('Missing or duplicate message resource acceptance marker')


if __name__ == '__main__':
    try:
        if len(sys.argv) != 2:
            raise ValueError('Expected Surefire report directory')
        verify_reports(Path(sys.argv[1]))
        print('MESSAGE RESOURCE REPORT PASS: actual V114 JDBC test; no PERMIT')
    except (OSError, ValueError, ElementTree.ParseError):
        print('MESSAGE RESOURCE REPORT BLOCKED: missing, malformed or failed acceptance', file=sys.stderr)
        sys.exit(1)
