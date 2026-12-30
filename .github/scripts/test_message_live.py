"""Regression controls for the private parent/JVM channel. No service credentials."""
from collections.abc import Iterable
from contextlib import redirect_stdout
import io
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import Mock, patch
import uuid

ROOT = Path(__file__).resolve().parents[2]
live = runpy.run_path(str(ROOT / "infra/identity-lab/message_live.py"))
STEPS = live["STEPS"]
PINS: tuple[str, str] = ("a" * 64, "b" * 64)


def message(number):
    return "R3B-CHECK " + str(number).zfill(43)


def sample():
    entries = []
    for i, stage in enumerate(STEPS):
        entries.append(stage)
        if i < len(STEPS) - 1:
            entries += [message(j) for j in range(live["CHECKPOINTS"][i], live["CHECKPOINTS"][i + 1])]
    return entries


class LiveTests(unittest.TestCase):
    def setUp(self) -> None:
        self.creds = tuple(str(uuid.uuid4()) for _ in range(6))
        self.output = io.StringIO()
        self.sent: list[str] = []
        self.refresh = Mock(return_value=PINS)

    def monitor(self, lines: Iterable[str]) -> int:
        with redirect_stdout(self.output):
            return live["transcript"](((line + "\n").encode() for line in lines), self.sent.append,
                                      self.creds, self.refresh, PINS)

    def test_only_one_set_of_credentials_and_fresh_reads(self):
        self.assertEqual(24, self.monitor(["PRIVATE_LOG", *sample()]))
        self.assertEqual(24, self.refresh.call_count)
        self.assertEqual(["\n".join(self.creds)] + [" ".join((str(i).zfill(43), *PINS)) for i in range(24)],
                         self.sent)
        for word in (*self.creds, *PINS, "PRIVATE_LOG", "LIVE LAB PASS"):
            self.assertNotIn(word, self.output.getvalue())

    def test_reject_partial_out_of_order_duplicate_or_denied(self):
        rows = sample()
        for changed in (rows[:-1], rows[1:], [rows[0], rows[0], *rows[1:]], [message(32), *rows],
                        [*rows, message(32)], [*rows, "R3B-LIVE-DENIED"], [rows[0], rows[2], *rows[2:]],
                        [rows[0], *rows[2:]], [rows[0], "R3B-CHECK x", *rows[1:]],
                        [*rows[:5], STEPS[1], *rows[6:]], [rows[0], rows[2], rows[1], *rows[3:]], ["R3B-CONTROL-PASS"]):
            with self.assertRaises(ValueError):
                self.monitor(changed)

    def test_pin_change_or_missing_observer_blocks_before_response(self):
        for changed in (None, (PINS[1], PINS[0]), (PINS[0], "f" * 64)):
            with self.subTest(pins=changed):
                self.sent.clear()
                self.refresh.reset_mock()
                self.refresh.return_value = changed
                with self.assertRaises(ValueError):
                    self.monitor(sample())
                self.refresh.assert_called_once_with()
                self.assertEqual(["\n".join(self.creds)], self.sent)

    def test_observer_error_blocks_response_and_hides_details(self):
        self.refresh.side_effect = OSError("PRIVATE_LOG")
        with self.assertRaises(OSError):
            self.monitor(sample())
        self.refresh.assert_called_once_with()
        self.assertEqual(["\n".join(self.creds)], self.sent)
        self.assertNotIn("PRIVATE_LOG", self.output.getvalue())

    def test_missing_channel_kills_child_before_sending_credentials(self):
        for stream in ("stdin", "stdout"):
            with self.subTest(stream=stream), patch.object(live["sp"], "Popen") as process:
                child = process.return_value.__enter__.return_value
                setattr(child, stream, None)
                with self.assertRaisesRegex(ValueError, "Missing live channel"):
                    live["launch"](["java"], self.creds, self.refresh, PINS)
                child.kill.assert_called_once_with()
                if stream == "stdout":
                    child.stdin.write.assert_not_called()

    def test_control_mode_never_loads_operators(self):
        run = Mock()
        functions = {"verify": Mock(), "run_controls": run}
        with patch.object(live["sys"], "argv", ["message_live.py", "--controls"]), \
                patch.dict(live["sys"].modules, {"message_policy": None, "message_transit": None}), \
                patch.dict(live["main"].__globals__, functions), redirect_stdout(self.output):
            live["main"]()
        run.assert_called_once()
        self.assertIn("CONTROLS ONLY", self.output.getvalue())
        self.assertNotIn("LIVE LAB PASS", self.output.getvalue())

    def test_prepare_and_live_preflight_are_distinct(self):
        for mode in ("--prepare", "--live"):
            policy = Mock(spec=["participants", "observe", "prepare_local"])
            policy.participants.return_value = self.creds[:2]
            transit = Mock(spec=["preflight", "prepare", "access"])
            transit.preflight.side_effect = ValueError("fixture")
            services = {"message_policy": policy, "message_transit": transit}
            with self.subTest(mode=mode), patch.dict(live["sys"].modules, services), \
                    patch.dict(live["os"].environ, {"CI": "", "GITHUB_ACTIONS": ""}), \
                    patch.object(live["sys"], "stdin", Mock(isatty=lambda: True)), \
                    patch.object(live["sys"], "stderr", Mock(isatty=lambda: True)), \
                    patch.object(live["os"], "access", return_value=True), \
                    patch.object(live["sp"], "run") as run, redirect_stdout(self.output):
                if mode == "--prepare":
                    live["interactive"](prepare=True)
                    policy.prepare_local.assert_called_once_with()
                    transit.prepare.assert_called_once_with()
                    transit.preflight.assert_not_called()
                else:
                    with self.assertRaisesRegex(ValueError, "fixture"):
                        live["interactive"](prepare=False)
                    policy.prepare_local.assert_not_called()
                    transit.prepare.assert_not_called()
                    transit.preflight.assert_called_once_with()
                policy.observe.assert_called_once_with(*self.creds[:2])
                transit.access.assert_not_called()
                run.assert_not_called()
                self.assertNotIn("LIVE LAB PASS", self.output.getvalue())

    def test_classpath_is_bound_to_surefire_output(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work).resolve()
            report = root / "target/surefire-reports/TEST-ru.safeai.gateway.erasure.MessageReviewReaderIT.xml"
            report.parent.mkdir(parents=True)
            cp = [root / "target/test-classes", root / "target/classes", root / "a.jar"]
            cp[0].mkdir()
            cp[1].mkdir()
            cp[2].touch()
            value = ":".join(map(str, cp))
            for bad in (value + ":", value + "::", value + ":.", value + ":untrusted.jar", "anything"):
                report.write_text('<testsuite name="ru.safeai.gateway.erasure.MessageReviewReaderIT"><properties>'
                                  f'<property name="surefire.test.class.path" value="{bad}"/></properties></testsuite>',
                                  encoding="utf-8")
                if bad == value + ":":
                    self.assertEqual(value, live["classpath"](root))
                else:
                    with self.assertRaises(ValueError):
                        live["classpath"](root)

    def test_control_cannot_return_live_success(self):
        with patch.object(live["sp"], "run") as process, redirect_stdout(self.output):
            process.return_value.returncode = 0
            process.return_value.stdout = b"R3B-LIVE-RECONCILED\nPRIVATE_LOG\n"
            with self.assertRaises(ValueError):
                live["controls"](["java"])
            self.assertEqual("Контрольный запуск — LiveMessageIdentityTest\n", self.output.getvalue())

    def test_interactive_mode_rejects_ci_before_any_operator_prompt(self):
        with patch.object(live["sys"], "argv", ["message_live.py", "--live"]), \
                patch.dict(live["os"].environ, {"CI": "true"}), \
                patch.object(live["sp"], "run") as run, patch.dict(live["main"].__globals__, {"verify": lambda: None}):
            with self.assertRaises(ValueError):
                live["main"]()
            run.assert_not_called()


if __name__ == "__main__":
    unittest.main()
