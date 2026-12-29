"""Trivy JSON qualification and fail-closed launcher regression tests."""
import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parent
gate = runpy.run_path(str(SCRIPTS / 'independent-security.py'))
TARGET = '.github/security/semgrep-rules/default.yml'
RULE = 'slack-web-hook'
LINE = 1683
COMMIT = 'a' * 40


def report(rows: list[dict[str, object]] | None = None, target: str = TARGET, *,
           commit: str = COMMIT) -> dict[str, object]:
    result: dict[str, object] = {'SchemaVersion': 2, 'ArtifactType': 'repository',
              'ArtifactName': '.', 'Metadata': {
                  'Commit': commit, 'Author': 'PRIVATE_FIXTURE', 'RepoURL': 'PRIVATE_FIXTURE'}}
    if rows is not None:
        result['Results'] = [{'Target': target, 'Class': 'secret', 'Secrets': rows}]
    return result


def finding(**changes: object) -> dict[str, object]:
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
        return gate['trivy_secrets_report'](raw, status, self.root, expected_commit=COMMIT)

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
                    report([finding(EndLine=True)]),
                    report([finding(EndLine=float(LINE))]),
                    report([finding(StartLine=True)])):
            with self.subTest(raw=raw):
                with self.assertRaises((ValueError, KeyError)):
                    self.check(raw)

    def test_repository_identity_is_required_and_redacted(self):
        clean = report()
        accepted = self.check(clean, 0)
        self.assertEqual('repository', accepted['artifact_type'])
        self.assertEqual(COMMIT, accepted['commit'])
        self.assertNotIn('PRIVATE_FIXTURE', json.dumps(accepted))
        self.assertEqual('PASS', self.check({**clean, 'ArtifactName': str(self.root.resolve())}, 0)['status'])
        cases = (
            ({**clean, 'ArtifactType': 'filesystem'}, 'unexpected-artifact-type'),
            ({**clean, 'ArtifactName': 'https://other.invalid/repo'}, 'unexpected-artifact-name'),
            ({**clean, 'Metadata': None}, 'missing-repository-metadata'),
            ({**clean, 'Metadata': {}}, 'repository-commit-mismatch'),
            (report(commit='b' * 40), 'repository-commit-mismatch'),
            (report(commit='PRIVATE_FIXTURE'), 'repository-commit-mismatch'),
        )
        for raw, code in cases:
            with self.subTest(code=code), self.assertRaisesRegex(gate['TrivyEvidenceError'], code):
                self.check(raw, 0)
        for invalid in ('', 'a' * 39, 'a' * 41, 'a' * 63, 'a' * 65, 'A' * 40):
            with self.subTest(length=len(invalid)), self.assertRaisesRegex(
                    gate['TrivyEvidenceError'], 'invalid-expected-commit'):
                gate['trivy_secrets_report'](clean, 0, self.root, expected_commit=invalid)
        commit64 = 'a' * 64
        accepted64 = gate['trivy_secrets_report'](report(commit=commit64), 0, self.root,
                                                   expected_commit=commit64)
        self.assertEqual('PASS', accepted64['status'])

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
        subprocess.run(['git', 'add', '--all'], cwd=self.root, check=True)
        subprocess.run(['git', '-c', 'user.name=Fixture', '-c',
                        'user.email=fixture@example.invalid', 'commit', '-qm', 'Fixture'],
                       cwd=self.root, check=True)
        commit = subprocess.check_output(['git', 'rev-parse', 'HEAD'],
                                         cwd=self.root, text=True).strip()
        bin_dir = self.root.parent / (self.root.name + '-bin')
        bin_dir.mkdir()
        self.addCleanup(lambda: shutil.rmtree(bin_dir))
        scanner = bin_dir / 'trivy'
        scanner.write_text(
            '#!/usr/bin/env python3\n'
            'import os, sys\n'
            'from pathlib import Path\n'
            'args = sys.argv[1:]\n'
            'if args == ["--version"]:\n'
            '    print("Version: " + os.environ.get("TEST_TRIVY_VERSION", "0.76.2"))\n'
            '    sys.exit(int(os.environ.get("TEST_VERSION_EXIT", "0")))\n'
            'assert args[-1] == "." and "--scanners" in args\n'
            'assert args[args.index("--scanners")+1] == "secret"\n'
            'assert "--ignorefile=" in args and "--secret-config=" in args\n'
            'assert args[args.index("--exit-code")+1] == "42"\n'
            'if "TEST_REPORT" in os.environ:\n'
            '    Path(args[args.index("--output")+1]).write_text(os.environ["TEST_REPORT"])\n'
            'print("PRIVATE_FIXTURE")\n'
            'sys.exit(int(os.environ["TEST_STATUS"]))\n'
        )
        scanner.chmod(0o700)
        good = json.dumps(report([finding()], commit=commit))
        cases = (
            (42, 0, '0.76.2', good, commit, None),
            (1, 1, '0.76.2', good, commit, None),
            (42, 1, '0.76.2', good, commit, 'trivy-version-command-failed'),
            (42, 1, '0.0.0', good, commit, 'trivy-version-mismatch'),
            (42, 1, '0.76.2', json.dumps(report([finding()], commit='b' * 40)),
             commit, 'repository-commit-mismatch'),
            (0, 1, '0.76.2', json.dumps({**report(commit=commit), 'ArtifactType': 'filesystem'}),
             commit, 'unexpected-artifact-type'),
            (0, 1, '0.76.2', '{PRIVATE_FIXTURE', commit, 'invalid-report-json'),
            (2, 1, '0.76.2', None, commit, 'missing-report'),
            (42, 1, '0.76.2', good, 'b' * 40, 'checkout-commit-mismatch'),
        )
        for status, expected, version, raw, github_sha, reason in cases:
            with self.subTest(status=status, reason=reason), tempfile.TemporaryDirectory() as output:
                summary = Path(output) / 'summary.json'
                env = dict(os.environ, PATH=str(bin_dir) + os.pathsep + os.environ['PATH'],
                           TEST_STATUS=str(status), TEST_TRIVY_VERSION=version,
                           TEST_VERSION_EXIT='1' if reason == 'trivy-version-command-failed' else '0',
                           GITHUB_SHA=github_sha)
                env.pop('TEST_REPORT', None)
                if raw is not None:
                    env['TEST_REPORT'] = raw
                result = subprocess.run(
                    ['bash', str(scripts / 'run-trivy-secret-gate.sh'), str(summary)],
                    cwd=self.root, env=env, capture_output=True, text=True, timeout=30
                )
                self.assertEqual(expected, result.returncode, result.stdout + result.stderr)
                evidence = json.loads(summary.read_text())
                self.assertEqual('PASS' if expected == 0 else 'FAIL', evidence['status'])
                if reason is not None:
                    self.assertEqual(reason, evidence['reason'])
                    self.assertIn(f'reason={reason}', result.stderr)
                self.assertNotIn('PRIVATE_FIXTURE', result.stdout + result.stderr + summary.read_text())


def live_contract() -> int:
    """Actual pinned Trivy against a disposable Git repo; never the project or its secrets."""
    with tempfile.TemporaryDirectory(prefix='safeai-trivy-live-') as name:
        base = Path(name)
        root = base / 'checkout'
        root.mkdir()
        scripts = root / '.github/scripts'
        scripts.mkdir(parents=True)
        for filename in ('run-trivy-secret-gate.sh', 'independent-security.py'):
            shutil.copyfile(SCRIPTS / filename, scripts / filename)
        ledger = root / '.github/security/reviewed-findings.json'
        ledger.parent.mkdir(parents=True)
        ledger.write_text('{"schema":1,"entries":[]}\n', encoding='utf-8')
        (root / 'README.txt').write_text('Synthetic clean control only.\n', encoding='utf-8')

        def git(*args: str) -> str:
            return subprocess.check_output(
                ['git', '-c', 'core.hooksPath=/dev/null', *args], cwd=root,
                text=True, stderr=subprocess.PIPE, timeout=30).strip()

        git('init', '-q')
        # Metadata only; no fetch or network access to this synthetic remote.
        git('remote', 'add', 'origin', 'https://example.invalid/synthetic.git')
        for positive in (False, True):
            if positive:
                # Public, deliberately unusable Slack example; assembled only in runner scratch.
                example = ('https://' + 'hooks.' + 'slack.com' + '/services/'
                           + 'T' + '0' * 8 + '/B' + '0' * 8 + '/' + 'X' * 24)
                (root / 'positive.txt').write_text(example + '\n', encoding='utf-8')
            git('add', '--all')
            git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
                'commit', '-qm', 'Synthetic control')
            commit = git('rev-parse', 'HEAD')
            env = dict(os.environ, GITHUB_SHA=commit)
            output = base / ('positive.json' if positive else 'negative.json')
            result = subprocess.run(
                ['bash', str(scripts / 'run-trivy-secret-gate.sh'), str(output)],
                cwd=root, env=env, capture_output=True, timeout=180)
            evidence = json.loads(output.read_text(encoding='utf-8'))
            expected_exit = 42 if positive else 0
            expected_findings = [{'rule': RULE, 'path': 'positive.txt', 'line': 1}] if positive else []
            ok = (result.returncode == int(positive)
                  and evidence.get('artifact_type') == 'repository'
                  and evidence.get('commit') == commit
                  and evidence.get('scanner_exit') == expected_exit
                  and evidence.get('status') == ('FAIL' if positive else 'PASS')
                  and evidence.get('reviewed_findings') == []
                  and evidence.get('blocking_findings') == expected_findings
                  and evidence.get('findings') == expected_findings)
            control = 'positive' if positive else 'negative'
            if not ok:
                # Only expose fixed codes / integers, never raw report fields or scanner logs.
                code = evidence.get('reason')
                safe_codes = ('checkout-unavailable', 'checkout-commit-mismatch', 'scratch-unavailable',
                              'trivy-not-found', 'trivy-version-command-failed', 'trivy-version-mismatch',
                              'unexpected-schema', 'unexpected-artifact-type', 'unexpected-artifact-name',
                              'missing-repository-metadata', 'repository-commit-mismatch',
                              'invalid-expected-commit', 'checkout-commit-changed',
                              'malformed-evidence', 'missing-report', 'invalid-report-json',
                              'scanner-exit-mismatch', 'unreviewed-findings')
                reason = code if code in safe_codes else 'unexpected-control-result'
                status = evidence.get('scanner_exit')
                stage = evidence.get('stage')
                if stage not in ('preflight', 'scan', 'report'):
                    stage = 'control'
                fallback = 'not-started' if stage == 'preflight' else 'unknown'
                print(f'TRIVY LIVE CONTROL: FAIL; control={control}; stage={stage}; reason={reason}; '
                      f'scanner_exit={status if type(status) is int else fallback}', file=sys.stderr)
                return 1
            print(f'TRIVY LIVE CONTROL: PASS; control={control}; scanner_exit={expected_exit}')
    return 0


if __name__ == '__main__':
    if sys.argv[1:] == ['--live']:
        try:
            sys.exit(live_contract())
        except (OSError, ValueError, TypeError, subprocess.SubprocessError):
            print('TRIVY LIVE CONTROL: FAIL; unavailable or malformed control evidence', file=sys.stderr)
            sys.exit(1)
    unittest.main()
