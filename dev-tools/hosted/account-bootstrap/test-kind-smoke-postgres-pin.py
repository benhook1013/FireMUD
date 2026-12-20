"""Inert Compose image pin tests for installed Smoke."""

import sys
import unittest

from importlib import import_module
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent / "installed-smoke"))
pinned_postgres_source = import_module("run_installed_smoke").pinned_postgres_source


class InstalledSmokePostgresPinTest(unittest.TestCase):
    def test_supported_majors_preserve_exact_pinned_source(self):
        for major in (18, 19):
            expected = f"postgres:{major}@sha256:" + "a" * 64
            compose = f"services:\n  other:\n    image: redis:8\n  postgres:\n    image: {expected}\n"
            with self.subTest(major=major):
                self.assertEqual(pinned_postgres_source(compose), expected)

    def test_refuses_missing_incomplete_or_ambiguous_pin(self):
        pg18 = "    image: postgres:18@sha256:" + "a" * 64
        pg19 = "    image: postgres:19@sha256:" + "b" * 64
        for compose in ("services:\n", "    image: postgres:19\n", pg18 + "\n" + pg19):
            with (
                self.subTest(compose=compose),
                self.assertRaisesRegex(ValueError, "exactly one PostgreSQL 18 or 19 SHA-256 image pin"),
            ):
                pinned_postgres_source(compose)


if __name__ == "__main__":
    unittest.main()
