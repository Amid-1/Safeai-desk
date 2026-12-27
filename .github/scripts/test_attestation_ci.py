# SafeAI-Desk/.github/scripts/test_attestation_ci.py
"""Negative tests for independent report and migration gates."""
import ast
import importlib.util
import json
import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path
from xml.etree import ElementTree


def load(name, filename):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(filename))
    if spec is None or spec.loader is None:
        raise ImportError(f"Cannot load {filename}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


reports = load('attestation_reports', 'check-attestation-reports.py')
flyway = load('attestation_migrations', 'check-flyway-migrations.py')
final = load('trusted_source_final', 'check-trusted-source-final.py')


class DockerMavenBootstrapTests(unittest.TestCase):
    @staticmethod
    def run_build(failed_versions: int, package_code: int) -> tuple[int, list[str], str]:
        dockerfile = Path(__file__).resolve().parents[2] / 'attestation-service/Dockerfile'
        commands = dockerfile.read_text(encoding='utf-8').splitlines()
        start = commands.index('RUN --mount=type=cache,target=/root/.m2 ' + chr(92))
        body: list[str] = []
        for line in commands[start + 1:]:
            body.append(line.rstrip().removesuffix(chr(92)))
            if not line.rstrip().endswith(chr(92)):
                break
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            backend = root / 'backend'
            backend.mkdir()
            bin_dir = root / 'bin'
            bin_dir.mkdir()
            log = root / 'calls.log'
            wrapper = backend / 'mvnw'
            wrapper.write_text(
                '#!/bin/sh\n'
                'if [ "$1" = --version ]; then\n'
                '  echo version >> "$CALLS"\n'
                '  test "$(grep -c "^version$" "$CALLS")" -gt "$FAILED_VERSIONS"\n'
                'else\n'
                '  echo package >> "$CALLS"\n'
                '  exit "$PACKAGE_CODE"\n'
                'fi\n', encoding='utf-8')
            timeout = bin_dir / 'timeout'
            timeout.write_text(
                '#!/bin/sh\n'
                'test "$MVNW_VERBOSE" = true && test "$1" = --kill-after=5s && '
                'test "$2" = 90s || exit 99\n'
                'shift 2\nexec "$@"\n', encoding='utf-8')
            sleep = bin_dir / 'sleep'
            sleep.write_text('#!/bin/sh\necho "sleep $1" >> "$CALLS"\n', encoding='utf-8')
            for executable in (wrapper, timeout, sleep):
                executable.chmod(0o700)
            env = dict(os.environ, PATH=str(bin_dir) + os.pathsep + os.environ.get('PATH', ''),
                       CALLS=str(log), FAILED_VERSIONS=str(failed_versions), PACKAGE_CODE=str(package_code))
            run = subprocess.run(['sh', '-c', ' '.join(body)], cwd=root, env=env,
                                 capture_output=True, text=True, timeout=10)
            result = run.returncode, log.read_text(encoding='utf-8').splitlines(), run.stderr
        return result

    def test_bootstrap_success_packages_once(self):
        code, calls, _ = self.run_build(0, 0)
        self.assertEqual((code, calls), (0, ['version', 'package']))

    def test_bootstrap_recovers_with_bounded_delays(self):
        code, calls, _ = self.run_build(2, 0)
        self.assertEqual((code, calls), (0, ['version', 'sleep 5', 'version', 'sleep 10', 'version', 'package']))

    def test_bootstrap_exhaustion_never_packages(self):
        code, calls, error = self.run_build(4, 0)
        self.assertNotEqual(code, 0)
        self.assertEqual(calls, ['version', 'sleep 5', 'version', 'sleep 10', 'version', 'sleep 15', 'version'])
        self.assertIn('Maven Wrapper bootstrap failed after 4 attempts', error)

    def test_package_failure_is_not_retried_or_ignored(self):
        code, calls, _ = self.run_build(0, 7)
        self.assertEqual((code, calls), (7, ['version', 'package']))


class ReportTests(unittest.TestCase):
    # unittest fixture lifecycle; not a constructor or a user-defined name.
    # noinspection PyPep8Naming,PyAttributeOutsideInit
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.xml = self.root / 'jacoco.xml'
        self.surefire = self.root / 'TEST-suite.xml'
        self.sources = self.root / 'sources'
        self.sources.mkdir()
        self.junit = ElementTree.Element('testsuite', tests=str(len(reports.JAVA)), failures='0', errors='0', skipped='0')
        for name, (message, _) in reports.JAVA.items():
            case = ElementTree.SubElement(self.junit, 'testcase', name=name, classname=reports.CLASS)
            ElementTree.SubElement(case, 'system-out').text = message + ('\n' + reports.AUTHORITY_MARKER if name == 'sourceEvidenceV3' else '')
        self.jacoco = ElementTree.Element('report')
        self.pkg = ElementTree.SubElement(self.jacoco, 'package', name=reports.PACKAGE)
        contract = ElementTree.SubElement(self.jacoco, 'package', name=reports.CONTRACTS)
        for name in reports.CONTRACT_SOURCES:
            src = ElementTree.SubElement(contract, 'sourcefile', name=name)
            if name == 'ChatExecutionAuthorityReader.java':
                for kind, (covered, total) in reports.AUTHORITY_BASELINE.items():
                    ElementTree.SubElement(src, 'counter', type=kind, covered=str(covered), missed=str(total-covered))
            elif name == 'ChatExecutionTrustStore.java':
                for kind in reports.TRUST_MIN:
                    ElementTree.SubElement(src, 'counter', type=kind, covered='60', missed='40')
            elif name == 'ChatExecutionFrozenManifest.java':
                for kind, percent in reports.MANIFEST_MIN.items():
                    ElementTree.SubElement(src, 'counter', type=kind, covered=str(percent), missed=str(100-percent))
        limits = ElementTree.SubElement(self.jacoco, 'package', name=reports.LIMITS_PACKAGE)
        ElementTree.SubElement(limits, 'sourcefile', name='ChatErasureLimits.java')
        for i in range(26):
            name = {16:'LabSourceEvidenceV3.java', 17:'JdbcInventorySource.java', 18:'IndependentTrustReader.java', 19:'LabCryptographicEvidenceV3.java', 20:'LabSourceAdmissionContract.java', 21:'JdbcCommittedReceiptReader.java', 22:'LabIndependentAdmission.java', 23:'LabTrustedSemanticEvidence.java', 24:'LabSigningRevalidation.java', 25:'LabExternalTrustWitness.java'}.get(i, f'Class{i}.java')
            (self.sources / name).write_text('// fixture')
            src = ElementTree.SubElement(self.pkg, 'sourcefile', name=name)
            if i == 0:
                for kind, (covered, total) in reports.BASELINE.items():
                    percent = reports.INVENTORY_MIN[kind]
                    ElementTree.SubElement(src, 'counter', type=kind, covered=str(covered-percent), missed=str(total-covered-(100-percent)))
            if i == 17:
                for kind, percent in reports.INVENTORY_MIN.items():
                    ElementTree.SubElement(src, 'counter', type=kind, covered=str(percent), missed=str(100-percent))
            if i == 18:
                for kind, percent in reports.TRUST_MIN.items():
                    ElementTree.SubElement(src, 'counter', type=kind, covered=str(percent), missed=str(100-percent))
            if i == 19:
                for kind, percent in reports.CRYPTO_MIN.items():
                    ElementTree.SubElement(src, 'counter', type=kind, covered=str(percent), missed=str(100-percent))
            if i == 20:
                for kind, percent in reports.ADMISSION_MIN.items():
                    ElementTree.SubElement(src, 'counter', type=kind, covered=str(percent), missed=str(100-percent))
            if i == 21:
                for kind, percent in reports.RECEIPT_MIN.items():
                    ElementTree.SubElement(src, 'counter', type=kind, covered=str(percent), missed=str(100-percent))
            if i == 22:
                for kind, percent in reports.INDEPENDENT_ADMISSION_MIN.items():
                    ElementTree.SubElement(src, 'counter', type=kind, covered=str(percent), missed=str(100-percent))
            if i == 23:
                for kind, percent in reports.SEMANTIC_MIN.items():
                    ElementTree.SubElement(src, 'counter', type=kind, covered=str(percent), missed=str(100-percent))
            if i == 24:
                for kind, percent in reports.REVALIDATION_MIN.items():
                    ElementTree.SubElement(src, 'counter', type=kind, covered=str(percent), missed=str(100-percent))
            if i == 25:
                for kind, percent in reports.WITNESS_MIN.items():
                    ElementTree.SubElement(src, 'counter', type=kind, covered=str(percent), missed=str(100-percent))
        for kind, (covered, total) in reports.BASELINE.items():
            percent = reports.TRUST_MIN[kind] + reports.CRYPTO_MIN[kind] + reports.ADMISSION_MIN[kind] + reports.RECEIPT_MIN[kind] + reports.INDEPENDENT_ADMISSION_MIN[kind] + reports.SEMANTIC_MIN[kind] + reports.REVALIDATION_MIN[kind] + reports.WITNESS_MIN[kind]
            ElementTree.SubElement(self.pkg, 'counter', type=kind, covered=str(covered+percent), missed=str(total-covered+800-percent))
        self.java = '\n'.join(m for m, _ in reports.JAVA.values()) + '\n' + reports.AUTHORITY_MARKER
        sql = '\n'.join(f'{name}: {count} checks; disposable DB only' for name, count in reports.SQL.items())
        self.psql = sql + '\nATTESTATION MIGRATION PASS: 15 checks; transactional psql, no network'
        jdbc = '\n'.join(f'PASS V3 JDBC {mode}: durable state {state}' for mode, state in reports.JDBC_CASES.items())
        jdbc += '\n' + '\n'.join(reports.RECEIPT_LIVE_MARKERS)
        self.maven = self.java + '\n' + sql + '\n' + jdbc + '\n' + reports.JDBC_MARKER + '\nATTESTATION MIGRATION PASS: 31 checks; real Flyway\n' \
            'ATTESTATION PACKAGE PASS: contract bytes, runtime boundary, help and fail-closed CLI\n[INFO] BUILD SUCCESS'

    def junit_check(self):
        ElementTree.ElementTree(self.junit).write(self.surefire)
        reports.check_junit(self.root)

    def cov_check(self):
        ElementTree.ElementTree(self.jacoco).write(self.xml)
        return reports.coverage(self.xml, self.sources)

    def test_valid_reports(self):
        self.junit_check()
        self.assertEqual(self.cov_check(), {kind: (covered + reports.TRUST_MIN[kind] + reports.CRYPTO_MIN[kind] + reports.ADMISSION_MIN[kind] + reports.RECEIPT_MIN[kind] + reports.INDEPENDENT_ADMISSION_MIN[kind] + reports.SEMANTIC_MIN[kind] + reports.REVALIDATION_MIN[kind] + reports.WITNESS_MIN[kind], total + 800)
                                           for kind, (covered, total) in reports.BASELINE.items()})
        reports.check_logs(self.java, self.psql, self.maven)

    def test_duplicate_attestation_system_out_denied(self):
        ElementTree.SubElement(self.junit.find('testcase'), 'system-out').text = 'extra'
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_misplaced_attestation_marker_denied(self):
        output = self.junit.find('testcase/system-out')
        output.text += '\n' + reports.JAVA['cryptographicEvidenceV3'][0]
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_missing_surefire(self):
        with self.assertRaises(ValueError):
            reports.check_junit(self.root)

    def test_skipped_case(self):
        ElementTree.SubElement(self.junit.find('testcase'), 'skipped')
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_flaky_case(self):
        ElementTree.SubElement(self.junit.find('testcase'), 'flakyFailure')
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_duplicate_case(self):
        self.junit.append(self.junit.find('testcase'))
        self.junit.set('tests', str(len(reports.JAVA)+1))
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_missing_case(self):
        self.junit.remove(self.junit.find('testcase'))
        self.junit.set('tests', str(len(reports.JAVA)-1))
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_missing_suite_marker(self):
        self.junit.find('testcase/system-out').text = 'PASS'
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_incomplete_sql(self):
        with self.assertRaises(ValueError):
            reports.check_logs(self.java, self.psql, self.maven.replace('69 checks', '68 checks'))

    def test_pre_v5_migration_logs_denied(self):
        for psql, maven in ((self.psql.replace('15 checks; transactional psql','9 checks; transactional psql'), self.maven),
                            (self.psql, self.maven.replace('31 checks; real Flyway','19 checks; real Flyway')),
                            (self.psql.replace('15 checks; transactional psql','13 checks; transactional psql'), self.maven),
                            (self.psql, self.maven.replace('31 checks; real Flyway','24 checks; real Flyway'))):
            with self.assertRaises(ValueError): reports.check_logs(self.java, psql, maven)

    def test_receipt_reader_marker_required_in_both_logs(self):
        expected = 'PERSISTENT RECEIPT READER POSTGRES PASS: 73 checks; disposable DB only'
        for psql, maven in ((self.psql.replace(expected, ''), self.maven),
                            (self.psql, self.maven.replace(expected, '')),
                            (self.psql + '\n' + expected, self.maven),
                            (self.psql, self.maven + '\n' + expected),
                            (self.psql, self.maven.replace('31 checks; real Flyway','26 checks; real Flyway'))):
            with self.assertRaises(ValueError): reports.check_logs(self.java, psql, maven)

    def test_signing_confirmation_marker_required_in_both_logs(self):
        expected = 'SIGNING CONFIRMATION HARDENING POSTGRES PASS: 39 checks; disposable DB only'
        for psql, maven in ((self.psql.replace(expected, ''), self.maven),
                            (self.psql, self.maven.replace(expected, '')),
                            (self.psql+'\n'+expected, self.maven), (self.psql,self.maven+'\n'+expected),
                            (self.psql,self.maven.replace('31 checks; real Flyway','27 checks; real Flyway'))):
            with self.assertRaises(ValueError): reports.check_logs(self.java,psql,maven)

    def test_pre_key_hardening_sql_counts_denied(self):
        new = 'SIGNING CONFIRMATION HARDENING POSTGRES PASS: 39 checks; disposable DB only'
        old = 'SIGNING CONFIRMATION HARDENING POSTGRES PASS: 32 checks; disposable DB only'
        for psql, maven in ((self.psql.replace(new, old), self.maven),
                            (self.psql, self.maven.replace(new, old))):
            with self.assertRaises(ValueError):
                reports.check_logs(self.java, psql, maven)

    def test_pre_relation_kind_fix_sql_counts_denied(self):
        for new, old in ((73, 70), (39, 38)):
            for psql, maven in ((self.psql.replace(f'{new} checks', f'{old} checks'), self.maven),
                                (self.psql, self.maven.replace(f'{new} checks', f'{old} checks'))):
                with self.assertRaises(ValueError):
                    reports.check_logs(self.java, psql, maven)

    def test_psql_cannot_replace_flyway(self):
        with self.assertRaises(ValueError):
            reports.check_logs(self.java, self.psql, self.psql + '\nBUILD SUCCESS')

    def test_duplicate_markers_denied(self):
        with self.assertRaises(ValueError):
            reports.check_logs(self.java + '\n' + self.java, self.psql, self.maven)

    def test_missing_jdbc_suite(self):
        with self.assertRaises(ValueError):
            reports.check_logs(self.java, self.psql, self.maven.replace(reports.JDBC_MARKER, 'SKIPPED'))

    def test_missing_jdbc_case(self):
        with self.assertRaises(ValueError):
            reports.check_logs(self.java, self.psql, self.maven.replace('PASS V3 JDBC race10:', 'SKIPPED:'))

    def test_wrong_reconciliation_state(self):
        with self.assertRaises(ValueError):
            reports.check_logs(self.java, self.psql, self.maven.replace('close-fault: durable state 1|1|1', 'close-fault: durable state 0|0|0'))

    def test_duplicate_jdbc_case(self):
        with self.assertRaises(ValueError):
            reports.check_logs(self.java, self.psql, self.maven+'\nPASS V3 JDBC valid: durable state 1|1|1')

    def test_missing_maven_v3_marker(self):
        with self.assertRaises(ValueError):
            reports.check_logs(self.java, self.psql, self.maven.replace(reports.JAVA['sourceEvidenceV3'][0], 'SKIPPED'))

    def test_missing_authority_marker_junit(self):
        self.junit.find("testcase[@name='sourceEvidenceV3']/system-out").text = reports.JAVA['sourceEvidenceV3'][0]
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_missing_authority_marker_log(self):
        for java, maven in ((self.java.replace(reports.AUTHORITY_MARKER, 'SKIPPED'), self.maven),
                            (self.java, self.maven.replace(reports.AUTHORITY_MARKER, 'SKIPPED'))):
            with self.assertRaises(ValueError):
                reports.check_logs(java, self.psql, maven)

    def test_authority_coverage_regression(self):
        src = self.jacoco.find("package[@name='ru/safeai/gateway/erasure']/sourcefile[@name='ChatExecutionAuthorityReader.java']")
        c = src.find("counter[@type='BRANCH']")
        covered, total = reports.AUTHORITY_BASELINE['BRANCH']
        c.set('covered',str(covered-1)); c.set('missed',str(total-covered+1))
        with self.assertRaisesRegex(ValueError,'Authority BRANCH regression'):
            self.cov_check()

    def test_authority_missing_counter(self):
        src = self.jacoco.find("package[@name='ru/safeai/gateway/erasure']/sourcefile[@name='ChatExecutionAuthorityReader.java']")
        src.remove(src.find("counter[@type='LINE']"))
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_missing_v3_source(self):
        (self.sources / 'LabSourceEvidenceV3.java').unlink()
        self.pkg.remove(self.pkg.find("sourcefile[@name='LabSourceEvidenceV3.java']"))
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_missing_package_check(self):
        with self.assertRaises(ValueError):
            reports.check_logs(self.java, self.psql, self.maven.replace('ATTESTATION PACKAGE PASS:', 'SKIPPED:'))

    def test_no_build_success(self):
        with self.assertRaises(ValueError):
            reports.check_logs(self.java, self.psql, self.maven.replace('BUILD SUCCESS', 'BUILD FAILURE'))

    def test_missing_inventory_suite_marker(self):
        self.junit.find("testcase[@name='inventoryVerification']/system-out").text = 'SKIPPED'
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_missing_inventory_marker_log(self):
        marker = reports.JAVA['inventoryVerification'][0]
        for java, maven in ((self.java.replace(marker, 'SKIPPED'), self.maven),
                            (self.java, self.maven.replace(marker, 'SKIPPED'))):
            with self.assertRaises(ValueError):
                reports.check_logs(java, self.psql, maven)

    def test_missing_trust_marker_junit(self):
        self.junit.find("testcase[@name='trustVerification']/system-out").text = 'SKIPPED'
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_missing_or_duplicate_trust_marker_logs(self):
        marker = reports.JAVA['trustVerification'][0]
        for java, maven in ((self.java.replace(marker, 'SKIPPED'), self.maven),
                            (self.java, self.maven.replace(marker, 'SKIPPED')),
                            (self.java + '\n' + marker, self.maven),
                            (self.java, self.maven + '\n' + marker)):
            with self.assertRaises(ValueError):
                reports.check_logs(java, self.psql, maven)

    def test_trusted_context_marker_mandatory_in_junit(self):
        self.junit.find("testcase[@name='trustedContextIntegration']/system-out").text = 'SKIPPED'
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_trusted_context_marker_mandatory_in_logs(self):
        marker = reports.JAVA['trustedContextIntegration'][0]
        for java, maven in ((self.java.replace(marker, 'SKIPPED'), self.maven),
                            (self.java, self.maven.replace(marker, 'SKIPPED')),
                            (self.java + '\n' + marker, self.maven),
                            (self.java, self.maven + '\n' + marker)):
            with self.assertRaises(ValueError):
                reports.check_logs(java, self.psql, maven)

    def test_crypto_marker_required_in_junit(self):
        self.junit.find("testcase[@name='cryptographicEvidenceV3']/system-out").text = 'SKIPPED'
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_crypto_marker_exactly_once_in_both_logs(self):
        marker = reports.JAVA['cryptographicEvidenceV3'][0]
        for java, maven in ((self.java.replace(marker, 'SKIPPED'), self.maven),
                            (self.java, self.maven.replace(marker, 'SKIPPED')),
                            (self.java + '\n' + marker, self.maven),
                            (self.java, self.maven + '\n' + marker)):
            with self.assertRaises(ValueError):
                reports.check_logs(java, self.psql, maven)

    def test_missing_crypto_source(self):
        (self.sources / 'LabCryptographicEvidenceV3.java').unlink()
        self.pkg.remove(self.pkg.find("sourcefile[@name='LabCryptographicEvidenceV3.java']"))
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_crypto_coverage_regression(self):
        src = self.pkg.find("sourcefile[@name='LabCryptographicEvidenceV3.java']")
        c = src.find("counter[@type='BRANCH']")
        c.set('covered', str(reports.CRYPTO_MIN['BRANCH'] - 1))
        c.set('missed', str(101 - reports.CRYPTO_MIN['BRANCH']))
        with self.assertRaisesRegex(ValueError, 'LabCryptographicEvidenceV3.java BRANCH below'):
            self.cov_check()

    def test_new_crypto_coverage_cannot_mask_legacy_regression(self):
        old = self.pkg.find("sourcefile[@name='Class0.java']/counter[@type='LINE']")
        new = self.pkg.find("sourcefile[@name='LabCryptographicEvidenceV3.java']/counter[@type='LINE']")
        for counter, delta in ((old,-1),(new,1)):
            counter.set('covered', str(int(counter.get('covered')) + delta))
            counter.set('missed', str(int(counter.get('missed')) - delta))
        with self.assertRaisesRegex(ValueError, 'Legacy Attestation LINE regression'):
            self.cov_check()

    def test_admission_marker_required_in_junit(self):
        self.junit.find("testcase[@name='sourceAdmissionContract']/system-out").text = 'SKIPPED'
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_admission_marker_exactly_once_in_both_logs(self):
        marker = reports.JAVA['sourceAdmissionContract'][0]
        for java, maven in ((self.java.replace(marker, 'SKIPPED'), self.maven),
                            (self.java, self.maven.replace(marker, 'SKIPPED')),
                            (self.java + '\n' + marker, self.maven),
                            (self.java, self.maven + '\n' + marker)):
            with self.assertRaises(ValueError):
                reports.check_logs(java, self.psql, maven)

    def test_missing_admission_source(self):
        (self.sources / 'LabSourceAdmissionContract.java').unlink()
        self.pkg.remove(self.pkg.find("sourcefile[@name='LabSourceAdmissionContract.java']"))
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_admission_coverage_regression(self):
        src = self.pkg.find("sourcefile[@name='LabSourceAdmissionContract.java']")
        c = src.find("counter[@type='BRANCH']")
        c.set('covered', str(reports.ADMISSION_MIN['BRANCH'] - 1))
        c.set('missed', str(101 - reports.ADMISSION_MIN['BRANCH']))
        with self.assertRaisesRegex(ValueError, 'LabSourceAdmissionContract.java BRANCH below'):
            self.cov_check()

    def test_new_admission_coverage_cannot_mask_legacy_regression(self):
        old = self.pkg.find("sourcefile[@name='Class0.java']/counter[@type='LINE']")
        new = self.pkg.find("sourcefile[@name='LabSourceAdmissionContract.java']/counter[@type='LINE']")
        for counter, delta in ((old,-1),(new,1)):
            counter.set('covered', str(int(counter.get('covered')) + delta))
            counter.set('missed', str(int(counter.get('missed')) - delta))
        with self.assertRaisesRegex(ValueError, 'Legacy Attestation LINE regression'):
            self.cov_check()

    def test_receipt_live_markers_required_exactly_once(self):
        for marker in reports.RECEIPT_LIVE_MARKERS:
            for maven in (self.maven.replace(marker, 'SKIPPED'), self.maven+'\n'+marker):
                with self.assertRaises(ValueError):
                    reports.check_logs(self.java,self.psql,maven)

    def test_receipt_java_marker_required_in_junit_and_logs(self):
        marker = reports.JAVA['committedReceiptJdbc'][0]
        self.junit.find("testcase[@name='committedReceiptJdbc']/system-out").text = 'SKIPPED'
        with self.assertRaises(ValueError):
            self.junit_check()
        for java,maven in ((self.java.replace(marker,'SKIPPED'),self.maven),
                           (self.java,self.maven.replace(marker,'SKIPPED'))):
            with self.assertRaises(ValueError):
                reports.check_logs(java,self.psql,maven)

    def test_independent_admission_marker_required(self):
        marker = reports.JAVA['independentAdmission'][0]
        for java, maven in ((self.java.replace(marker, ''), self.maven),
                            (self.java, self.maven.replace(marker, '')),
                            (self.java, self.maven + '\n' + marker)):
            with self.assertRaises(ValueError):
                reports.check_logs(java, self.psql, maven)
        self.junit.find("testcase[@name='independentAdmission']/system-out").text = ''
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_independent_admission_coverage_regression(self):
        src = self.pkg.find("sourcefile[@name='LabIndependentAdmission.java']")
        c = src.find("counter[@type='BRANCH']")
        c.set('covered', '74')
        c.set('missed', '26')
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_independent_admission_missing_source(self):
        self.pkg.remove(self.pkg.find("sourcefile[@name='LabIndependentAdmission.java']"))
        (self.sources / 'LabIndependentAdmission.java').unlink()
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_semantic_marker_required_in_junit_and_logs(self):
        marker = reports.JAVA['trustedSemanticEvidence'][0]
        for java, maven in ((self.java.replace(marker, ''), self.maven),
                            (self.java, self.maven.replace(marker, '')),
                            (self.java + '\n' + marker, self.maven),
                            (self.java, self.maven + '\n' + marker)):
            with self.assertRaises(ValueError):
                reports.check_logs(java, self.psql, maven)
        self.junit.find("testcase[@name='trustedSemanticEvidence']/system-out").text = ''
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_semantic_coverage_floor(self):
        for kind, percent in reports.SEMANTIC_MIN.items():
            src = self.pkg.find("sourcefile[@name='LabTrustedSemanticEvidence.java']")
            c = src.find(f"counter[@type='{kind}']")
            c.set('covered', str(percent - 1))
            c.set('missed', str(101 - percent))
            with self.assertRaisesRegex(ValueError, 'LabTrustedSemanticEvidence.java ' + kind + ' below'):
                self.cov_check()
            c.set('covered', str(percent))
            c.set('missed', str(100 - percent))

    def test_semantic_missing_source(self):
        self.pkg.remove(self.pkg.find("sourcefile[@name='LabTrustedSemanticEvidence.java']"))
        (self.sources / 'LabTrustedSemanticEvidence.java').unlink()
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_semantic_coverage_cannot_mask_legacy_regression(self):
        old = self.pkg.find("sourcefile[@name='Class0.java']/counter[@type='LINE']")
        new = self.pkg.find("sourcefile[@name='LabTrustedSemanticEvidence.java']/counter[@type='LINE']")
        for counter, delta in ((old, -1), (new, 1)):
            counter.set('covered', str(int(counter.get('covered')) + delta))
            counter.set('missed', str(int(counter.get('missed')) - delta))
        with self.assertRaisesRegex(ValueError, 'Legacy Attestation LINE regression'):
            self.cov_check()

    def test_witness_marker_required_in_junit_and_logs(self):
        marker = reports.JAVA['externalTrustWitness'][0]
        for java, maven in ((self.java.replace(marker, ''), self.maven),
                            (self.java, self.maven.replace(marker, '')),
                            (self.java + '\n' + marker, self.maven),
                            (self.java, self.maven + '\n' + marker)):
            with self.assertRaises(ValueError):
                reports.check_logs(java, self.psql, maven)
        self.junit.find("testcase[@name='externalTrustWitness']/system-out").text = ''
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_persistent_witness_marker_required_in_junit_and_logs(self):
        marker = reports.JAVA['persistentWitness'][0]
        for java, maven in ((self.java.replace(marker, ''), self.maven),
                            (self.java, self.maven.replace(marker, '')),
                            (self.java + '\n' + marker, self.maven),
                            (self.java, self.maven + '\n' + marker)):
            with self.assertRaises(ValueError):
                reports.check_logs(java, self.psql, maven)
        self.junit.find("testcase[@name='persistentWitness']/system-out").text = ''
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_witness_coverage_floor(self):
        for kind, percent in reports.WITNESS_MIN.items():
            src = self.pkg.find("sourcefile[@name='LabExternalTrustWitness.java']")
            c = src.find(f"counter[@type='{kind}']")
            c.set('covered', str(percent - 1))
            c.set('missed', str(101 - percent))
            with self.assertRaisesRegex(ValueError, 'LabExternalTrustWitness.java ' + kind + ' below'):
                self.cov_check()
            c.set('covered', str(percent))
            c.set('missed', str(100 - percent))

    def test_witness_missing_source(self):
        self.pkg.remove(self.pkg.find("sourcefile[@name='LabExternalTrustWitness.java']"))
        (self.sources / 'LabExternalTrustWitness.java').unlink()
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_witness_coverage_cannot_mask_prior_regression(self):
        old = self.pkg.find("sourcefile[@name='Class0.java']/counter[@type='LINE']")
        new = self.pkg.find("sourcefile[@name='LabExternalTrustWitness.java']/counter[@type='LINE']")
        for counter, delta in ((old, -1), (new, 1)):
            counter.set('covered', str(int(counter.get('covered')) + delta))
            counter.set('missed', str(int(counter.get('missed')) - delta))
        with self.assertRaisesRegex(ValueError, 'Legacy Attestation LINE regression'):
            self.cov_check()

    def test_revalidation_marker_required_in_junit_and_logs(self):
        marker = reports.JAVA['signingRevalidation'][0]
        for java, maven in ((self.java.replace(marker, ''), self.maven),
                            (self.java, self.maven.replace(marker, '')),
                            (self.java + '\n' + marker, self.maven),
                            (self.java, self.maven + '\n' + marker)):
            with self.assertRaises(ValueError):
                reports.check_logs(java, self.psql, maven)
        self.junit.find("testcase[@name='signingRevalidation']/system-out").text = ''
        with self.assertRaises(ValueError):
            self.junit_check()

    def test_revalidation_coverage_floor(self):
        for kind, percent in reports.REVALIDATION_MIN.items():
            src = self.pkg.find("sourcefile[@name='LabSigningRevalidation.java']")
            c = src.find(f"counter[@type='{kind}']")
            c.set('covered', str(percent - 1))
            c.set('missed', str(101 - percent))
            with self.assertRaisesRegex(ValueError, 'LabSigningRevalidation.java ' + kind + ' below'):
                self.cov_check()
            c.set('covered', str(percent))
            c.set('missed', str(100 - percent))

    def test_revalidation_missing_source(self):
        self.pkg.remove(self.pkg.find("sourcefile[@name='LabSigningRevalidation.java']"))
        (self.sources / 'LabSigningRevalidation.java').unlink()
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_revalidation_coverage_cannot_mask_legacy_regression(self):
        old = self.pkg.find("sourcefile[@name='Class0.java']/counter[@type='LINE']")
        new = self.pkg.find("sourcefile[@name='LabSigningRevalidation.java']/counter[@type='LINE']")
        for counter, delta in ((old, -1), (new, 1)):
            counter.set('covered', str(int(counter.get('covered')) + delta))
            counter.set('missed', str(int(counter.get('missed')) - delta))
        with self.assertRaisesRegex(ValueError, 'Legacy Attestation LINE regression'):
            self.cov_check()

    def test_receipt_coverage_regression(self):
        src = self.pkg.find("sourcefile[@name='JdbcCommittedReceiptReader.java']")
        c = src.find("counter[@type='BRANCH']")
        c.set('covered',str(reports.RECEIPT_MIN['BRANCH']-1))
        c.set('missed',str(101-reports.RECEIPT_MIN['BRANCH']))
        with self.assertRaisesRegex(ValueError,'JdbcCommittedReceiptReader.java BRANCH below'):
            self.cov_check()

    def test_receipt_coverage_cannot_mask_legacy_regression(self):
        old = self.pkg.find("sourcefile[@name='Class0.java']/counter[@type='LINE']")
        new = self.pkg.find("sourcefile[@name='JdbcCommittedReceiptReader.java']/counter[@type='LINE']")
        for counter,delta in ((old,-1),(new,1)):
            counter.set('covered',str(int(counter.get('covered'))+delta))
            counter.set('missed',str(int(counter.get('missed'))-delta))
        with self.assertRaisesRegex(ValueError,'Legacy Attestation LINE regression'):
            self.cov_check()

    def test_missing_trust_source(self):
        (self.sources / 'IndependentTrustReader.java').unlink()
        self.pkg.remove(self.pkg.find("sourcefile[@name='IndependentTrustReader.java']"))
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_missing_trust_contract(self):
        pkg = self.jacoco.find("package[@name='ru/safeai/gateway/erasure']")
        pkg.remove(pkg.find("sourcefile[@name='ChatExecutionTrustStore.java']"))
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_unexercised_trust_contract(self):
        src = self.jacoco.find("package[@name='ru/safeai/gateway/erasure']/sourcefile[@name='ChatExecutionTrustStore.java']")
        src.find("counter[@type='LINE']").set('covered', '0')
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_trust_reader_coverage_regression(self):
        src = self.pkg.find("sourcefile[@name='IndependentTrustReader.java']")
        c = src.find("counter[@type='BRANCH']")
        c.set('covered', str(reports.TRUST_MIN['BRANCH'] - 1))
        c.set('missed', str(101 - reports.TRUST_MIN['BRANCH']))
        with self.assertRaisesRegex(ValueError, 'IndependentTrustReader.java BRANCH below'):
            self.cov_check()

    def test_missing_manifest_source(self):
        pkg = self.jacoco.find("package[@name='ru/safeai/gateway/erasure']")
        pkg.remove(pkg.find("sourcefile[@name='ChatExecutionFrozenManifest.java']"))
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_missing_inventory_source(self):
        (self.sources / 'JdbcInventorySource.java').unlink()
        self.pkg.remove(self.pkg.find("sourcefile[@name='JdbcInventorySource.java']"))
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_inventory_coverage_regression(self):
        src = self.pkg.find("sourcefile[@name='JdbcInventorySource.java']")
        c = src.find("counter[@type='BRANCH']")
        c.set('covered', str(reports.INVENTORY_MIN['BRANCH']-1))
        c.set('missed', str(101-reports.INVENTORY_MIN['BRANCH']))
        with self.assertRaisesRegex(ValueError, 'JdbcInventorySource.java BRANCH below'):
            self.cov_check()

    def test_manifest_coverage_regression(self):
        src = self.jacoco.find("package[@name='ru/safeai/gateway/erasure']/sourcefile[@name='ChatExecutionFrozenManifest.java']")
        c = src.find("counter[@type='LINE']")
        c.set('covered', str(reports.MANIFEST_MIN['LINE']-1))
        c.set('missed', str(101-reports.MANIFEST_MIN['LINE']))
        with self.assertRaisesRegex(ValueError, 'ChatExecutionFrozenManifest.java LINE below'):
            self.cov_check()

    def test_missing_limits_source(self):
        pkg = self.jacoco.find("package[@name='ru/safeai/gateway/chat/service']")
        pkg.remove(pkg.find('sourcefile'))
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_missing_sourcefile(self):
        self.pkg.remove(self.pkg.find('sourcefile'))
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_missing_contract_package(self):
        self.jacoco.remove(self.jacoco.findall('package')[1])
        with self.assertRaises(ValueError):
            self.cov_check()

    def test_coverage_regression(self):
        for node in (self.pkg, self.pkg.find('sourcefile')):
            c = node.find("counter[@type='LINE']")
            c.set('covered', str(int(c.get('covered'))-1))
            c.set('missed', str(int(c.get('missed'))+1))
        with self.assertRaisesRegex(ValueError, 'regression'):
            self.cov_check()

    def test_denominator_shrink(self):
        for node in (self.pkg, self.pkg.find('sourcefile')):
            c = node.find("counter[@type='BRANCH']")
            c.set('missed', str(int(c.get('missed'))-1))
        with self.assertRaisesRegex(ValueError, 'denominator'):
            self.cov_check()

    def test_inconsistent_counter(self):
        self.pkg.find("counter[@type='LINE']").set('covered', '9999')
        with self.assertRaisesRegex(ValueError, 'reconcile'):
            self.cov_check()


class V110AuthorityReportTests(unittest.TestCase):
    # unittest fixture lifecycle; not a constructor or a user-defined name.
    # noinspection PyPep8Naming,PyAttributeOutsideInit
    def setUp(self) -> None:
        self.gate = load('v110_authority_reports', 'check-v110-authority-reports.py')
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.xml = self.root / f'TEST-{self.gate.CLASS}.xml'
        self.suite = ElementTree.Element('testsuite', name=self.gate.CLASS, tests=str(len(self.gate.CASES)), failures='0', errors='0', skipped='0')
        names: frozenset[str] = self.gate.CASES
        for name in sorted(names):
            ElementTree.SubElement(self.suite,'testcase',name=name,classname=self.gate.CLASS)

    def verify(self):
        ElementTree.ElementTree(self.suite).write(self.xml)
        self.gate.verify(self.root)

    def test_real_suite_accepted(self):
        self.verify()

    def test_unnamed_extra_case_denied(self):
        for attrs in ({}, {'name': ''}):
            with self.subTest(attrs=attrs):
                extra = ElementTree.SubElement(self.suite, 'testcase', classname=self.gate.CLASS, **attrs)
                self.suite.set('tests', str(len(self.suite)))
                try:
                    with self.assertRaisesRegex(ValueError, 'Invalid or duplicate V110 case'):
                        self.verify()
                finally:
                    self.suite.remove(extra)
                    self.suite.set('tests', str(len(self.suite)))

    def test_missing_real_case_denied(self):
        self.suite.remove(self.suite.find('testcase'))
        self.suite.set('tests',str(len(self.gate.CASES)-1))
        with self.assertRaisesRegex(ValueError,'Missing real V110 cases'):
            self.verify()

    def test_skipped_real_case_denied(self):
        ElementTree.SubElement(self.suite.find('testcase'),'skipped')
        with self.assertRaises(ValueError):
            self.verify()

    def test_duplicate_real_case_denied(self):
        self.suite.append(self.suite.find('testcase'))
        self.suite.set('tests',str(len(self.gate.CASES)+1))
        with self.assertRaises(ValueError):
            self.verify()

    def test_flaky_real_case_denied(self):
        ElementTree.SubElement(self.suite.find('testcase'),'flakyFailure')
        with self.assertRaises(ValueError):
            self.verify()


class IsolatedSignerTests(unittest.TestCase):
    # unittest class-fixture lifecycle.
    # noinspection PyPep8Naming
    @classmethod
    def setUpClass(cls) -> None:
        import sys
        from unittest.mock import patch
        service = Path(__file__).resolve().parents[2] / 'attestation-service'
        with patch.object(sys, 'path', [str(service), *sys.path]):
            spec = importlib.util.spec_from_file_location('v111_signer_probe', service / 'test_inventory_v111_e2e.py')
            if spec is None or spec.loader is None:
                raise ImportError('Missing V111 runner')
            cls.runner = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(cls.runner)

    def test_live_scope_commits_to_both_inputs(self):
        scope = self.runner.signing_scope
        key = 'A' * 43 + '='
        digest = scope('a' * 64, key)
        self.assertNotEqual(digest, scope('b' * 64, key))
        self.assertNotEqual(digest, scope('a' * 64, 'B' + key[1:]))
        with self.assertRaises(RuntimeError):
            scope('a' * 63, key)

    def test_live_witness_rejects_repeated_nonce_and_wrong_stage(self):
        from unittest.mock import patch, Mock
        nonce = bytes(range(32))
        for stage, seen in ((1, {nonce}), (2, set())):
            with self.subTest(stage=stage), patch.object(
                    self.runner, 'read_exact', return_value=bytes([1]) + bytes(16) + nonce
            ), patch.object(self.runner.subprocess, 'run') as invoke:
                with self.assertRaisesRegex(RuntimeError, 'Unexpected witness stage'):
                    self.runner.challenge_live(Path('java'), '.', Path('.'), b'', Mock(), stage, seen, 1.0)
                invoke.assert_not_called()

    def test_isolation_contract(self):
        classes = Path('/tmp/lab-only').resolve()
        host = dict(Privileged=False, ReadonlyRootfs=True, CapAdd=None, CapDrop=['ALL'],
                    SecurityOpt=['no-new-privileges'], PidMode='', IpcMode='none',
                    LogConfig={'Type': 'none'}, PortBindings={})
        info = dict(Image='id', State={'Running': True}, Config={'User': '10002:10002'},
                    HostConfig=host, NetworkSettings={'Networks': {'isolated': {}}},
                    Mounts=[dict(Type='bind', RW=False, Destination='/worker', Source=str(classes))])
        verify = self.runner.verify_isolation
        verify(info, 'isolated', classes, 'id')
        for field, value in dict(Privileged=True, ReadonlyRootfs=False, CapAdd=['SYS_ADMIN'], CapDrop=[],
                                 SecurityOpt=[], PidMode='host', IpcMode='host', LogConfig={'Type': 'json-file'},
                                 PortBindings={'8200': []}).items():
            with self.subTest(field=field), self.assertRaises(RuntimeError):
                verify(dict(info, HostConfig={**host, field: value}), 'isolated', classes, 'id')
        mount = info['Mounts'][0]
        for change in (dict(Image='substitution'), dict(Config={'User': '0'}),
                       dict(NetworkSettings={'Networks': {'isolated': {}, 'bridge': {}}}),
                       dict(Mounts=[dict(mount, RW=True)]), dict(Mounts=[mount, mount]),
                       dict(Mounts=[dict(mount, Source='/var/run/docker.sock')])):
            with self.subTest(change=change), self.assertRaises(RuntimeError):
                verify({**info, **change}, 'isolated', classes, 'id')

    def test_worker_classpath_allowlist(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            package = root / 'ru/safeai/attestation'
            package.mkdir(parents=True)
            expected = {'LabIsolatedTransit.class', 'StrictJson.class', 'LabEd25519.class'}
            for filename in expected | {'Driver.class', 'LabInventoryV111JdbcIT.class', 'secret'}:
                (package / filename).write_bytes(b'fixture')
            target = root / 'stage'
            self.runner.stage_signer(root, target)
            self.assertEqual(expected, {p.name for p in target.rglob('*') if p.is_file()})

    def test_worker_frame_limits(self):
        frame = self.runner.worker_frame
        pin = 'A' * 43 + '='
        self.assertEqual(frame(pin, 'test-only', b'data'), b'\x00,' + pin.encode() + b'\x00\x09test-onlydata')
        for args in (('', 'test-only', b'x'), (pin, '\ninvalid', b'x'),
                     (pin, 'test-only', b''), (pin, 'test-only', bytes(96001))):
            with self.assertRaises(RuntimeError):
                frame(*args)


class V111InventoryReportTests(unittest.TestCase):
    # unittest fixture lifecycle; not a constructor or a user-defined name.
    # noinspection PyPep8Naming,PyAttributeOutsideInit
    def setUp(self) -> None:
        self.gate = load('v111_inventory_reports', 'check-v111-inventory-reports.py')
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.xml = self.root / f'TEST-{self.gate.CLASS}.xml'
        self.suite = ElementTree.Element('testsuite', name=self.gate.CLASS, tests='5', failures='0', errors='0', skipped='0')
        self.case = ElementTree.SubElement(self.suite,'testcase',name=self.gate.MAIN_CASE,classname=self.gate.CLASS)
        self.output = ElementTree.SubElement(self.case,'system-out')
        self.checkpoint = 'V111 RESTORE ATTESTATION CHECKPOINT: expected=' + 'a'*64 + ' old=' + 'b'*64 + ' latest=' + 'a'*64
        self.output.text = '\n'.join((*self.gate.MARKERS, self.checkpoint))
        self.boundary = ElementTree.SubElement(self.suite, 'testcase', name=self.gate.BOUNDARY_CASE, classname=self.gate.CLASS)
        self.boundary_output = ElementTree.SubElement(self.boundary, 'system-out')
        self.boundary_output.text = self.gate.BOUNDARY_MARKER
        self.retrieval = ElementTree.SubElement(self.suite, 'testcase', name=self.gate.RETRIEVAL_CASE, classname=self.gate.CLASS)
        self.retrieval_output = ElementTree.SubElement(self.retrieval, 'system-out')
        self.retrieval_output.text = self.gate.RETRIEVAL_MARKER + '\n' + self.gate.RETRIEVAL_PERFORMANCE_MARKER
        self.concurrency = ElementTree.SubElement(self.suite, 'testcase', name=self.gate.CONCURRENCY_CASE, classname=self.gate.CLASS)
        self.concurrency_output = ElementTree.SubElement(self.concurrency, 'system-out')
        self.concurrency_output.text = '\n'.join(self.gate.CONCURRENCY_MARKERS)
        self.performance = ElementTree.SubElement(self.suite, 'testcase', name=self.gate.PERFORMANCE_CASE, classname=self.gate.CLASS)
        self.performance_output = ElementTree.SubElement(self.performance, 'system-out')
        self.metrics = 'V111 COMBINED LOAD METRICS: samples=12; valid_max_ms=123; wrong_request_max_ms=2; wrong_org_max_ms=3'
        self.performance_output.text = '\n'.join((*self.gate.PERFORMANCE_MARKERS, self.metrics))

    def verify(self):
        ElementTree.ElementTree(self.suite).write(self.xml)
        self.gate.verify(self.root)

    def test_complete_suite(self):
        self.verify()

    def test_unnamed_extra_case_denied(self):
        for attrs in ({}, {'name': ''}):
            with self.subTest(attrs=attrs):
                extra = ElementTree.SubElement(self.suite, 'testcase', classname=self.gate.CLASS, **attrs)
                self.suite.set('tests', str(len(self.suite)))
                try:
                    with self.assertRaisesRegex(ValueError, 'Invalid or duplicate V111 case'):
                        self.verify()
                finally:
                    self.suite.remove(extra)
                    self.suite.set('tests', str(len(self.suite)))

    def test_pre_v7_restore_report_denied(self):
        marker = 'V111 RESTORE ATTESTATION V7 HISTORY PASS: source, old and latest; exact reviewed versions V1-V7'
        original = self.output.text
        for evidence in (original.replace(marker+'\n', ''), original+'\n'+marker):
            with self.subTest(evidence=evidence), self.assertRaisesRegex(ValueError, 'Missing or duplicate V111 result'):
                self.output.text = evidence
                self.verify()

    def test_missing_marker(self):
        self.output.text = '\n'.join(self.gate.MARKERS[:-1])
        with self.assertRaises(ValueError):
            self.verify()

    def test_duplicate_marker(self):
        self.output.text += '\n' + self.gate.MARKERS[0]
        with self.assertRaises(ValueError):
            self.verify()

    def test_receipt_not_reconciled(self):
        self.output.text = self.output.text.replace('post-consumption-hold 1|1|1','post-consumption-hold 0|0|0')
        with self.assertRaises(ValueError):
            self.verify()

    def test_missing_case(self):
        self.suite.remove(self.case)
        self.suite.set('tests','4')
        with self.assertRaises(ValueError):
            self.verify()

    def test_missing_boundary_case(self):
        self.suite.remove(self.boundary)
        self.suite.set('tests', '4')
        with self.assertRaises(ValueError):
            self.verify()

    def test_missing_retrieval_case(self):
        self.suite.remove(self.retrieval)
        self.suite.set('tests', '4')
        with self.assertRaisesRegex(ValueError, 'Missing real V111 cases'):
            self.verify()

    def test_retrieval_marker_in_wrong_case(self):
        self.retrieval_output.text = ''
        self.output.text += '\n' + self.gate.RETRIEVAL_MARKER
        with self.assertRaisesRegex(ValueError, 'Missing or duplicate V111 result'):
            self.verify()

    def test_retrieval_performance_marker_missing(self):
        self.retrieval_output.text = self.gate.RETRIEVAL_MARKER
        with self.assertRaisesRegex(ValueError, 'Missing or duplicate V111 result'):
            self.verify()

    def test_retrieval_performance_marker_duplicate(self):
        self.retrieval_output.text += '\n' + self.gate.RETRIEVAL_PERFORMANCE_MARKER
        with self.assertRaisesRegex(ValueError, 'Missing or duplicate V111 result'):
            self.verify()

    def test_boundary_marker_in_wrong_case(self):
        self.boundary_output.text = ''
        self.output.text += '\n' + self.gate.BOUNDARY_MARKER
        with self.assertRaises(ValueError):
            self.verify()

    def test_old_fix32m_report_is_not_accepted(self):
        self.suite.remove(self.concurrency)
        self.suite.set('tests', '4')
        with self.assertRaisesRegex(ValueError, 'Missing real V111 cases'):
            self.verify()

    def test_every_concurrency_marker_is_mandatory(self):
        for marker in self.gate.CONCURRENCY_MARKERS:
            with self.subTest(marker=marker):
                self.concurrency_output.text = '\n'.join(m for m in self.gate.CONCURRENCY_MARKERS if m != marker)
                with self.assertRaisesRegex(ValueError, 'Missing or duplicate V111 result'):
                    self.verify()

    def test_duplicate_concurrency_marker(self):
        self.concurrency_output.text += '\n' + self.gate.CONCURRENCY_MARKERS[-1]
        with self.assertRaisesRegex(ValueError, 'Missing or duplicate V111 result'):
            self.verify()

    def test_concurrency_markers_in_wrong_case(self):
        self.output.text += '\n' + self.concurrency_output.text
        self.concurrency_output.text = ''
        with self.assertRaisesRegex(ValueError, 'Missing or duplicate V111 result'):
            self.verify()

    def test_concurrency_skipped_even_with_markers(self):
        ElementTree.SubElement(self.concurrency, 'skipped')
        with self.assertRaisesRegex(ValueError, 'Failed, skipped or flaky case'):
            self.verify()

    def test_each_trusted_context_case_is_mandatory(self):
        baseline = self.output.text
        markers = [m for m in self.gate.MARKERS if m.startswith('V111 TWO DB RECONCILIATION PASS: trust-')]
        self.assertEqual(4, len(markers))
        for marker in markers:
            for replacement in ('', marker + '\n' + marker, marker[:-5] + '9|9|9'):
                with self.subTest(marker=marker, replacement=replacement):
                    self.output.text = baseline.replace(marker, replacement)
                    with self.assertRaises(ValueError):
                        self.verify()

    def test_crash_recovery_and_concurrent_replay_evidence_required(self):
        baseline = self.output.text
        markers = [m for m in self.gate.MARKERS if 'CRASH RECOVERY PASS:' in m
                   or 'RECONCILIATION PASS: crash-recovery' in m or 'RECONCILIATION PASS: concurrent-replay' in m]
        self.assertEqual(3, len(markers))
        for marker in markers:
            for replacement in ('', marker+'\n'+marker, marker+' forged'):
                with self.subTest(marker=marker, replacement=replacement):
                    self.output.text = baseline.replace(marker,replacement)
                    with self.assertRaises(ValueError):
                        self.verify()

    def test_two_db_independent_admission_required_once(self):
        marker = next(m for m in self.gate.MARKERS if m.startswith('V111 TWO DB ADMISSION PASS:'))
        original = self.output.text
        for mutated in (original.replace(marker, ''), original + '\n' + marker,
                        original.replace(marker, marker.replace('unchanged ledgers', 'changed ledgers'))):
            self.output.text = mutated
            with self.assertRaises(ValueError):
                self.verify()
        self.output.text = original

    def test_two_db_crypto_evidence_required_once(self):
        marker = next(m for m in self.gate.MARKERS if m.startswith('V111 TWO DB CRYPTO EVIDENCE PASS:'))
        baseline = self.output.text
        for replacement in ('', marker + '\n' + marker, marker + ' forged'):
            self.output.text = baseline.replace(marker, replacement)
            with self.assertRaises(ValueError):
                self.verify()

    def test_two_db_semantic_evidence_required_once(self):
        marker = next(m for m in self.gate.MARKERS if m.startswith('V111 TWO DB SEMANTIC EVIDENCE PASS:'))
        baseline = self.output.text
        for replacement in ('', marker + '\n' + marker, marker + ' forged',
                            marker.replace('unchanged ledgers', 'changed ledgers')):
            self.output.text = baseline.replace(marker, replacement)
            with self.assertRaises(ValueError):
                self.verify()

    def test_two_db_revalidation_required_once(self):
        marker = next(m for m in self.gate.MARKERS if m.startswith('V111 TWO DB REVALIDATION PASS:'))
        baseline = self.output.text
        for replacement in ('', marker + '\n' + marker, marker + ' forged',
                            marker.replace('unchanged ledgers', 'changed ledgers')):
            self.output.text = baseline.replace(marker, replacement)
            with self.assertRaises(ValueError):
                self.verify()

    def test_full_live_journal_required_once(self):
        markers = [m for m in self.gate.MARKERS if m.startswith(
            ('V111 TWO DB FULL LIVE ', 'V111 RESTORE FULL LIVE JOURNAL PASS:'))]
        self.assertEqual(len(markers), 5)
        baseline = self.output.text
        for marker in markers:
            for replacement in ('', marker + '\n' + marker, marker + ' forged'):
                with self.subTest(marker=marker, replacement=replacement):
                    self.output.text = baseline.replace(marker, replacement)
                    with self.assertRaises(ValueError):
                        self.verify()

    def test_full_live_kms_counts_cannot_be_forged(self):
        self.output.text = self.output.text.replace('UNKNOWN; 0 KMS calls', 'UNKNOWN; 1 KMS calls')
        with self.assertRaises(ValueError):
            self.verify()

    def test_old_eight_case_report_denied(self):
        self.output.text = self.output.text.replace('10 cases; signed Trust','8 cases; signed Trust')
        with self.assertRaises(ValueError):
            self.verify()

    def test_old_synthetic_trust_report_denied(self):
        self.output.text = '\n'.join(m for m in self.gate.MARKERS
            if not m.startswith('V111 TWO DB RECONCILIATION PASS: trust-')
            and not m.startswith('V111 TWO DB ACCEPTANCE PASS:'))
        self.output.text += '\nV111 TWO DB ACCEPTANCE PASS: 4 cases; synthetic Trust and step-up events; no PERMIT\n' + self.checkpoint
        with self.assertRaises(ValueError):
            self.verify()

    def test_contradictory_two_database_evidence_denied(self):
        self.output.text += '\nV111 TWO DB RECONCILIATION PASS: trust-post-consumption-rotation 0|0|0'
        with self.assertRaisesRegex(ValueError, 'Unexpected two-database evidence'):
            self.verify()

    def test_two_database_evidence_in_wrong_case_denied(self):
        self.boundary_output.text += '\nV111 TWO DB RECONCILIATION PASS: trust-fake 0|0|0'
        with self.assertRaisesRegex(ValueError, 'Misplaced V111 evidence'):
            self.verify()

    def test_signer_isolation_evidence_required_once(self):
        marker = next(m for m in self.gate.MARKERS if m.startswith('V111 TWO DB SIGNER ISOLATION PASS:'))
        baseline = self.output.text
        for claim in ('', marker + '\n' + marker, marker.replace('2 disposable', '1 disposable')):
            with self.subTest(claim=claim):
                self.output.text = baseline.replace(marker, claim)
                with self.assertRaises(ValueError):
                    self.verify()

    def test_final_witness_evidence_required_once(self):
        marker = next(m for m in self.gate.MARKERS if m.startswith('V111 TWO DB FINAL WITNESS PASS:'))
        baseline = self.output.text
        for claim in ('', marker + '\n' + marker, marker.replace('9 fresh', '8 fresh')):
            with self.subTest(claim=claim):
                self.output.text = baseline.replace(marker, claim)
                with self.assertRaises(ValueError):
                    self.verify()

    def test_restore_witness_evidence(self):
        marker = next(m for m in self.gate.MARKERS if m.startswith('V111 TWO DB WITNESS RESTORE PASS:'))
        baseline = self.output.text
        for claim in ('', marker + '\n' + marker, marker.replace('denied', 'accepted'),
                      marker + '\nV111 TWO DB WITNESS RESTORE PASS: skipped'):
            with self.subTest(claim=claim):
                self.output.text = baseline.replace(marker, claim)
                with self.assertRaises(ValueError):
                    self.verify()

    def test_restore_witness_wrong_case(self):
        marker = next(m for m in self.gate.MARKERS if m.startswith('V111 TWO DB WITNESS RESTORE PASS:'))
        self.boundary_output.text += '\n' + marker
        with self.assertRaisesRegex(ValueError, 'Misplaced V111 evidence'):
            self.verify()

    def test_every_restore_marker_is_mandatory(self):
        markers = [m for m in self.gate.MARKERS if m.startswith('V111 RESTORE ')]
        self.assertEqual(8, len(markers))
        for marker in markers:
            with self.subTest(marker=marker):
                self.output.text = '\n'.join(m for m in self.gate.MARKERS if m != marker)
                with self.assertRaisesRegex(ValueError, 'Missing or duplicate V111 result'):
                    self.verify()

    def test_acl_normalization_marker_required_exactly_once(self):
        marker = next(m for m in self.gate.MARKERS if m.startswith('V111 RESTORE ACL NORMALIZATION PASS:'))
        baseline = self.output.text
        for candidate in ('', marker+'\n'+marker, marker.replace('rollback mutation', 'unchecked')):
            with self.subTest(candidate=candidate):
                self.output.text = baseline.replace(marker, candidate)
                with self.assertRaisesRegex(ValueError, 'Missing or duplicate V111 result'):
                    self.verify()

    def test_duplicate_restore_marker(self):
        self.output.text += '\n' + next(m for m in self.gate.MARKERS if m.startswith('V111 RESTORE '))
        with self.assertRaisesRegex(ValueError, 'Missing or duplicate V111 result'):
            self.verify()

    def test_old_fix32n_report_is_not_accepted(self):
        self.output.text = '\n'.join(m for m in self.gate.MARKERS if not m.startswith('V111 RESTORE '))
        with self.assertRaisesRegex(ValueError, 'Missing or duplicate V111 result'):
            self.verify()

    def test_restore_checkpoint_missing_duplicate_or_malformed(self):
        baseline = self.output.text
        for candidate in ('', self.checkpoint+'\n'+self.checkpoint, 'V111 RESTORE ATTESTATION CHECKPOINT: invalid'):
            with self.subTest(candidate=candidate):
                self.output.text = baseline.replace(self.checkpoint, candidate)
                with self.assertRaisesRegex(ValueError, 'restore checkpoint'):
                    self.verify()

    def test_restore_checkpoint_stale_latest_or_identical_old(self):
        baseline = self.output.text
        for candidate in (self.checkpoint.replace('latest='+'a'*64, 'latest='+'b'*64),
                          self.checkpoint.replace('old='+'b'*64, 'old='+'a'*64)):
            with self.subTest(candidate=candidate):
                self.output.text = baseline.replace(self.checkpoint, candidate)
                with self.assertRaisesRegex(ValueError, 'Restore checkpoint mismatch'):
                    self.verify()

    def test_missing_combined_case(self):
        self.suite.remove(self.performance)
        self.suite.set('tests', '4')
        with self.assertRaisesRegex(ValueError, 'Missing real V111 cases'):
            self.verify()

    def test_combined_markers_required_exactly_once(self):
        baseline = self.performance_output.text
        for marker in self.gate.PERFORMANCE_MARKERS:
            for replacement in ('', marker + '\n' + marker):
                with self.subTest(marker=marker, replacement=replacement):
                    self.performance_output.text = baseline.replace(marker, replacement)
                    with self.assertRaisesRegex(ValueError, 'Missing or duplicate V111 result'):
                        self.verify()

    def test_combined_metrics_required_and_well_formed(self):
        baseline = self.performance_output.text
        for replacement in ('', self.metrics + '\n' + self.metrics,
                            self.metrics.replace('samples=12', 'samples=11'),
                            self.metrics.replace('valid_max_ms=123', 'valid_max_ms=-1')):
            with self.subTest(replacement=replacement):
                self.performance_output.text = baseline.replace(self.metrics, replacement)
                with self.assertRaisesRegex(ValueError, 'combined load metrics'):
                    self.verify()

    def test_combined_markers_in_wrong_case(self):
        self.output.text += '\n' + self.performance_output.text
        self.performance_output.text = ''
        with self.assertRaisesRegex(ValueError, 'Missing or duplicate V111 result'):
            self.verify()

    def test_combined_case_skipped_even_with_markers(self):
        ElementTree.SubElement(self.performance, 'skipped')
        with self.assertRaisesRegex(ValueError, 'Failed, skipped or flaky case'):
            self.verify()

    def test_failed_or_skipped_case(self):
        for tag in ('failure','error','skipped','flakyFailure','rerunError'):
            with self.subTest(tag=tag):
                child=ElementTree.SubElement(self.case,tag)
                with self.assertRaises(ValueError):
                    self.verify()
                self.case.remove(child)


    def test_misplaced_duplicate_marker(self):
        self.boundary_output.text += '\n' + self.gate.MARKERS[0]
        with self.assertRaisesRegex(ValueError, 'Misplaced V111 evidence'):
            self.verify()

    def test_duplicate_system_out(self):
        ElementTree.SubElement(self.case, 'system-out').text = 'extra output'
        with self.assertRaisesRegex(ValueError, 'Duplicate V111 system-out'):
            self.verify()

    def test_full_rejects_selected_only(self):
        self.verify()
        with self.assertRaisesRegex(ValueError, 'Missing historical migration cases'):
            self.gate.verify_full(self.root)

    # Populates the additional full-report fixture only for full-mode tests.
    # noinspection PyAttributeOutsideInit
    def prepare_full(self) -> None:
        legacy_names: frozenset[str] = self.gate.LEGACY_CASES
        for name in sorted(legacy_names):
            ElementTree.SubElement(self.suite, 'testcase', name=name, classname=self.gate.CLASS)
        self.suite.set('tests', str(len(self.suite.findall('testcase'))))
        self.verify()
        authority = load('authority_full_fixture', 'check-v110-authority-reports.py')
        suite = ElementTree.Element('testsuite', name=authority.CLASS, tests=str(len(authority.CASES)),
                           failures='0', errors='0', skipped='0')
        authority_names: frozenset[str] = authority.CASES
        for name in sorted(authority_names):
            ElementTree.SubElement(suite, 'testcase', name=name, classname=authority.CLASS)
        self.authority_xml = self.root / f'TEST-{authority.CLASS}.xml'
        ElementTree.ElementTree(suite).write(self.authority_xml)
        standard = load('standard_full_fixture', 'check-maven-reports.py')
        remaining = self.gate.MIN_FULL_TESTS - len(self.suite.findall('testcase')) - len(authority.CASES)
        self.other = ElementTree.Element('testsuite', name='SyntheticFixture', tests=str(remaining),
                                failures='0', errors='0', skipped=str(len(standard.STANDARD_SKIPS)))
        standard_skips: set[tuple[str, str]] = standard.STANDARD_SKIPS
        for cls, name in sorted(standard_skips):
            ElementTree.SubElement(ElementTree.SubElement(self.other, 'testcase', name=name, classname=cls), 'skipped')
        for i in range(remaining - len(standard.STANDARD_SKIPS)):
            ElementTree.SubElement(self.other, 'testcase', name=f'fixture{i}', classname='SyntheticFixture')
        self.other_xml = self.root / 'TEST-SyntheticFixture.xml'
        ElementTree.ElementTree(self.other).write(self.other_xml)

    def test_full_complete_fixture(self):
        self.prepare_full()
        self.assertEqual(self.gate.MIN_FULL_TESTS, self.gate.verify_full(self.root))

    def test_full_missing_authority(self):
        self.prepare_full()
        self.authority_xml.unlink()
        with self.assertRaises(OSError):
            self.gate.verify_full(self.root)

    def test_full_rejects_count_regression(self):
        self.prepare_full()
        self.other.remove(self.other[-1])
        self.other.set('tests', str(len(self.other)))
        ElementTree.ElementTree(self.other).write(self.other_xml)
        with self.assertRaisesRegex(ValueError, 'below'):
            self.gate.verify_full(self.root)

    def test_full_rejects_wrong_skips(self):
        self.prepare_full()
        self.other[0].set('name', 'wrongSkip')
        ElementTree.ElementTree(self.other).write(self.other_xml)
        with self.assertRaisesRegex(ValueError, 'skip inventory mismatch'):
            self.gate.verify_full(self.root)

    def test_full_rejects_flaky_outside_v111(self):
        self.prepare_full()
        ElementTree.SubElement(self.other[-1], 'flakyFailure')
        ElementTree.ElementTree(self.other).write(self.other_xml)
        with self.assertRaisesRegex(ValueError, 'Failed or flaky Backend test'):
            self.gate.verify_full(self.root)

    def test_full_rejects_inconsistent_report_counts(self):
        self.prepare_full()
        for field, value in (('tests', '1'), ('skipped', '0')):
            with self.subTest(field=field):
                previous = self.other.get(field)
                self.other.set(field, value)
                ElementTree.ElementTree(self.other).write(self.other_xml)
                with self.assertRaisesRegex(ValueError, 'count mismatch'):
                    self.gate.verify_full(self.root)
                self.other.set(field, previous)


class CodeqlWrapperStartupTests(unittest.TestCase):
    """Run the actual workflow startup commands against a deterministic local stub.
    No network, real Maven download, or CodeQL success is implied by this test."""
    # unittest fixture lifecycle; not a constructor or a user-defined name.
    # noinspection PyPep8Naming,PyAttributeOutsideInit
    def setUp(self) -> None:
        self.workflow = (Path(__file__).resolve().parents[1] / 'workflows' / 'security-ci.yml').read_text()
        self.blocks = []
        for module, init in (('Backend', 'Инициализация CodeQL'),
                             ('Attestation', 'Инициализация CodeQL Attestation')):
            pattern = (r'(?m)^      - name: Инициализация Maven Wrapper для ' + module
                       + r'\n(?:(?!^      - name:)[\s\S])*?^        run: \|\n((?:^          .*\n)+)')
            match = re.search(pattern, self.workflow)
            self.assertIsNotNone(match, f'Missing Maven startup for {module}')
            self.blocks.append('\n'.join(line[10:] for line in match[1].splitlines()))
            self.assertLess(match.start(), self.workflow.index('      - name: ' + init + '\n'))

    @staticmethod
    def run_startup(script: str, success_on: int) -> tuple[int, int]:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            wrapper = root / 'mvnw'
            wrapper.write_text('#!/bin/sh\n'
                               'test "$#" -eq 1 && test "$1" = --version || exit 99\n'
                               'count=0\n'
                               'if [ -f attempts ]; then count=$(cat attempts); fi\n'
                               'count=$((count+1))\n'
                               'printf "%s\\n" "$count" > attempts\n'
                               f'test "$count" -ge {success_on}\n')
            wrapper.chmod(0o700)
            result = subprocess.run(['bash', '-c', 'sleep() { :; }\n' + script],
                                    cwd=root, capture_output=True, text=True, timeout=10)
            outcome = result.returncode, int((root / 'attempts').read_text())
        return outcome

    def test_startup_recovers_two_transient_failures(self):
        for script in self.blocks:
            self.assertEqual(self.run_startup(script, 3), (0, 3))

    def test_startup_does_not_retry_success(self):
        for script in self.blocks:
            self.assertEqual(self.run_startup(script, 1), (0, 1))

    def test_startup_fails_closed_after_three_attempts(self):
        for script in self.blocks:
            result, attempts = self.run_startup(script, 99)
            self.assertNotEqual(result, 0)
            self.assertEqual(attempts, 3)


class PostgresHarnessScopeTests(unittest.TestCase):
    def test_main_helpers_are_not_rebound_by_test_fixtures(self):
        # A loop target shares the enclosing function scope in Python. A SQL
        # fixture must never overwrite a helper used by a later live scenario.
        path = Path(__file__).resolve().parents[2] / 'attestation-service/test_postgres.py'
        tree = ast.parse(path.read_text(encoding='utf-8'), filename=str(path))
        main = next(node for node in tree.body
                    if isinstance(node, ast.FunctionDef) and node.name == 'main')

        class Bindings(ast.NodeVisitor):
            def __init__(self):
                self.helpers = {}
                self.rebindings = []

            # noinspection PyPep8Naming
            def visit_FunctionDef(self, node):
                if node.name in self.helpers:
                    self.rebindings.append((node.name, node.lineno))
                self.helpers[node.name] = node.lineno
                # The nested function body has its own local scope.

            visit_AsyncFunctionDef = visit_FunctionDef

            # noinspection PyPep8Naming
            def visit_ClassDef(self, node):
                self.rebindings.append((node.name, node.lineno))

            # noinspection PyPep8Naming
            def visit_Name(self, node):
                if isinstance(node.ctx, (ast.Store, ast.Del)):
                    self.rebindings.append((node.id, node.lineno))

            # noinspection PyPep8Naming
            def visit_ExceptHandler(self, node):
                if node.name is not None:
                    self.rebindings.append((node.name, node.lineno))
                self.generic_visit(node)

            # noinspection PyPep8Naming
            def visit_alias(self, node):
                self.rebindings.append((node.asname or node.name.split('.')[0], node.lineno))

            # noinspection PyPep8Naming
            def visit_Lambda(self, node):
                pass

        bindings = Bindings()
        for statement in main.body:
            bindings.visit(statement)
        self.assertIn('revoke', bindings.helpers)
        self.assertEqual([], [(name, line) for name, line in bindings.rebindings
                              if name in bindings.helpers], 'A fixture rebinds a PostgreSQL helper')


class RestoreFlywayTargetTests(unittest.TestCase):
    # unittest fixture lifecycle; not a constructor or a user-defined name.
    # noinspection PyPep8Naming,PyAttributeOutsideInit
    def setUp(self) -> None:
        from unittest.mock import patch
        path = Path(__file__).resolve().parents[2] / 'attestation-service/lab_migrations.py'
        spec = importlib.util.spec_from_file_location('restore_lab_migrations', path)
        if spec is None or spec.loader is None:
            raise ImportError('Cannot load lab migrations')
        self.lab = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.lab)
        self.container = 'safeai-idbind-it-' + 'a'*12
        self.password = 'a'*43
        port_patch = patch.object(self.lab, 'loopback_port', return_value=54321)
        self.port = port_patch.start()
        self.addCleanup(port_patch.stop)
        run_patch = patch.object(self.lab.subprocess, 'run',
                                 return_value=subprocess.CompletedProcess([], 0, '', ''))
        self.run_mock = run_patch.start()
        self.addCleanup(run_patch.stop)

    def test_mock_does_not_replace_unittest_run(self):
        self.assertNotIn("run", vars(self))
        self.assertTrue(callable(self.run))
        self.run_mock.assert_not_called()

    def test_local_image_id_is_exact_and_bounded(self):
        from unittest.mock import patch
        image_id = 'sha256:' + 'a'*64
        with patch.object(self.lab.subprocess, 'check_output', return_value=image_id+'\n') as inspect:
            self.assertEqual(self.lab.local_postgres_image_id('reviewed-image'), image_id)
            inspect.assert_called_once_with(
                ['docker', 'image', 'inspect', '--format', '{{.Id}}', 'reviewed-image'],
                text=True, timeout=10)

    def test_local_image_id_rejects_malformed_or_multiple_results(self):
        from unittest.mock import patch
        valid = 'sha256:' + 'a'*64
        for result in ('', 'sha256:'+'z'*64, 'sha256:'+'a'*63, valid+'\n'+valid):
            with self.subTest(result=result), patch.object(self.lab.subprocess, 'check_output', return_value=result):
                with self.assertRaises(RuntimeError):
                    self.lab.local_postgres_image_id('reviewed-image')
        self.run_mock.assert_not_called()

    def test_local_image_inspection_timeout_fails_closed(self):
        from unittest.mock import patch
        with patch.object(self.lab.subprocess, 'check_output',
                          side_effect=subprocess.TimeoutExpired('docker image inspect', 10)):
            with self.assertRaises(subprocess.TimeoutExpired):
                self.lab.local_postgres_image_id('reviewed-image')
        self.run_mock.assert_not_called()

    def test_exact_reviewed_history_required(self):
        self.lab.require_reviewed_history('1,2,3,4,5,6,7')
        for history in ('1,2,3,4,5', '1,2,3,4,5,6', '1,2,3,4,5,6,7,8', '1,2,3,4,5,7,6',
                        '1,2,3,4,5,6,6', '1,2,3,4,5,6,7,7', '', None):
            with self.subTest(history=history), self.assertRaises(RuntimeError):
                self.lab.require_reviewed_history(history)
        self.run_mock.assert_not_called()
        self.port.assert_not_called()

    def test_only_exact_restored_database_validation(self):
        for name in ('safeai_attestation_restore_old', 'safeai_attestation_restore_latest'):
            self.lab.flyway(self.container, self.password, 'validate', restore_database=name)
            args, kwargs = self.run_mock.call_args
            self.assertEqual('flyway:validate', args[0][2])
            self.assertEqual('jdbc:postgresql://127.0.0.1:54321/'+name+'?sslmode=disable', kwargs['env']['FLYWAY_URL'])
        self.lab.flyway(self.container, self.password, 'validate')
        self.assertIn('/safeai_attestation_lab?', self.run_mock.call_args.kwargs['env']['FLYWAY_URL'])

    def test_restore_target_cannot_migrate_clean_or_override_locations(self):
        cases = [('migrate', {'restore_database':'safeai_attestation_restore_old'}),
                 ('clean', {'restore_database':'safeai_attestation_restore_latest','denial':'blocked'}),
                 ('validate', {'restore_database':'safeai'}),
                 ('validate', {'restore_database':'safeai_attestation_restore_bad'}),
                 ('validate', {'restore_database':'safeai_attestation_restore_old','target':'1'}),
                 ('validate', {'restore_database':'safeai_attestation_restore_latest','locations':Path('/tmp')}),
                 ('validate', {'restore_database':'safeai_attestation_restore_latest','denial':'ignored'})]
        for goal, options in cases:
            with self.subTest(goal=goal, options=options):
                with self.assertRaises(ValueError):
                    self.lab.flyway(self.container, self.password, goal, **options)
        self.run_mock.assert_not_called()
        self.port.assert_not_called()


class MigrationTests(unittest.TestCase):
    # unittest fixture lifecycle; not a constructor or a user-defined name.
    # noinspection PyPep8Naming,PyAttributeOutsideInit
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.repo = Path(tmp.name)
        self.directory = self.repo / flyway.ATTESTATION_MIGRATIONS
        self.directory.mkdir(parents=True)
        for name in ('V1__identity_binding.sql', 'V2__step_up.sql',
                     'V3__permit_issuance.sql', 'V4__persistent_intent.sql', 'V5__signing_outcome.sql', 'V6__persistent_receipt_reader.sql', 'V7__signing_confirmation_hardening.sql'):
            (self.directory / name).write_text('SELECT 1;\n')
        for args in (('init', '-q'), ('config', 'user.email', 'ci@example.invalid'),
                     ('config', 'user.name', 'CI'), ('add', '.'), ('commit', '-qm', 'fixture')):
            subprocess.run(['git', *args], cwd=self.repo, check=True)

    def check(self):
        return flyway.validate_immutability(self.repo, 'HEAD', flyway.ATTESTATION_MIGRATIONS)

    def test_unchanged(self):
        self.assertEqual(self.check(), (7, 7))

    def test_append(self):
        (self.directory / 'V8__next.sql').write_text('SELECT 2;\n')
        self.assertEqual(self.check(), (8, 7))

    def test_edit_denied(self):
        (self.directory / 'V1__identity_binding.sql').write_text('SELECT 2;\n')
        with self.assertRaises(ValueError):
            self.check()

    def test_delete_denied(self):
        (self.directory / 'V4__persistent_intent.sql').unlink()
        with self.assertRaises(ValueError):
            self.check()

    def test_v5_required(self):
        (self.directory / 'V5__signing_outcome.sql').unlink()
        with self.assertRaises(ValueError): self.check()

    def test_v6_required(self):
        (self.directory / 'V6__persistent_receipt_reader.sql').unlink()
        with self.assertRaises(ValueError): self.check()

    def test_v7_required(self):
        (self.directory / 'V7__signing_confirmation_hardening.sql').unlink()
        with self.assertRaises(ValueError): self.check()

    def test_gap_denied(self):
        (self.directory / 'V9__next.sql').write_text('SELECT 2;\n')
        with self.assertRaises(ValueError):
            self.check()

    def test_repeatable_denied(self):
        (self.directory / 'R__bypass.sql').write_text('SELECT 2;\n')
        with self.assertRaises(ValueError):
            self.check()

    def test_symlink_denied(self):
        (self.directory / 'V8__link.sql').symlink_to(self.directory / 'V1__identity_binding.sql')
        with self.assertRaises(ValueError):
            self.check()


class DurableIssuerHarnessTests(unittest.TestCase):
    # unittest class-fixture lifecycle.
    # noinspection PyPep8Naming
    @classmethod
    def setUpClass(cls) -> None:
        import sys
        path = Path(__file__).resolve().parents[2] / 'attestation-service/test_permit_openbao.py'
        spec = importlib.util.spec_from_file_location('durable_permit_harness', path)
        if spec is None or spec.loader is None:
            raise ImportError('Cannot load permit harness')
        cls.harness = importlib.util.module_from_spec(spec)
        sys.path.insert(0, str(path.parent))
        try:
            spec.loader.exec_module(cls.harness)
        finally:
            sys.path.pop(0)

    @staticmethod
    def fixture():
        import hashlib
        import uuid
        refs = sorted(str(uuid.UUID(int=i)) for i in range(1, 12))
        permit, event = refs[0], refs[1]
        row = {'permit_id': permit, 'digest': 'a' * 64}
        before = {'reservations': [], 'used_refs': []}
        after = {'reservations': [row], 'used_refs': [{'ref': r, 'permit_id': permit} for r in refs]}
        fingerprint = hashlib.sha256('\n'.join((permit, row['digest'], *refs)).encode('ascii')).hexdigest()
        return before, after, event, fingerprint

    def test_request_expected_statuses_and_object(self):
        from unittest.mock import patch
        h = self.harness
        with patch.object(h.OPENER, 'open') as opener:
            response = opener.return_value.__enter__.return_value
            response.status = 200
            response.read.return_value = b'{"data":{}}'
            self.assertEqual(h.request(18200, '/v1/sys/health', expected=(200, 204)), {"data": {}})
            response.status = 204
            response.read.return_value = b''
            self.assertEqual(h.request(18200, '/v1/sys/health', expected=(200, 204)), {})
            with self.assertRaisesRegex(RuntimeError, 'Unexpected HTTP status'):
                h.request(18200, '/v1/sys/health', expected=200)

    def test_request_non_object_json_denied(self):
        from unittest.mock import patch
        h = self.harness
        with patch.object(h.OPENER, 'open') as opener:
            response = opener.return_value.__enter__.return_value
            response.status = 200
            for body in (b'[1]', b'null', b'"text"', b'12'):
                with self.subTest(body=body):
                    response.read.return_value = body
                    with self.assertRaisesRegex(RuntimeError, 'Expected JSON object'):
                        h.request(18200, '/v1/sys/health')
            response.read.return_value = b'{"data":1,"data":2}'
            with self.assertRaisesRegex(RuntimeError, 'Duplicate JSON field'):
                h.request(18200, '/v1/sys/health')

    def test_exact_reservation_fingerprint(self):
        before, after, event, fingerprint = self.fixture()
        self.assertEqual(self.harness.journal_delta(before, after, event, fingerprint),
                         after['reservations'][0]['permit_id'])

    def test_reference_substitution_same_count_denied(self):
        before, after, event, fingerprint = self.fixture()
        after['used_refs'][-1]['ref'] = '00000000-0000-0000-0000-000000000099'
        with self.assertRaises(RuntimeError): self.harness.journal_delta(before, after, event, fingerprint)

    def test_partial_or_duplicate_refs_denied(self):
        before, after, event, fingerprint = self.fixture()
        after['used_refs'].pop()
        with self.assertRaises(RuntimeError): self.harness.journal_delta(before, after, event, fingerprint)
        after['used_refs'].append(after['used_refs'][0])
        with self.assertRaises(RuntimeError): self.harness.journal_delta(before, after, event, fingerprint)

    def test_prior_row_mutation_denied(self):
        import copy
        before, after, event, fingerprint = self.fixture()
        previous = copy.deepcopy(after)
        mutated = copy.deepcopy(after)
        mutated['reservations'][0]['digest'] = 'b' * 64
        with self.assertRaises(RuntimeError): self.harness.journal_delta(previous, mutated, event, fingerprint)

    def test_actual_halt_code_and_fingerprint_required(self):
        line = 'DURABLE RESERVATION SHA256: ' + 'c' * 64
        self.assertEqual(self.harness.durable_report('crash', 74, line, ''), 'c' * 64)
        for code, output in ((0, line), (74, ''), (74, line + '\n' + line)):
            with self.assertRaises(RuntimeError): self.harness.durable_report('crash', code, output, '')

    def test_replay_must_not_report_new_reservation(self):
        marker = 'DURABLE ISSUER JVM PASS: replay'
        self.assertIsNone(self.harness.durable_report('replay', 0, marker, ''))
        with self.assertRaises(RuntimeError): self.harness.durable_report(
            'replay', 0, 'DURABLE RESERVATION SHA256: ' + 'a' * 64 + '\n' + marker, '')

    def test_signing_report_exact_start_and_terminal(self):
        h = self.harness
        a, b, c = 'a' * 64, 'b' * 64, 'c' * 64
        output = '\n'.join(('SIGNING START SHA256: ' + a, 'SIGNING TERMINAL: VERIFIED:' + b,
                            'DURABLE RESERVATION SHA256: ' + c, 'DURABLE ISSUER JVM PASS: success'))
        self.assertEqual(h.signing_report('success', 0, output, ''), (c, a, ('VERIFIED', b)))
        for wrong in (output.replace('VERIFIED', 'UNKNOWN'), output.replace('VERIFIED:' + b, 'VERIFIED:-'),
                      '\n'.join(output.splitlines()[1:]), output + '\n' + output.splitlines()[0]):
            with self.assertRaises(RuntimeError): h.signing_report('success', 0, wrong, '')

    def test_signing_crash_requires_actual_exit_and_no_terminal(self):
        h = self.harness
        output = 'SIGNING START SHA256: ' + 'a' * 64 + '\nDURABLE RESERVATION SHA256: ' + 'b' * 64
        for mode, code in [('crash-start', 75), ('crash-signed', 76)]:
            self.assertEqual(h.signing_report(mode, code, output, ''), ('b' * 64, 'a' * 64, None))
            with self.assertRaises(RuntimeError): h.signing_report(mode, 0, output, '')
            with self.assertRaises(RuntimeError): h.signing_report(mode, code, output + '\nSIGNING TERMINAL: UNKNOWN:-', '')

    def test_replay_never_reports_start_or_outcome(self):
        h = self.harness
        self.assertEqual(h.signing_report('replay', 0, 'DURABLE ISSUER JVM PASS: replay', ''), (None, None, None))
        with self.assertRaises(RuntimeError): h.signing_report('replay', 0,
            'SIGNING START SHA256: ' + 'a' * 64 + '\nDURABLE ISSUER JVM PASS: replay', '')

    def test_signing_delta_matches_request_and_terminal(self):
        import hashlib
        import copy
        before, after, event, _ = self.fixture()
        permit = after['reservations'][0]['permit_id']
        before.update(signing_starts=[], signing_outcomes=[])
        after['reservations'][0].update(reserved_at='2026-01-01T00:00:00+00:00', deadline='2026-01-01T00:00:10+00:00')
        start = {'permit_id': permit, 'reservation_digest': 'a' * 64, 'request_nonce': event,
                 'request_digest': 'c' * 64, 'started_at': '2026-01-01T00:00:01+00:00'}
        after['signing_starts'] = [start]
        after['signing_outcomes'] = [{'permit_id': permit, 'outcome': 'VERIFIED', 'reason': 'VERIFIED_TEST_ENVELOPE',
            'recorded_by': self.harness.VERIFIER, 'request_digest': 'c' * 64, 'signature_digest': 'd' * 64, 'observed_at': '2026-01-01T00:00:02+00:00'}]
        fingerprint = hashlib.sha256('\n'.join((permit, start['reservation_digest'], event, start['request_digest'])).encode('ascii')).hexdigest()
        self.harness.signing_delta(before, after, permit, 'success', fingerprint, ('VERIFIED', 'd' * 64))
        for reservations in ([], [after['reservations'][0]] * 2):
            changed = copy.deepcopy(after)
            changed['reservations'] = reservations
            with self.assertRaisesRegex(RuntimeError, 'Expected exactly one reservation'):
                self.harness.signing_delta(before, changed, permit, 'success', fingerprint, ('VERIFIED', 'd' * 64))
        for field, value in [('request_digest', 'e' * 64), ('request_nonce', permit), ('reservation_digest', 'e' * 64)]:
            changed = copy.deepcopy(after)
            changed['signing_starts'][0][field] = value
            with self.assertRaises(RuntimeError): self.harness.signing_delta(before, changed, permit, 'success', fingerprint, ('VERIFIED', 'd' * 64))
        for field, value in [('signature_digest', 'e' * 64), ('observed_at', '2026-01-01T00:00:11+00:00'), ('recorded_by', self.harness.RECONCILER), ('recorded_by', self.harness.WRITER), ('request_digest', 'e' * 64)]:
            changed = copy.deepcopy(after)
            changed['signing_outcomes'][0][field] = value
            with self.assertRaises(RuntimeError): self.harness.signing_delta(before, changed, permit, 'success', fingerprint, ('VERIFIED', 'd' * 64))


class TrustedSourceFinalTests(unittest.TestCase):
    # unittest fixture lifecycle; not a constructor or a user-defined name.
    # noinspection PyPep8Naming,PyAttributeOutsideInit
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.repo = Path(tmp.name)
        self.directory = self.repo / 'src'
        self.directory.mkdir()
        self.source = self.directory / 'Contract.java'
        self.source.write_text('reviewed')
        self.manifest = self.repo / final.MANIFEST
        self.manifest.parent.mkdir(parents=True)
        self.manifest.write_text(json.dumps({'schema': 1, 'scope': 'LAB_ONLY_NO_PERMIT',
            'files': final.source_hashes(self.repo, ('src',), ())}))

    def verify(self):
        return final.verify_sources(self.repo, ('src',), ())

    def test_reviewed_sources_accepted(self):
        self.assertEqual(self.verify(), 1)

    def test_modified_reviewed_source_denied(self):
        self.source.write_text('mutant')
        with self.assertRaises(ValueError): self.verify()

    def test_missing_reviewed_source_denied(self):
        self.source.unlink()
        with self.assertRaises(ValueError): self.verify()

    def test_extra_source_denied(self):
        (self.directory / 'Bypass.java').write_text('extra')
        with self.assertRaises(ValueError): self.verify()

    def test_symlink_denied_even_with_matching_bytes(self):
        self.source.unlink()
        other = self.repo / 'other'
        other.write_text('reviewed')
        self.source.symlink_to(other)
        with self.assertRaises(ValueError): self.verify()

    def test_duplicate_manifest_key_denied(self):
        self.manifest.write_text(self.manifest.read_text().replace('"schema": 1', '"schema": 1, "schema": 1'))
        with self.assertRaises(ValueError): self.verify()

    def test_production_scope_denied(self):
        self.manifest.write_text(self.manifest.read_text().replace('LAB_ONLY_NO_PERMIT', 'PRODUCTION'))
        with self.assertRaises(ValueError): self.verify()

    def test_permit_boundary_log_complete(self):
        log = self.repo / 'permit.log'
        log.write_text('\n'.join(final.PERMIT_MARKERS) + '\n')
        final.verify_permit_log(log)

    def test_permit_boundary_log_missing_or_offline_only(self):
        with self.assertRaises(ValueError): final.verify_permit_log(None)
        log = self.repo / 'permit.log'
        log.write_text(final.PERMIT_MARKERS[0] + '\n')
        with self.assertRaises(ValueError): final.verify_permit_log(log)

    def test_permit_boundary_log_rejects_duplicate_wrong_order_and_blocked(self):
        log = self.repo / 'permit.log'
        for markers in (final.PERMIT_MARKERS + (final.PERMIT_MARKERS[0],),
                        tuple(reversed(final.PERMIT_MARKERS)), final.PERMIT_MARKERS + ('OPENBAO PERMIT BOUNDARY BLOCKED: failed',)):
            log.write_text('\n'.join(markers) + '\n')
            with self.assertRaises(ValueError): final.verify_permit_log(log)

    def test_permit_3a_report_is_not_accepted(self):
        log = self.repo / 'permit.log'
        log.write_text('\n'.join(m for m in final.PERMIT_MARKERS if 'ISSUER CORE' not in m) + '\n')
        with self.assertRaises(ValueError): final.verify_permit_log(log)

    def test_every_issuer_core_marker_required(self):
        log = self.repo / 'permit.log'
        for marker in final.PERMIT_MARKERS:
            if 'ISSUER CORE' in marker:
                log.write_text('\n'.join(m for m in final.PERMIT_MARKERS if m != marker) + '\n')
                with self.assertRaises(ValueError): final.verify_permit_log(log)

    def test_permit_3b_report_is_not_accepted(self):
        log = self.repo / 'permit.log'
        log.write_text('\n'.join(m for m in final.PERMIT_MARKERS if 'DURABLE' not in m) + '\n')
        with self.assertRaises(ValueError): final.verify_permit_log(log)

    def test_every_durable_marker_required(self):
        log = self.repo / 'permit.log'
        for marker in final.PERMIT_MARKERS:
            if 'DURABLE' in marker:
                log.write_text('\n'.join(m for m in final.PERMIT_MARKERS if m != marker) + '\n')
                with self.assertRaises(ValueError): final.verify_permit_log(log)

    def test_previous_reservation_only_log_denied(self):
        log = self.repo / 'permit.log'
        log.write_text('\n'.join(m for m in final.PERMIT_MARKERS if 'SIGNING OUTCOME' not in m) + '\n')
        with self.assertRaises(ValueError): final.verify_permit_log(log)

    def test_each_outcome_marker_required(self):
        log = self.repo / 'permit.log'
        for marker in final.PERMIT_MARKERS:
            if 'SIGNING OUTCOME' in marker:
                log.write_text('\n'.join(m for m in final.PERMIT_MARKERS if m != marker) + '\n')
                with self.assertRaises(ValueError): final.verify_permit_log(log)

    def test_pre_v7_signing_report_denied(self):
        log = self.repo / 'permit.log'
        marker = next(m for m in final.PERMIT_MARKERS if m.startswith('SIGNING JOURNAL V7 LIVE PASS:'))
        for markers in (tuple(m for m in final.PERMIT_MARKERS if m != marker), final.PERMIT_MARKERS+(marker,),
                        tuple('SIGNING JOURNAL V7 LIVE PASS: bounded confirmations; reserve ACL gate; exact restored functions; no PERMIT' if m == marker else m for m in final.PERMIT_MARKERS)):
            log.write_text('\n'.join(markers)+'\n')
            with self.assertRaises(ValueError): final.verify_permit_log(log)

    def test_pre_hardening_signing_report_denied(self):
        log = self.repo / 'permit.log'
        log.write_text('\n'.join(m for m in final.PERMIT_MARKERS if not m.startswith('SIGNING JOURNAL ')) + '\n')
        with self.assertRaises(ValueError): final.verify_permit_log(log)

    def test_each_signing_hardening_marker_required(self):
        log = self.repo / 'permit.log'
        for marker in final.PERMIT_MARKERS:
            if marker.startswith('SIGNING JOURNAL '):
                log.write_text('\n'.join(m for m in final.PERMIT_MARKERS if m != marker) + '\n')
                with self.assertRaises(ValueError): final.verify_permit_log(log)

    def test_full_requires_all_logs(self):
        for scope in ('attestation', 'full'):
            with self.assertRaises(ValueError): final.commands(scope, None, None, None)

    def test_each_attestation_log_required(self):
        for scope in ('attestation', 'full'):
            for index in range(3):
                logs: list[Path | None] = [Path('java.log'), Path('psql.log'), Path('maven.log')]
                logs[index] = None
                with self.subTest(scope=scope, index=index), self.assertRaisesRegex(ValueError, 'All three'):
                    final.commands(scope, *logs)
        with self.assertRaisesRegex(ValueError, 'OpenBao boundary acceptance log is required'):
            final.verify_permit_log(None)

    def test_full_includes_both_gates(self):
        logs = (Path('java.log'), Path('psql.log'), Path('maven.log'))
        backend = final.commands('backend', None, None, None)
        attestation = final.commands('attestation', *logs)
        self.assertIn('--full', backend[0])
        self.assertEqual(final.commands('full', *logs), backend + attestation)
        self.assertEqual(len(backend), 4)
        self.assertEqual(len(attestation), 2)


if __name__ == '__main__':
    unittest.main()
