"""Trivy JSON qualification and fail-closed launcher regression tests."""
import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parent
gate = runpy.run_path(str(SCRIPTS / 'independent-security.py'))
TARGET = '.github/security/semgrep-rules/default.yml'
RULE = 'slack-web-hook'
LINE = 1683


def report(rows=None, target=TARGET):
    result = {'SchemaVersion': 2, 'ArtifactType': 'filesystem',
              'ArtifactName': '.'}
    if rows is not None:
        result['Results'] = [{'Target': target, 'Class': 'secret', 'Secrets': rows}]
    return result


def finding(**changes):
    return {'RuleID': RULE, 'StartLine': LINE, 'EndLine': LINE,
            'Match': 'PRIVATE_FIXTURE', 'Code': 'PRIVATE_FIXTURE', **changes}


class TrivyReviewedTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.target = self.root / TARGET
        self.target.parent.mkdir(parents=True)
        self.target.write_text('reviewed public fixture\n', encoding='utf-8')
        self.ledger = self.root / '.github/security/reviewed-findings.json'
        self.ledger.write_text(json.dumps({'schema': 1, 'entries': [{
            'scanner': 'trivy', 'rule': RULE, 'path': TARGET, 'line': LINE,
            'content_sha256': hashlib.sha256(self.target.read_bytes()).hexdigest(),
            'reason': 'deliberately_invalid_token_example',
        }]}), encoding='utf-8')

    def check(self, raw, status=42):
        return gate['trivy_secrets_report'](raw, status, self.root)

    def test_exact_review_and_redaction(self):
        result = self.check(report([finding()]))
        self.assertEqual('PASS', result['status'])
        self.assertEqual(1, len(result['reviewed_findings']))
        self.assertNotIn('PRIVATE_FIXTURE', json.dumps(result))

    def test_changed_rule_location_range_or_bytes_blocks(self):
        for raw in (report([finding(RuleID='other')]),
                    report([finding(StartLine=LINE + 1, EndLine=LINE + 1)]),
                    report([finding(EndLine=LINE + 1)]),
                    report([finding()], target='other.yml'),
                    report([finding(), finding()])):
            self.assertEqual('FAIL', self.check(raw)['status'])
        self.target.write_text('changed\n', encoding='utf-8')
        self.assertEqual('FAIL', self.check(report([finding()]))['status'])

    def test_finding_exit_and_clean_exit_must_agree(self):
        self.assertEqual('PASS', self.check(report(), 0)['status'])
        self.assertEqual('PASS', self.check(report([]), 0)['status'])
        for status in (0, 1, 2, 127):
            self.assertEqual('FAIL', self.check(report([finding()]), status)['status'])
        self.assertEqual('FAIL', self.check(report(), 42)['status'])
        self.assertEqual('FAIL', self.check(report(), 1)['status'])

    def test_malformed_reports_block(self):
        for raw in ({}, {**report(), 'SchemaVersion': 3},
                    {**report(), 'ArtifactType': 'container_image'},
                    {**report(), 'Results': 'broken'},
                    report([finding(EndLine='invalid')]),
                    report([finding(EndLine=LINE - 1)]),
                    report([finding(StartLine=True)])):
            with self.subTest(raw=raw):
                with self.assertRaises((ValueError, KeyError)):
                    self.check(raw)

    def test_real_ledger_is_not_a_global_rule_or_path_allow(self):
        ledger = json.loads((SCRIPTS.parent / 'security/reviewed-findings.json').read_text())
        entries = [e for e in ledger['entries'] if e['scanner'] == 'trivy']
        self.assertEqual(1, len(entries))
        self.assertEqual((RULE, TARGET, LINE), tuple(entries[0][key] for key in ('rule', 'path', 'line')))
        self.assertEqual(
            'cc8ced7631bc2386d210e78dd98c977c0e097c8a2a09cfdf999bc0ffc79e2d52',
            entries[0]['content_sha256']
        )

    def test_launcher_mock_trivy_private_output_and_runtime_failure(self):
        subprocess.run(['git', 'init', '-q', str(self.root)], check=True)
        scripts = self.root / '.github/scripts'
        scripts.mkdir()
        for filename in ('run-trivy-secret-gate.sh', 'independent-security.py'):
            shutil.copyfile(SCRIPTS / filename, scripts / filename)
        bin_dir = self.root.parent / (self.root.name + '-bin')
        bin_dir.mkdir()
        self.addCleanup(shutil.rmtree, bin_dir)
        scanner = bin_dir / 'trivy'
        scanner.write_text(
            '#!/usr/bin/env python3\n'
            'import os, sys\n'
            'from pathlib import Path\n'
            'args = sys.argv[1:]\n'
            'if args == ["--version"]:\n'
            '    print("Version: " + os.environ.get("TEST_TRIVY_VERSION", "0.76.2"))\n'
            '    sys.exit(0)\n'
            'assert args[-1] == "." and "--scanners" in args\n'
            'assert args[args.index("--scanners")+1] == "secret"\n'
            'assert "--ignorefile=" in args and "--secret-config=" in args\n'
            'assert args[args.index("--exit-code")+1] == "42"\n'
            'Path(args[args.index("--output")+1]).write_text(os.environ["TEST_REPORT"])\n'
            'print("PRIVATE_FIXTURE")\n'
            'sys.exit(int(os.environ["TEST_STATUS"]))\n'
        )
        scanner.chmod(0o700)
        for status, expected, version in ((42, 0, '0.76.2'), (1, 1, '0.76.2'), (42, 1, '0.0.0')):
            with tempfile.TemporaryDirectory() as output:
                summary = Path(output) / 'summary.json'
                env = dict(os.environ, PATH=str(bin_dir) + os.pathsep + os.environ['PATH'],
                           TEST_REPORT=json.dumps(report([finding()])), TEST_STATUS=str(status),
                           TEST_TRIVY_VERSION=version)
                result = subprocess.run(
                    ['bash', str(scripts / 'run-trivy-secret-gate.sh'), str(summary)],
                    cwd=self.root, env=env, capture_output=True, text=True
                )
                self.assertEqual(expected, result.returncode, result.stdout + result.stderr)
                self.assertEqual('PASS' if expected == 0 else 'FAIL',
                                 json.loads(summary.read_text())['status'])
                self.assertNotIn('PRIVATE_FIXTURE', result.stdout + result.stderr + summary.read_text())


if __name__ == '__main__':
    unittest.main()
