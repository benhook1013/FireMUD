"""Run the account-bootstrap fixture tests, whose hyphenated file names unittest discovery skips."""

import os
import subprocess
import sys
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
FIXTURES = ROOT / "dev-tools/hosted/account-bootstrap"
SEARCH_PATH = (ROOT / "dev-tools/smoke", FIXTURES, FIXTURES / "installed-smoke")


def run_file(path: Path) -> subprocess.CompletedProcess[str]:
    # Each file gets its own process because two folders hold files with the same name.
    # unittest exits with a failure when a file contains no tests.
    return subprocess.run(
        [sys.executable, "-m", "unittest", path.stem],
        cwd=path.parent,
        env={**os.environ, "PYTHONPATH": os.pathsep.join(map(str, SEARCH_PATH))},
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        timeout=120,
        check=False,
    )


class AccountBootstrapFixtureTests(unittest.TestCase):
    def test_every_fixture_test_file_passes(self) -> None:
        paths = sorted(FIXTURES.rglob("test[-_]*.py"))
        self.assertTrue(paths, "no account-bootstrap test files found")
        with ThreadPoolExecutor(max_workers=2) as pool:
            for path, result in zip(paths, pool.map(run_file, paths)):
                with self.subTest(file=str(path.relative_to(ROOT))):
                    self.assertEqual(0, result.returncode, result.stdout)


if __name__ == "__main__":
    unittest.main()
