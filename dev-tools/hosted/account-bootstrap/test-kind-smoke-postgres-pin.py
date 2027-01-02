"""Inert Compose image pin tests for installed Smoke."""

import hashlib
import json
import sys
import unittest
from importlib import import_module
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent / "installed-smoke"))
pinned_postgres_source = import_module("run_installed_smoke").pinned_postgres_source
first_open_migration_bindings = import_module("native_owner_migrations").first_open_migration_bindings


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


class FirstOpenOwnerMigrationBindingTest(unittest.TestCase):
    def test_exact_installed_frontier_binds_both_owners_to_the_receipt_bytes(self):
        receipt = {
            "ownerMigrations": {
                "game-session-service": "1098",
                "world-management-service": "1083",
            },
            "postgresPodUid": "fixture-pod",
            "fresh": True,
        }
        raw = json.dumps(receipt).encode("utf-8")
        digest = "sha256:" + hashlib.sha256(raw).hexdigest()
        self.assertEqual(
            [
                {"name": "world-management-service", "version": "1083", "digest": digest},
                {"name": "game-session-service", "version": "1098", "digest": digest},
            ],
            first_open_migration_bindings(raw, "fixture-pod"),
        )

    def test_refuses_wrong_frontier_or_unqualified_receipt(self):
        versions = {"game-session-service": "1098", "world-management-service": "1083"}
        receipt = {"ownerMigrations": versions, "postgresPodUid": "fixture-pod", "fresh": True}
        for invalid in (
            {**receipt, "ownerMigrations": {**versions, "game-session-service": "1074"}},
            {**receipt, "ownerMigrations": {**versions, "game-session-service": "1075"}},
            {**receipt, "ownerMigrations": {**versions, "game-session-service": "1094"}},
            {**receipt, "ownerMigrations": {**versions, "world-management-service": "1076"}},
            {**receipt, "ownerMigrations": {"game-session-service": "1098"}},
            {**receipt, "ownerMigrations": {**versions, "unexpected-service": "1"}},
            {**receipt, "postgresPodUid": "different-pod"},
            {**receipt, "fresh": False},
        ):
            with self.subTest(receipt=invalid), self.assertRaisesRegex(ValueError, "First-OPEN owner migrations"):
                first_open_migration_bindings(json.dumps(invalid).encode("utf-8"), "fixture-pod")
        with self.assertRaisesRegex(ValueError, "First-OPEN owner migrations"):
            first_open_migration_bindings(json.dumps(receipt).encode("utf-8"), "")


if __name__ == "__main__":
    unittest.main()
