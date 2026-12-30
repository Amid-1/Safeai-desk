"""Regression checks for exact action pins independently of network access."""
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

SPEC = importlib.util.spec_from_file_location('action_pins', Path(__file__).with_name('check-action-pins.py'))
if SPEC is None or SPEC.loader is None:
    raise ImportError('Cannot load action pins gate')
pins = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(pins)


class ActionPinTests(unittest.TestCase):
    def setUp(self) -> None:
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.workflow = self.root / '.github/workflows/example.yml'
        self.workflow.parent.mkdir(parents=True)
        self.lock = self.root / '.github/security/action-pins.json'
        self.lock.parent.mkdir(parents=True)
        self.sha = 'a' * 40
        self.lock.write_text(json.dumps({'schema': 1, 'actions': {'actions/checkout@v7': self.sha}}))
        self.workflow.write_text(f'      - uses: actions/checkout@{self.sha} # v7\n')

    def test_exact_pin_and_local_reusable_workflow(self) -> None:
        with self.workflow.open('a') as file:
            file.write('    uses: ./.github/workflows/reusable.yml\n')
        self.assertEqual(1, pins.check(self.root))

    def test_mutable_missing_wrong_pin_and_noncanonical_syntax_block(self) -> None:
        for line in ('      - uses: actions/checkout@v7',
                     f'      - uses: actions/checkout@{self.sha}',
                     f'      - uses: actions/checkout@{"b" * 40} # v7',
                     f'      - uses: actions/checkout@{self.sha} # v6',
                     '      - "uses": actions/checkout@v7',
                     '      - {uses: actions/checkout@v7}'):
            self.workflow.write_text(line + '\n')
            with self.subTest(line=line), self.assertRaises(ValueError):
                pins.check(self.root)

    def test_duplicate_or_unused_lock_entries_block(self) -> None:
        for text in ('{"schema":1,"schema":1,"actions":{}}',
                     json.dumps({'schema': 1, 'actions': {'actions/checkout@v7': self.sha,
                                                          'actions/setup-java@v6': 'b' * 40}})):
            self.lock.write_text(text)
            with self.assertRaises(ValueError):
                pins.check(self.root)

    def test_actual_repository(self) -> None:
        self.assertGreater(pins.check(Path(__file__).resolve().parents[2]), 0)


if __name__ == '__main__':
    unittest.main()
